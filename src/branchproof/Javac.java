package branchproof;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.util.*;
import java.io.*;
import java.lang.module.*;
import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import javax.tools.*;

/** Runs the real Java compiler over a snapshot, entirely in memory, without generating class files. */
final class Javac {
    private static final JavaCompiler TOOL = ToolProvider.getSystemJavaCompiler();
    private static final Pattern CAPTURE = Pattern.compile("capture#\\d+");
    private static final Pattern MISSING = Pattern.compile("^cannot find symbol[\\s\\S]*location: package (\\S+)");
    private final Git git;
    private final String classpath;
    private final String source;
    private final Map<String, Facts> facts = new ConcurrentHashMap<>();
    private volatile Set<String> modules;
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
        Src(String path, String oid, boolean outline) {
            super(uri(path), Kind.SOURCE);
            this.path = path;
            this.oid = oid;
            this.stub = outline || crashed.contains(name(path)) && facts(oid) != null;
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

    /**
     * Show the compiler only the JDK modules this project mentions. For every reference to a missing library, javac
     * searches all modules it can see just to word the error; with the whole JDK that is most of the running time.
     * Call this once, after all sources are known and before compiling: every tree must see the same modules.
     */
    void limitModules() {
        Map<String, ModuleReference> system = new HashMap<>();
        Map<String, String> owner = new HashMap<>();
        for (ModuleReference r : ModuleFinder.ofSystem().findAll()) {
            system.put(r.descriptor().name(), r);
            for (String p : r.descriptor().packages()) owner.put(p, r.descriptor().name());
        }
        Set<String> names = new HashSet<>();
        for (Facts f : facts.values()) names.addAll(f.platform);
        Deque<String> todo = new ArrayDeque<>(List.of("java.base"));
        for (String n : names) for (String p = n; ; p = p.substring(0, p.lastIndexOf('.'))) {
            if (owner.containsKey(p)) { todo.add(owner.get(p)); break; }
            if (p.indexOf('.') < 0) break;
        }
        Set<String> need = new HashSet<>();
        while (!todo.isEmpty()) {
            String m = todo.pop();
            if (system.containsKey(m) && need.add(m)) for (ModuleDescriptor.Requires r : system.get(m).descriptor().requires()) todo.add(r.name());
        }
        modules = need;
    }

    Facts facts(String oid) { return facts.get(oid); }

    /** Parse every blob of the snapshot that has not been seen before. */
    void learn(Snap s) throws IOException {
        List<Src> todo = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        s.java.forEach((p, oid) -> { if (!facts.containsKey(oid) && seen.add(oid)) todo.add(new Src(p, oid, false)); });
        if (todo.isEmpty()) return;
        JavacTask t = (JavacTask) TOOL.getTask(Writer.nullWriter(), managers.get(), d -> { }, options(), null, todo);
        Trees trees = Trees.instance(t);
        for (CompilationUnitTree cu : t.parse()) {
            String oid = s.java.get(path(cu.getSourceFile()));
            facts.put(oid, Facts.of(cu, git.blob(oid), trees));
        }
    }

    /**
     * Compile the given files of a snapshot and return their errors. Other files are available on the source path,
     * without method bodies, and errors in them are not reported.
     */
    List<Issue> compile(Snap s, Collection<String> only) throws IOException {
        List<Issue> r = new ArrayList<>();
        for (Set<String> piece : split(only == null ? s.java.keySet() : only, part)) r.addAll(part(s, piece));
        return r;
    }

    /** Compile a whole snapshot, using every thread of the pool. */
    List<Issue> compileAll(Snap s, ExecutorService pool, int threads) throws IOException {
        List<Future<List<Issue>>> jobs = new ArrayList<>();
        for (Set<String> piece : split(s.java.keySet(), Math.min(part, Math.max(700, s.java.size() / threads)))) jobs.add(pool.submit(() -> part(s, piece)));
        List<Issue> r = new ArrayList<>();
        try {
            for (Future<List<Issue>> j : jobs) r.addAll(j.get());
        } catch (InterruptedException e) {
            throw new IOException(e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException x) throw x;
            if (e.getCause() instanceof IOException x) throw x;
            throw new IOException(e.getCause());
        }
        return r;
    }

    /** Files per compiler run: what fits when every thread gets its share of the memory. */
    private static int part = 1000;

    static void share(int threads) { part = (int) Math.max(1000, Runtime.getRuntime().maxMemory() / threads / (900L << 10)); }

    /**
     * javac keeps every syntax tree in memory, so big projects are compiled in parts. A file goes to a part by its
     * name, not its position: a file added elsewhere must not move it.
     */
    private static Collection<Set<String>> split(Collection<String> paths, int size) {
        if (paths.size() <= size * 3 / 2) return List.of(new LinkedHashSet<>(paths));
        // Powers of two, so that the number of parts rarely changes between trees and then only splits parts.
        int n = Integer.highestOneBit(Math.max(1, (paths.size() - 1) / size)) * 2;
        Map<Integer, Set<String>> r = new TreeMap<>();
        for (String p : paths) r.computeIfAbsent((name(p).hashCode() * 0x9E3779B9 >>> 1) % n, k -> new LinkedHashSet<>()).add(p);
        return r.values();
    }

    /** Files declaring types that cannot be found by file name. The compiler always has to be given those. */
    private Set<String> helpers(Snap s) {
        Set<String> r = new HashSet<>();
        s.java.forEach((p, oid) -> {
            String n = name(p).replace(".java", "");
            for (String t : facts(oid).topLevel) if (!t.equals(n)) r.add(p);
        });
        return r;
    }

    private List<Issue> part(Snap s, Set<String> only) throws IOException {
        while (true) {
            String[] at = new String[2];
            try {
                long t0 = System.nanoTime();
                List<Issue> found = attempt(s, only, at);
                if (System.getenv("BRANCHPROOF_TRACE") != null) System.err.printf("trace: compiled %s of %d files, %d errors, %.1fs%n",
                        only.size(), s.java.size(), found.size(), (System.nanoTime() - t0) / 1e9);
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

    private List<Issue> attempt(Snap s, Set<String> wanted, String[] at) throws IOException {
        boolean full = wanted.containsAll(s.java.keySet());
        Set<String> outlined = Set.copyOf(crashed), without = Set.copyOf(hopeless);
        List<Src> roots = new ArrayList<>();
        for (String p : wanted) if (s.java.containsKey(p) && !without.contains(name(p))) roots.add(new Src(p, s.java.get(p), false));
        if (roots.isEmpty()) return new ArrayList<>();
        if (!full) for (String p : helpers(s)) if (!wanted.contains(p) && !without.contains(name(p))) roots.add(new Src(p, s.java.get(p), true));

        Map<String, List<Src>> byPackage = new HashMap<>();
        if (!full) s.java.forEach((p, oid) -> { if (!without.contains(name(p))) byPackage.computeIfAbsent(facts(oid).pkg, k -> new ArrayList<>()).add(new Src(p, oid, true)); });

        List<Issue> out = new ArrayList<>();
        Map<String, Issue> texts = new HashMap<>();
        DiagnosticListener<JavaFileObject> listen = d -> {
            if (d.getKind() != Diagnostic.Kind.ERROR) return;
            String path = d.getSource() == null ? "" : path(d.getSource());
            // Wording a message is expensive and a big project without its libraries has hundreds of thousands.
            if (!wanted.contains(path)) return;
            String msg = d.getMessage(Locale.ENGLISH).strip();
            // For a missing library javac picks one of two wordings depending on which files it has loaded so far.
            Matcher lib = MISSING.matcher(msg);
            String key = lib.find() ? "compiler.err.doesnt.exist|package " + lib.group(1) + " does not exist" : d.getCode() + "|"
                    // "capture#681" is a running number: it shifts whenever any other file is added.
                    + (msg.contains("capture#") ? CAPTURE.matcher(msg).replaceAll("capture") : msg);
            // Use the file name, not the path: when one branch moves a file, its old errors move with it.
            String file = path.substring(path.lastIndexOf('/') + 1);
            // The same error often repeats dozens of times in one file; share its texts.
            Issue same = texts.get(file + "|" + key);
            if (same == null) {
                same = new Issue(Issue.Kind.COMPILE, file + "|" + key, msg.indexOf('\n') < 0 ? msg : msg.lines().findFirst().orElse(""), msg, List.of());
                texts.put(same.key(), same);
            }
            out.add(new Issue(same.kind(), same.key(), same.title(), same.detail(), List.of(new Issue.Loc(path, Math.max(0, d.getLineNumber())))));
        };
        var fm = new ForwardingJavaFileManager<>(managers.get()) {
            @Override public boolean hasLocation(Location l) {
                return l == StandardLocation.SOURCE_PATH ? !full : super.hasLocation(l);
            }
            @Override public Iterable<Set<Location>> listLocationsForModules(Location l) throws IOException {
                Iterable<Set<Location>> all = super.listLocationsForModules(l);
                if (l != StandardLocation.SYSTEM_MODULES || modules == null) return all;
                List<Set<Location>> r = new ArrayList<>();
                for (Set<Location> set : all) {
                    Set<Location> keep = new LinkedHashSet<>();
                    for (Location m : set) if (modules.contains(inferModuleName(m))) keep.add(m);
                    if (!keep.isEmpty()) r.add(keep);
                }
                return r;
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
