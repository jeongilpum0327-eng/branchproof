package branchproof;

import java.util.*;

/** An immutable view of the repository at one (possibly virtual) commit. */
final class Snap {
    final String commit;
    final Map<String, String> files;
    final Map<String, String> java = new TreeMap<>();

    Snap(String commit, Map<String, String> files, boolean tests) {
        this.commit = commit;
        this.files = files;
        files.forEach((p, oid) -> {
            if (p.endsWith(".java") && !p.endsWith("module-info.java")
                    && (tests || !p.startsWith("src/test/") && !p.contains("/src/test/"))) java.put(p, oid);
        });
    }

    /** Paths added, removed or modified relative to another snapshot. */
    Set<String> changedFrom(Snap o) {
        Set<String> d = new TreeSet<>();
        files.forEach((p, id) -> { if (!id.equals(o.files.get(p))) d.add(p); });
        for (String p : o.files.keySet()) if (!files.containsKey(p)) d.add(p);
        return d;
    }
}
