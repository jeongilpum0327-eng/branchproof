package branchproof;

import java.util.BitSet;

/** Maximum independent set: the most branches we can take with no two of them in conflict. */
final class Sets {
    private static final int BUDGET = 2_000_000;
    private final BitSet[] bad;
    private BitSet best = new BitSet();
    private int steps;

    private Sets(BitSet[] bad) { this.bad = bad; }

    static BitSet independent(BitSet[] bad, BitSet among) {
        Sets s = new Sets(bad);
        s.search(new BitSet(), (BitSet) among.clone());
        return s.best;
    }

    // Exact for any realistic number of branches; past the step budget it keeps the best set found so far.
    private void search(BitSet in, BitSet left) {
        if (steps++ > BUDGET || in.cardinality() + left.cardinality() <= best.cardinality()) return;
        int pick = -1, deg = -1;
        for (int i = left.nextSetBit(0); i >= 0; i = left.nextSetBit(i + 1)) {
            BitSet d = (BitSet) bad[i].clone();
            d.and(left);
            int c = d.cardinality();
            if (c == 0) { pick = i; deg = 0; break; }
            if (c > deg) { pick = i; deg = c; }
        }
        if (pick < 0) { best = (BitSet) in.clone(); return; }
        BitSet with = (BitSet) in.clone(), rest = (BitSet) left.clone();
        with.set(pick);
        rest.andNot(bad[pick]);
        rest.clear(pick);
        search(with, rest);
        if (deg == 0) return;
        BitSet without = (BitSet) left.clone();
        without.clear(pick);
        search(in, without);
    }
}
