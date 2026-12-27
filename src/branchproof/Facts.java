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
    /** The file with method bodies, comments and spacing removed: all that other files can depend on. */
    String api;
    /** Lombok adds members that only exist after its annotation processor has run. */
    boolean lombok;
    Set<String> apiTokens;
    Set<String> tokens;

    private static final Pattern IDENT = Pattern.compile("[\\p{L}_$][\\p{L}\\p{N}_$]*");
    private static final Pattern NOISE = Pattern.compile("\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])*'|//[^\\n]*|/\\*[\\s\\S]*?\\*/");

    private static Set<String> idents(String s) {
        Set<String> r = new HashSet<>();
        for (Matcher m = IDENT.matcher(s); m.find(); ) r.add(m.group().intern());
        return r;
    }

    static String stripComments(String s) {
        return NOISE.matcher(s).replaceAll(m -> m.group().startsWith("/") ? " " : Matcher.quoteReplacement(m.group()));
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
        List<long[]> bodies = new ArrayList<>();
        for (Tree t : cu.getTypeDecls()) if (t instanceof ClassTree c) {
            f.topLevel.add(c.getSimpleName().toString());
            f.addType(c, "", cu, pos, bodies);
        }

        StringBuilder api = new StringBuilder();
        int at = 0;
        bodies.sort(Comparator.comparingLong(b -> b[0]));
        for (long[] b : bodies) {
            if (b[0] < at) continue;
            api.append(src, at, (int) b[0]).append("{}");
            at = (int) b[1];
        }
        api.append(src.substring(at));
        f.api = stripComments(api.toString()).replaceAll("\\s+", " ");
        f.apiTokens = idents(f.api);
        f.tokens = idents(src);
        return f;
    }

    private void addType(ClassTree c, String outer, CompilationUnitTree cu, SourcePositions pos, List<long[]> bodies) {
        String simple = c.getSimpleName().toString();
        String nested = outer.isEmpty() ? simple : outer + "." + simple;
        declares.add(simple);
        boolean iface = c.getKind() == Tree.Kind.INTERFACE || c.getKind() == Tree.Kind.ANNOTATION_TYPE;
        List<String> supers = new ArrayList<>();
        if (c.getExtendsClause() != null) supers.add(raw(c.getExtendsClause()));
        for (Tree t : c.getImplementsClause()) supers.add(raw(t));
        List<Method> methods = new ArrayList<>();
        List<Param> auto = new ArrayList<>(), finals = new ArrayList<>();
        for (Tree m : c.getMembers()) {
            if (m instanceof ClassTree n) addType(n, nested, cu, pos, bodies);
            else if (m instanceof MethodTree mt) {
                if (mt.getBody() != null) body(mt.getBody(), cu, pos, bodies);
                List<Param> ps = new ArrayList<>();
                for (VariableTree v : mt.getParameters()) ps.add(param(v, cu, pos));
                methods.add(new Method(mt.getName().toString(), mt.getReturnType() == null ? "" : raw(mt.getReturnType()),
                        anns(mt.getModifiers()), ps, mt.getReturnType() == null, line(mt, cu, pos)));
            } else if (m instanceof BlockTree b) body(b, cu, pos, bodies);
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

    private static void body(Tree b, CompilationUnitTree cu, SourcePositions pos, List<long[]> out) {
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
                        out.add(s.substring(s.lastIndexOf('.') + 1));
                        if (k.equals("value") || k.equals("path") || k.equals("name")) lit = false;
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
