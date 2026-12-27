package branchproof;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Talks to git. Every object we create (virtual merges, worktree snapshots) goes to a temporary
 * object store, so the user's repository, index and working trees are never written to.
 */
final class Git implements AutoCloseable {
    record Merge(String commit, List<String> conflicts) {
        boolean clean() { return conflicts.isEmpty(); }
    }
    record Result(int code, String out, String err) {}

    final Path repo;
    private final Path tmp;
    private final Map<String, String> env = new HashMap<>();
    private final Map<String, String> blobs = new ConcurrentHashMap<>();
    private Process cat;
    private DataInputStream catOut;
    private OutputStream catIn;

    Git(Path repo) throws IOException {
        this.repo = repo;
        this.tmp = Files.createTempDirectory("branchproof-");
        Files.createDirectories(tmp.resolve("objects"));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { close(); } catch (IOException | RuntimeException ignored) { }
        }));
        String objects = must("rev-parse", "--path-format=absolute", "--git-path", "objects").trim();
        env.put("GIT_OBJECT_DIRECTORY", tmp.resolve("objects").toString());
        env.put("GIT_ALTERNATE_OBJECT_DIRECTORIES", objects);
        for (String who : List.of("AUTHOR", "COMMITTER")) {
            env.put("GIT_" + who + "_NAME", "branchproof");
            env.put("GIT_" + who + "_EMAIL", "branchproof@localhost");
            env.put("GIT_" + who + "_DATE", "2000-01-01T00:00:00Z");
        }
    }

    Result run(Path dir, Map<String, String> extra, String... args) throws IOException {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile());
        pb.environment().putAll(env);
        pb.environment().putAll(extra);
        Path err = Files.createTempFile(tmp, "err", "");
        pb.redirectError(err.toFile());
        Process p = pb.start();
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            int code = p.waitFor();
            return new Result(code, out, Files.readString(err));
        } catch (InterruptedException e) {
            throw new IOException(e);
        } finally {
            Files.deleteIfExists(err);
        }
    }

    String must(String... args) throws IOException { return must(repo, Map.of(), args); }

    String must(Path dir, Map<String, String> extra, String... args) throws IOException {
        Result r = run(dir, extra, args);
        if (r.code != 0) throw new UserError("git " + String.join(" ", args) + " failed: " + r.err.trim());
        return r.out;
    }

    String commit(String ref) throws IOException {
        Result r = run(repo, Map.of(), "rev-parse", "--verify", "--quiet", "--end-of-options", ref + "^{commit}");
        if (r.code != 0) throw new UserError("not a commit or branch: " + ref);
        return r.out.trim();
    }

    /** Whether two commits have a common ancestor. Git refuses to merge branches that do not, such as gh-pages. */
    boolean related(String a, String b) throws IOException {
        Result r = run(repo, Map.of(), "merge-base", a, b);
        if (r.code == 0) return true;
        if (r.code != 1) throw new UserError("git merge-base failed: " + r.err.trim());
        // A shallow clone hides the common ancestor; skipping the branch then would hide real conflicts.
        if (must("rev-parse", "--is-shallow-repository").trim().equals("true"))
            throw new UserError("this is a shallow clone, so git cannot see where branches split off; run git fetch --unshallow first");
        return false;
    }

    /** Merge two commits in memory. A clean merge comes back as a real commit so it can be merged again. */
    Merge merge(String a, String b) throws IOException {
        Result r = run(repo, Map.of(), "merge-tree", "--write-tree", "--name-only", "--no-messages", "-z", a, b);
        if (r.code != 0 && r.code != 1)
            throw new UserError("git merge-tree failed (git 2.38+ is required): " + r.err.trim());
        String[] parts = r.out.split("\0");
        if (r.code == 1) {
            List<String> files = new ArrayList<>(new LinkedHashSet<>(Arrays.asList(parts).subList(1, parts.length)));
            files.removeIf(String::isEmpty);
            return new Merge(null, files.isEmpty() ? List.of("(unknown)") : files);
        }
        String c = must("commit-tree", parts[0].trim(), "-p", a, "-p", b, "-m", "branchproof virtual merge").trim();
        return new Merge(c, List.of());
    }

    /** Commit whatever is in a worktree right now, including uncommitted and untracked files. */
    String snapshot(Path worktree) throws IOException {
        Path index = tmp.resolve("index-" + UUID.randomUUID());
        Map<String, String> e = Map.of("GIT_INDEX_FILE", index.toString());
        must(worktree, e, "read-tree", "HEAD");
        must(worktree, e, "add", "-A");
        String tree = must(worktree, e, "write-tree").trim();
        String head = must(worktree, Map.of(), "rev-parse", "HEAD").trim();
        if (tree.equals(must(worktree, Map.of(), "rev-parse", "HEAD^{tree}").trim())) return head;
        return must("commit-tree", tree, "-p", head, "-m", "branchproof worktree snapshot").trim();
    }

    Map<String, String> tree(String commit) throws IOException {
        Map<String, String> files = new TreeMap<>();
        for (String e : must("ls-tree", "-r", "-z", commit).split("\0")) {
            if (e.isEmpty()) continue;
            int tab = e.indexOf('\t');
            String[] meta = e.substring(0, tab).split(" ");
            if (meta[1].equals("blob") && !meta[0].equals("120000")) files.put(e.substring(tab + 1), meta[2]);
        }
        return files;
    }

    String blob(String oid) {
        return blobs.computeIfAbsent(oid, this::readBlob);
    }

    private synchronized String readBlob(String oid) {
        try {
            if (cat == null) {
                ProcessBuilder pb = new ProcessBuilder("git", "cat-file", "--batch").directory(repo.toFile());
                pb.environment().putAll(env);
                pb.redirectError(ProcessBuilder.Redirect.DISCARD);
                cat = pb.start();
                catIn = cat.getOutputStream();
                catOut = new DataInputStream(new BufferedInputStream(cat.getInputStream(), 1 << 16));
            }
            catIn.write((oid + "\n").getBytes(StandardCharsets.US_ASCII));
            catIn.flush();
            StringBuilder head = new StringBuilder();
            for (int c; (c = catOut.read()) != '\n'; ) {
                if (c < 0) throw new EOFException("git cat-file closed");
                head.append((char) c);
            }
            String[] h = head.toString().split(" ");
            if (h.length != 3) throw new IOException("cannot read object " + head);
            byte[] data = new byte[Integer.parseInt(h[2])];
            catOut.readFully(data);
            catOut.read();
            return new String(data, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override public void close() throws IOException {
        if (cat != null) cat.destroy();
        if (!Files.exists(tmp)) return;
        try (var s = Files.walk(tmp)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                p.toFile().setWritable(true);
                Files.deleteIfExists(p);
            }
        }
    }
}
