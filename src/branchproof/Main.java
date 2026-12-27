package branchproof;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

public final class Main {
    static final String VERSION = "0.2.4";
    private static final String HELP = """
            branchproof %s - find branches that merge cleanly but break together

            usage: branchproof [options] [branch or glob ...]
              With no branches, every local branch not yet merged into the base is checked. If there are
              none, as in a fresh clone, the 20 most recently updated remote branches are.
              Remote branches can be named too: origin/feature or 'origin/*'.

              -C <dir>            repository (default: current directory)
              --base <ref>        branch everything lands on (default: the remote's default branch, main or master)
              --worktrees         check every git worktree as it is now, uncommitted work included
              --classpath <cp>    library jars, or @file containing them (finds more, see README)
              --source <n>        Java language level (default: that of the running JDK)
              --no-tests          ignore src/test (faster, useful without a full classpath)
              --html <file>       write a report page
              --json <file>       write machine-readable results ("-" for stdout)
              --prompts <dir>     write one fix instruction per held branch, ready for a coding agent
              --threads <n>       parallel checks (default: number of CPUs, fewer when memory is short)

            exit code: 0 all branches work together, 1 something is held back, 2 could not run
            """.formatted(VERSION);

    public static void main(String[] argv) {
        int code;
        try {
            code = run(argv);
        } catch (UserError e) {
            System.err.println("branchproof: " + e.getMessage());
            code = 2;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            for (Throwable t = e; t != null; t = t.getCause()) if (t instanceof OutOfMemoryError) {
                System.err.println("branchproof: out of memory. Give it more with JAVA_TOOL_OPTIONS=-Xmx4g, or use --threads 1 or --no-tests");
                System.exit(2);
            }
            System.err.println("branchproof: internal error, please report this");
            e.printStackTrace();
            code = 2;
        }
        System.exit(code);
    }

    static int run(String[] argv) throws IOException {
        Path dir = Path.of("");
        String base = null, cp = null, source = null, html = null, json = null, prompts = null;
        boolean worktrees = false, tests = true;
        // Each thread runs its own compiler, which wants several hundred megabytes on a big project.
        int threads = (int) Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory() / (600L << 20)));
        List<String> want = new ArrayList<>();
        for (Iterator<String> it = List.of(argv).iterator(); it.hasNext(); ) {
            String a = it.next();
            switch (a) {
                case "-h", "--help" -> { System.out.print(HELP); return 0; }
                case "--version" -> { System.out.println(VERSION); return 0; }
                case "-C" -> dir = Path.of(value(a, it));
                case "--base" -> base = value(a, it);
                case "--classpath" -> cp = value(a, it);
                case "--source" -> source = value(a, it);
                case "--html" -> html = value(a, it);
                case "--json" -> json = value(a, it);
                case "--prompts" -> prompts = value(a, it);
                case "--worktrees" -> worktrees = true;
                case "--no-tests" -> tests = false;
                case "--threads" -> {
                    try { threads = Math.max(1, Integer.parseInt(value(a, it))); }
                    catch (NumberFormatException e) { throw new UserError("--threads needs a number"); }
                }
                default -> {
                    if (a.startsWith("-")) throw new UserError("unknown option " + a + " (try --help)");
                    want.add(a);
                }
            }
        }
        if (!Files.isDirectory(dir.toAbsolutePath())) throw new UserError("no such directory: " + dir);
        if (cp != null && cp.startsWith("@")) {
            Path f = Path.of(cp.substring(1));
            if (!Files.isRegularFile(f)) throw new UserError("no such classpath file: " + f);
            cp = Files.readString(f).strip();
        }
        try (Git git = new Git(dir.toAbsolutePath())) {
            if (base == null) base = defaultBase(git);
            String baseCommit = git.commit(base);
            List<String> skipped = new ArrayList<>();
            List<Engine.Branch> bs = worktrees ? worktrees(git, base, baseCommit, want, skipped) : branches(git, base, baseCommit, want, skipped);
            if (!skipped.isEmpty()) System.err.println("branchproof: skipped " + String.join(", ", skipped) + " (no common history with " + base + ")");
            if (bs.isEmpty()) {
                System.out.println("branchproof: nothing to check, every " + (skipped.isEmpty() ? "" : "other ") + "branch is already in " + base + " (try git fetch)");
                return 0;
            }
            // An empty classpath would make javac fall back to the current directory.
            Javac javac = new Javac(git, cp == null || cp.isEmpty() ? "/branchproof-no-classpath" : cp, source);
            Engine engine = new Engine(git, javac, threads, tests);
            Engine.Outcome o = engine.run(base, baseCommit, bs);
            Report r = new Report(o, engine, git);
            if ("-".equals(json)) System.out.println(r.json());
            else {
                System.out.print(r.text());
                if (json != null) write(Path.of(json), r.json());
            }
            if (html != null) write(Path.of(html), r.html());
            if (prompts != null) for (Engine.Held h : o.held())
                write(Path.of(prompts).resolve(bs.get(h.branch()).name.replaceAll("[^\\p{L}\\p{N}._-]", "-") + ".md"), r.prompt(h));
            return o.clean() ? 0 : 1;
        }
    }

    private static String value(String opt, Iterator<String> it) {
        if (!it.hasNext()) throw new UserError(opt + " needs a value");
        return it.next();
    }

    private static void write(Path p, String s) throws IOException {
        if (p.toAbsolutePath().getParent() != null) Files.createDirectories(p.toAbsolutePath().getParent());
        Files.writeString(p, s);
    }

    private static String defaultBase(Git git) throws IOException {
        List<String> tries = new ArrayList<>();
        Git.Result head = git.run(git.repo, Map.of(), "symbolic-ref", "--quiet", "--short", "refs/remotes/origin/HEAD");
        if (head.code() == 0) {
            String remote = head.out().trim();
            tries.add(remote.replaceFirst("^origin/", ""));
            tries.add(remote);
        }
        tries.addAll(List.of("main", "master"));
        for (String t : tries)
            if (git.run(git.repo, Map.of(), "rev-parse", "--verify", "--quiet", t + "^{commit}").code() == 0) return t;
        throw new UserError("cannot tell which branch is the base; pass --base");
    }

    private static List<String> refs(Git git, String... args) throws IOException {
        List<String> cmd = new ArrayList<>(List.of("for-each-ref", "--format=%(symref)%(refname)"));
        cmd.addAll(List.of(args));
        // Symbolic refs such as origin/HEAD print their target first and are dropped here.
        return git.must(cmd.toArray(String[]::new)).lines().filter(l -> l.indexOf("refs/", 1) < 0)
                .map(l -> l.replaceFirst("^refs/(heads|remotes)/", "")).toList();
    }

    private static List<Engine.Branch> branches(Git git, String base, String baseCommit, List<String> want, List<String> skipped) throws IOException {
        List<String> all = refs(git, "refs/heads", "refs/remotes");
        // The base also exists as origin/main; comparing it with itself is noise.
        String baseName = base.replaceFirst("^[^/]+/(?=(main|master|develop)$)", "");
        Set<String> remotes = new HashSet<>(git.must("remote").lines().toList());
        Set<String> names = new LinkedHashSet<>();
        if (want.isEmpty()) {
            names.addAll(refs(git, "--no-merged=" + base, "refs/heads"));
            names.remove(base);
            names.removeAll(unrelated(git, baseCommit, names, skipped));
            if (names.isEmpty()) {
                List<String> remote = new ArrayList<>(refs(git, "--no-merged=" + base, "--sort=-committerdate", "refs/remotes"));
                remote.removeIf(n -> isBase(n, baseName, remotes));
                // Look only as far as needed: a big project can have thousands of remote branches.
                for (int i = 0; i < remote.size() && names.size() < 20; ) {
                    if (unrelated(git, baseCommit, List.of(remote.get(i)), skipped).isEmpty()) names.add(remote.get(i++));
                    else remote.remove(i);
                }
                if (!names.isEmpty()) System.err.println("branchproof: no unmerged local branches; checking "
                        + (remote.size() > 20 ? "the 20 most recently updated of " + remote.size() : "" + remote.size()) + " remote branches");
            }
        } else for (String w : want) {
            if (w.contains("*")) {
                String re = "\\Q" + w.replace("*", "\\E.*\\Q") + "\\E";
                List<String> hit = all.stream().filter(b -> b.matches(re) && !isBase(b, baseName, remotes)).toList();
                if (hit.isEmpty()) throw new UserError("no branch matches " + w + " (for remote branches: 'origin/*', after git fetch)");
                names.addAll(hit);
                names.removeAll(unrelated(git, baseCommit, hit, skipped));
            } else {
                if (!git.related(baseCommit, git.commit(w))) throw new UserError(w + " has no common history with " + base + ", so git cannot merge it");
                names.add(w);
            }
        }
        names.remove(base);
        List<Engine.Branch> r = new ArrayList<>();
        for (String n : names) r.add(new Engine.Branch(n, git.commit(n)));
        return r;
    }

    /** The branches git could never merge into the base. They are also added to skipped, once each. */
    private static List<String> unrelated(Git git, String baseCommit, Collection<String> names, List<String> skipped) throws IOException {
        List<String> r = new ArrayList<>();
        for (String n : names) if (!git.related(baseCommit, git.commit(n))) {
            r.add(n);
            if (!skipped.contains(n)) skipped.add(n);
        }
        return r;
    }

    private static boolean isBase(String branch, String base, Set<String> remotes) {
        int slash = branch.indexOf('/');
        return branch.equals(base) || slash > 0 && remotes.contains(branch.substring(0, slash)) && branch.substring(slash + 1).equals(base);
    }

    private static List<Engine.Branch> worktrees(Git git, String base, String baseCommit, List<String> want, List<String> skipped) throws IOException {
        if (!want.isEmpty()) throw new UserError("--worktrees checks all worktrees; do not list branches with it");
        List<Engine.Branch> r = new ArrayList<>();
        for (String block : git.must("worktree", "list", "--porcelain").split("\n\n")) {
            String path = null, branch = null;
            boolean skip = false;
            for (String l : block.split("\n")) {
                if (l.startsWith("worktree ")) path = l.substring(9);
                if (l.startsWith("branch ")) branch = l.substring(7).replaceFirst("^refs/heads/", "");
                if (l.equals("bare") || l.startsWith("prunable")) skip = true;
            }
            if (path == null || skip || base.equals(branch)) continue;
            String name = branch != null ? branch : Path.of(path).getFileName().toString(), commit = git.snapshot(Path.of(path));
            if (git.related(baseCommit, commit)) r.add(new Engine.Branch(name, commit));
            else skipped.add(name);
        }
        return r;
    }
}
