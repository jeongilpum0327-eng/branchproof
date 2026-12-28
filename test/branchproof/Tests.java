package branchproof;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Self-contained tests: each case is a tiny repository with a base and two branches. No test framework needed. */
public final class Tests {
    private static final String C = "src/main/java/a/";
    private static int run, failed;

    private static String cls(String imports, String body) { return "package a;\n" + imports + "\n" + body + "\n"; }

    private static Map<String, String> with(Map<String, String> a, Map<String, String> b) {
        Map<String, String> r = new HashMap<>(a);
        r.putAll(b);
        return r;
    }

    private static Map<String, String> conf(String bean) {
        return files(C + "Conf.java", cls("import org.springframework.context.annotation.*;", "@Configuration class Conf { " + bean + " }"));
    }

    private static Map<String, String> files(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private static void git(Path d, String... a) throws IOException {
        List<String> c = new ArrayList<>(List.of("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false"));
        c.addAll(List.of(a));
        try {
            Process p = new ProcessBuilder(c).directory(d.toFile()).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes());
            if (p.waitFor() != 0) throw new IOException(c + ": " + out);
        } catch (InterruptedException e) { throw new IOException(e); }
    }

    private static void put(Path d, Map<String, String> f) throws IOException {
        for (var e : f.entrySet()) {
            Path p = d.resolve(e.getKey());
            if (e.getValue() == null) { Files.delete(p); continue; }
            Files.createDirectories(p.getParent());
            Files.writeString(p, e.getValue());
        }
    }

    @SafeVarargs
    private static Engine.Outcome outcome(Map<String, String> base, Map<String, String>... branches) throws IOException {
        Path d = Files.createTempDirectory("branchproof-test");
        git(d, "init", "-q", "-b", "main");
        put(d, base);
        git(d, "add", "-A"); git(d, "commit", "-q", "-m", "base");
        for (int i = 0; i < branches.length; i++) {
            git(d, "checkout", "-q", "-b", "b" + i, "main");
            put(d, branches[i]);
            git(d, "add", "-A"); git(d, "commit", "-q", "-m", "b" + i);
        }
        try (Git g = new Git(d)) {
            Engine e = new Engine(g, new Javac(g, "/none", null), 2, true);
            List<Engine.Branch> bs = new ArrayList<>();
            for (int i = 0; i < branches.length; i++) bs.add(new Engine.Branch("b" + i, g.commit("b" + i)));
            Engine.Outcome o = e.run("main", g.commit("main"), bs);
            for (Engine.Pair p : o.pairs()) {
                Set<String> fast = new TreeSet<>(), slow = new TreeSet<>();
                for (Issue i : p.issues()) if (i.kind() == Issue.Kind.COMPILE || i.kind() == Issue.Kind.TEXT) fast.add(i.key());
                for (Issue i : e.bruteForce(o.baseSnap(), bs.get(p.a()), bs.get(p.b()))) slow.add(i.key());
                if (!fast.equals(slow)) throw new AssertionError("incremental " + fast + " but full " + slow);
            }
            new Report(o, e, g).text(); new Report(o, e, g).json(); new Report(o, e, g).html();
            return o;
        }
    }

    private static void expect(String what, String kinds, Map<String, String> base, Map<String, String> a, Map<String, String> b) {
        check(what, () -> {
            Engine.Outcome o = outcome(base, a, b);
            for (Engine.Branch x : o.branches()) if (!x.alone.isEmpty()) return "branch " + x.name + " broken alone: " + x.alone;
            Set<String> got = new TreeSet<>();
            for (Engine.Pair p : o.pairs()) for (Issue i : p.issues()) got.add(i.kind().name());
            return String.join(",", got).equals(kinds) ? null : "expected [" + kinds + "] got " + got;
        });
    }

    private interface Case { String go() throws Exception; }
    private static void check(String what, Case c) {
        run++;
        String r;
        try { r = c.go(); } catch (Throwable t) { r = t.toString(); }
        if (r != null) failed++;
        System.out.println((r == null ? "ok    " : "FAIL  ") + what + (r == null ? "" : ": " + r));
    }

    public static void main(String[] x) {
        String svc = cls("", "public class Svc { public int get(int i) { return i; } }");
        String st = "import org.springframework.stereotype.*; import org.springframework.web.bind.annotation.*; import org.springframework.context.annotation.*; import jakarta.persistence.*;";

        expect("rename vs new caller", "COMPILE", files(C + "Svc.java", svc),
                files(C + "Svc.java", svc.replace("get(", "fetch(")), files(C + "Use.java", cls("", "class Use { int x = new Svc().get(1); }")));
        expect("rename vs unrelated new class", "", files(C + "Svc.java", svc),
                files(C + "Svc.java", svc.replace("get(", "fetch(")), files(C + "Other.java", cls("", "class Other { int x = 1; }")));
        expect("new caller inside an existing method body", "COMPILE", files(C + "Svc.java", svc, C + "Use.java", cls("", "class Use { int m() { return 0; } }")),
                files(C + "Svc.java", svc.replace("get(", "fetch(")), files(C + "Use.java", cls("", "class Use { int m() { return new Svc().get(1); } }")));
        expect("new abstract method vs new implementation", "COMPILE", files(C + "I.java", cls("", "interface I { void a(); }")),
                files(C + "I.java", cls("", "interface I { void a(); void b(); }")), files(C + "Impl.java", cls("", "class Impl implements I { public void a() { } }")));
        expect("untouched file broken only by both sides", "COMPILE",
                files(C + "I.java", cls("", "interface I { }"), C + "Base.java", cls("", "class Base { public void m() { } }"), C + "Mid.java", cls("", "class Mid extends Base implements I { }")),
                files(C + "I.java", cls("", "interface I { void m(); }")), files(C + "Base.java", cls("", "class Base { }")));
        expect("return type reached through a call chain", "COMPILE",
                files(C + "A.java", cls("", "class A { B b() { return null; } }"), C + "B.java", cls("", "class B { int v; }")),
                files(C + "B.java", cls("", "class B { int w; }")), files(C + "Use.java", cls("", "class Use { int x = new A().b().v; }")));
        expect("constant changed in one branch, duplicated in a switch by the other", "COMPILE",
                files(C + "K.java", cls("", "class K { static final int A = 1; static final int B = 2; }")),
                files(C + "K.java", cls("", "class K { static final int A = 2; static final int B = 2; }")),
                files(C + "Use.java", cls("", "class Use { int m(int i) { switch (i) { case K.A: return 1; case K.B: return 2; default: return 0; } } }")));
        expect("record component removed vs used", "COMPILE", files(C + "R.java", cls("", "record R(int a, int b) { }")),
                files(C + "R.java", cls("", "record R(int a) { }")), files(C + "Use.java", cls("", "class Use { int m(R r) { return r.b(); } }")));
        expect("import switched to another type of the same name", "COMPILE",
                files("src/main/java/p/T.java", "package p; public class T { public int v; }", "src/main/java/q/T.java", "package q; public class T { }", C + "H.java", cls("import p.T;", "class H { T get() { return null; } }")),
                files(C + "H.java", cls("import q.T;", "class H { T get() { return null; } }")), files(C + "Use.java", cls("", "class Use { int x = new H().get().v; }")));
        expect("private member changed", "", files(C + "Svc.java", svc, C + "P.java", cls("", "class P { private int a; }")),
                files(C + "P.java", cls("", "class P { private long b; private Svc s() { return null; } }")), files(C + "Use.java", cls("", "class Use { P p; }")));
        String q3 = "\"\"\"";
        String block = cls("", "@interface Q { String value(); }\ninterface Repo { // it's fine\n @Q(" + q3 + "\n  select \"x\" // y\n  from t\n " + q3 + ")\n int find(int a);\n int other();\n}");
        expect("text blocks survive in files that are only read", "", files(C + "Repo.java", block, C + "Use.java", cls("", "class Use { Repo r; int m() { return 0; } }"), C + "Svc.java", svc),
                files(C + "Svc.java", svc.replace("get(int i)", "get(int i, int j)")), files(C + "Use.java", cls("", "class Use { Repo r; int m() { return r.find(1); } }")));
        check("text blocks survive in a branch checked alone", () -> {
            Engine.Outcome o = outcome(files(C + "Repo.java", block), files(C + "Use.java", cls("", "class Use { int m(Repo r) { return r.find(1); } }")));
            return o.branches().get(0).alone.isEmpty() ? null : "" + o.branches().get(0).alone;
        });
        expect("nested type reached through a subclass", "COMPILE",
                files(C + "Out.java", cls("", "class Out { static class In { int v; } }"), C + "Sub.java", cls("", "class Sub extends Out { }")),
                files(C + "Out.java", cls("", "class Out { static class In { int w; } }")), files(C + "Use.java", cls("", "class Use extends Sub { int m(In i) { return i.v; } }")));
        expect("moved to another package vs new use", "COMPILE", files(C + "Svc.java", svc, C + "Stay.java", cls("", "class Stay { }"), C + "Stay2.java", cls("", "class Stay2 { }")),
                files(C + "Svc.java", null, "src/main/java/b/Svc.java", svc.replace("package a", "package b")), files(C + "Use.java", cls("", "class Use { Svc s; }")));
        String two = cls("", "class T {\n int m() {\n  int a = 1;\n  int k = 0;\n  int l = 0;\n  int z = 0;\n  int y = 0;\n  return k + l;\n }\n}");
        expect("local variable removed vs used, same method", "COMPILE", files(C + "T.java", two),
                files(C + "T.java", two.replace("  int a = 1;\n", "")), files(C + "T.java", two.replace("return k + l", "return k + l + a")));
        expect("same new class in both, different modules of text", "COMPILE", files(C + "Svc.java", svc),
                files(C + "N1.java", cls("", "class N1 { } class Helper { }")), files(C + "N2.java", cls("", "class N2 { } class Helper { }")));
        expect("secondary top-level class is still found", "", files(C + "Svc.java", svc, C + "Two.java", cls("", "class Two { } class Hidden { int h; }")),
                files(C + "Svc.java", svc.replace("get(", "fetch(")), files(C + "Use.java", cls("", "class Use { int x = new Hidden().h; }")));
        expect("git conflict", "TEXT", files(C + "Svc.java", svc), files(C + "Svc.java", svc.replace("return i", "return 1")), files(C + "Svc.java", svc.replace("return i", "return 2")));
        expect("unknown libraries do not cause noise", "", files(C + "Svc.java", svc),
                files(C + "P.java", cls("import lib.X;", "class P { X x; void m() { x.go(); } }")), files(C + "Q.java", cls("import lib.X;", "class Q extends X { @Override public void z() { } }")));
        String repo = cls("import lib.Query;", "interface Repo {\n  @Query int a();\n\n  int x1();\n  int x2();\n  int x3();\n  int x4();\n}");
        expect("file moved by one branch, edited by the other", "", files("m1/" + C + "Repo.java", repo, "m1/" + C + "Svc.java", svc),
                files("m1/" + C + "Repo.java", null, "m2/" + C + "Repo.java", repo), files("m1/" + C + "Repo.java", repo.replace("int x4();", "int x4();\n  @Query int b();")));
        expect("moved file still reports real breakage", "COMPILE", files("m1/" + C + "Repo.java", repo, "m1/" + C + "Svc.java", svc),
                files("m1/" + C + "Repo.java", null, "m2/" + C + "Repo.java", repo, "m1/" + C + "Svc.java", svc.replace("get(", "fetch(")),
                files("m1/" + C + "Repo.java", repo.replace("int x4();", "int x4();\n  int Z = new Svc().get(1);")));
        String wild = "class %s { void m(java.util.List<? extends Number> l) { gone(l.get(0)); } }";
        expect("numbered types in old errors do not look new", "", files(C + "Svc.java", svc, C + "Wild.java", cls("", wild.formatted("Wild"))),
                files(C + "Svc.java", svc.replace("int get", "long get"), C + "A1.java", cls("", "class A1 { void m(java.util.List<?> l) { Object o = l.get(0); } }")),
                files(C + "A2.java", cls("", "class A2 { void m(java.util.List<?> l) { Object o = l.get(0); } }")));
        check("numbered types do not hold back a train", () -> {
            Map<String, String> b0 = files(C + "Wild.java", cls("", wild.formatted("Wild")));
            Engine.Outcome o = outcome(b0, files(C + "A1.java", cls("", "class A1 { void m(java.util.List<?> l) { Object o = l.get(0); } }")), files(C + "A2.java", cls("", "class A2 { void m(java.util.List<?> l) { Object o = l.get(0); } }")), files(C + "A3.java", cls("", "class A3 { }")));
            return o.train().size() == 3 ? null : "held " + o.held();
        });
        expect("text that looks like comments", "", files(C + "S.java", cls("", "class S { String u = \"http://x/*\"; }")),
                files(C + "S.java", cls("", "class S { String u = \"http://y/*\"; }")), files(C + "Use.java", cls("", "class Use { String s = new S().u; }")));

        String big = "class Big { static final String B = \"" + "x\\\\n".repeat(60_000) + "\"; }";
        expect("a very long string", "COMPILE", files(C + "Svc.java", svc, C + "Big.java", cls("", big)),
                files(C + "Svc.java", svc.replace("get(", "fetch(")), files(C + "Use.java", cls("", "class Use { int x = new Svc().get(1); }"), C + "Big.java", cls("", big + " // new")));
        check("comments", () -> {
            String in = "a/*x*/b \"//\" '\"' // y\n\"\"\"\n/* \\\"\"\" z */ \"\"\"c '\\'' /**/d";
            String out = Facts.stripComments(in), want = "a b \"//\" '\"'  \n\"\"\"\n/* \\\"\"\" z */ \"\"\"c '\\''  d";
            return out.equals(want) ? null : out;
        });

        expect("same route", "ENDPOINT", files(C + "Svc.java", svc),
                files(C + "R1.java", cls(st, "@RestController class R1 { @GetMapping(\"/x\") String a() { return \"\"; } }")),
                files(C + "R2.java", cls(st, "@RestController @RequestMapping(\"x\") class R2 { @GetMapping String a() { return \"\"; } }")));
        expect("same route, other variable name", "ENDPOINT_AMBIGUOUS", files(C + "Svc.java", svc),
                files(C + "R1.java", cls(st, "@RestController class R1 { @GetMapping(\"/x/{id}\") String a() { return \"\"; } }")),
                files(C + "R2.java", cls(st, "@RestController @RequestMapping(\"/x\") class R2 { @GetMapping(\"/{key}\") String a() { return \"\"; } }")));
        expect("same path, other verb or media type", "", files(C + "Svc.java", svc),
                files(C + "R1.java", cls(st, "@RestController class R1 { @GetMapping(\"/x\") String a() { return \"\"; } @GetMapping(value=\"/y\", produces=\"a/b\") String b() { return \"\"; } }")),
                files(C + "R2.java", cls(st, "@RestController class R2 { @PostMapping(\"/x\") String a() { return \"\"; } @GetMapping(value=\"/y\", produces=\"c/d\") String b() { return \"\"; } }")));
        expect("same component name, other package", "BEAN_NAME", files(C + "Svc.java", svc),
                files("src/main/java/a/p/Mailer.java", "package a.p; " + st + " @Component public class Mailer { }"), files("src/main/java/a/q/Mailer.java", "package a.q; " + st + " @Service public class Mailer { }"));
        expect("same component name behind profiles", "", files(C + "Svc.java", svc),
                files("src/main/java/a/p/Mailer.java", "package a.p; " + st + " @Profile(\"x\") @Component public class Mailer { }"), files("src/main/java/a/q/Mailer.java", "package a.q; " + st + " @Profile(\"y\") @Service public class Mailer { }"));
        String cfg = "@Configuration class %s { @Bean Svc clock() { return null; } }";
        expect("same @Bean name", "BEAN_NAME", files(C + "Svc.java", svc), files(C + "C1.java", cls(st, cfg.formatted("C1"))), files(C + "C2.java", cls(st, cfg.formatted("C2"))));
        expect("same @Bean name, overriding allowed", "", files(C + "Svc.java", svc, "src/main/resources/application.yml", "spring:\n  main:\n    allow-bean-definition-overriding: true\n"),
                files(C + "C1.java", cls(st, cfg.formatted("C1"))), files(C + "C2.java", cls(st, cfg.formatted("C2"))));
        expect("same entity name", "ENTITY", files(C + "Svc.java", svc),
                files("src/main/java/a/p/Tag.java", "package a.p; " + st + " @Entity public class Tag { }"), files("src/main/java/a/q/Tag.java", "package a.q; " + st + " @Entity public class Tag { }"));

        Map<String, String> pay = files(C + "Pay.java", cls("", "interface Pay { }"), C + "Kakao.java", cls(st, "@Component class Kakao implements Pay { }"));
        Map<String, String> toss = files(C + "Toss.java", cls(st, "@Component class Toss implements Pay { }"));
        String user = "@Service class U { U(Pay %s) { } }";
        expect("second implementation vs new injection", "INJECTION", pay, toss, files(C + "U.java", cls(st, user.formatted("pay"))));
        expect("injection picks a bean by parameter name", "", pay, toss, files(C + "U.java", cls(st, user.formatted("kakao"))));
        expect("second implementation is @Primary", "", pay, files(C + "Toss.java", cls(st, "@Primary @Component class Toss implements Pay { }")), files(C + "U.java", cls(st, user.formatted("pay"))));
        expect("injection of all implementations", "", pay, toss, files(C + "U.java", cls("import java.util.*;" + st, "@Service class U { U(List<Pay> pay) { } }")));

        String m = "src/main/resources/db/migration/";
        expect("same migration version", "MIGRATION", files(C + "Svc.java", svc), files(m + "V2__a.sql", "a"), files(m + "V2_0__b.sql", "b"));
        expect("different migration versions", "", files(C + "Svc.java", svc), files(m + "V2__a.sql", "a"), files(m + "V3__b.sql", "b"));

        expect("same version in sibling folders", "MIGRATION", files(m + "V1__a.sql", "a"), files(m + "order/V2__a.sql", "a"), files(m + "pay/V2__b.sql", "b"));
        expect("same version in one folder and below it", "MIGRATION", files(m + "V1__a.sql", "a"), files(m + "V2__a.sql", "a"), files(m + "pay/V2__b.sql", "b"));
        expect("database vendors have their own versions", "", files(m + "mysql/V1__a.sql", "a"), files(m + "mysql/V2__a.sql", "a"), files(m + "postgresql/V2__b.sql", "b"));
        expect("oauth2 is not the H2 database", "MIGRATION", files(m + "V1__a.sql", "a"), files(m + "oauth2/V2__a.sql", "a"), files(m + "pay/V2__b.sql", "b"));
        expect("a database name with a version", "", files(m + "V1__a.sql", "a"), files(m + "postgres_16/V2__a.sql", "a"), files(m + "mysql8/V2__b.sql", "b"));
        expect("several shared versions in sibling folders", "MIGRATION", files(m + "V1__a.sql", "a"), files(m + "order/V2__a.sql", "a", m + "order/V3__a.sql", "a"), files(m + "pay/V2__b.sql", "b", m + "pay/V3__b.sql", "b"));
        expect("one branch may start two histories", "", files("x.txt", "x"), files(m + "main/V1__a.sql", "a", m + "tenant/V1__a.sql", "a"), files("y.txt", "y"));
        expect("separate histories per schema", "", files(m + "main/V1__a.sql", "a", m + "main/V2__a.sql", "a", m + "tenant/V1__a.sql", "a", m + "tenant/V2__a.sql", "a"),
                files(m + "main/V3__a.sql", "a"), files(m + "tenant/V3__b.sql", "b"));
        expect("separate histories by configuration", "", files(m + "V1__a.sql", "a", "src/main/resources/application.yml", "spring:\n  flyway:\n    locations: classpath:db/migration/order\n"),
                files(m + "order/V2__a.sql", "a"), files(m + "pay/V2__b.sql", "b"));

        String lom = "src/main/java/lombok/Getter.java", ann = "package lombok; public @interface Getter { }";
        // Spring can still choose here, so staying quiet is right. Each group ends with a twin that really breaks.
        Map<String, String> injects = files(C + "U.java", cls(st, user.formatted("pay")));
        String q = "import org.springframework.beans.factory.annotation.*; import java.lang.annotation.*;";
        for (String mark : List.of("@Main", "@Lib"))
            expect("custom qualifier " + mark + " on the parameter", "", with(pay, files(C + "Main.java", cls(q, "@Qualifier @Retention(RetentionPolicy.RUNTIME) @interface Main { }"))),
                    toss, files(C + "U.java", cls(st, "@Service class U { U(" + mark + " Pay pay) { } }")));
        expect("custom qualifier on the constructor", "", with(pay, files(C + "Main.java", cls(q, "@Qualifier @interface Main { }"))),
                toss, files(C + "U.java", cls(st, "@Service class U { @Main U(Pay pay) { } }")));
        expect("harmless annotation on the parameter", "INJECTION", pay, toss, files(C + "U.java", cls(st, "@Service class U { U(@Lazy Pay pay) { } }")));

        expect("second bean is a fallback", "", pay, files(C + "Toss.java", cls(st, "@Component @Fallback class Toss implements Pay { }")), injects);
        expect("second bean is a fallback @Bean", "", pay, conf("@Bean @Fallback Pay toss() { return null; }"), injects);
        expect("one fallback, two regular beans", "INJECTION", with(pay, files(C + "Old.java", cls(st, "@Component @Fallback class Old implements Pay { }"))), toss, injects);
        expect("fallbacks only", "INJECTION", files(C + "Pay.java", cls("", "interface Pay { }"), C + "Old.java", cls(st, "@Component @Fallback class Old implements Pay { }")),
                files(C + "Older.java", cls(st, "@Component @Fallback class Older implements Pay { }")), injects);

        expect("bean that is no default candidate", "", pay, conf("@Bean(defaultCandidate = false) Pay toss() { return null; }"), injects);
        expect("bean that is no autowire candidate", "", pay, conf("@Bean(autowireCandidate = false) Pay toss() { return null; }"), injects);
        expect("bean that is a default candidate", "INJECTION", pay, conf("@Bean(defaultCandidate = true) Pay toss() { return null; }"), injects);
        expect("plain @Bean as second candidate", "INJECTION", pay, conf("@Bean Pay toss() { return null; }"), injects);
        expect("bean with a matching alias", "", pay, conf("@Bean({\"toss\", \"pay\"}) Pay toss() { return null; }"), injects);
        expect("bean chosen by @Priority", "", pay, files(C + "Toss.java", cls(st, "@Component @jakarta.annotation.Priority(1) class Toss implements Pay { }")), injects);
        expect("profile behind a custom annotation", "", with(pay, files(C + "Dev.java", cls(st, "@Profile(\"dev\") @interface Dev { }"))),
                files(C + "Toss.java", cls(st, "@Component @Dev class Toss implements Pay { }")), injects);
        expect("primary behind a custom annotation", "", with(pay, files(C + "Best.java", cls(st, "@Primary @interface Best { }"))),
                files(C + "Toss.java", cls(st, "@Component @Best class Toss implements Pay { }")), injects);

        String route = "@RestController class %s { @GetMapping(%s) int m() { return 1; } }";
        Map<String, String> none = files(C + "Svc.java", svc);
        String v1 = "path = \"/a\", version = \"1\"", v2 = "path = \"/a\", version = \"2\"";
        expect("same route, other version", "", none, files(C + "R1.java", cls(st, route.formatted("R1", v1))), files(C + "R2.java", cls(st, route.formatted("R2", v2))));
        expect("same route, version of the class", "", none, files(C + "R1.java", cls(st, "@RequestMapping(version = \"1\") " + route.formatted("R1", "\"/a\""))),
                files(C + "R2.java", cls(st, "@RequestMapping(version = \"2\") " + route.formatted("R2", "\"/a\""))));
        expect("same route, version in a constant", "", none, files(C + "R1.java", cls(st, route.formatted("R1", "path = \"/a\", version = A.V"))),
                files(C + "R2.java", cls(st, route.formatted("R2", "path = \"/a\", version = B.V"))));
        expect("same route except for the last slash", "", none, files(C + "R1.java", cls(st, route.formatted("R1", "\"/a\""))), files(C + "R2.java", cls(st, route.formatted("R2", "\"/a/\""))));
        expect("one method, two spellings of a route", "", none, files(C + "R1.java", cls(st, route.formatted("R1", "{\"\", \"/\"}"))), files(C + "Other.java", cls("", "class Other { }")));
        expect("same route, joined with a slash", "ENDPOINT", none, files(C + "R1.java", cls(st, "@RequestMapping(\"/a/\") " + route.formatted("R1", "\"/b\""))),
                files(C + "R2.java", cls(st, "@RequestMapping(\"a\") " + route.formatted("R2", "\"b\""))));
        expect("same route, same version", "ENDPOINT", none, files(C + "R1.java", cls(st, route.formatted("R1", v1))), files(C + "R2.java", cls(st, route.formatted("R2", v1))));

        expect("component names in constants", "", none, files(C + "N1.java", cls(st, "@Component(N1.NAME) class N1 { static final String NAME = \"x\"; }")),
                files(C + "N2.java", cls(st, "@Component(N2.NAME) class N2 { static final String NAME = \"y\"; }")));
        expect("same component name", "BEAN_NAME", none, files(C + "N1.java", cls(st, "@Component(\"x\") class N1 { }")), files(C + "N2.java", cls(st, "@Component(\"x\") class N2 { }")));

        String user2 = cls("import lombok.Getter;", "@Getter public class User { private String name; }");
        check("Lombok getter does not make a branch look broken", () -> {
            Engine.Outcome o = outcome(files(C + "Svc.java", svc, lom, ann), files(C + "User.java", user2, C + "V.java", cls("", "class V { String m(User u) { return u.getName(); } }")), files("x.txt", "x"));
            return o.branches().get(0).alone.isEmpty() && o.train().size() == 2 ? null : "alone " + o.branches().get(0).alone;
        });
        check("plain errors are still reported next to Lombok", () -> {
            Engine.Outcome o = outcome(files(C + "Svc.java", svc, lom, ann, C + "User.java", user2), files(C + "Bad.java", cls("", "class Bad { int x = \"\"; }")));
            return o.branches().get(0).alone.size() == 1 ? null : "alone " + o.branches().get(0).alone;
        });
        String getter = cls("", "class V { String m(User u) { return u.getName(); } }"), wrong = cls("", "class Bad { int x = \"\"; }");
        check("a plain error is found although the base already uses Lombok getters", () -> {
            Engine.Outcome o = outcome(files(C + "Svc.java", svc, lom, ann, C + "User.java", user2, C + "V.java", getter), files(C + "Bad.java", wrong),
                    files(C + "Bad2.java", cls("", "class Bad2 { void m() { nothing(); } }")), files(C + "W.java", getter.replace("class V", "class W")));
            var b = o.branches();
            return b.get(0).alone.size() == 1 && b.get(1).alone.size() == 1 && b.get(2).alone.isEmpty() && b.get(2).undecided == 1 && b.get(0).undecided == 0 ? null
                    : b.get(0).alone + " " + b.get(1).alone + " " + b.get(2).alone + " " + b.get(2).undecided;
        });
        check("a certain error is found even without libraries, a doubtful one is counted", () -> {
            Engine.Outcome o = outcome(files(C + "L.java", cls("import lib.X;", "class L { X x; }")), files(C + "Bad.java", wrong), files(C + "Syn.java", cls("", "class Syn { void m() { int y = ; } }")),
                    files(C + "P.java", cls("import lib.X;", "class P extends X { int z = size(); }")));
            var b = o.branches();
            return b.get(0).alone.size() == 1 && b.get(1).alone.size() >= 1 && b.get(2).alone.isEmpty() && b.get(2).undecided > 0 ? null
                    : b.get(0).alone + " " + b.get(1).alone + " " + b.get(2).alone + " " + b.get(2).undecided;
        });
        check("conflicts are still found in a project that uses Lombok", () -> {
            Engine.Outcome o = outcome(files(C + "Svc.java", svc, lom, ann, C + "User.java", user2), files(C + "Svc.java", svc.replace("get(", "fetch(")), files(C + "Use.java", cls("", "class Use { int x = new Svc().get(1); }")));
            return o.pairs().get(0).issues().size() == 1 ? null : "pairs " + o.pairs();
        });
        check("fresh clone checks remote branches", () -> {
            Path up = Files.createTempDirectory("branchproof-test"), dir = Files.createTempDirectory("branchproof-test");
            git(up, "init", "-q", "-b", "trunk");
            put(up, files(m + "V1__a.sql", "a"));
            git(up, "add", "-A"); git(up, "commit", "-q", "-m", "base");
            for (String b : List.of("a", "b")) {
                git(up, "checkout", "-q", "-b", "feat/" + b, "trunk");
                put(up, files(m + "V2__" + b + ".sql", b));
                git(up, "add", "-A"); git(up, "commit", "-q", "-m", b);
            }
            git(up, "checkout", "-q", "trunk");
            git(dir, "clone", "-q", up.toString(), "c");
            String c = dir.resolve("c").toString();
            int plain = Main.run(new String[]{"-C", c}), glob = Main.run(new String[]{"-C", c, "origin/*"}), one = Main.run(new String[]{"-C", c, "origin/feat/a", "origin/trunk"});
            return plain == 1 && glob == 1 && one == 0 ? null : plain + " " + glob + " " + one;
        });

        check("branches without common history are skipped, not fatal", () -> {
            Path up = Files.createTempDirectory("branchproof-test"), dir = Files.createTempDirectory("branchproof-test");
            git(up, "init", "-q", "-b", "main");
            put(up, files(m + "V1__a.sql", "a"));
            git(up, "add", "-A"); git(up, "commit", "-q", "-m", "base");
            git(up, "checkout", "-q", "--orphan", "gh-pages");
            git(up, "commit", "-q", "-m", "site");
            git(up, "checkout", "-q", "main");
            String u = up.toString();
            int only = Main.run(new String[]{"-C", u});
            for (String b : List.of("a", "b")) {
                git(up, "checkout", "-q", "-b", "feat/" + b, "main");
                put(up, files(m + "V2__" + b + ".sql", b));
                git(up, "add", "-A"); git(up, "commit", "-q", "-m", b);
            }
            git(up, "checkout", "-q", "main");
            git(dir, "clone", "-q", u, "c");
            git(dir, "clone", "-q", "--depth", "1", "--no-single-branch", "file://" + u, "s");
            int local = Main.run(new String[]{"-C", u}), glob = Main.run(new String[]{"-C", u, "*"}), remote = Main.run(new String[]{"-C", dir.resolve("c").toString()});
            git(up, "worktree", "add", "-q", dir.resolve("w").toString(), "gh-pages");
            git(up, "worktree", "add", "-q", dir.resolve("a").toString(), "feat/a");
            int trees = Main.run(new String[]{"-C", u, "--worktrees"});
            String named = "no error", shallow = "no error";
            try { Main.run(new String[]{"-C", u, "gh-pages"}); } catch (UserError e) { named = e.getMessage(); }
            // Skipping everything here would report real conflicts as fine.
            try { Main.run(new String[]{"-C", dir.resolve("s").toString()}); } catch (UserError e) { shallow = e.getMessage(); }
            return only == 0 && local == 1 && glob == 1 && remote == 1 && trees == 0 && named.contains("no common history") && shallow.contains("--unshallow") ? null
                    : only + " " + local + " " + glob + " " + remote + " " + trees + " " + named + " " + shallow;
        });

        check("three-way conflict that no pair shows", () -> {
            Engine.Outcome o = outcome(
                    files(C + "I.java", cls("", "interface I { }"), C + "B.java", cls("", "class B { public void m() { } }"), C + "D.java", cls("", "class D { public void m() { } }"), C + "X.java", cls("", "class X extends B { }")),
                    files(C + "I.java", cls("", "interface I { void m(); }")),
                    files(C + "X.java", cls("", "class X extends B implements I { }")),
                    files(C + "B.java", cls("", "class B { }")));
            for (Engine.Pair p : o.pairs()) if (!p.issues().isEmpty()) return "pair already conflicts: " + p.issues();
            return o.train().size() == 2 && o.held().size() == 1 ? null : "train " + o.train() + " held " + o.held();
        });
        // On JDK 17 and 21 javac itself dies on this file when lib.Gone is missing.
        String killer = cls("import lib.Gone;", "class Killer { Gone m(String s) { return switch (s) { case \"a\" -> Gone.A; default -> Gone.B; }; } }");
        expect("compiler crash in one file does not stop the check", "COMPILE", files(C + "Svc.java", svc, C + "Killer.java", killer),
                files(C + "Svc.java", svc.replace("get(", "fetch(")), files(C + "Use.java", cls("", "class Use { int x = new Svc().get(1); }")));
        expect("compiler crash in a file that one branch edits", "", files(C + "Svc.java", svc, C + "Killer.java", killer),
                files(C + "Killer.java", killer.replace("Gone.B", "Gone.C")), files(C + "Use.java", cls("", "class Use { int x = new Svc().get(1); }")));
        check("three-way conflict is found among bystanders", () -> {
            Engine.Outcome o = outcome(
                    files(C + "I.java", cls("", "interface I { }"), C + "B.java", cls("", "class B { public void m() { } }"), C + "X.java", cls("", "class X extends B { }")),
                    files("1.txt", "1"), files(C + "I.java", cls("", "interface I { void m(); }")), files("2.txt", "2"),
                    files(C + "X.java", cls("", "class X extends B implements I { }")), files("3.txt", "3"), files(C + "B.java", cls("", "class B { }")), files("4.txt", "4"));
            return o.train().equals(List.of(0, 1, 2, 3, 4, 6)) && o.held().size() == 1 && o.held().get(0).branch() == 5 ? null : "train " + o.train() + " held " + o.held();
        });
        check("migrations are ordered by version", () -> {
            Engine.Outcome o = outcome(files("README.md", "x"), files(m + "V10__a.sql", "a"), files(m + "V9__b.sql", "b"), files("x.txt", "x"));
            return o.train().equals(List.of(2, 1, 0)) ? null : "order " + o.train();
        });
        check("branch that breaks the build alone is excluded", () -> {
            Engine.Outcome o = outcome(files(C + "Svc.java", svc), files(C + "Bad.java", cls("", "class Bad { int x = \"\"; }")), files("x.txt", "x"));
            return o.branches().get(0).alone.size() == 1 && o.train().equals(List.of(1)) ? null : "train " + o.train();
        });
        check("a misspelled JDK package is an error, not a missing library", () -> {
            Engine.Outcome o = outcome(files(C + "Svc.java", svc), files(C + "Bad.java", cls("import java.utl.List;", "class Bad { }")));
            return o.branches().get(0).alone.size() == 1 ? null : "alone " + o.branches().get(0).alone;
        });
        System.out.println(run - failed + "/" + run + " passed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
