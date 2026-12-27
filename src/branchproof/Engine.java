package branchproof;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import java.util.stream.*;

/**
 * The core idea: a combination of branches is broken if it has an issue that none of its parts has on its own.
 * Because we compare against the parts, missing dependencies, generated code and existing errors cancel out.
 */
final class Engine {
    static final class Branch {
        final String name;
        final String commit;
        Snap solo;
        /** Every issue of this branch merged into the base. */
        Tally known = Tally.NONE;
        List<Issue> alone = List.of();
        private boolean blind;
        private Tally full;
        /** Compile errors that may only mean that libraries or generated code are missing from our view. */
        int undecided;
        Set<String> changed = Set.of();
        /** Types whose visible shape this branch changed. */
        Set<String> shapes = Set.of();
        Branch(String name, String commit) { this.name = name; this.commit = commit; }
        boolean usable() { return solo != null && alone.isEmpty(); }
    }
    enum How { SAME, PROVEN, COMPILED }
    record Pair(int a, int b, List<Issue> issues, How how, int compiled) {}
    record Held(int branch, List<Issue> issues, List<Integer> against) {}
    record Outcome(String base, Snap baseSnap, List<Branch> branches, List<Pair> pairs, List<Integer> train, List<Held> held,
                   boolean classpathIncomplete, int javaFiles, long millis) {
        boolean clean() { return held.isEmpty() && branches.stream().allMatch(Branch::usable); }
    }

    private final Git git;
    private final Javac javac;
    private final int threads;
    private final boolean tests;
    /** The base branch; it tells which migration folders are separate histories. */
    private Snap origin;
    private ExecutorService pool;

    Engine(Git git, Javac javac, int threads, boolean tests) {
        this.git = git;
        this.javac = javac;
        this.threads = threads;
        this.tests = tests;
    }

    Set<String> crashed() { return new TreeSet<>(javac.crashed()); }

    private Snap snap(String commit) throws IOException {
        Snap s = new Snap(commit, git.tree(commit), tests);
        javac.learn(s);
        return s;
    }

    /** Everything wrong with a tree. Uses the whole pool, so never call this from one of its threads. */
    private List<Issue> all(Snap s) throws IOException {
        List<Issue> r = javac.compileAll(s, pool, threads);
        r.addAll(Spring.check(origin, s, javac::facts, git::blob));
        return r;
    }

    /** What is wrong with the base. Kept per file, because a branch replaces the verdict of files it influences. */
    private record Base(Snap snap, Tally all, Map<String, long[]> byFile, List<Issue> spring) {}

    private static Base summarize(Snap snap, List<Issue> issues) {
        Map<String, List<Long>> files = new HashMap<>();
        List<Issue> spring = new ArrayList<>();
        for (Issue i : issues) {
            if (i.kind() == Issue.Kind.COMPILE) files.computeIfAbsent(i.at().get(0).path(), k -> new ArrayList<>()).add(Tally.id(i));
            else spring.add(i);
        }
        Map<String, long[]> packed = new HashMap<>();
        files.forEach((p, l) -> packed.put(p, l.stream().mapToLong(x -> x).toArray()));
        return new Base(snap, Tally.of(issues), packed, spring);
    }

    /**
     * Checks a single branch and returns the issues it adds to the base. Files it cannot influence keep the verdict
     * they have on the base.
     */
    private List<Issue> solo(Branch b, Base base) throws IOException {
        if (b.changed.isEmpty()) { b.known = base.all; return List.of(); }
        Set<String> check = new TreeSet<>(affected(b.shapes, b.solo, base.snap));
        for (String p : b.changed) if (b.solo.java.containsKey(p)) check.add(p);
        List<Issue> now = new ArrayList<>(javac.compile(b.solo, check));
        now.addAll(Spring.check(origin, b.solo, javac::facts, git::blob));
        Map<Long, Integer> change = new HashMap<>(), listed = new HashMap<>(), seen = new HashMap<>();
        for (Issue i : now) { change.merge(Tally.id(i), 1, Integer::sum); listed.merge(Tally.id(i), 1, Integer::sum); }
        for (Issue i : base.spring) change.merge(Tally.id(i), -1, Integer::sum);
        base.byFile.forEach((p, ids) -> {
            if (check.contains(p) || !b.solo.java.containsKey(p)) for (long id : ids) change.merge(id, -1, Integer::sum);
        });
        b.known = base.all.plus(change);
        List<Issue> added = new ArrayList<>();
        for (Issue i : now) {
            long id = Tally.id(i);
            if (seen.merge(id, 1, Integer::sum) > listed.get(id) - Math.max(0, change.get(id)) && !unreliable(i)) added.add(i);
        }
        return added;
    }

    /** A file javac dies on has no reliable error list, in any of the trees. */
    private boolean unreliable(Issue i) {
        return i.kind() == Issue.Kind.COMPILE && javac.crashed().contains(Javac.name(i.at().get(0).path()));
    }

    /** True when code imports packages that are neither on the classpath nor part of this project. */
    private boolean missesLibraries(Snap s, List<Issue> issues) {
        Set<String> own = new HashSet<>();
        for (String oid : s.java.values()) own.add(root(javac.facts(oid).pkg));
        return issues.stream().filter(i -> i.key().contains("|compiler.err.doesnt.exist|"))
                .map(i -> i.title().replaceFirst("^package ", "").replaceFirst(" does not exist.*", ""))
                .anyMatch(p -> !p.startsWith("java.") && !own.contains(root(p)));
    }

    private static String root(String pkg) {
        String[] p = pkg.split("\\.");
        return p.length < 3 ? p[0] : p[0] + "." + p[1];
    }

    private static final Set<String> CERTAIN = Set.of("already.defined", "missing.ret.stmt", "unreachable.stmt", "int.number.too.large",
            "not.stmt", "else.without.if", "catch.without.try", "finally.without.try", "try.without.catch.finally.or.resource.decls",
            "premature.eof", "unclosed.str.lit", "unclosed.comment", "unclosed.char.lit", "illegal.char", "orphaned", "break.outside.switch.loop",
            "cont.outside.loop", "ret.outside.meth", "invalid.meth.decl.ret.type.req", "class.public.should.be.in.file", "duplicate.class", "cyclic.inheritance");
    private static final Pattern MISMATCH = Pattern.compile("incompatible types: (?:possible lossy conversion from )?(\\S+) (?:cannot be converted to|to) (\\S+)");
    private static final Set<String> PRIMITIVES = Set.of("int", "long", "short", "byte", "char", "boolean", "float", "double", "<null>");

    /** Is this an error no matter which libraries or generated members are missing? */
    private boolean certain(Issue i, Snap s) {
        String code = i.key().split("\\|", 3)[1].replaceFirst("^compiler\\.err\\.", "");
        if (code.startsWith("expected") || code.startsWith("illegal.start.of") || CERTAIN.contains(code)) return true;
        Matcher m = MISMATCH.matcher(i.title());
        return m.lookingAt() && builtIn(m.group(1), s) && builtIn(m.group(2), s);
    }

    private boolean builtIn(String printed, Snap s) {
        // javac prints short or full names depending on what it could resolve.
        String type = printed.replaceFirst("^java\\.lang\\.(?=[A-Z])", "");
        if (PRIMITIVES.contains(type)) return true;
        if (!type.matches("[A-Z]\\w*") || s.java.values().stream().anyMatch(o -> javac.facts(o).declares.contains(type))) return false;
        try { Class.forName("java.lang." + type, false, null); return true; }
        catch (ClassNotFoundException e) { return false; }
    }

    /** Files that use Lombok, or types whose members it may have generated. */
    private Set<String> lombokUsers(Snap s) {
        Set<String> names = new HashSet<>(), r = new HashSet<>();
        s.java.forEach((p, oid) -> {
            Facts f = javac.facts(oid);
            if (f.lombok) { names.addAll(f.topLevel); r.add(p); }
        });
        r.addAll(affected(names, s));
        return r;
    }

    /** Issues in {@code whole} that neither part explains. */
    private List<Issue> fresh(List<Issue> whole, Tally a, Tally b, Tally base) {
        Map<Long, Integer> seen = new HashMap<>();
        List<Issue> r = new ArrayList<>();
        for (Issue i : whole) {
            if (unreliable(i)) continue;
            long id = Tally.id(i);
            int x = a.get(id), y = b.get(id), z = base.get(id);
            if (seen.merge(id, 1, Integer::sum) > Math.max(Math.max(x, y), x + y - z)) r.add(i);
        }
        return r;
    }

    private static Issue text(List<String> files) {
        return new Issue(Issue.Kind.TEXT, "text", "git cannot merge " + (files.size() == 1 ? files.get(0) : files.size() + " files"),
                "Both sides edited the same lines.", files.stream().map(f -> new Issue.Loc(f, 0)).toList());
    }

    private Set<String> shapes(Snap base, Snap solo, Set<String> changed) {
        Set<String> names = new HashSet<>();
        for (String p : changed) {
            String x = base.java.get(p), y = solo.java.get(p);
            Facts fx = x == null ? null : javac.facts(x), fy = y == null ? null : javac.facts(y);
            if (fx != null && fy != null && fx.shape.equals(fy.shape)) continue;
            if (fx != null) names.addAll(fx.topLevel);
            if (fy != null) names.addAll(fy.topLevel);
        }
        return names;
    }

    /**
     * Files of the merged tree whose meaning can change because these types changed shape. Shapes refer to other
     * shapes, so names are followed transitively; method bodies are only looked at on the last hop. Top-level names
     * are enough: code that uses a nested type must also mention its outer type, or a subtype that does.
     */
    private Set<String> affected(Set<String> shapes, Snap... trees) {
        if (shapes.isEmpty()) return Set.of();
        Set<String> names = new HashSet<>(shapes);
        Set<String> oids = new HashSet<>();
        for (Snap s : trees) oids.addAll(s.java.values());
        for (boolean grew = true; grew; ) {
            grew = false;
            for (Iterator<String> it = oids.iterator(); it.hasNext(); ) {
                Facts f = javac.facts(it.next());
                if (Collections.disjoint(names, f.shapeTokens)) continue;
                grew |= names.addAll(f.topLevel);
                it.remove();
            }
        }
        Set<String> r = new HashSet<>();
        trees[0].java.forEach((p, oid) -> { if (!Collections.disjoint(names, javac.facts(oid).tokens)) r.add(p); });
        return r;
    }

    private Tally full(Branch b, Tally base) throws IOException {
        synchronized (b) {
            if (b.full == null) b.full = base.store(javac.compile(b.solo, null));
            return b.full;
        }
    }

    /** The slow, obvious way to compute a pair's compile issues. Used to test the fast way. */
    List<Issue> bruteForce(Snap base, Branch a, Branch b) throws IOException {
        Git.Merge m = git.merge(a.solo.commit, b.solo.commit);
        if (!m.clean()) return List.of(text(m.conflicts()));
        return fresh(javac.compile(snap(m.commit()), null), Tally.of(javac.compile(a.solo, null)), Tally.of(javac.compile(b.solo, null)), Tally.of(javac.compile(base, null)));
    }

    private Pair pair(List<Branch> bs, int i, int j, Tally base) throws IOException {
        Branch a = bs.get(i), b = bs.get(j);
        Git.Merge m = git.merge(a.solo.commit, b.solo.commit);
        if (!m.clean()) return new Pair(i, j, List.of(text(m.conflicts())), How.SAME, 0);
        Snap s = snap(m.commit());
        if (s.files.equals(a.solo.files) || s.files.equals(b.solo.files)) return new Pair(i, j, List.of(), How.SAME, 0);

        // An untouched file can only break if both branches reach it. A file touched by
        // one branch can only break if the other branch touches or reaches it too.
        Set<String> check = new TreeSet<>(), fromA = affected(a.shapes, s, a.solo, b.solo), fromB = affected(b.shapes, s, a.solo, b.solo);
        for (String p : s.java.keySet()) {
            boolean ta = a.changed.contains(p), tb = b.changed.contains(p);
            boolean ra = ta || fromA.contains(p), rb = tb || fromB.contains(p);
            if (ra && rb) check.add(p);
        }
        int size = check.size();
        List<Issue> found = new ArrayList<>(javac.compile(s, check));
        found = fresh(found, a.known, b.known, base);
        // javac words some errors differently depending on what else it has read, so compare like with like first.
        if (!found.isEmpty()) found = new ArrayList<>(fresh(found, Tally.of(javac.compile(a.solo, check)), Tally.of(javac.compile(b.solo, check)), Tally.of(javac.compile(origin, check))));
        // Partial builds are a filter, never a verdict: confirm with complete builds before accusing anyone.
        if (!found.isEmpty()) found = new ArrayList<>(fresh(javac.compile(s, null), full(a, base), full(b, base), base));
        found.addAll(fresh(Spring.check(origin, s, javac::facts, git::blob), a.known, b.known, base));
        return new Pair(i, j, List.copyOf(found), size == 0 ? How.PROVEN : How.COMPILED, size);
    }

    Outcome run(String baseName, String baseCommit, List<Branch> bs) throws IOException {
        long t0 = System.nanoTime();
        Snap base = snap(baseCommit);
        origin = base;
        Javac.share(threads);
        pool = Executors.newFixedThreadPool(threads, r -> { Thread t = new Thread(null, r, "branchproof", 64L << 20); t.setDaemon(true); return t; });
        try {
            for (Branch b : bs) {
                Git.Merge m = git.merge(base.commit, b.commit);
                if (!m.clean()) { b.alone = List.of(text(m.conflicts())); continue; }
                b.solo = snap(m.commit());
                b.changed = b.solo.changedFrom(base);
                b.shapes = shapes(base, b.solo, b.changed);
            }
            javac.limitModules();
            // Only the summary may outlive this block; the list itself can take hundreds of megabytes.
            List<Issue> baseIssues = all(base);
            boolean incomplete = missesLibraries(base, baseIssues);
            Set<String> baseLombok = lombokUsers(base);
            Base summary = summarize(base, baseIssues);
            boolean baseBlind = incomplete || baseIssues.stream().anyMatch(i -> i.kind() == Issue.Kind.COMPILE && !baseLombok.contains(i.at().get(0).path()));
            baseIssues = null;
            if (System.getenv("BRANCHPROOF_TRACE") != null) for (Branch b : bs) if (b.solo != null)
                System.err.println("trace: " + b.name + " changes the shape of " + b.shapes + ", reaching " + affected(b.shapes, b.solo, base).size() + " files");
            List<Future<?>> jobs = new ArrayList<>();
            for (Branch b : bs) if (b.solo != null) jobs.add(pool.submit(() -> {
                List<Issue> own = new ArrayList<>(solo(b, summary));
                // Some errors only mean that we cannot see everything: libraries, or code generated by Lombok and the
                // like. Those are counted and shown as undecided. Everything else is a real error of the branch.
                b.blind = missesLibraries(b.solo, own);
                boolean blind = baseBlind || b.blind;
                Set<String> generated = blind ? Set.of() : lombokUsers(b.solo);
                int all = own.size();
                own.removeIf(i -> i.kind() == Issue.Kind.COMPILE && (blind || generated.contains(i.at().get(0).path())) && !certain(i, b.solo));
                b.undecided = all - own.size();
                // One branch adding both files means them to be separate histories, as far as we can tell.
                own.removeIf(i -> i.kind() == Issue.Kind.MIGRATION && i.key().contains("+") && i.at().stream().allMatch(l -> b.changed.contains(l.path())));
                b.alone = own;
                return null;
            }));
            for (Future<?> f : jobs) f.get();

            List<Future<Pair>> work = new ArrayList<>();
            for (int i = 0; i < bs.size(); i++) for (int j = i + 1; j < bs.size(); j++) {
                if (!bs.get(i).usable() || !bs.get(j).usable()) continue;
                int x = i, y = j;
                work.add(pool.submit(() -> pair(bs, x, y, summary.all)));
            }
            List<Pair> pairs = new ArrayList<>();
            for (Future<Pair> f : work) pairs.add(f.get());

            List<Integer> train = new ArrayList<>();
            List<Held> held = new ArrayList<>();
            plan(bs, pairs, base, summary.all, train, held);
            return new Outcome(baseName, base, bs, pairs, train, held, incomplete || bs.stream().anyMatch(b -> b.blind), base.java.size(), (System.nanoTime() - t0) / 1_000_000);
        } catch (InterruptedException e) {
            throw new IOException(e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException r) throw r;
            if (e.getCause() instanceof IOException r) throw r;
            throw new IOException(e.getCause());
        } finally {
            pool.shutdownNow();
        }
    }

    /** Result of merging branches one after another: how many went in, and what is broken that no branch explains. */
    private record Stack(int merged, List<Issue> found) {}

    private Stack stack(List<Branch> bs, List<Integer> line, Snap base, Tally known) throws IOException {
        String tip = base.commit;
        int n = 0;
        for (int i : line) {
            Git.Merge m = git.merge(tip, bs.get(i).solo.commit);
            n++;
            if (!m.clean()) return new Stack(n, List.of(text(m.conflicts())));
            tip = m.commit();
        }
        if (n < 3) return new Stack(n, List.of());
        // Every branch may bring its own known issues; anything beyond base plus those is new.
        Map<Long, Integer> extra = new HashMap<>(), seen = new HashMap<>();
        for (int i : line) bs.get(i).known.change().forEach((k, c) -> extra.merge(k, Math.max(0, c), Integer::sum));
        List<Issue> found = new ArrayList<>();
        for (Issue i : all(snap(tip))) {
            long id = Tally.id(i);
            if (!unreliable(i) && seen.merge(id, 1, Integer::sum) > known.get(id) + extra.getOrDefault(id, 0)) found.add(i);
        }
        return new Stack(n, found);
    }

    /** Pick the largest set of branches that work together, then prove that the whole set really does. */
    private void plan(List<Branch> bs, List<Pair> pairs, Snap base, Tally known, List<Integer> train, List<Held> held) throws IOException {
        int n = bs.size();
        BitSet[] bad = new BitSet[n];
        for (int i = 0; i < n; i++) bad[i] = new BitSet();
        for (Pair p : pairs) if (!p.issues.isEmpty()) { bad[p.a].set(p.b); bad[p.b].set(p.a); }
        BitSet ok = new BitSet();
        for (int i = 0; i < n; i++) if (bs.get(i).usable()) ok.set(i);
        BitSet best = Sets.independent(bad, ok);

        List<Integer> order = new ArrayList<>(best.stream().boxed().toList());
        // Flyway wants migrations to arrive in version order.
        order.sort(Comparator.comparing((Integer i) -> newest(bs.get(i), base), Engine::compareVersions).thenComparing(i -> i));

        // Pairs are already known to work, so check the whole train once. Only when that fails, look for the branch
        // that breaks it: the last one of the shortest failing prefix.
        List<Integer> line = order;
        while (true) {
            Stack all = stack(bs, line, base, known);
            if (all.found.isEmpty()) break;
            int good = Math.min(2, all.merged - 1), fails = all.merged;
            Stack worst = all;
            while (fails - good > 1) {
                int mid = (good + fails) / 2;
                Stack half = stack(bs, line.subList(0, mid), base, known);
                if (half.found.isEmpty()) good = mid;
                else { fails = mid; worst = half; }
            }
            held.add(new Held(line.get(fails - 1), worst.found, List.copyOf(line.subList(0, fails - 1))));
            line = new ArrayList<>(line);
            line.remove(fails - 1);
        }
        train.addAll(line);
        for (int i = ok.nextSetBit(0); i >= 0; i = ok.nextSetBit(i + 1)) {
            if (best.get(i)) continue;
            List<Issue> why = new ArrayList<>();
            List<Integer> against = new ArrayList<>();
            for (Pair p : pairs) if (!p.issues.isEmpty() && (p.a == i && train.contains(p.b) || p.b == i && train.contains(p.a))) {
                why.addAll(p.issues);
                against.add(p.a == i ? p.b : p.a);
            }
            if (why.isEmpty()) for (Pair p : pairs) if (!p.issues.isEmpty() && (p.a == i || p.b == i)) {
                why.addAll(p.issues);
                against.add(p.a == i ? p.b : p.a);
            }
            held.add(new Held(i, why, against));
        }
        held.sort(Comparator.comparingInt(Held::branch));
    }

    private static String newest(Branch b, Snap base) {
        return b.changed.stream().filter(p -> !base.files.containsKey(p)).map(Spring::migration).filter(Objects::nonNull)
                .max(Engine::compareVersions).orElse("");
    }

    static int compareVersions(String a, String b) {
        String[] x = a.isEmpty() ? new String[0] : a.split("\\."), y = b.isEmpty() ? new String[0] : b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            var p = i < x.length ? new java.math.BigInteger(x[i]) : java.math.BigInteger.valueOf(-1);
            var q = i < y.length ? new java.math.BigInteger(y[i]) : java.math.BigInteger.valueOf(-1);
            if (!p.equals(q)) return p.compareTo(q);
        }
        return 0;
    }

    /** Changed files of the other branch that the broken file mentions: the likely cause. */
    List<String> suspects(Issue i, Branch other, Snap base) {
        if (i.kind() != Issue.Kind.COMPILE || other.solo == null) return List.of();
        String path = i.at().get(0).path();
        Set<String> tokens = new HashSet<>();
        for (Snap s : List.of(base, other.solo)) if (s.java.containsKey(path)) tokens.addAll(javac.facts(s.java.get(path)).tokens);
        for (var m : i.detail().split("[^\\p{L}\\p{N}_$]+")) tokens.add(m);
        return other.changed.stream().filter(p -> p.endsWith(".java") && !p.equals(path)).filter(p -> {
            String oid = other.solo.java.getOrDefault(p, base.java.get(p));
            return oid != null && !Collections.disjoint(javac.facts(oid).declares, tokens);
        }).limit(3).collect(Collectors.toList());
    }
}
