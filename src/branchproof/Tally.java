package branchproof;

import java.util.*;

/**
 * How often each issue occurs in a tree. A big project without its libraries has hundreds of thousands of errors, so
 * only counts are kept, and a branch only stores how it differs from the base.
 */
final class Tally {
    static final Tally NONE = new Tally(null, Map.of());
    private final Tally parent;
    private final Map<Long, Integer> counts;

    private Tally(Tally parent, Map<Long, Integer> counts) { this.parent = parent; this.counts = counts; }

    static long id(Issue i) {
        long h = 0xcbf29ce484222325L;
        String k = i.key();
        for (int n = 0; n < k.length(); n++) h = (h ^ k.charAt(n)) * 0x100000001b3L;
        return h ^ h >>> 32;
    }

    static Tally of(Collection<Issue> l) {
        Map<Long, Integer> m = new HashMap<>();
        for (Issue i : l) m.merge(id(i), 1, Integer::sum);
        return new Tally(null, m);
    }

    /** The same counts as this one, plus {@code change}. */
    Tally plus(Map<Long, Integer> change) {
        Map<Long, Integer> m = new HashMap<>(change);
        m.values().removeIf(n -> n == 0);
        return new Tally(this, m);
    }

    /** Counts of a complete list, stored as the difference to this one. */
    Tally store(Collection<Issue> l) {
        Map<Long, Integer> m = new HashMap<>(of(l).counts);
        counts.forEach((k, n) -> m.merge(k, -n, Integer::sum));
        return plus(m);
    }

    int get(long id) { return counts.getOrDefault(id, 0) + (parent == null ? 0 : parent.get(id)); }

    /** What was added or removed compared to the tally this one is based on. */
    Map<Long, Integer> change() { return parent == null ? Map.of() : counts; }
}
