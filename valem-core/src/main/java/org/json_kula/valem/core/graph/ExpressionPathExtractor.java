package org.json_kula.valem.core.graph;

import org.json_kula.jsonata_jvm.parser.Parser;
import org.json_kula.jsonata_jvm.parser.ast.AstNode;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Walks a JSONata expression AST and collects all field path references the expression reads.
 *
 * <p>Paths use JsonPath notation with {@code [*]} for array-wildcard steps,
 * e.g. {@code "$.order.items[*].qty"}, {@code "$.order.customer.creditLimit"}.
 * These paths drive the dependency graph: when any returned path changes,
 * the expression must be re-evaluated.
 *
 * <p>For wildcard-derivation expressions that use {@code $parent} to refer to the
 * current array element, pass the element-context pattern as {@code parentPrefix}
 * (e.g. {@code "$.items[*]"} for a derivation at {@code "$.items[*].lineTotal"}).
 * {@code $parent.price} then resolves to {@code "$.items[*].price"}.
 */
public final class ExpressionPathExtractor {

    private ExpressionPathExtractor() {}

    /**
     * Parses {@code expr} and returns all field paths it reads.
     * Equivalent to {@code extract(expr, "")}.
     *
     * @throws IllegalArgumentException if the expression cannot be parsed
     */
    public static Set<String> extract(String expr) {
        return extract(expr, "");
    }

    /**
     * Parses {@code expr} and returns all field paths it reads.
     *
     * <p>When {@code parentPrefix} is non-empty (e.g. {@code "$.items[*]"}), any
     * {@code $parent} variable reference in a path expression is resolved relative
     * to that prefix: {@code $parent.price} → {@code $.items[*].price}.
     *
     * @param parentPrefix element-context prefix for {@code $parent} resolution;
     *                     pass {@code ""} (or use the single-arg overload) for non-wildcard
     * @throws IllegalArgumentException if the expression cannot be parsed
     */
    public static Set<String> extract(String expr, String parentPrefix) {
        AstNode ast;
        try {
            ast = Parser.parse(expr);
        } catch (Exception e) {
            throw new IllegalArgumentException("Cannot parse JSONata expression: " + expr, e);
        }
        Set<String> paths = new LinkedHashSet<>();
        walk(ast, "", parentPrefix, paths);
        return Set.copyOf(paths);
    }

    // ── Walker ────────────────────────────────────────────────────────────────
    //
    // Two mutually recursive functions share the work:
    //   resolve(node, ctx) — records everything the node reads on the way (predicates, sort keys,
    //                        arguments) and returns the path its RESULT comes from;
    //   walk(node, ctx)    — resolve, then records the result path itself as read.
    //
    // ctx is the path of the value the node is evaluated against: "" is the document root. A field
    // name inside a predicate, a mapped block or a function argument is relative to that context,
    // so the context is threaded through every construct rather than reset to the root.

    /**
     * The context of a value that has no document path of its own: a literal, a computed value, a
     * variable. Its inputs were recorded, whole, when it was resolved, so fields read out of it add
     * nothing and must not be mistaken for root-level fields.
     */
    private static final String COMPUTED = "\u0000";

    private static void walk(AstNode node, String ctx, String parentPrefix, Set<String> out) {
        if (node == null) return;
        add(resolve(node, ctx, parentPrefix, out), out);
    }

    private static String resolve(AstNode node, String ctx, String parentPrefix, Set<String> out) {
        switch (node) {

            case AstNode.FieldRef fr -> { return join(ctx, fr.name()); }

            case AstNode.PathExpr pe -> { return resolvePath(pe.steps(), ctx, parentPrefix, out); }

            // Bare * means "all fields". At the root there is no path to record.
            case AstNode.WildcardStep ignored -> { return ctx.isEmpty() ? COMPUTED : element(ctx); }

            // ** reaches any depth, so it reads the whole subtree.
            case AstNode.DescendantStep ignored -> { add(ctx, out); return COMPUTED; }

            case AstNode.ParentStep ignored -> { return parentOf(ctx); }

            case AstNode.ContextRef ignored -> { return ctx; }

            // $$ is the document root, whatever the current context is.
            case AstNode.RootRef ignored -> { return ""; }

            // $const.vatRate, $lib.table, a locally bound $x: a value that lives outside the document,
            // or one whose source was recorded where it was bound. Walking on would invent a phantom
            // base field ("$const.monthlyFee" -> "$.monthlyFee") that nothing can ever write.
            // $parent as the head of a path is handled in resolvePath.
            case AstNode.VariableRef ignored -> { return COMPUTED; }

            case AstNode.ArraySubscript as -> {
                // source[N]: which element that is depends on the array itself
                String source = resolve(as.source(), ctx, parentPrefix, out);
                add(source, out);
                walk(as.index(), element(source), parentPrefix, out);
                return source;
            }

            case AstNode.PredicateExpr pe -> {
                String source = resolve(pe.source(), ctx, parentPrefix, out);
                switch (pe.predicate()) {
                    case AstNode.WildcardStep ignored -> { }                  // items[*]
                    case AstNode.NumberLiteral ignored -> {                   // items[0]
                        add(source, out);
                        return source;
                    }
                    // items[type = "x"]: evaluated with each element as its context, so its field
                    // refs are element fields: "$.items[*].type", never a root-level "$.type".
                    default -> walk(pe.predicate(), element(source), parentPrefix, out);
                }
                return element(source);
            }

            case AstNode.ForceArray fa -> { return resolve(fa.source(), ctx, parentPrefix, out); }

            case AstNode.Parenthesized p -> { return resolve(p.inner(), ctx, parentPrefix, out); }

            case AstNode.Block blk -> {
                String last = COMPUTED;
                for (int i = 0; i < blk.expressions().size(); i++) {
                    last = resolve(blk.expressions().get(i), ctx, parentPrefix, out);
                    if (i < blk.expressions().size() - 1) add(last, out);
                }
                return last;
            }

            case AstNode.SortExpr se -> {
                String source = resolve(se.source(), ctx, parentPrefix, out);
                se.keys().forEach(k -> walk(k.key(), element(source), parentPrefix, out));
                return source;
            }

            case AstNode.GroupByExpr gb -> {
                String source = resolve(gb.source(), ctx, parentPrefix, out);
                add(source, out);
                gb.pairs().forEach(p -> {
                    walk(p.key(),   element(source), parentPrefix, out);
                    walk(p.value(), element(source), parentPrefix, out);
                });
                return COMPUTED;
            }

            // A binding step (@$e, #$i) does not move the context, but the bound variable can be
            // read anywhere later, so whatever it is bound to counts as read.
            case AstNode.ContextBinding ignored -> { add(ctx, out); return ctx; }
            case AstNode.PositionBinding ignored -> { add(ctx, out); return ctx; }

            // Operators
            case AstNode.BinaryOp bo -> {
                walk(bo.left(),  ctx, parentPrefix, out);
                walk(bo.right(), ctx, parentPrefix, out);
            }

            case AstNode.UnaryMinus um -> walk(um.operand(), ctx, parentPrefix, out);

            case AstNode.ElvisExpr ev -> {
                walk(ev.left(),  ctx, parentPrefix, out);
                walk(ev.right(), ctx, parentPrefix, out);
            }

            case AstNode.CoalesceExpr co -> {
                walk(co.left(),  ctx, parentPrefix, out);
                walk(co.right(), ctx, parentPrefix, out);
            }

            case AstNode.RangeExpr re -> {
                walk(re.from(), ctx, parentPrefix, out);
                walk(re.to(),   ctx, parentPrefix, out);
            }

            case AstNode.ConditionalExpr ce -> {
                walk(ce.condition(), ctx, parentPrefix, out);
                walk(ce.then(),      ctx, parentPrefix, out);
                walk(ce.otherwise(), ctx, parentPrefix, out);
            }

            // Functions
            case AstNode.FunctionCall fc ->
                fc.args().forEach(arg -> walk(arg, ctx, parentPrefix, out));

            case AstNode.PartialApplication pa ->
                pa.args().forEach(arg -> walk(arg, ctx, parentPrefix, out));

            case AstNode.LambdaCall lc -> {
                walk(lc.lambda().body(), ctx, parentPrefix, out);
                lc.args().forEach(arg -> walk(arg, ctx, parentPrefix, out));
            }

            case AstNode.Lambda lam -> walk(lam.body(), ctx, parentPrefix, out);

            case AstNode.VariableBinding vb -> walk(vb.value(), ctx, parentPrefix, out);

            // Constructors
            case AstNode.ObjectConstructor oc ->
                oc.pairs().forEach(p -> {
                    walk(p.key(),   ctx, parentPrefix, out);
                    walk(p.value(), ctx, parentPrefix, out);
                });

            case AstNode.ArrayConstructor ac ->
                ac.elements().forEach(e -> walk(e, ctx, parentPrefix, out));

            // Chain / transform
            case AstNode.ChainExpr ce ->
                ce.steps().forEach(s -> walk(s, ctx, parentPrefix, out));

            case AstNode.TransformExpr te -> {
                String source = resolve(te.source(), ctx, parentPrefix, out);
                add(source, out);
                walkTransform(te.pattern(), te.update(), te.delete(), source, parentPrefix, out);
            }

            case AstNode.TransformLambda tl ->
                walkTransform(tl.pattern(), tl.update(), tl.delete(), ctx, parentPrefix, out);

            // Leaf nodes — no field dependencies
            case AstNode.NumberLiteral     ignored -> {}
            case AstNode.StringLiteral     ignored -> {}
            case AstNode.BooleanLiteral    ignored -> {}
            case AstNode.NullLiteral       ignored -> {}
            case AstNode.RegexLiteral      ignored -> {}
            case AstNode.PartialPlaceholder ignored -> {}

            // jsonata-jvm-compiler 1.0.7 added this variant, and handling it is not a formality:
            // it is how the compiler stopped crashing in codegen on an expression it cannot
            // translate (e.g. $filter(items) with the function argument missing). Instead of
            // throwing out of compile(), it now parks a DeferredError in the tree that throws when
            // EVALUATED -- which is also where reference JSONata reports a bad builtin signature.
            //
            // It contributes no paths, and that is the safe answer rather than a lossy one: the
            // node can never yield a value, so there is no dependency to miss and no number that
            // could come out stale. Deliberately NOT a `default` arm -- the exhaustive switch is
            // what turned this upstream change into a compile error instead of a silently ignored
            // node, and that is worth keeping for the next new variant.
            case AstNode.DeferredError     ignored -> {}
        }
        return COMPUTED;
    }

    /** {@code |pattern|update,delete|}: the update runs against each value the pattern matched. */
    private static void walkTransform(AstNode pattern, AstNode update, AstNode delete, String ctx,
                                      String parentPrefix, Set<String> out) {
        String matched = resolve(pattern, ctx, parentPrefix, out);
        add(matched, out);
        walk(update, element(matched), parentPrefix, out);
        walk(delete, element(matched), parentPrefix, out);
    }

    // ── Path steps ────────────────────────────────────────────────────────────

    /**
     * Follows the steps of a {@link AstNode.PathExpr}, each evaluated against the result of the one
     * before it. A computed step after the first maps over the elements of that result, so its
     * context gains {@code [*]}: {@code order.items.(qty * price)} reads
     * {@code $.order.items[*].qty}.
     *
     * <p>{@code $parent} at the head resolves to {@code parentPrefix}, so {@code $parent.price} in a
     * derivation at {@code $.items[*].lineTotal} is {@code $.items[*].price}. {@code $parent} on its
     * own records nothing.
     */
    private static String resolvePath(List<AstNode> steps, String ctx, String parentPrefix, Set<String> out) {
        String current = ctx;
        for (int i = 0; i < steps.size(); i++) {
            AstNode step = steps.get(i);
            if (i == 0 && steps.size() > 1 && step instanceof AstNode.VariableRef vr
                    && "parent".equals(vr.name())) {
                current = parentPrefix.isEmpty() ? COMPUTED : parentPrefix;
                continue;
            }
            String next = resolve(step, i > 0 && mapsOverElements(step) ? element(current) : current,
                    parentPrefix, out);
            current = next;
        }
        return current;
    }

    /** Steps written as an expression of their own, as opposed to plain navigation. */
    private static boolean mapsOverElements(AstNode step) {
        return switch (step) {
            case AstNode.FieldRef ignored -> false;
            case AstNode.WildcardStep ignored -> false;
            case AstNode.DescendantStep ignored -> false;
            case AstNode.ParentStep ignored -> false;
            case AstNode.PredicateExpr ignored -> false;
            case AstNode.ArraySubscript ignored -> false;
            case AstNode.ForceArray ignored -> false;
            case AstNode.SortExpr ignored -> false;
            case AstNode.GroupByExpr ignored -> false;
            case AstNode.ContextBinding ignored -> false;
            case AstNode.PositionBinding ignored -> false;
            default -> true;
        };
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static void add(String path, Set<String> out) {
        if (!path.isEmpty() && !COMPUTED.equals(path)) out.add(path);
    }

    /** The path of one element (or field) of the value at {@code path}. */
    private static String element(String path) {
        return path.isEmpty() || COMPUTED.equals(path) || path.endsWith("[*]") ? path : path + "[*]";
    }

    /** What {@code %} refers to: the object that holds the value at {@code path}. */
    private static String parentOf(String path) {
        if (path.isEmpty() || COMPUTED.equals(path)) return COMPUTED;
        String p = path;
        while (p.endsWith("[*]")) p = p.substring(0, p.length() - 3);
        int dot = p.lastIndexOf('.');
        return dot <= 1 ? "" : p.substring(0, dot);
    }

    /** Appends {@code name} to {@code ctx} with a {@code .} separator, adding {@code $.} root for top-level paths. */
    private static String join(String ctx, String name) {
        if (COMPUTED.equals(ctx)) return COMPUTED;
        return ctx.isEmpty() ? "$." + name : ctx + "." + name;
    }
}
