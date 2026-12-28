package branchproof;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.*;

/** Turns an outcome into text, JSON, an HTML page, or an instruction for a coding agent. */
final class Report {
    private final Engine.Outcome o;
    private final Engine engine;
    private final Git git;

    Report(Engine.Outcome o, Engine engine, Git git) { this.o = o; this.engine = engine; this.git = git; }

    private String name(int i) { return o.branches().get(i).name; }

    private String undecided() {
        List<String> l = o.branches().stream().filter(b -> b.undecided > 0).map(b -> b.name + " (" + b.undecided + ")").toList();
        return String.join(", ", l.subList(0, Math.min(8, l.size()))) + (l.size() > 8 ? " and " + (l.size() - 8) + " more" : "");
    }

    private static String plural(int n, String s) { return n + " " + s + (n == 1 ? "" : "s"); }

    private Engine.Pair pair(int a, int b) {
        for (Engine.Pair p : o.pairs()) if (p.a() == a && p.b() == b || p.a() == b && p.b() == a) return p;
        return null;
    }

    private String names(Collection<Integer> l) { return l.stream().map(this::name).collect(Collectors.joining(", ")); }

    private List<String> suspects(Issue i, List<Integer> parties) {
        List<String> r = new ArrayList<>();
        if (i.kind() != Issue.Kind.COMPILE) return r;
        String at = i.at().get(0).path();
        for (int p : parties) {
            Engine.Branch b = o.branches().get(p);
            List<String> s = engine.suspects(i, b, o.baseSnap());
            if (!s.isEmpty() && !(b.changed.contains(at) && parties.stream().anyMatch(q -> !o.branches().get(q).changed.contains(at))))
                r.add(b.name + " changed " + String.join(", ", s));
        }
        return r;
    }

    String text() {
        StringBuilder s = new StringBuilder();
        s.append("branchproof: ").append(plural(o.branches().size(), "branch").replace("branchs", "branches")).append(" onto ").append(o.base())
                .append(", ").append(plural(o.pairs().size(), "pair")).append(", ").append(plural(o.javaFiles(), "Java file")).append(", ")
                .append(String.format(Locale.ROOT, "%.1fs", o.millis() / 1000.0)).append("\n");
        if (o.classpathIncomplete()) s.append("note: some libraries are not on the classpath; pass --classpath to check code that uses them more deeply\n");
        if (!undecided().isEmpty()) s.append("note: UNDECIDED compile errors, maybe only because libraries or generated code (Lombok) are missing here: ")
                .append(undecided()).append(". Build these branches on their own\n");
        if (!engine.crashed().isEmpty()) s.append("note: this JDK's compiler crashed on ").append(String.join(", ", engine.crashed())).append("; code inside those methods was not checked\n");
        if (!o.train().isEmpty()) {
            s.append("\nNO CONFLICT FOUND, merge in this order\n");
            int n = 1;
            for (int i : o.train()) s.append(String.format("  %d. %s%s%n", n++, name(i), o.branches().get(i).undecided > 0 ? "  (UNDECIDED, only partly checked)" : ""));
        }
        for (Engine.Branch b : o.branches()) if (!b.alone.isEmpty()) {
            s.append("\nBROKEN ALONE ").append(b.name).append("\n");
            for (Issue i : b.alone) issue(s, i, List.of());
        }
        for (Engine.Held h : o.held()) {
            s.append("\nHELD ").append(name(h.branch())).append("  (with ").append(names(h.against())).append(")\n");
            for (Issue i : h.issues()) issue(s, i, parties(h));
        }
        if (o.clean()) s.append(undecided().isEmpty() ? "\nNo conflict found. Keep your tests: changed behaviour is not checked.\n" : "\nNo conflict found, but see UNDECIDED above.\n");
        return s.toString();
    }

    private List<Integer> parties(Engine.Held h) {
        List<Integer> r = new ArrayList<>(h.against());
        r.add(h.branch());
        return r;
    }

    private void issue(StringBuilder s, Issue i, List<Integer> parties) {
        s.append("  [").append(i.kind().phase).append("] ").append(i.title()).append("\n");
        for (Issue.Loc l : i.at()) s.append("      ").append(l).append(owner(l, parties)).append("\n");
        if (i.kind() == Issue.Kind.COMPILE) i.detail().lines().skip(1).forEach(x -> s.append("      ").append(x.strip()).append("\n"));
        else s.append("      ").append(i.detail()).append("\n");
        for (String c : suspects(i, parties)) s.append("      because ").append(c).append("\n");
    }

    private String owner(Issue.Loc l, List<Integer> parties) {
        String who = parties.stream().filter(p -> o.branches().get(p).changed.contains(l.path())).map(this::name).collect(Collectors.joining(", "));
        return who.isEmpty() ? "" : "  <- " + who;
    }

    String prompt(Engine.Held h) {
        StringBuilder s = new StringBuilder("# Fix " + name(h.branch()) + " so it works with the rest\n\n");
        s.append("Your branch `").append(name(h.branch())).append("` is fine on its own, but breaks when combined with ")
                .append(h.against().stream().map(i -> "`" + name(i) + "`").collect(Collectors.joining(", "))).append(". ")
                .append(h.issues().stream().anyMatch(i -> i.kind() == Issue.Kind.TEXT) ? "" : "Git will not warn you: the text merges cleanly. ")
                .append("Those branches land first, so change yours.\n\n## What breaks\n\n");
        for (Issue i : h.issues()) {
            s.append("- **").append(i.title()).append("**\n");
            for (Issue.Loc l : i.at()) s.append("  - `").append(l).append("`").append(owner(l, parties(h))).append("\n");
            i.detail().lines().skip(i.kind() == Issue.Kind.COMPILE ? 1 : 0).forEach(x -> s.append("  - ").append(x.strip()).append("\n"));
            for (String c : suspects(i, parties(h))) s.append("  - Likely cause: ").append(c).append("\n");
        }
        s.append("\n## What to do\n\n1. Merge these into your branch: ")
                .append(h.against().stream().map(i -> "`" + name(i) + "`").collect(Collectors.joining(", ")))
                .append(".\n2. Fix the problems above without undoing what the other branches intended.\n")
                .append("3. Run the build and tests, then run `branchproof` again. It must exit with 0.\n");
        return s.toString();
    }

    // --- JSON ---

    private static String q(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20 || c == '<' || c == '\u2028' || c == '\u2029') b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    private static String arr(Stream<String> s) { return s.collect(Collectors.joining(",", "[", "]")); }

    private String json(Issue i, List<Integer> parties) {
        return "{\"phase\":" + q(i.kind().phase) + ",\"kind\":" + q(i.kind().name().toLowerCase(Locale.ROOT)) + ",\"title\":" + q(i.title())
                + ",\"detail\":" + q(i.detail()) + ",\"at\":" + arr(i.at().stream().map(l -> "{\"path\":" + q(l.path()) + ",\"line\":" + l.line()
                + ",\"branches\":" + arr(parties.stream().filter(p -> o.branches().get(p).changed.contains(l.path())).map(p -> q(name(p)))) + "}"))
                + ",\"causes\":" + arr(suspects(i, parties).stream().map(Report::q)) + "}";
    }

    String json() {
        return "{\"version\":" + q(Main.VERSION) + ",\"base\":" + q(o.base()) + ",\"ok\":" + o.clean() + ",\"javaFiles\":" + o.javaFiles()
                + ",\"millis\":" + o.millis() + ",\"classpathIncomplete\":" + o.classpathIncomplete()
                + ",\"uncheckedFiles\":" + arr(engine.crashed().stream().map(Report::q)) + ",\"branches\":" + arr(o.branches().stream().map(b -> "{\"name\":" + q(b.name) + ",\"changedFiles\":" + b.changed.size() + ",\"undecidedErrors\":" + b.undecided
                + ",\"brokenAlone\":" + arr(b.alone.stream().map(i -> json(i, List.of()))) + "}"))
                + ",\"mergeOrder\":" + arr(o.train().stream().map(i -> q(name(i))))
                + ",\"held\":" + arr(o.held().stream().map(h -> "{\"branch\":" + q(name(h.branch())) + ",\"against\":" + arr(h.against().stream().map(i -> q(name(i))))
                + ",\"issues\":" + arr(h.issues().stream().map(i -> json(i, parties(h)))) + "}"))
                + ",\"pairs\":" + arr(o.pairs().stream().map(p -> "{\"a\":" + q(name(p.a())) + ",\"b\":" + q(name(p.b())) + ",\"filesCompiled\":" + p.compiled()
                + ",\"issues\":" + arr(p.issues().stream().map(i -> json(i, List.of(p.a(), p.b())))) + "}")) + "}";
    }

    // --- HTML ---

    private static String h(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private String source(Issue i, Issue.Loc l, List<Integer> parties) {
        if (l.line() <= 0) return "";
        for (int p : parties) {
            Engine.Branch b = o.branches().get(p);
            if (b.solo == null || !b.changed.contains(l.path()) || !b.solo.files.containsKey(l.path())) continue;
            String[] lines = git.blob(b.solo.files.get(l.path())).split("\n", -1);
            // Virtual merges can shift lines; only show the source when it is unambiguous.
            long touching = parties.stream().filter(x -> o.branches().get(x).changed.contains(l.path())).count();
            if (touching == 1 && l.line() <= lines.length) return "<code class=src>" + h(lines[(int) l.line() - 1].strip()) + "</code>";
        }
        return "";
    }

    private void card(StringBuilder s, String title, String sub, List<Issue> issues, List<Integer> parties) {
        s.append("<article><h3>").append(h(title)).append("</h3><p class=sub>").append(h(sub)).append("</p>");
        for (Issue i : issues) {
            s.append("<div class=issue><span class='tag ").append(i.kind().phase).append("'>").append(i.kind().phase).append("</span><h4>").append(h(i.title())).append("</h4><ul>");
            for (Issue.Loc l : i.at()) s.append("<li><span class=loc>").append(h(l.toString())).append("</span><span class=who>").append(h(owner(l, parties).replace("  <- ", ""))).append("</span>").append(source(i, l, parties)).append("</li>");
            s.append("</ul><p>");
            s.append(h(i.kind() == Issue.Kind.COMPILE ? i.detail().lines().skip(1).map(String::strip).collect(Collectors.joining(" · ")) : i.detail())).append("</p>");
            for (String c : suspects(i, parties)) s.append("<p class=cause>Because ").append(h(c)).append("</p>");
            s.append("</div>");
        }
        s.append("</article>");
    }

    String html() throws IOException {
        int n = o.branches().size();
        long hidden = o.pairs().stream().filter(p -> !p.issues().isEmpty() && p.issues().stream().noneMatch(i -> i.kind() == Issue.Kind.TEXT)).count();
        long text = o.pairs().stream().filter(p -> p.issues().stream().anyMatch(i -> i.kind() == Issue.Kind.TEXT)).count();
        StringBuilder s = new StringBuilder();
        s.append("<header><p class=brand>branchproof</p><h1>").append(o.clean() ? undecided().isEmpty() ? "No conflict found in " + plural(n, "branch").replace("branchs", "branches") + "." : "No conflict found, with some errors undecided."
                : o.train().size() + " of " + n + " branches can land on " + h(o.base()) + " now.").append("</h1><p class=lede>")
                .append(plural((int) hidden, "conflict").replace("conflict", "hidden conflict")).append(" that git merges without warning, ")
                .append(plural((int) text, "ordinary text conflict")).append(". Checked ").append(plural(o.pairs().size(), "pair")).append(" across ")
                .append(plural(o.javaFiles(), "Java file")).append(" in ").append(String.format(Locale.ROOT, "%.1f", o.millis() / 1000.0)).append(" s.</p></header>");
        if (!o.train().isEmpty()) {
            s.append("<section><h2>Merge in this order</h2><ol class=train>");
            for (int i : o.train()) s.append("<li>").append(h(name(i))).append(o.branches().get(i).undecided > 0 ? " (undecided, only partly checked)" : "").append("</li>");
            s.append("</ol></section>");
        }
        s.append("<section><h2>Every pair</h2><div class=scroll><table><thead><tr><th></th>");
        for (int i = 0; i < n; i++) s.append("<th scope=col>").append(i + 1).append("</th>");
        s.append("</tr></thead><tbody>");
        for (int i = 0; i < n; i++) {
            s.append("<tr><th scope=row><b>").append(i + 1).append("</b> ").append(h(name(i))).append("</th>");
            for (int j = 0; j < n; j++) {
                Engine.Pair p = pair(i, j);
                String c, tip;
                if (i == j) { c = "self"; tip = ""; }
                else if (p == null) { c = "none"; tip = "not checked: one side is broken alone"; }
                else if (p.issues().isEmpty()) { c = "ok"; tip = "no conflict found"; }
                else { c = p.issues().get(0).kind().phase; tip = p.issues().stream().map(Issue::title).collect(Collectors.joining("; ")); }
                s.append("<td class='").append(c).append("' title=\"").append(h(i == j ? "" : name(i) + " + " + name(j) + ": " + tip)).append("\"><span>")
                        .append(switch (c) { case "ok" -> "·"; case "self" -> ""; case "none" -> "–"; default -> c.substring(0, 1).toUpperCase(Locale.ROOT); }).append("</span></td>");
            }
            s.append("</tr>");
        }
        s.append("</tbody></table></div><p class=key><span class='tag compile'>C compile</span><span class='tag boot'>B boot</span><span class='tag request'>R request</span><span class='tag merge'>M merge</span> · no conflict found</p></section>");
        if (!o.clean()) {
            s.append("<section><h2>Held back</h2>");
            for (Engine.Branch b : o.branches()) if (!b.alone.isEmpty()) card(s, b.name, "Broken on its own", b.alone, List.of());
            for (Engine.Held x : o.held()) card(s, name(x.branch()), "Breaks with " + names(x.against()), x.issues(), parties(x));
            s.append("</section>");
        }
        if (o.classpathIncomplete()) s.append("<p class=note>Some libraries were not on the classpath. Problems that depend on library types may be missing here.</p>");
        if (!undecided().isEmpty()) s.append("<p class=note><b>Undecided:</b> compile errors that may only mean that libraries or generated code (Lombok) are missing here: ")
                .append(h(undecided())).append(". Build these branches on their own.</p>");
        if (!engine.crashed().isEmpty()) s.append("<p class=note>The compiler crashed on ").append(h(String.join(", ", engine.crashed()))).append(". Code inside those methods was not checked.</p>");
        try (InputStream in = Report.class.getResourceAsStream("report.html")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("{{base}}", h(o.base())).replace("{{body}}", s);
        }
    }
}
