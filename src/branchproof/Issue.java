package branchproof;

import java.util.List;

/**
 * One way a tree is broken. {@code key} identifies the issue independent of line numbers, so the same
 * issue can be recognised across different trees and subtracted out.
 */
record Issue(Kind kind, String key, String title, String detail, List<Loc> at) {
    enum Kind {
        TEXT("merge"), COMPILE("compile"), ENDPOINT("boot"), ENDPOINT_AMBIGUOUS("request"), BEAN_NAME("boot"),
        INJECTION("boot"), MIGRATION("boot"), ENTITY("boot");
        final String phase;
        Kind(String phase) { this.phase = phase; }
    }
    record Loc(String path, long line) {
        @Override public String toString() { return line > 0 ? path + ":" + line : path; }
    }
}
