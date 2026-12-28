package branchproof;

import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.util.*;
import java.util.regex.*;

/** Everything we need to know about one source file, derived from its syntax tree and cached by blob id. */
final class Facts {
    record Ann(String name, Map<String, List<String>> values, boolean literal) {
        List<String> get(String... keys) {
            for (String k : keys) if (values.containsKey(k)) return values.get(k);
            return List.of();
        }
    }
    record Param(String name, String type, Set<String> anns, long line) {}
    record Method(String name, String returns, List<Ann> anns, List<Param> params, boolean ctor, long line) {}
    record Type(String simple, String nested, String fqn, boolean isAbstract, boolean isInterface, List<Ann> anns,
                List<String> supers, List<Method> methods, List<Param> autowiredFields, List<Param> finalFields, long line) {
        Ann ann(String... names) {
            for (Ann a : anns) for (String n : names) if (a.name.equals(n)) return a;
            return null;
        }
    }

    String pkg = "";
    final Map<String, String> imports = new HashMap<>();
    final List<String> starImports = new ArrayList<>();
    final List<Type> types = new ArrayList<>();
    /** Simple names of every type declared here (nested ones too). */
    final Set<String> declares = new HashSet<>();
    final List<String> topLevel = new ArrayList<>();
    /** The file without method bodies. Otherwise untouched, because it has to compile in place of the file. */
    String api;
    /** Lombok adds members that only exist after its annotation processor has run. */
    boolean lombok;
    /** All that other files can depend on: no private members, no initial values except constants, only imports that matter. */
    String shape;
    Set<String> shapeTokens;
    Set<String> tokens;
    /** Dotted names that could belong to the JDK, such as java.sql.Date. */
    final Set<String> platform = new HashSet<>();

    private static final Pattern PLATFORM = Pattern.compile("\\b(?:java|javax|jdk|sun|com\\.sun|org\\.w3c|org\\.xml|org\\.ietf|netscape)(?:\\.\\w+)+");
    private static final Pattern IDENT = Pattern.compile("[\\p{L}_$][\\p{L}\\p{N}_$]*");

    private static Set<String> idents(String s) {
        Set<String> r = new HashSet<>();
        for (Matcher m = IDENT.matcher(s); m.find(); ) r.add(m.group().intern());
        return r;
    }

    /** Written by hand, because a regular expression runs out of stack on very long string literals. */
    static String stripComments(String s) {
        StringBuilder r = new StringBuilder(s.length());
        int n = s.length(), i = 0;
        while (i < n) {
            char c = s.charAt(i);
            int end = -1;
            if (s.startsWith("//", i) || s.startsWith("/*", i)) {
                boolean line = s.charAt(i + 1) == '/';
                end = s.indexOf(line ? "\n" : "*/", i + 2);
                i = end < 0 ? n : line ? end : end + 2;
                r.append(' ');
                continue;
            }
            if (s.startsWith("\"\"\"", i)) end = close(s, i + 3, "\"\"\"");
            else if (c == '"' || c == '\'') end = close(s, i + 1, String.valueOf(c));
            if (end < 0) end = i + 1;
            r.append(s, i, end);
            i = end;
        }
        return r.toString();
    }

    /** The position after the closing quote, or -1. A backslash hides the next character; only text blocks span lines. */
    private static int close(String s, int from, String quote) {
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') i++;
            else if (c == '\n' && quote.length() == 1) return -1;
            else if (s.startsWith(quote, i)) return i + quote.length();
        }
        return -1;
    }

    static Facts of(CompilationUnitTree cu, String src, Trees trees) {
        Facts f = new Facts();
        if (cu.getPackageName() != null) f.pkg = cu.getPackageName().toString();
        for (ImportTree i : cu.getImports()) {
            String q = i.getQualifiedIdentifier().toString();
            f.lombok |= q.startsWith("lombok.");
            if (i.isStatic()) continue;
            if (q.endsWith(".*")) f.starImports.add(q.substring(0, q.length() - 2));
            else f.imports.put(q.substring(q.lastIndexOf('.') + 1), q);
        }
        SourcePositions pos = trees.getSourcePositions();
        List<long[]> bodies = new ArrayList<>(), hidden = new ArrayList<>();
        for (Tree t : cu.getTypeDecls()) if (t instanceof ClassTree c) {
            f.topLevel.add(c.getSimpleName().toString());
            f.addType(c, "", cu, pos, bodies, hidden);
        }
        f.api = cut(src, bodies, "{}");

        hidden.addAll(bodies);
        for (ImportTree i : cu.getImports()) range(i, cu, pos, hidden);
        String visible = stripComments(cut(src, hidden, ";")).replaceAll("\\s+", " ");
        f.shapeTokens = idents(visible);
        // An import only matters to others when the name it brings in is part of the shape.
        StringBuilder used = new StringBuilder();
        for (ImportTree i : cu.getImports()) {
            String q = i.getQualifiedIdentifier().toString(), last = q.substring(q.lastIndexOf('.') + 1);
            if (!last.equals("*") && !f.shapeTokens.contains(last)) continue;
            used.append(i.isStatic() ? "static " : "").append(q).append(';');
            if (i.isStatic()) f.shapeTokens.addAll(idents(q));
        }
        f.shape = used + visible;
        f.tokens = idents(src);
        for (Matcher m = PLATFORM.matcher(src); m.find(); ) f.platform.add(m.group());
        return f;
    }

    /** Replace the given ranges of a text; ranges inside an earlier one are skipped. */
    private static String cut(String src, List<long[]> ranges, String with) {
        StringBuilder r = new StringBuilder();
        int at = 0;
        ranges.sort(Comparator.<long[]>comparingLong(x -> x[0]).thenComparingLong(x -> -x[1]));
        for (long[] x : ranges) {
            if (x[0] < at) continue;
            r.append(src, at, (int) x[0]).append(with);
            at = (int) x[1];
        }
        return r.append(src.substring(at)).toString();
    }

    private void addType(ClassTree c, String outer, CompilationUnitTree cu, SourcePositions pos, List<long[]> bodies, List<long[]> hidden) {
        String simple = c.getSimpleName().toString();
        String nested = outer.isEmpty() ? simple : outer + "." + simple;
        declares.add(simple);
        boolean iface = c.getKind() == Tree.Kind.INTERFACE || c.getKind() == Tree.Kind.ANNOTATION_TYPE;
        List<String> supers = new ArrayList<>();
        if (c.getExtendsClause() != null) supers.add(raw(c.getExtendsClause()));
        for (Tree t : c.getImplementsClause()) supers.add(raw(t));
        List<Method> methods = new ArrayList<>();
        List<Param> auto = new ArrayList<>(), finals = new ArrayList<>();
        // Fields of a record are private in the syntax tree but define its constructor and accessors.
        boolean record = c.getKind() == Tree.Kind.RECORD;
        for (Tree m : c.getMembers()) {
            if (!record && m instanceof MethodTree x && isPrivate(x.getModifiers())) range(x, cu, pos, hidden);
            if (!record && m instanceof VariableTree x) {
                if (isPrivate(x.getModifiers())) range(x, cu, pos, hidden);
                else if (x.getInitializer() != null && !maybeConstant(x, iface) && !(x.getInitializer() instanceof NewClassTree && c.getKind() == Tree.Kind.ENUM)) range(x.getInitializer(), cu, pos, hidden);
            }
            if (m instanceof ClassTree n) addType(n, nested, cu, pos, bodies, hidden);
            else if (m instanceof MethodTree mt) {
                if (mt.getBody() != null) range(mt.getBody(), cu, pos, bodies);
                List<Param> ps = new ArrayList<>();
                for (VariableTree v : mt.getParameters()) ps.add(param(v, cu, pos));
                methods.add(new Method(mt.getName().toString(), mt.getReturnType() == null ? "" : raw(mt.getReturnType()),
                        anns(mt.getModifiers()), ps, mt.getReturnType() == null, line(mt, cu, pos)));
            } else if (m instanceof BlockTree b) range(b, cu, pos, bodies);
            else if (m instanceof VariableTree v) {
                Param p = param(v, cu, pos);
                var flags = v.getModifiers().getFlags();
                if (p.anns.contains("Autowired") || p.anns.contains("Inject")) auto.add(p);
                else if (flags.contains(javax.lang.model.element.Modifier.FINAL)
                        && !flags.contains(javax.lang.model.element.Modifier.STATIC) && v.getInitializer() == null) finals.add(p);
            }
        }
        types.add(new Type(simple, nested, (pkg.isEmpty() ? "" : pkg + ".") + nested,
                iface || c.getModifiers().getFlags().contains(javax.lang.model.element.Modifier.ABSTRACT), iface,
                anns(c.getModifiers()), supers, methods, auto, finals, line(c, cu, pos)));
    }

    private static boolean isPrivate(ModifiersTree m) { return m.getFlags().contains(javax.lang.model.element.Modifier.PRIVATE); }

    /** The value of a compile-time constant can matter elsewhere, for example in a switch or an annotation. */
    private static boolean maybeConstant(VariableTree v, boolean iface) {
        return (iface || v.getModifiers().getFlags().contains(javax.lang.model.element.Modifier.FINAL))
                && v.getType() != null && (v.getType() instanceof PrimitiveTypeTree || v.getType().toString().endsWith("String"));
    }

    private static void range(Tree b, CompilationUnitTree cu, SourcePositions pos, List<long[]> out) {
        long s = pos.getStartPosition(cu, b), e = pos.getEndPosition(cu, b);
        if (s >= 0 && e > s) out.add(new long[]{s, e});
    }

    private static long line(Tree t, CompilationUnitTree cu, SourcePositions pos) {
        // Modifiers (annotations) come first; point at the declaration itself when we can.
        long p = pos.getStartPosition(cu, t);
        ModifiersTree m = t instanceof ClassTree c ? c.getModifiers() : t instanceof MethodTree x ? x.getModifiers() : null;
        if (m != null) {
            long e = pos.getEndPosition(cu, m);
            if (e > p) {
                p = e;
                try {
                    CharSequence s = cu.getSourceFile().getCharContent(true);
                    while (p < s.length() && Character.isWhitespace(s.charAt((int) p))) p++;
                } catch (java.io.IOException ignored) { }
            }
        }
        return p < 0 ? 0 : cu.getLineMap().getLineNumber(p);
    }

    private static Param param(VariableTree v, CompilationUnitTree cu, SourcePositions pos) {
        Set<String> a = new HashSet<>();
        for (Ann x : anns(v.getModifiers())) a.add(x.name);
        return new Param(v.getName().toString(), v.getType() == null ? "" : v.getType().toString(), a, line(v, cu, pos));
    }

    private static String raw(Tree t) {
        return t instanceof ParameterizedTypeTree p ? p.getType().toString() : t.toString();
    }

    private static List<Ann> anns(ModifiersTree m) {
        List<Ann> r = new ArrayList<>();
        for (AnnotationTree a : m.getAnnotations()) {
            Map<String, List<String>> vals = new HashMap<>();
            boolean lit = true;
            for (ExpressionTree e : a.getArguments()) {
                String k = "value";
                ExpressionTree v = e;
                if (e instanceof AssignmentTree as) { k = as.getVariable().toString(); v = as.getExpression(); }
                List<String> out = new ArrayList<>();
                for (ExpressionTree x : v instanceof NewArrayTree n && n.getInitializers() != null ? n.getInitializers() : List.of(v)) {
                    if (x instanceof LiteralTree l) out.add(String.valueOf(l.getValue()));
                    else {
                        String s = x.toString();
                        // RequestMethod.GET is GET, but A.NAME and B.NAME are two names.
                        out.add(k.equals("method") ? s.substring(s.lastIndexOf('.') + 1) : s);
                        if (k.equals("value") || k.equals("path") || k.equals("name") || k.equals("version")) lit = false;
                    }
                }
                vals.put(k, out);
            }
            String n = a.getAnnotationType().toString();
            r.add(new Ann(n.substring(n.lastIndexOf('.') + 1), vals, lit));
        }
        return r;
    }
}
