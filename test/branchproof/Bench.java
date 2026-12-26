package branchproof;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * Checks branchproof against real repositories.
 *   history: replays real merge commits. They landed, so a reported conflict deserves a look; the incremental
 *            answer must also equal a complete rebuild.
 *   mutate:  branch A renames a method everywhere, branch B adds a copy of a class. The verdict is compared
 *            with a separate javac process compiling the merged files on disk.
 */
public final class Bench {
    public static void main(String[] a) throws Exception {
        try (Git g = new Git(Path.of(a[1]).toAbsolutePath())) {
            if (a[0].equals("history")) history(g, Integer.parseInt(a[2]), a.length > 3);
            else mutate(g, Integer.parseInt(a[2]), a[3], Long.parseLong(a[4]));
        }
        System.exit(0);
    }

    private static void history(Git g, int max, boolean noTests) throws IOException {
        Engine e = new Engine(g, new Javac(g, "/none", null), 2, !noTests);
        int n = 0, text = 0, flagged = 0, differ = 0;
        for (String m : g.must("rev-list", "--merges", "HEAD").lines().toList()) {
            if (n >= max) break;
            String[] p = g.must("rev-list", "--parents", "-n", "1", m).trim().split(" ");
            if (p.length != 3) continue;
            Git.Result mb = g.run(g.repo, Map.of(), "merge-base", p[1], p[2]);
            String base = mb.out().trim();
            if (mb.code() != 0 || base.equals(p[1]) || base.equals(p[2])) continue;
            if (g.must("diff", "--name-only", base, p[1], "--", "*.java").isBlank() || g.must("diff", "--name-only", base, p[2], "--", "*.java").isBlank()) continue;
            List<Engine.Branch> bs = List.of(new Engine.Branch("p1", p[1]), new Engine.Branch("p2", p[2]));
            Engine.Outcome o = e.run("base", base, bs);
            n++;
            if (o.pairs().isEmpty()) { System.out.println(m.substring(0, 10) + " broken alone " + bs.get(0).alone + bs.get(1).alone); continue; }
            Set<String> fast = new TreeSet<>(), slow = new TreeSet<>();
            boolean t = false, f = false;
            for (Issue i : o.pairs().get(0).issues()) {
                if (i.kind() == Issue.Kind.TEXT) t = true; else { f = true; System.out.println(m.substring(0, 10) + " " + i.kind() + " " + i.at() + " " + i.detail().replace("\n", " ")); }
                if (i.kind() == Issue.Kind.COMPILE || i.kind() == Issue.Kind.TEXT) fast.add(i.key());
            }
            for (Issue i : e.bruteForce(o.baseSnap(), bs.get(0), bs.get(1))) slow.add(i.key());
            if (t) text++;
            if (f) flagged++;
            if (!fast.equals(slow)) { differ++; System.out.println(m.substring(0, 10) + " DIFFER fast=" + fast + " slow=" + slow); }
        }
        System.out.printf("history: %d merges, %d text conflicts, %d flagged, %d differ from a full rebuild%n", n, text, flagged, differ);
    }

    private static String commit(Git g, String parent, Map<String, String> set) throws IOException {
        Path idx = Files.createTempFile("idx", ""), blob = Files.createTempFile("blob", "");
        Files.delete(idx);
        Map<String, String> env = Map.of("GIT_INDEX_FILE", idx.toString());
        g.must(g.repo, env, "read-tree", parent);
        for (var e : set.entrySet()) {
            Files.writeString(blob, e.getValue());
            String oid = g.must("hash-object", "-w", "--no-filters", blob.toString()).trim();
            g.must(g.repo, env, "update-index", "--add", "--cacheinfo", "100644," + oid + "," + e.getKey());
        }
        String tree = g.must(g.repo, env, "write-tree").trim();
        Files.deleteIfExists(idx);
        return g.must("commit-tree", tree, "-p", parent, "-m", "x").trim();
    }

    private static boolean compiles(Git g, String commit, String prefix) throws Exception {
        Path d = Files.createTempDirectory("truth");
        List<String> cmd = new ArrayList<>(List.of("javac", "-proc:none", "-nowarn", "-cp", "/none", "-d", d.resolve("out").toString()));
        for (var e : g.tree(commit).entrySet()) if (e.getKey().startsWith(prefix) && e.getKey().endsWith(".java") && !e.getKey().endsWith("module-info.java")) {
            Path p = d.resolve(e.getKey());
            Files.createDirectories(p.getParent());
            Files.writeString(p, g.blob(e.getValue()));
            cmd.add(p.toString());
        }
        Path args = Files.write(d.resolve("args"), cmd.subList(1, cmd.size()));
        int code = new ProcessBuilder("javac", "@" + args).redirectErrorStream(true).redirectOutput(d.resolve("log").toFile()).start().waitFor();
        try (var s = Files.walk(d)) { for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(p); }
        return code == 0;
    }

    private static void mutate(Git g, int want, String prefix, long seed) throws Exception {
        String head = g.commit("HEAD");
        if (!compiles(g, head, prefix)) throw new IllegalStateException("base does not compile on its own");
        Map<String, String> src = new TreeMap<>();
        g.tree(head).forEach((p, o) -> { if (p.startsWith(prefix) && p.endsWith(".java") && !p.endsWith("-info.java")) src.put(p, g.blob(o)); });
        List<String> paths = new ArrayList<>(src.keySet());
        Random r = new Random(seed);
        Pattern decl = Pattern.compile("(?:public|protected|static) [\\w<>\\[\\], ?]*\\b([a-z]\\w{4,})\\(");
        Engine e = new Engine(g, new Javac(g, "/none", null), 2, false);
        int tp = 0, tn = 0, fp = 0, fn = 0, skipped = 0;
        long ms = 0;
        while (tp + tn + fp + fn < want) {
            List<String> names = new ArrayList<>();
            String home = paths.get(r.nextInt(paths.size()));
            for (Matcher m = decl.matcher(src.get(home)); m.find(); ) names.add(m.group(1));
            if (names.isEmpty()) continue;
            String name = names.get(r.nextInt(names.size()));
            Pattern use = Pattern.compile("\\b" + name + "\\b");
            Map<String, String> a = new HashMap<>();
            src.forEach((p, s) -> { if (use.matcher(s).find()) a.put(p, use.matcher(s).replaceAll(name + "Renamed")); });
            // Mostly copy another file that mentions the method, otherwise any file.
            Set<String> users = new TreeSet<>(a.keySet());
            users.remove(home);
            List<String> from = r.nextInt(4) > 0 ? new ArrayList<>(users) : paths;
            if (from.isEmpty()) continue;
            String victim = from.get(r.nextInt(from.size()));
            String cls = victim.substring(victim.lastIndexOf('/') + 1).replace(".java", "");
            Map<String, String> b = Map.of(victim.replace(cls + ".java", cls + "Copy.java"), src.get(victim).replaceAll("\\b" + cls + "\\b", cls + "Copy"));
            List<Engine.Branch> bs = List.of(new Engine.Branch("a", commit(g, head, a)), new Engine.Branch("b", commit(g, head, b)));
            Engine.Outcome o = e.run("HEAD", head, bs);
            if (o.pairs().isEmpty()) { skipped++; continue; }
            boolean said = !o.pairs().get(0).issues().isEmpty();
            boolean truth = !compiles(g, g.merge(bs.get(0).commit, bs.get(1).commit).commit(), prefix);
            ms += o.millis();
            if (said && truth) tp++; else if (said) fp++; else if (truth) fn++; else tn++;
            System.out.println(name + " + copy of " + cls + ": " + (truth ? "broken" : "fine") + (said == truth ? ", correct" : ", WRONG"));
            if (said != truth) System.out.println("WRONG said=" + said + " truth=" + truth + " " + name + " copy of " + victim + " " + o.pairs().get(0).issues());
        }
        System.out.printf("mutate: %d cases, really broken %d, found %d, missed %d, false alarms %d, clean %d, unusable mutations skipped %d, average %d ms%n",
                want, tp + fn, tp, fn, fp, tn, skipped, ms / want);
    }
}
