package branchproof;

import java.beans.Introspector;
import java.util.*;
import java.util.function.Function;
import java.util.regex.*;
import java.util.stream.Stream;

/** Finds problems the compiler cannot see: the application compiles, then dies on startup. */
final class Spring {
    private static final String[] STEREOTYPES = {"Component", "Service", "Repository", "Controller", "RestController",
            "Configuration", "ControllerAdvice", "RestControllerAdvice", "SpringBootApplication"};
    private static final Map<String, String> MAPPINGS = Map.of("GetMapping", "GET", "PostMapping", "POST", "PutMapping", "PUT",
            "DeleteMapping", "DELETE", "PatchMapping", "PATCH", "RequestMapping", "");
    private static final Pattern MIGRATION = Pattern.compile("(.*/)?V([0-9][0-9._]*)__[^/]*\\.(sql|java)");
    private static final Pattern FLYWAY_ROOT = Pattern.compile("(.*src/main/resources/db/migration/).*");
    private static final Pattern LOCATIONS = Pattern.compile("(?i)flyway[\\s\\S]*locations");
    /** A database name as a whole word of the path: oauth2 is not H2. */
    private static final Pattern VENDOR = Pattern.compile("(?i)(?<![a-z0-9])(mysql|mariadb|postgres|postgresql|oracle|h2|hsql|hsqldb|sqlserver|mssql|db2|sqlite|derby|cockroach|cockroachdb|redshift|snowflake|sybase|informix|firebird|hana)[0-9]*(?![a-z0-9])");
    private static final Pattern OVERRIDE = Pattern.compile("allow-bean-definition-overriding\\s*[:=]\\s*true");

    private record Item(String path, Facts file, Facts.Type type) {}
    /** Annotations that surely do not influence which bean gets injected. Any other one may be a custom qualifier. */
    private static final Set<String> HARMLESS = Set.of("Autowired", "Inject", "Lazy", "Nullable", "NonNull", "Nonnull", "NotNull", "Valid", "Validated",
            "Deprecated", "SuppressWarnings", "Override", "Getter", "Setter", "VisibleForTesting", "ConstructorProperties", "Builder");
    /** No names means that the name is not known, for example because it is a constant. */
    private record Bean(List<String> names, String fqn, boolean primary, boolean fallback, Issue.Loc at) {
        String label() { return names.isEmpty() ? fqn.substring(fqn.lastIndexOf('.') + 1) : names.get(0); }
    }

    static List<Issue> check(Snap base, Snap s, Function<String, Facts> facts, Function<String, String> blob) {
        List<Issue> out = new ArrayList<>();
        migrations(base, s, blob, out);
        Map<String, List<Item>> modules = new TreeMap<>();
        s.java.forEach((p, oid) -> {
            int src = p.startsWith("src/") ? 0 : p.indexOf("/src/") + 1;
            if (src == 0 && !p.startsWith("src/") || p.startsWith("src/test/", src)) return;
            Facts f = facts.apply(oid);
            for (Facts.Type t : f.types) modules.computeIfAbsent(p.substring(0, src), k -> new ArrayList<>()).add(new Item(p, f, t));
        });
        // Annotations of the project can carry others: @Dev may stand for @Profile("dev").
        Map<String, Item> notes = new HashMap<>();
        modules.values().forEach(l -> l.forEach(i -> { if (i.type.isInterface()) notes.putIfAbsent(i.type.fqn(), i); }));
        modules.forEach((m, items) -> {
            boolean override = s.files.entrySet().stream().anyMatch(e -> e.getKey().startsWith(m + "src/main/resources/application")
                    && OVERRIDE.matcher(blob.apply(e.getValue())).find());
            module(m, items, notes, override, out);
        });
        return out;
    }

    static String version(String v) {
        List<String> n = new ArrayList<>();
        for (String x : v.replace('_', '.').split("\\.")) if (!x.isEmpty()) n.add(x.replaceFirst("^0+(?=.)", ""));
        while (n.size() > 1 && n.get(n.size() - 1).equals("0")) n.remove(n.size() - 1);
        return String.join(".", n);
    }

    /** Version of a Flyway migration path, or null when the path is not one. */
    static String migration(String path) {
        Matcher m = MIGRATION.matcher(path);
        return m.matches() && !path.contains("src/test/") ? version(m.group(2)) : null;
    }

    private static void migrations(Snap base, Snap s, Function<String, String> blob, List<Issue> out) {
        Map<String, List<String>> by = new TreeMap<>();
        Map<String, Map<String, Map<String, String>>> roots = new TreeMap<>();
        for (String p : s.files.keySet()) {
            String v = migration(p);
            if (v == null) continue;
            String dir = p.substring(0, p.lastIndexOf('/') + 1);
            by.computeIfAbsent(dir + "V" + v, k -> new ArrayList<>()).add(p);
            Matcher m = FLYWAY_ROOT.matcher(dir);
            if (m.matches()) roots.computeIfAbsent(m.group(1), k -> new TreeMap<>()).computeIfAbsent(dir, k -> new TreeMap<>()).putIfAbsent(v, p);
        }
        roots.forEach((root, dirs) -> { if (dirs.size() > 1) nested(base, s, root, dirs, blob, out); });
        by.forEach((k, ps) -> {
            if (ps.size() > 1) out.add(new Issue(Issue.Kind.MIGRATION, k,
                    "two Flyway migrations share version " + k.substring(k.lastIndexOf('V') + 1),
                    "Flyway refuses to start: \"Found more than one migration with version\". Renumber one of them.",
                    ps.stream().map(p -> new Issue.Loc(p, 0)).toList()));
        });
    }

    /** Flyway reads its location recursively, so sibling folders below db/migration share one list of versions. */
    private static void nested(Snap base, Snap s, String root, Map<String, Map<String, String>> dirs, Function<String, String> blob, List<Issue> out) {
        String module = root.substring(0, root.length() - "db/migration/".length());
        for (var e : s.files.entrySet()) {
            // With configured locations the folders may well be separate; do not guess.
            String f = e.getKey();
            if (f.startsWith(module + "application") && LOCATIONS.matcher(blob.apply(e.getValue())).find()) return;
        }
        List<String> names = new ArrayList<>(dirs.keySet());
        for (int i = 0; i < names.size(); i++) for (int j = i + 1; j < names.size(); j++) {
            Map<String, String> a = dirs.get(names.get(i)), b = dirs.get(names.get(j));
            if (VENDOR.matcher(names.get(i).substring(root.length())).find() || VENDOR.matcher(names.get(j).substring(root.length())).find()) continue;
            // Folders that already share a version on the base branch are separate histories, one per schema or tenant.
            Set<String> x = versions(base, names.get(i));
            x.retainAll(versions(base, names.get(j)));
            if (!x.isEmpty()) continue;
            for (String v : a.keySet()) if (b.containsKey(v))
                out.add(new Issue(Issue.Kind.MIGRATION, names.get(i) + "+" + names.get(j) + "V" + v, "two Flyway migrations share version " + v,
                        "Flyway reads folders below db/migration recursively and refuses to start: \"Found more than one migration with version\". Renumber one of them.",
                        List.of(new Issue.Loc(a.get(v), 0), new Issue.Loc(b.get(v), 0))));
        }
    }

    private static Set<String> versions(Snap s, String dir) {
        Set<String> r = new HashSet<>();
        for (String p : s.files.keySet()) if (p.startsWith(dir) && p.indexOf('/', dir.length()) < 0 && migration(p) != null) r.add(migration(p));
        return r;
    }

    /** The names of these annotations and of all annotations behind them, as far as the project declares them. */
    private static Set<String> marks(List<Facts.Ann> anns, Facts file, Map<String, Item> notes) {
        Set<String> r = new HashSet<>();
        marks(anns, file, notes, r);
        return r;
    }

    private static void marks(List<Facts.Ann> anns, Facts file, Map<String, Item> notes, Set<String> out) {
        for (Facts.Ann a : anns) {
            if (!out.add(a.name())) continue;
            String fqn = resolve(a.name(), file, notes);
            if (fqn != null) marks(notes.get(fqn).type.anns(), notes.get(fqn).file, notes, out);
        }
    }

    private static boolean conditional(Set<String> marks) {
        return marks.stream().anyMatch(a -> a.equals("Profile") || a.startsWith("Conditional"));
    }

    /** A condition on the class itself or on a class around it. */
    private static boolean conditional(Item i, Map<String, Item> byFqn, Map<String, Item> notes) {
        for (String n = i.type.fqn(); n != null && byFqn.containsKey(n); n = n.contains(".") ? n.substring(0, n.lastIndexOf('.')) : null)
            if (conditional(marks(byFqn.get(n).type.anns(), byFqn.get(n).file, notes))) return true;
        return conditional(marks(i.type.anns(), i.file, notes));
    }

    private static void module(String module, List<Item> all, Map<String, Item> notes, boolean override, List<Issue> out) {
        // Without a known scan root we assume the module is scanned as a whole.
        List<String> roots = all.stream().filter(i -> i.type.ann("SpringBootApplication") != null).map(i -> i.file.pkg).toList();
        List<Item> items = all.stream().filter(i -> roots.isEmpty()
                || roots.stream().anyMatch(r -> r.isEmpty() || i.file.pkg.equals(r) || i.file.pkg.startsWith(r + "."))).toList();
        Map<String, Item> byFqn = new HashMap<>();
        for (Item i : all) byFqn.putIfAbsent(i.type.fqn(), i);

        Map<String, List<Issue.Loc>> endpoints = new TreeMap<>(), components = new TreeMap<>(), factories = new TreeMap<>(), entities = new TreeMap<>();
        Map<String, Set<String>> spelled = new HashMap<>();
        List<Bean> beans = new ArrayList<>();

        for (Item i : items) {
            Facts.Type t = i.type;
            if (conditional(i, byFqn, notes)) continue;
            Facts.Ann entity = t.ann("Entity");
            if (entity != null && entity.literal()) entities.computeIfAbsent(first(entity.get("name"), t.simple()), k -> new ArrayList<>()).add(new Issue.Loc(i.path, t.line()));
            Facts.Ann st = t.ann(STEREOTYPES);
            if (st == null || t.isAbstract()) continue;
            Issue.Loc at = new Issue.Loc(i.path, t.line());
            String name = st.name().equals("SpringBootApplication") ? "" : first(st.get("value"), "");
            if (name.isEmpty()) name = Introspector.decapitalize(t.nested());
            boolean known = st.literal() || st.name().equals("SpringBootApplication");
            if (known) components.computeIfAbsent(name, k -> new ArrayList<>()).add(at);
            Set<String> marks = marks(t.anns(), i.file, notes);
            beans.add(new Bean(known ? List.of(name) : List.of(), t.fqn(), marks.contains("Primary"), marks.contains("Fallback"), at));
            for (Facts.Method m : t.methods()) {
                Set<String> on = marks(m.anns(), i.file, notes);
                if (conditional(on)) continue;
                for (Facts.Ann a : m.anns()) {
                    if (a.name().equals("Bean")) {
                        List<String> names = !a.literal() ? List.of() : a.get("name", "value").isEmpty() ? List.of(m.name()) : a.get("name", "value");
                        Issue.Loc bl = new Issue.Loc(i.path, m.line());
                        if (!names.isEmpty()) {
                            List<Issue.Loc> l = factories.computeIfAbsent(names.get(0), k -> new ArrayList<>());
                            // Overloads inside one class are legal; only count the first.
                            if (l.stream().noneMatch(x -> x.path().equals(i.path))) l.add(bl);
                        }
                        String r = resolve(m.returns(), i.file, byFqn);
                        if (r != null && candidate(a)) beans.add(new Bean(names, r, on.contains("Primary"), on.contains("Fallback"), bl));
                    }
                    if (MAPPINGS.containsKey(a.name()) && t.ann("Controller", "RestController") != null) endpoint(i, t, m, a, endpoints, spelled);
                }
            }
        }

        endpoints.forEach((k, at) -> {
            if (at.size() < 2) return;
            Set<String> paths = spelled.get(k);
            boolean exact = paths.size() < at.size();
            String route = k.substring(0, k.indexOf('\t')) + " " + paths.iterator().next();
            out.add(new Issue(exact ? Issue.Kind.ENDPOINT : Issue.Kind.ENDPOINT_AMBIGUOUS, module + k,
                    "two handlers for " + route,
                    exact ? "Spring MVC refuses to start: \"Ambiguous mapping\"."
                          : "Starts, but every request to this route fails: \"Ambiguous handler methods mapped\" (" + String.join(" vs ", paths) + ").", at));
        });
        components.forEach((n, at) -> {
            if (at.size() > 1) out.add(new Issue(Issue.Kind.BEAN_NAME, module + "c:" + n, "two components named '" + n + "'",
                    "Startup fails with ConflictingBeanDefinitionException. Rename one class or give it an explicit bean name.", at));
        });
        if (!override) factories.forEach((n, at) -> {
            if (at.size() > 1) out.add(new Issue(Issue.Kind.BEAN_NAME, module + "b:" + n, "two @Bean methods named '" + n + "'",
                    "Spring Boot disables bean overriding by default, so startup fails with BeanDefinitionOverrideException.", at));
        });
        entities.forEach((n, at) -> {
            if (at.size() > 1) out.add(new Issue(Issue.Kind.ENTITY, module + "e:" + n, "two JPA entities named '" + n + "'",
                    "Hibernate refuses to start with DuplicateMappingException. Set @Entity(name = ...) on one.", at));
        });
        injections(module, items, byFqn, notes, beans, out);
    }

    /** @Bean(defaultCandidate = false) and @Bean(autowireCandidate = false) are never injected by type alone. */
    private static boolean candidate(Facts.Ann bean) {
        return Stream.of("defaultCandidate", "autowireCandidate").allMatch(k -> bean.get(k).isEmpty() || bean.get(k).equals(List.of("true")));
    }

    private static void endpoint(Item i, Facts.Type t, Facts.Method m, Facts.Ann a, Map<String, List<Issue.Loc>> endpoints, Map<String, Set<String>> spelled) {
        Facts.Ann prefix = t.ann("RequestMapping");
        if (!a.literal() || prefix != null && !prefix.literal()) return;
        List<String> pre = prefix == null ? List.of("") : or(prefix.get("value", "path"));
        List<String> verbs = a.name().equals("RequestMapping") ? a.get("method") : List.of(MAPPINGS.get(a.name()));
        if (verbs.isEmpty()) verbs = List.of("ANY");
        StringBuilder cond = new StringBuilder();
        for (String c : List.of("params", "headers", "consumes", "produces")) {
            Set<String> both = new TreeSet<>(a.get(c));
            if (prefix != null) both.addAll(prefix.get(c));
            cond.append(c).append(both);
        }
        cond.append("version").append(a.get("version").isEmpty() && prefix != null ? prefix.get("version") : a.get("version"));
        for (String p : pre) for (String q : or(a.get("value", "path"))) for (String v : verbs) {
            // /a and /a/ are two routes since Spring 6.
            String path = ("/" + p + (p.isEmpty() || q.isEmpty() ? "" : "/") + q).replaceAll("/+", "/");
            String key = v + "\t" + path.replaceAll("\\{[^}:/]+}", "{}") + "\t" + cond;
            Issue.Loc at = new Issue.Loc(i.path, m.line());
            List<Issue.Loc> l = endpoints.computeIfAbsent(key, k -> new ArrayList<>());
            // One method may list the same route twice.
            if (!l.contains(at)) l.add(at);
            spelled.computeIfAbsent(key, k -> new TreeSet<>()).add(path);
        }
    }

    private static void injections(String module, List<Item> items, Map<String, Item> byFqn, Map<String, Item> notes, List<Bean> beans, List<Issue> out) {
        Map<String, Set<String>> supers = new HashMap<>();
        for (Item i : items) {
            Facts.Type t = i.type;
            if (t.isAbstract() || t.ann(STEREOTYPES) == null || conditional(i, byFqn, notes)) continue;
            List<Facts.Param> points = new ArrayList<>(t.autowiredFields());
            List<Facts.Method> ctors = t.methods().stream().filter(Facts.Method::ctor).toList();
            for (Facts.Method m : t.methods()) {
                boolean auto = m.anns().stream().anyMatch(a -> a.name().equals("Autowired") || a.name().equals("Bean"));
                boolean bean = m.anns().stream().anyMatch(a -> a.name().equals("Bean"));
                // Spring also reads a qualifier on the constructor or setter itself.
                if (!bean && m.anns().stream().anyMatch(a -> !HARMLESS.contains(a.name()))) continue;
                // A bean that may not exist injects nothing.
                if (bean && conditional(marks(m.anns(), i.file, notes))) continue;
                if (auto || m.ctor() && ctors.size() == 1) points.addAll(m.params());
            }
            if (ctors.isEmpty() && t.ann("RequiredArgsConstructor", "AllArgsConstructor") != null) points.addAll(t.finalFields());
            for (Facts.Param p : points) {
                if (!HARMLESS.containsAll(p.anns())) continue;
                String want = resolve(p.type(), i.file, byFqn);
                if (want == null) continue;
                List<Bean> c = beans.stream().filter(b -> closure(b.fqn, byFqn, supers).contains(want)).toList();
                if (c.size() < 2 || c.stream().filter(Bean::primary).count() == 1 || c.stream().filter(b -> !b.fallback).count() == 1) continue;
                if (c.stream().anyMatch(b -> b.names.isEmpty() || b.names.contains(p.name()) || byFqn.get(b.fqn).type.ann("Priority") != null)) continue;
                List<Issue.Loc> at = new ArrayList<>(List.of(new Issue.Loc(i.path, p.line())));
                c.forEach(b -> at.add(b.at));
                String simple = want.substring(want.lastIndexOf('.') + 1);
                out.add(new Issue(Issue.Kind.INJECTION, module + "i:" + t.fqn() + ":" + p.name() + ":" + want,
                        t.simple() + " injects one " + simple + ", but " + c.size() + " beans match",
                        "Startup fails: \"expected single matching bean but found " + c.size() + "\" (candidates: "
                                + String.join(", ", c.stream().map(Bean::label).toList()) + "). Mark one @Primary or add a @Qualifier.", at));
            }
        }
    }

    private static Set<String> closure(String fqn, Map<String, Item> byFqn, Map<String, Set<String>> memo) {
        Set<String> r = memo.get(fqn);
        if (r != null) return r;
        r = new HashSet<>(Set.of(fqn));
        memo.put(fqn, r);
        Item i = byFqn.get(fqn);
        if (i != null) for (String s : i.type.supers()) {
            String x = resolve(s, i.file, byFqn);
            if (x != null) r.addAll(closure(x, byFqn, memo));
        }
        return r;
    }

    /** Resolve a simple type name to a type declared in this module. Generic and library types give null. */
    private static String resolve(String type, Facts f, Map<String, Item> byFqn) {
        if (type.isEmpty() || type.contains("<") || type.contains("[")) return null;
        if (byFqn.containsKey(type)) return type;
        String imp = f.imports.get(type);
        if (imp != null) return byFqn.containsKey(imp) ? imp : null;
        String same = f.pkg.isEmpty() ? type : f.pkg + "." + type;
        if (byFqn.containsKey(same)) return same;
        for (String p : f.starImports) if (byFqn.containsKey(p + "." + type)) return p + "." + type;
        return null;
    }

    private static String first(List<String> l, String or) { return l.isEmpty() || l.get(0).isEmpty() ? or : l.get(0); }
    private static List<String> or(List<String> l) { return l.isEmpty() ? List.of("") : l; }
}
