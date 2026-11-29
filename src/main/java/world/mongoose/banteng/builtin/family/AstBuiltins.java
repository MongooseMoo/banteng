package world.mongoose.banteng.builtin.family;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.builtin.ArgType;
import world.mongoose.banteng.builtin.BuiltinCatalog;
import world.mongoose.banteng.builtin.BuiltinRegistrar;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.builtin.BuiltinSpec;
import world.mongoose.banteng.builtin.CallShape;
import world.mongoose.banteng.bytecode.LayoutCompiler;
import world.mongoose.banteng.bytecode.MooCompiler;
import world.mongoose.banteng.syntax.Ast;
import world.mongoose.banteng.syntax.MooParser;
import world.mongoose.banteng.syntax.MooUnparser;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.FloatValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;

/**
 * Syntax trees as MOO values: the Mongoose ToastStunt fork's parse_ast(), verb_ast(),
 * validate_ast() and unparse_ast(), as Barn implements them (barn/builtins/ast.go). A program is
 * a LIST of statement nodes; a node is a MAP holding a "type" string and that type's fields.
 * Trees are written from the program {@link MooParser} builds and turned back into code by
 * verb_code()'s layout.
 */
public final class AstBuiltins {
    private static final Set<ArgType> ANY = Set.of(ArgType.ANY);
    private static final Set<ArgType> LIST = Set.of(ArgType.LIST);

    private AstBuiltins() {
    }

    public static void register(List<BuiltinSpec> entries, BuiltinCatalog catalog) {
        BuiltinRegistrar registrar = new BuiltinRegistrar(entries);
        registrar.builtin("parse_ast", List.of(new CallShape(List.of(LIST), List.of(), Optional.empty())))
                .implementation(call -> parseAst(catalog, (ListValue) call.arguments().getFirst()));
        registrar.builtin("verb_ast", List.of(new CallShape(List.of(ANY, ANY), List.of(), Optional.empty())))
                .implementation(call -> VerbBuiltins.withReadableVerb(
                        call.arguments(), call.world(), call.programmer(),
                        verb -> sourceTree(verb.programSource())));
        registrar.builtin("validate_ast", List.of(new CallShape(List.of(ANY), List.of(), Optional.empty())))
                .implementation(call -> BuiltinResult.value(new IntegerValue(
                        new TreeReader(catalog).program(call.arguments().getFirst()) != null ? 1 : 0)));
        registrar.builtin("unparse_ast", List.of(new CallShape(List.of(LIST), List.of(ANY, ANY), Optional.empty())))
                .implementation(call -> unparseAst(catalog, call.arguments()));
    }

    /**
     * parse_ast(LIST code): E_TYPE unless every line is a string; code that does not compile
     * raises E_INVARG with the first compiler error as the message and all of them, as
     * set_verb_code() returns them, as the value.
     */
    private static BuiltinResult parseAst(BuiltinCatalog catalog, ListValue code) {
        if (code.elements().stream().anyMatch(line -> !(line instanceof StringValue))) {
            return BuiltinResult.error(ErrorValue.E_TYPE);
        }
        String source = code.elements().stream()
                .map(line -> ((StringValue) line).text())
                .collect(Collectors.joining("\n"));
        MooCompiler.CompilationResult compiled =
                new MooCompiler().compileResult(source, name -> catalog.spec(name).isPresent());
        if (!compiled.diagnostics().isEmpty()) {
            return BuiltinResult.raised(
                    ErrorValue.E_INVARG,
                    StringValue.of(compiled.diagnostics().getFirst().display()),
                    new ListValue(compiled.diagnostics().stream()
                            .map(diagnostic -> (MooValue) StringValue.of(diagnostic.display()))
                            .toList()));
        }
        return sourceTree(source);
    }

    /**
     * The tree of compiled or stored source. Every program the compiler accepts has a tree, so
     * Barn's E_INVARG for Barn-only spellings (labelled for loops) has no case here.
     */
    private static BuiltinResult sourceTree(String source) {
        Ast.Program program = MooParser.parse(source);
        return BuiltinResult.value(new TreeWriter(program).block(program.statements()));
    }

    /**
     * unparse_ast(LIST ast [, fully-paren [, indent]]): the code for a tree, laid out as
     * verb_code() lays out code. A malformed tree raises E_INVARG with a message saying where,
     * and 0 as the value.
     */
    private static BuiltinResult unparseAst(BuiltinCatalog catalog, List<MooValue> arguments) {
        TreeReader reader = new TreeReader(catalog);
        Ast.Program program = reader.program(arguments.getFirst());
        if (program == null) {
            return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of(reader.message()), new IntegerValue(0));
        }
        if (program.statements().isEmpty()) {
            return BuiltinResult.value(new ListValue(List.of()));
        }
        return BuiltinResult.value(VerbBuiltins.codeLines(
                program,
                arguments.size() >= 2 && arguments.get(1).isTruthy(),
                arguments.size() < 3 || arguments.get(2).isTruthy()));
    }

    /** One node map, written in Toast's sorted key order. */
    private static final class Node {
        private final MapValue.Builder fields = new MapValue.Builder();

        private Node(@Nullable String type) {
            if (type != null) {
                fields.add(StringValue.of("type"), StringValue.of(type));
            }
        }

        private Node put(String key, MooValue value) {
            fields.add(StringValue.of(key), value);
            return this;
        }

        private MapValue build() {
            return fields.build();
        }
    }

    private static Node node(String type) {
        return new Node(type);
    }

    private static MapValue literalNode(MooValue value) {
        return node("literal").put("value", value).build();
    }

    // ---- program to tree ----------------------------------------------------

    /** Turns a parsed program into its tree (barn/builtins/ast.go astWriter). */
    private static final class TreeWriter {
        /** Lower-case variable name to the program's spelling (first spelling, builtin spellings). */
        private final Map<String, String> spelling = new HashMap<>();

        private TreeWriter(Ast.Program program) {
            LayoutCompiler.Variables variables = LayoutCompiler.variables(program);
            for (int index = 0; index < variables.spellings().size(); index++) {
                spelling.putIfAbsent(variables.names().get(index), variables.spellings().get(index));
            }
        }

        private StringValue name(String name) {
            return StringValue.of(spelling.getOrDefault(name.toLowerCase(Locale.ROOT), name));
        }

        private ListValue block(List<Ast.Statement> statements) {
            List<MooValue> nodes = new ArrayList<>(statements.size());
            for (Ast.Statement statement : statements) {
                nodes.add(statement(statement));
            }
            return new ListValue(nodes);
        }

        private MooValue statement(Ast.Statement statement) {
            return switch (statement) {
                case Ast.ExpressionStatement expression ->
                        node("expr").put("expr", expression(expression.expression())).build();
                case Ast.Return returned -> {
                    Node node = node("return");
                    returned.value().ifPresent(value -> node.put("value", expression(value)));
                    yield node.build();
                }
                case Ast.If conditional -> {
                    List<MooValue> arms = new ArrayList<>();
                    arms.add(arm(conditional.condition(), conditional.body()));
                    for (Ast.ElseIf elseIf : conditional.elseIfs()) {
                        arms.add(arm(elseIf.condition(), elseIf.body()));
                    }
                    Node node = node("if").put("arms", new ListValue(arms));
                    if (!conditional.elseBody().isEmpty()) {
                        node.put("else", block(conditional.elseBody()));
                    }
                    yield node.build();
                }
                case Ast.For loop when loop.rangeEnd().isPresent() -> node("for_range")
                        .put("var", name(loop.variable()))
                        .put("from", expression(loop.iterable()))
                        .put("to", expression(loop.rangeEnd().orElseThrow()))
                        .put("body", block(loop.body()))
                        .build();
                case Ast.For loop -> {
                    Node node = node("for")
                            .put("var", name(loop.variable()))
                            .put("expr", expression(loop.iterable()))
                            .put("body", block(loop.body()));
                    loop.indexVariable().ifPresent(index -> node.put("index", name(index)));
                    yield node.build();
                }
                case Ast.While loop -> {
                    Node node = node("while")
                            .put("condition", expression(loop.condition()))
                            .put("body", block(loop.body()));
                    loop.loopVariable().ifPresent(label -> node.put("name", name(label)));
                    yield node.build();
                }
                case Ast.Fork fork -> {
                    Node node = node("fork")
                            .put("delay", expression(fork.delay()))
                            .put("body", block(fork.body()));
                    fork.taskIdVariable().ifPresent(variable -> node.put("var", name(variable)));
                    yield node.build();
                }
                case Ast.Try guarded when guarded.finallyClause().isPresent() -> node("try_finally")
                        .put("body", block(guarded.body()))
                        .put("finally", block(guarded.finallyClause().orElseThrow().body()))
                        .build();
                case Ast.Try guarded -> {
                    List<MooValue> excepts = new ArrayList<>();
                    for (Ast.ExceptClause clause : guarded.exceptClauses()) {
                        Node handler = new Node(null).put("body", block(clause.body()));
                        clause.variable().ifPresent(variable -> handler.put("var", name(variable)));
                        if (clause.errors() instanceof Ast.ErrorList codes) {
                            handler.put("codes", arguments(codes.expressions()));
                        }
                        excepts.add(handler.build());
                    }
                    yield node("try_except")
                            .put("body", block(guarded.body()))
                            .put("excepts", new ListValue(excepts))
                            .build();
                }
                case Ast.Break broken -> {
                    Node node = node("break");
                    broken.loopVariable().ifPresent(label -> node.put("name", name(label)));
                    yield node.build();
                }
                case Ast.Continue continued -> {
                    Node node = node("continue");
                    continued.loopVariable().ifPresent(label -> node.put("name", name(label)));
                    yield node.build();
                }
            };
        }

        private MooValue arm(Ast.Expression condition, List<Ast.Statement> body) {
            return new Node(null).put("condition", expression(condition)).put("body", block(body)).build();
        }

        private ListValue arguments(List<Ast.Expression> expressions) {
            List<MooValue> items = new ArrayList<>(expressions.size());
            for (Ast.Expression expression : expressions) {
                items.add(expression(expression));
            }
            return new ListValue(items);
        }

        private MooValue expression(Ast.Expression expression) {
            return switch (expression) {
                case Ast.IntegerLiteral integer -> literalNode(new IntegerValue(integer.value()));
                case Ast.FloatLiteral floating -> literalNode(new FloatValue(floating.value()));
                case Ast.StringLiteral string -> literalNode(StringValue.of(string.value()));
                case Ast.ObjectLiteral object -> literalNode(new ObjectValue(object.value()));
                case Ast.ErrorLiteral error -> literalNode(ErrorValue.valueOf(error.name()));
                case Ast.Identifier identifier -> node("variable").put("name", name(identifier.name())).build();
                case Ast.Unary unary -> node("unary")
                        .put("op", StringValue.of(MooUnparser.operatorSpelling(unary.operator())))
                        .put("expr", expression(unary.operand()))
                        .build();
                case Ast.Binary binary -> node("binary")
                        .put("op", StringValue.of(MooUnparser.operatorSpelling(binary.operator())))
                        .put("lhs", expression(binary.left()))
                        .put("rhs", expression(binary.right()))
                        .build();
                case Ast.Ternary ternary -> node("conditional")
                        .put("condition", expression(ternary.condition()))
                        .put("consequent", expression(ternary.trueExpression()))
                        .put("alternate", expression(ternary.falseExpression()))
                        .build();
                case Ast.FirstIndex ignored -> node("first").build();
                case Ast.LastIndex ignored -> node("last").build();
                case Ast.IndexAccess index -> node("index")
                        .put("base", expression(index.collection()))
                        .put("index", expression(index.index()))
                        .build();
                case Ast.RangeAccess range -> node("range")
                        .put("base", expression(range.collection()))
                        .put("from", expression(range.start()))
                        .put("to", expression(range.end()))
                        .build();
                case Ast.PropertyAccess property -> node("prop")
                        .put("object", expression(property.object()))
                        .put("property", expression(property.property()))
                        .build();
                case Ast.VerbCall call -> node("verb_call")
                        .put("object", expression(call.object()))
                        .put("verb", expression(call.name()))
                        .put("args", arguments(call.arguments()))
                        .build();
                case Ast.Call call -> node("call")
                        .put("function", StringValue.of(call.name().toLowerCase(Locale.ROOT)))
                        .put("args", arguments(call.arguments()))
                        .build();
                case Ast.Splice splice -> node("splice").put("expr", expression(splice.value())).build();
                case Ast.Catch caught -> {
                    Node node = node("catch").put("expr", expression(caught.guarded()));
                    if (caught.errors() instanceof Ast.ErrorList codes) {
                        node.put("codes", arguments(codes.expressions()));
                    }
                    caught.fallback().ifPresent(value -> node.put("default", expression(value)));
                    yield node.build();
                }
                case Ast.Assignment assignment -> node("assign")
                        .put("target", target(assignment.target()))
                        .put("value", expression(assignment.value()))
                        .build();
                case Ast.ListLiteral list -> node("list").put("items", arguments(list.elements())).build();
                case Ast.MapLiteral map -> {
                    List<MooValue> entries = new ArrayList<>(map.entries().size());
                    for (Ast.MapEntry entry : map.entries()) {
                        entries.add(new Node(null)
                                .put("key", expression(entry.key()))
                                .put("value", expression(entry.value()))
                                .build());
                    }
                    yield node("map").put("entries", new ListValue(entries)).build();
                }
                // The compiler rejects a scatter element outside an assignment target.
                case Ast.ScatterElement element ->
                        throw new IllegalStateException("scatter element " + element.name() + " outside a scatter target");
            };
        }

        private MooValue target(Ast.AssignmentTarget target) {
            return switch (target) {
                case Ast.VariableTarget variable -> node("variable").put("name", name(variable.name())).build();
                case Ast.PropertyTarget property -> node("prop")
                        .put("object", expression(property.object()))
                        .put("property", expression(property.property()))
                        .build();
                case Ast.IndexTarget index -> node("index")
                        .put("base", expression(index.collection()))
                        .put("index", expression(index.index()))
                        .build();
                case Ast.RangeTarget range -> node("range")
                        .put("base", expression(range.collection()))
                        .put("from", expression(range.start()))
                        .put("to", expression(range.end()))
                        .build();
                case Ast.ScatterTarget scatter -> {
                    List<MooValue> items = new ArrayList<>(scatter.elements().size());
                    for (Ast.ScatterElement element : scatter.elements()) {
                        String kind = element.rest() ? "rest" : element.optional() ? "optional" : "required";
                        Node item = new Node(null).put("kind", StringValue.of(kind)).put("var", name(element.name()));
                        if (element.optional()) {
                            element.defaultValue().ifPresent(value -> item.put("default", expression(value)));
                        }
                        items.add(item.build());
                    }
                    yield node("scatter").put("items", new ListValue(items)).build();
                }
            };
        }
    }

    // ---- tree to program ----------------------------------------------------

    /**
     * Turns a tree into a program, checking that it has a shape the parser could have produced.
     * Its checks, their order and its messages are the fork's (src/ast_map.cc build_*), as Barn
     * ports them (barn/builtins/ast.go astBuilder). A failed check records what is wrong and
     * returns null; callers add their position on the way out, so the path reads outermost first.
     */
    private static final class TreeReader {
        /** How deeply a tree from MOO code may nest (fork AST_MAX_DEPTH). */
        private static final int MAX_DEPTH = 1000;

        private final BuiltinCatalog catalog;
        /** Lower-case variable name to its first spelling, seeded with the builtin variables. */
        private final Map<String, String> spelling = new HashMap<>();
        private final List<String> path = new ArrayList<>();
        private int depth;
        private String failure = "";

        private TreeReader(BuiltinCatalog catalog) {
            this.catalog = catalog;
            LayoutCompiler.Variables builtins = LayoutCompiler.variables(new Ast.Program(List.of()));
            for (int index = 0; index < builtins.spellings().size(); index++) {
                spelling.put(builtins.names().get(index), builtins.spellings().get(index));
            }
        }

        /** Records the problem, cut to the fork's 199-byte message buffer. */
        private void fail(String message) {
            failure = message.length() > 199 ? message.substring(0, 199) : message;
        }

        private void atKey(String key) {
            path.add("." + key);
        }

        private void atIndex(int index) {
            path.add("[" + index + "]");
        }

        /** unparse_ast()'s E_INVARG message. */
        private String message() {
            StringBuilder where = new StringBuilder();
            for (int index = path.size() - 1; index >= 0; index--) {
                where.append(path.get(index));
            }
            String location = where.length() > 200 ? where.substring(0, 200) + "..." : where.toString();
            return "Invalid AST" + (location.isEmpty() ? "" : " at " + location) + ": " + failure;
        }

        /** Looks a field up with the exact letter case of its key. */
        private static @Nullable MooValue find(MooValue node, String key) {
            return ((MapValue) node).get(StringValue.of(key), true).orElse(null);
        }

        private @Nullable MooValue findRequired(MooValue node, String key) {
            MooValue value = find(node, key);
            if (value == null) {
                fail("missing \"" + key + "\"");
            }
            return value;
        }

        private boolean checkType(MooValue value, MooValue.Type type) {
            if (value.type() == type) {
                return true;
            }
            fail("expected " + type.toastName() + ", found " + value.type().toastName());
            return false;
        }

        /** The "type" of a node, or null if value is not a node. */
        private @Nullable String nodeType(MooValue value) {
            if (!checkType(value, MooValue.Type.MAP)) {
                return null;
            }
            if (!(find(value, "type") instanceof StringValue type)) {
                fail("missing \"type\"");
                return null;
            }
            return type.text();
        }

        private static boolean isNode(MooValue value, String type) {
            return value instanceof MapValue
                    && find(value, "type") instanceof StringValue found
                    && found.text().equals(type);
        }

        private Ast.@Nullable Expression expressionField(MooValue node, String key) {
            MooValue value = findRequired(node, key);
            if (value == null) {
                return null;
            }
            Ast.Expression expression = expression(value);
            if (expression == null) {
                atKey(key);
            }
            return expression;
        }

        /** An optional field that was well formed: its value, or empty when it was left out. */
        private record Field<T>(Optional<T> value) {}

        /** Empty when the field is absent; null when it is present and malformed. */
        private @Nullable Field<Ast.Expression> optionalExpressionField(MooValue node, String key) {
            MooValue value = find(node, key);
            if (value == null) {
                return new Field<>(Optional.empty());
            }
            Ast.Expression expression = expression(value);
            if (expression == null) {
                atKey(key);
                return null;
            }
            return new Field<>(Optional.of(expression));
        }

        /** Empty when an optional name is absent; null when the name is missing or malformed. */
        private @Nullable Field<String> nameField(MooValue node, String key, boolean optional) {
            MooValue value = find(node, key);
            if (value == null) {
                if (!optional) {
                    fail("missing \"" + key + "\"");
                    return null;
                }
                return new Field<>(Optional.empty());
            }
            if (!(value instanceof StringValue name) || !MooParser.isIdentifier(name.text())) {
                fail("expected a variable name");
                atKey(key);
                return null;
            }
            return new Field<>(Optional.of(
                    spelling.computeIfAbsent(name.text().toLowerCase(Locale.ROOT), ignored -> name.text())));
        }

        private @Nullable ListValue listField(MooValue node, String key) {
            MooValue list = findRequired(node, key);
            if (list == null) {
                return null;
            }
            if (!checkType(list, MooValue.Type.LIST)) {
                atKey(key);
                return null;
            }
            return (ListValue) list;
        }

        private @Nullable List<Ast.Expression> arguments(ListValue list) {
            List<Ast.Expression> arguments = new ArrayList<>(list.size());
            for (int index = 1; index <= list.size(); index++) {
                MooValue item = list.elements().get(index - 1);
                Ast.Expression expression;
                if (isNode(item, "splice")) {
                    Ast.Expression inner = expressionField(item, "expr");
                    expression = inner == null ? null : new Ast.Splice(inner);
                } else {
                    expression = expression(item);
                }
                if (expression == null) {
                    atIndex(index);
                    return null;
                }
                arguments.add(expression);
            }
            return arguments;
        }

        private @Nullable List<Ast.Expression> argumentsField(MooValue node, String key) {
            ListValue list = listField(node, key);
            if (list == null) {
                return null;
            }
            List<Ast.Expression> arguments = arguments(list);
            if (arguments == null) {
                atKey(key);
            }
            return arguments;
        }

        /** ANY for an absent "codes"; null when it is malformed. */
        private Ast.@Nullable ErrorSelector codesField(MooValue node) {
            MooValue list = find(node, "codes");
            if (list == null) {
                return new Ast.AnyErrors();
            }
            List<Ast.Expression> codes = null;
            boolean ok = checkType(list, MooValue.Type.LIST);
            if (ok && ((ListValue) list).size() == 0) {
                fail("must not be empty; leave it out to catch ANY");
                ok = false;
            }
            if (ok) {
                codes = arguments((ListValue) list);
            }
            if (codes == null) {
                atKey("codes");
                return null;
            }
            return new Ast.ErrorList(codes);
        }

        private @Nullable List<Ast.Statement> bodyField(MooValue node, String key, boolean optional) {
            if (optional && find(node, key) == null) {
                return List.of();
            }
            ListValue list = listField(node, key);
            if (list == null) {
                return null;
            }
            List<Ast.Statement> statements = statements(list);
            if (statements == null) {
                atKey(key);
            }
            return statements;
        }

        private Ast.@Nullable Expression literal(MooValue node) {
            MooValue value = findRequired(node, "value");
            if (value == null) {
                return null;
            }
            // A negative number is the folded literal the parser makes of minus and a number.
            return switch (value) {
                case StringValue string -> new Ast.StringLiteral(string.text());
                case IntegerValue integer -> new Ast.IntegerLiteral(integer.value());
                case FloatValue floating -> new Ast.FloatLiteral(floating.value());
                case ObjectValue object -> new Ast.ObjectLiteral(object.value());
                case ErrorValue error -> new Ast.ErrorLiteral(error.name());
                default -> {
                    fail("a value of type " + value.type().toastName() + " cannot be written as a literal");
                    atKey("value");
                    yield null;
                }
            };
        }

        private Ast.@Nullable Expression operator(MooValue node, int arity) {
            MooValue op = findRequired(node, "op");
            if (op == null) {
                return null;
            }
            String spelling = op instanceof StringValue string ? string.text() : null;
            if (arity == 1) {
                Ast.UnaryOperator unary = null;
                for (Ast.UnaryOperator candidate : Ast.UnaryOperator.values()) {
                    if (MooUnparser.operatorSpelling(candidate).equals(spelling)) {
                        unary = candidate;
                    }
                }
                if (unary == null) {
                    fail("not a unary operator");
                    atKey("op");
                    return null;
                }
                Ast.Expression operand = expressionField(node, "expr");
                return operand == null ? null : new Ast.Unary(unary, operand);
            }
            Ast.BinaryOperator binary = null;
            for (Ast.BinaryOperator candidate : Ast.BinaryOperator.values()) {
                if (MooUnparser.operatorSpelling(candidate).equals(spelling)) {
                    binary = candidate;
                }
            }
            if (binary == null) {
                fail("not a binary operator");
                atKey("op");
                return null;
            }
            Ast.Expression left = expressionField(node, "lhs");
            if (left == null) {
                return null;
            }
            Ast.Expression right = expressionField(node, "rhs");
            return right == null ? null : new Ast.Binary(left, binary, right);
        }

        private Ast.@Nullable Expression property(MooValue node) {
            Ast.Expression object = expressionField(node, "object");
            if (object == null) {
                return null;
            }
            Ast.Expression property = expressionField(node, "property");
            return property == null ? null : new Ast.PropertyAccess(object, property);
        }

        private Ast.@Nullable Expression verbCall(MooValue node) {
            Ast.Expression object = expressionField(node, "object");
            if (object == null) {
                return null;
            }
            Ast.Expression verb = expressionField(node, "verb");
            if (verb == null) {
                return null;
            }
            List<Ast.Expression> arguments = argumentsField(node, "args");
            return arguments == null ? null : new Ast.VerbCall(object, verb, arguments);
        }

        private Ast.@Nullable Expression index(MooValue node) {
            Ast.Expression base = expressionField(node, "base");
            if (base == null) {
                return null;
            }
            Ast.Expression index = expressionField(node, "index");
            return index == null ? null : new Ast.IndexAccess(base, index);
        }

        private Ast.@Nullable Expression range(MooValue node) {
            Ast.Expression base = expressionField(node, "base");
            if (base == null) {
                return null;
            }
            Ast.Expression from = expressionField(node, "from");
            if (from == null) {
                return null;
            }
            Ast.Expression to = expressionField(node, "to");
            return to == null ? null : new Ast.RangeAccess(base, from, to);
        }

        private Ast.@Nullable ScatterElement scatterItem(MooValue item) {
            if (!checkType(item, MooValue.Type.MAP)) {
                return null;
            }
            MooValue kind = findRequired(item, "kind");
            if (kind == null) {
                return null;
            }
            String kindName = kind instanceof StringValue string ? string.text() : "";
            if (!kindName.equals("required") && !kindName.equals("optional") && !kindName.equals("rest")) {
                fail("expected \"required\", \"optional\" or \"rest\"");
                atKey("kind");
                return null;
            }
            Field<String> name = nameField(item, "var", false);
            if (name == null) {
                return null;
            }
            Field<Ast.Expression> value = optionalExpressionField(item, "default");
            if (value == null) {
                return null;
            }
            if (value.value().isPresent() && !kindName.equals("optional")) {
                fail("only an optional target can have a default");
                return null;
            }
            return new Ast.ScatterElement(
                    name.value().orElseThrow(), kindName.equals("rest"), kindName.equals("optional"), value.value());
        }

        private Ast.@Nullable ScatterTarget scatter(MooValue node) {
            ListValue items = listField(node, "items");
            if (items == null) {
                return null;
            }
            List<Ast.ScatterElement> elements = new ArrayList<>(items.size());
            for (int index = 1; index <= items.size(); index++) {
                Ast.ScatterElement element = scatterItem(items.elements().get(index - 1));
                if (element == null) {
                    atIndex(index);
                    atKey("items");
                    return null;
                }
                elements.add(element);
            }
            return new Ast.ScatterTarget(elements);
        }

        /**
         * The parser's test of an assignment's left side (a variable, a property, or an index or
         * range of one of those, fork assignable()), made into the target it denotes.
         */
        private static Ast.@Nullable AssignmentTarget assignTarget(Ast.Expression expression) {
            return switch (expression) {
                case Ast.RangeAccess range when isCollection(range.collection()) ->
                        new Ast.RangeTarget(range.collection(), range.start(), range.end());
                case Ast.Identifier identifier -> new Ast.VariableTarget(identifier.name());
                case Ast.PropertyAccess property -> new Ast.PropertyTarget(property.object(), property.property());
                case Ast.IndexAccess index when isCollection(index.collection()) ->
                        new Ast.IndexTarget(index.collection(), index.index());
                default -> null;
            };
        }

        private static boolean isCollection(Ast.Expression expression) {
            return expression instanceof Ast.Identifier
                    || expression instanceof Ast.PropertyAccess
                    || (expression instanceof Ast.IndexAccess index && isCollection(index.collection()));
        }

        private Ast.@Nullable Expression assign(MooValue node) {
            MooValue targetNode = findRequired(node, "target");
            if (targetNode == null) {
                return null;
            }
            Ast.AssignmentTarget target = null;
            if (isNode(targetNode, "scatter")) {
                target = scatter(targetNode);
            } else {
                Ast.Expression expression = expression(targetNode);
                if (expression != null) {
                    target = assignTarget(expression);
                    if (target == null) {
                        fail("cannot be assigned to");
                    }
                }
            }
            if (target == null) {
                atKey("target");
                return null;
            }
            Ast.Expression value = expressionField(node, "value");
            return value == null ? null : new Ast.Assignment(target, value);
        }

        private Ast.@Nullable Expression call(MooValue node) {
            MooValue name = findRequired(node, "function");
            if (name == null) {
                return null;
            }
            String function = name instanceof StringValue string ? string.text().toLowerCase(Locale.ROOT) : "";
            if (catalog.spec(function).isEmpty()) {
                fail("not a built-in function");
                atKey("function");
                return null;
            }
            List<Ast.Expression> arguments = argumentsField(node, "args");
            return arguments == null ? null : new Ast.Call(function, arguments);
        }

        private Ast.@Nullable Expression list(MooValue node) {
            List<Ast.Expression> items = argumentsField(node, "items");
            return items == null ? null : new Ast.ListLiteral(items);
        }

        private Ast.@Nullable Expression map(MooValue node) {
            ListValue entries = listField(node, "entries");
            if (entries == null) {
                return null;
            }
            List<Ast.MapEntry> pairs = new ArrayList<>(entries.size());
            for (int index = 1; index <= entries.size(); index++) {
                MooValue entry = entries.elements().get(index - 1);
                Ast.Expression key = null;
                Ast.Expression value = null;
                if (checkType(entry, MooValue.Type.MAP)) {
                    key = expressionField(entry, "key");
                    if (key != null) {
                        value = expressionField(entry, "value");
                    }
                }
                if (key == null || value == null) {
                    atIndex(index);
                    atKey("entries");
                    return null;
                }
                pairs.add(new Ast.MapEntry(key, value));
            }
            return new Ast.MapLiteral(pairs);
        }

        private Ast.@Nullable Expression conditional(MooValue node) {
            Ast.Expression condition = expressionField(node, "condition");
            if (condition == null) {
                return null;
            }
            Ast.Expression consequent = expressionField(node, "consequent");
            if (consequent == null) {
                return null;
            }
            Ast.Expression alternate = expressionField(node, "alternate");
            return alternate == null ? null : new Ast.Ternary(condition, consequent, alternate);
        }

        private Ast.@Nullable Expression caught(MooValue node) {
            Ast.Expression inner = expressionField(node, "expr");
            if (inner == null) {
                return null;
            }
            Ast.ErrorSelector codes = codesField(node);
            if (codes == null) {
                return null;
            }
            Field<Ast.Expression> value = optionalExpressionField(node, "default");
            return value == null ? null : new Ast.Catch(inner, codes, value.value());
        }

        private Ast.@Nullable Expression expression(MooValue value) {
            String nodeType = nodeType(value);
            if (nodeType == null) {
                return null;
            }
            Ast.Expression expression = null;
            if (++depth > MAX_DEPTH) {
                fail("nested more than " + MAX_DEPTH + " levels deep");
            } else {
                switch (nodeType) {
                    case "literal" -> expression = literal(value);
                    case "variable" -> {
                        Field<String> name = nameField(value, "name", false);
                        if (name != null) {
                            expression = new Ast.Identifier(name.value().orElseThrow());
                        }
                    }
                    case "binary" -> expression = operator(value, 2);
                    case "unary" -> expression = operator(value, 1);
                    case "prop" -> expression = property(value);
                    case "verb_call" -> expression = verbCall(value);
                    case "index" -> expression = index(value);
                    case "range" -> expression = range(value);
                    case "assign" -> expression = assign(value);
                    case "call" -> expression = call(value);
                    case "list" -> expression = list(value);
                    case "map" -> expression = map(value);
                    case "conditional" -> expression = conditional(value);
                    case "catch" -> expression = caught(value);
                    case "first" -> expression = new Ast.FirstIndex();
                    case "last" -> expression = new Ast.LastIndex();
                    case "scatter" -> fail("a scatter can only be the target of an assignment");
                    case "splice" -> fail("a splice can only appear in an argument list or a list");
                    default -> fail("\"" + nodeType + "\" is not an expression");
                }
            }
            depth--;
            return expression;
        }

        private Ast.@Nullable Statement ifStatement(MooValue node) {
            ListValue arms = listField(node, "arms");
            if (arms == null) {
                return null;
            }
            if (arms.size() == 0) {
                fail("must not be empty");
                atKey("arms");
                return null;
            }
            List<Ast.ElseIf> chain = new ArrayList<>(arms.size());
            for (int index = 1; index <= arms.size(); index++) {
                MooValue arm = arms.elements().get(index - 1);
                Ast.Expression condition = null;
                List<Ast.Statement> body = null;
                if (checkType(arm, MooValue.Type.MAP)) {
                    condition = expressionField(arm, "condition");
                    if (condition != null) {
                        body = bodyField(arm, "body", false);
                    }
                }
                if (condition == null || body == null) {
                    atIndex(index);
                    atKey("arms");
                    return null;
                }
                chain.add(new Ast.ElseIf(condition, body));
            }
            List<Ast.Statement> otherwise = bodyField(node, "else", true);
            if (otherwise == null) {
                return null;
            }
            Ast.ElseIf first = chain.getFirst();
            return new Ast.If(first.condition(), first.body(), chain.subList(1, chain.size()), otherwise);
        }

        private Ast.@Nullable Statement forStatement(MooValue node) {
            Field<String> variable = nameField(node, "var", false);
            if (variable == null) {
                return null;
            }
            Field<String> index = nameField(node, "index", true);
            if (index == null) {
                return null;
            }
            Ast.Expression collection = expressionField(node, "expr");
            if (collection == null) {
                return null;
            }
            List<Ast.Statement> body = bodyField(node, "body", false);
            return body == null ? null
                    : new Ast.For(variable.value().orElseThrow(), index.value(), collection, Optional.empty(), body);
        }

        private Ast.@Nullable Statement forRangeStatement(MooValue node) {
            Field<String> variable = nameField(node, "var", false);
            if (variable == null) {
                return null;
            }
            Ast.Expression from = expressionField(node, "from");
            if (from == null) {
                return null;
            }
            Ast.Expression to = expressionField(node, "to");
            if (to == null) {
                return null;
            }
            List<Ast.Statement> body = bodyField(node, "body", false);
            return body == null ? null
                    : new Ast.For(variable.value().orElseThrow(), Optional.empty(), from, Optional.of(to), body);
        }

        private Ast.@Nullable Statement whileStatement(MooValue node) {
            Field<String> label = nameField(node, "name", true);
            if (label == null) {
                return null;
            }
            Ast.Expression condition = expressionField(node, "condition");
            if (condition == null) {
                return null;
            }
            List<Ast.Statement> body = bodyField(node, "body", false);
            return body == null ? null : new Ast.While(label.value(), condition, body);
        }

        private Ast.@Nullable Statement forkStatement(MooValue node) {
            Field<String> variable = nameField(node, "var", true);
            if (variable == null) {
                return null;
            }
            Ast.Expression delay = expressionField(node, "delay");
            if (delay == null) {
                return null;
            }
            List<Ast.Statement> body = bodyField(node, "body", false);
            return body == null ? null : new Ast.Fork(variable.value(), delay, body);
        }

        private Ast.@Nullable Statement tryExceptStatement(MooValue node) {
            List<Ast.Statement> body = bodyField(node, "body", false);
            if (body == null) {
                return null;
            }
            ListValue excepts = listField(node, "excepts");
            if (excepts == null) {
                return null;
            }
            if (excepts.size() == 0) {
                fail("must not be empty");
                atKey("excepts");
                return null;
            }
            List<Ast.ExceptClause> clauses = new ArrayList<>(excepts.size());
            for (int index = 1; index <= excepts.size(); index++) {
                MooValue except = excepts.elements().get(index - 1);
                Field<String> variable = null;
                Ast.ErrorSelector codes = null;
                List<Ast.Statement> handler = null;
                if (checkType(except, MooValue.Type.MAP)) {
                    variable = nameField(except, "var", true);
                    if (variable != null) {
                        codes = codesField(except);
                    }
                    if (codes != null) {
                        handler = bodyField(except, "body", false);
                    }
                }
                if (variable == null || codes == null || handler == null) {
                    atIndex(index);
                    atKey("excepts");
                    return null;
                }
                clauses.add(new Ast.ExceptClause(variable.value(), codes, handler));
            }
            return new Ast.Try(body, clauses, Optional.empty());
        }

        private Ast.@Nullable Statement tryFinallyStatement(MooValue node) {
            List<Ast.Statement> body = bodyField(node, "body", false);
            if (body == null) {
                return null;
            }
            List<Ast.Statement> handler = bodyField(node, "finally", false);
            return handler == null ? null
                    : new Ast.Try(body, List.of(), Optional.of(new Ast.FinallyClause(handler)));
        }

        private Ast.@Nullable Statement statement(MooValue value) {
            String nodeType = nodeType(value);
            if (nodeType == null) {
                return null;
            }
            Ast.Statement statement = null;
            if (++depth > MAX_DEPTH) {
                fail("nested more than " + MAX_DEPTH + " levels deep");
            } else {
                switch (nodeType) {
                    case "if" -> statement = ifStatement(value);
                    case "for" -> statement = forStatement(value);
                    case "for_range" -> statement = forRangeStatement(value);
                    case "while" -> statement = whileStatement(value);
                    case "fork" -> statement = forkStatement(value);
                    case "expr" -> {
                        Ast.Expression expression = expressionField(value, "expr");
                        if (expression != null) {
                            statement = new Ast.ExpressionStatement(expression);
                        }
                    }
                    case "return" -> {
                        Field<Ast.Expression> result = optionalExpressionField(value, "value");
                        if (result != null) {
                            statement = new Ast.Return(result.value());
                        }
                    }
                    case "try_except" -> statement = tryExceptStatement(value);
                    case "try_finally" -> statement = tryFinallyStatement(value);
                    case "break", "continue" -> {
                        Field<String> label = nameField(value, "name", true);
                        if (label != null) {
                            statement = nodeType.equals("break")
                                    ? new Ast.Break(label.value()) : new Ast.Continue(label.value());
                        }
                    }
                    default -> fail("\"" + nodeType + "\" is not a statement");
                }
            }
            depth--;
            return statement;
        }

        private @Nullable List<Ast.Statement> statements(ListValue list) {
            List<Ast.Statement> statements = new ArrayList<>(list.size());
            for (int index = 1; index <= list.size(); index++) {
                Ast.Statement statement = statement(list.elements().get(index - 1));
                if (statement == null) {
                    atIndex(index);
                    return null;
                }
                statements.add(statement);
            }
            return statements;
        }

        /** The program of a tree, or null with the failure recorded. */
        private Ast.@Nullable Program program(MooValue tree) {
            if (!checkType(tree, MooValue.Type.LIST)) {
                return null;
            }
            List<Ast.Statement> statements = statements((ListValue) tree);
            return statements == null ? null : new Ast.Program(statements);
        }
    }
}
