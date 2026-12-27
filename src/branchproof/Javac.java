package branchproof;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.util.*;
import java.io.*;
import java.net.URI;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.*;
import javax.tools.*;

/** Runs the real Java compiler over a snapshot, entirely in memory, without generating class files. */
final class Javac {
    private static final JavaCompiler TOOL = ToolProvider.getSystemJavaCompiler();
    private static final Pattern MISSING = Pattern.compile("^cannot find symbol[\\s\\S]*location: package (\\S+)");
    private final Git git;
    private final String classpath;
    private final String source;
    private final Map<String, Facts> facts = new ConcurrentHashMap<>();
    private final Set<String> crashed = ConcurrentHashMap.newKeySet();
    private final Set<String> hopeless = ConcurrentHashMap.newKeySet();
    private final ThreadLocal<StandardJavaFileManager> managers =
            ThreadLocal.withInitial(() -> TOOL.getStandardFileManager(d -> { }, Locale.ENGLISH, null));

    Javac(Git git, String classpath, String source) {
        if (TOOL == null) throw new UserError("branchproof needs a JDK (17+), not just a JRE");
        this.git = git;
        this.classpath = classpath;
        this.source = source;
    }

    private final class Src extends SimpleJavaFileObject {
        final String path, oid;
        final boolean stub;
        Src(String path, String oid) {
            super(uri(path), Kind.SOURCE);
            this.path = path;
            this.oid = oid;
            this.stub = crashed.contains(name(path)) && facts(oid) != null;
        }
        @Override public CharSequence getCharContent(boolean i) { return stub ? facts(oid).api : git.blob(oid); }
    }

    private static URI uri(String path) {
        try { return new URI("mem", null, "/" + path, null); }
        catch (java.net.URISyntaxException e) { throw new IllegalArgumentException(path, e); }
    }

    /** javac hands our file objects back inside its own wrappers, so identify them by URI. */
    private static String path(JavaFileObject f) {
        URI u = f.toUri();
        return "mem".equals(u.getScheme()) ? u.getPath().substring(1) : u.toString();
    }

    private List<String> options() {
        List<String> o = new ArrayList<>(List.of("-proc:none", "-implicit:none", "-Xlint:none", "-nowarn",
                "-Xmaxerrs", "1000000", "-XDshould-stop.ifError=FLOW", "-classpath", classpath));
        if (source != null) o.addAll(List.of("-source", source));
        return o;
    }

    /** File names whose method bodies this compiler cannot get through. Only their outline is compiled. */
    Set<String> crashed() { return crashed; }

    static String name(String path) { return path.substring(path.lastIndexOf('/') + 1); }

    Facts facts(String oid) { return facts.get(oid); }

    /** Parse every blob of the snapshot that has not been seen before. */
    void learn(Snap s) throws IOException {
        List<Src> todo = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        s.java.forEach((p, oid) -> { if (!facts.containsKey(oid) && seen.add(oid)) todo.add(new Src(p, oid)); });
        if (todo.isEmpty()) return;
        JavacTask t = (JavacTask) TOOL.getTask(Writer.nullWriter(), managers.get(), d -> { }, options(), null, todo);
        Trees trees = Trees.instance(t);
        for (CompilationUnitTree cu : t.parse()) {
            String oid = s.java.get(path(cu.getSourceFile()));
            facts.put(oid, Facts.of(cu, git.blob(oid), trees));
        }
    }

    /** Compile the given files of a snapshot; everything else is available on the source path. */
    List<Issue> compile(Snap s, Collection<String> only) throws IOException {
        while (true) {
            String[] at = new String[2];
            try {
                List<Issue> found = attempt(s, only, at);
                found.removeIf(i -> crashed.contains(name(i.at().get(0).path())));
                return found;
            } catch (IllegalStateException e) {
                // javac has bugs of its own, mostly around code whose libraries are missing. Leave out the bodies of
                // the file it died on and go again; if even the outline kills it, leave out the file.
                if (!(e.getCause() instanceof AssertionError || e.getCause() instanceof RuntimeException) || at[0] == null) throw e;
                String file = name(at[0]);
                boolean outlineOnly = at[1] != null;
                if (!crashed.add(file) && outlineOnly && !hopeless.add(file)) throw e;
            }
        }
    }

    private List<Issue> attempt(Snap s, Collection<String> only, String[] at) throws IOException {
        boolean full = only == null;
        Set<String> outlined = Set.copyOf(crashed), without = Set.copyOf(hopeless);
        List<Src> roots = new ArrayList<>();
        for (String p : full ? s.java.keySet() : only) if (s.java.containsKey(p) && !without.contains(name(p))) roots.add(new Src(p, s.java.get(p)));
        if (roots.isEmpty()) return new ArrayList<>();

        Map<String, List<Src>> byPackage = new HashMap<>();
        if (!full) s.java.forEach((p, oid) -> { if (!without.contains(name(p))) byPackage.computeIfAbsent(facts(oid).pkg, k -> new ArrayList<>()).add(new Src(p, oid)); });

        List<Issue> out = new ArrayList<>();
        DiagnosticListener<JavaFileObject> listen = d -> {
            if (d.getKind() != Diagnostic.Kind.ERROR) return;
            String path = d.getSource() == null ? "" : path(d.getSource());
            String msg = d.getMessage(Locale.ENGLISH).strip();
            // For a missing library javac picks one of two wordings depending on which files it has loaded so far.
            Matcher lib = MISSING.matcher(msg);
            String key = lib.find() ? "compiler.err.doesnt.exist|package " + lib.group(1) + " does not exist" : d.getCode() + "|" + msg;
            // Use the file name, not the path: when one branch moves a file, its old errors move with it.
            String file = path.substring(path.lastIndexOf('/') + 1);
            out.add(new Issue(Issue.Kind.COMPILE, file + "|" + key, msg.lines().findFirst().orElse(""),
                    msg, List.of(new Issue.Loc(path, Math.max(0, d.getLineNumber())))));
        };
        var fm = new ForwardingJavaFileManager<>(managers.get()) {
            @Override public boolean hasLocation(Location l) {
                return l == StandardLocation.SOURCE_PATH ? !full : super.hasLocation(l);
            }
            @Override public Iterable<JavaFileObject> list(Location l, String pkg, Set<JavaFileObject.Kind> kinds, boolean rec) throws IOException {
                if (l != StandardLocation.SOURCE_PATH) return super.list(l, pkg, kinds, rec);
                return kinds.contains(JavaFileObject.Kind.SOURCE) ? List.copyOf(byPackage.getOrDefault(pkg, List.of())) : List.of();
            }
            @Override public String inferBinaryName(Location l, JavaFileObject f) {
                if (!(f instanceof Src x)) return super.inferBinaryName(l, f);
                String n = x.path.substring(x.path.lastIndexOf('/') + 1).replace(".java", "");
                String pkg = facts(x.oid).pkg;
                return pkg.isEmpty() ? n : pkg + "." + n;
            }
            @Override public boolean isSameFile(FileObject a, FileObject b) {
                return a instanceof Src x && b instanceof Src y ? x.path.equals(y.path) : a.equals(b);
            }
            @Override public boolean contains(Location l, FileObject f) throws IOException {
                return f instanceof Src ? l == StandardLocation.SOURCE_PATH : super.contains(l, f);
            }
            @Override public void close() { }
        };
        JavacTask t = (JavacTask) TOOL.getTask(Writer.nullWriter(), fm, listen, options(), null, roots);
        t.addTaskListener(new TaskListener() {
            @Override public void started(TaskEvent e) {
                if (e.getKind() == TaskEvent.Kind.ANALYZE && e.getSourceFile() != null) {
                    at[0] = path(e.getSourceFile());
                    at[1] = outlined.contains(name(at[0])) ? "" : null;
                }
            }
        });
        t.analyze();
        return out;
    }
}
