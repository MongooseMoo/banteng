package world.mongoose.banteng.vm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import world.mongoose.banteng.bytecode.MooCompiler;
import world.mongoose.banteng.syntax.MooParser;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;

/**
 * parse_ast(), validate_ast() and unparse_ast() run as MOO code. Programs and expected values are
 * Barn's tests/mongoose-conformance/builtins/{parse_ast,validate_ast,unparse_ast}.yaml, whose
 * expectations Barn took from the Mongoose ToastStunt fork build.
 */
final class AstBuiltinsVmTest {
  private static MooValue run(String source) {
    VmState state =
        new VmState(
            new TaskOrigin(Map.of(), 0, new ObjectValue(-1), "", "", true),
            new TaskBudget(10_000_000, 60, 50));
    new PureVmFixture().execute(new MooCompiler().compile(MooParser.parse(source)), state);
    assertEquals(VmState.Outcome.RETURNED, state.outcome(), source);
    return state.returnValue().orElseThrow();
  }

  /**
   * Runs source on a thread with an 8 MiB stack. A tree nested to the fork's 1000-level limit is
   * read and rendered recursively; Gradle's test worker thread overflows below that depth, and a
   * 1 MiB thread (the Linux JVM default for VM worker threads) is not reliably enough either.
   */
  private static MooValue runOnLargeStack(String source) throws InterruptedException {
    MooValue[] result = new MooValue[1];
    Thread thread = new Thread(null, () -> result[0] = run(source), "ast-deep-tree", 8L << 20);
    thread.start();
    thread.join();
    return java.util.Objects.requireNonNull(result[0], "deep-tree run failed; see thread output");
  }

  /** Runs {@code return toliteral(<expression>);} and returns the literal text. */
  private static String literal(String expression) {
    return ((StringValue) run("return toliteral(" + expression + ");")).text();
  }

  private static String moo(String text) {
    return StringValue.of(text).toLiteral();
  }

  private static void assertTree(String expected, String... lines) {
    List<String> quoted = new ArrayList<>();
    for (String line : lines) {
      quoted.add(moo(line));
    }
    assertEquals(expected, literal("parse_ast({" + String.join(", ", quoted) + "})"));
  }

  @Test
  void parseAstWritesTheForkTree() {
    assertTree("{}");
    assertTree(
        "{[\"type\" -> \"return\", \"value\" -> [\"items\" -> {[\"type\" -> \"literal\", \"value\" -> 1], [\"type\" -> \"literal\", \"value\" -> -1], [\"type\" -> \"literal\", \"value\" -> 1.5], [\"type\" -> \"literal\", \"value\" -> -2.5], [\"type\" -> \"literal\", \"value\" -> \"one\"], [\"type\" -> \"literal\", \"value\" -> #1], [\"type\" -> \"literal\", \"value\" -> #-1], [\"type\" -> \"literal\", \"value\" -> E_PERM], [\"type\" -> \"literal\", \"value\" -> -5], [\"type\" -> \"literal\", \"value\" -> 5]}, \"type\" -> \"list\"]]}",
        "return {1, -1, 1.5, -2.5, \"one\", #1, #-1, E_PERM, -(5), - -5};");
    assertTree(
        "{[\"type\" -> \"return\", \"value\" -> [\"items\" -> {[\"type\" -> \"literal\", \"value\" -> 1e+20], [\"type\" -> \"literal\", \"value\" -> 0.1], [\"type\" -> \"literal\", \"value\" -> 1e-10], [\"type\" -> \"literal\", \"value\" -> 100000.0], [\"type\" -> \"literal\", \"value\" -> 1.0], [\"type\" -> \"literal\", \"value\" -> 3.14159], [\"type\" -> \"literal\", \"value\" -> 9223372036854775807]}, \"type\" -> \"list\"]]}",
        "return {1e20, 0.1, 1.0e-10, 100000.0, 1.0, 3.14159, 9223372036854775807};");
    assertTree(
        "{[\"expr\" -> [\"target\" -> [\"name\" -> \"Foo\", \"type\" -> \"variable\"], \"type\" -> \"assign\", \"value\" -> [\"type\" -> \"literal\", \"value\" -> 1]], \"type\" -> \"expr\"], [\"type\" -> \"return\", \"value\" -> [\"items\" -> {[\"name\" -> \"Foo\", \"type\" -> \"variable\"], [\"name\" -> \"Foo\", \"type\" -> \"variable\"], [\"name\" -> \"player\", \"type\" -> \"variable\"], [\"name\" -> \"this\", \"type\" -> \"variable\"], [\"name\" -> \"true\", \"type\" -> \"variable\"], [\"name\" -> \"false\", \"type\" -> \"variable\"], [\"name\" -> \"INT\", \"type\" -> \"variable\"], [\"name\" -> \"OBJ\", \"type\" -> \"variable\"]}, \"type\" -> \"list\"]]}",
        "Foo = 1;", "return {foo, FOO, PLAYER, This, true, False, int, Obj};");
    assertTree(
        "{[\"type\" -> \"return\", \"value\" -> [\"items\" -> {[\"expr\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"op\" -> \"-\", \"type\" -> \"unary\"], [\"expr\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"op\" -> \"!\", \"type\" -> \"unary\"], [\"expr\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"op\" -> \"~\", \"type\" -> \"unary\"], [\"expr\" -> [\"object\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"property\" -> [\"type\" -> \"literal\", \"value\" -> \"b\"], \"type\" -> \"prop\"], \"op\" -> \"-\", \"type\" -> \"unary\"], [\"expr\" -> [\"expr\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"op\" -> \"!\", \"type\" -> \"unary\"], \"op\" -> \"!\", \"type\" -> \"unary\"]}, \"type\" -> \"list\"]]}",
        "return {-a, !a, ~a, -a.b, !!a};");
    assertTree(
        "{[\"type\" -> \"return\", \"value\" -> [\"lhs\" -> [\"lhs\" -> [\"lhs\" -> [\"lhs\" -> [\"lhs\" -> [\"lhs\" -> [\"type\" -> \"literal\", \"value\" -> 1], \"op\" -> \"+\", \"rhs\" -> [\"type\" -> \"literal\", \"value\" -> 2], \"type\" -> \"binary\"], \"op\" -> \"*\", \"rhs\" -> [\"lhs\" -> [\"type\" -> \"literal\", \"value\" -> 3], \"op\" -> \"^\", \"rhs\" -> [\"type\" -> \"literal\", \"value\" -> 2], \"type\" -> \"binary\"], \"type\" -> \"binary\"], \"op\" -> \"%\", \"rhs\" -> [\"type\" -> \"literal\", \"value\" -> 4], \"type\" -> \"binary\"], \"op\" -> \"==\", \"rhs\" -> [\"expr\" -> [\"name\" -> \"x\", \"type\" -> \"variable\"], \"op\" -> \"!\", \"type\" -> \"unary\"], \"type\" -> \"binary\"], \"op\" -> \"||\", \"rhs\" -> [\"lhs\" -> [\"name\" -> \"y\", \"type\" -> \"variable\"], \"op\" -> \"in\", \"rhs\" -> [\"name\" -> \"l\", \"type\" -> \"variable\"], \"type\" -> \"binary\"], \"type\" -> \"binary\"], \"op\" -> \"&&\", \"rhs\" -> [\"expr\" -> [\"name\" -> \"z\", \"type\" -> \"variable\"], \"op\" -> \"~\", \"type\" -> \"unary\"], \"type\" -> \"binary\"]], [\"type\" -> \"return\", \"value\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"]]}",
        "return (1 + 2) * 3 ^ 2 % 4 == !x || y in l && ~z;", "return ((a));");
    assertTree(
        "{[\"type\" -> \"return\", \"value\" -> [\"items\" -> {[\"object\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"property\" -> [\"type\" -> \"literal\", \"value\" -> \"b\"], \"type\" -> \"prop\"], [\"object\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"property\" -> [\"name\" -> \"b\", \"type\" -> \"variable\"], \"type\" -> \"prop\"], [\"object\" -> [\"type\" -> \"literal\", \"value\" -> #0], \"property\" -> [\"type\" -> \"literal\", \"value\" -> \"b\"], \"type\" -> \"prop\"], [\"object\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"property\" -> [\"type\" -> \"literal\", \"value\" -> \"c\"], \"type\" -> \"prop\"], [\"object\" -> [\"type\" -> \"literal\", \"value\" -> #5], \"property\" -> [\"type\" -> \"literal\", \"value\" -> \"d\"], \"type\" -> \"prop\"]}, \"type\" -> \"list\"]]}",
        "return {a.b, a.(b), $b, a.(\"c\"), #5.d};");
    assertTree(
        "{[\"type\" -> \"return\", \"value\" -> [\"object\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"property\" -> [\"type\" -> \"literal\", \"value\" -> \":w\"], \"type\" -> \"prop\"]]}",
        "return a.:w;");
    assertTree(
        "{[\"expr\" -> [\"args\" -> {}, \"object\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"type\" -> \"verb_call\", \"verb\" -> [\"type\" -> \"literal\", \"value\" -> \"b\"]], \"type\" -> \"expr\"], [\"expr\" -> [\"args\" -> {[\"type\" -> \"literal\", \"value\" -> 1], [\"expr\" -> [\"name\" -> \"c\", \"type\" -> \"variable\"], \"type\" -> \"splice\"]}, \"object\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"type\" -> \"verb_call\", \"verb\" -> [\"name\" -> \"b\", \"type\" -> \"variable\"]], \"type\" -> \"expr\"], [\"expr\" -> [\"args\" -> {[\"type\" -> \"literal\", \"value\" -> 2]}, \"object\" -> [\"type\" -> \"literal\", \"value\" -> #0], \"type\" -> \"verb_call\", \"verb\" -> [\"type\" -> \"literal\", \"value\" -> \"d\"]], \"type\" -> \"expr\"], [\"expr\" -> [\"args\" -> {}, \"object\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"type\" -> \"verb_call\", \"verb\" -> [\"type\" -> \"literal\", \"value\" -> \"e\"]], \"type\" -> \"expr\"]}",
        "a:b();", "a:(b)(1, @c);", "$d(2);", "a:(\"e\")();");
    assertTree(
        "{[\"type\" -> \"return\", \"value\" -> [\"items\" -> {[\"args\" -> {[\"name\" -> \"a\", \"type\" -> \"variable\"]}, \"function\" -> \"length\", \"type\" -> \"call\"], [\"args\" -> {}, \"function\" -> \"time\", \"type\" -> \"call\"], [\"args\" -> {[\"expr\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"type\" -> \"splice\"], [\"type\" -> \"literal\", \"value\" -> 1]}, \"function\" -> \"tostr\", \"type\" -> \"call\"]}, \"type\" -> \"list\"]]}",
        "return {length(a), time(), tostr(@a, 1)};");
    assertTree(
        "{[\"type\" -> \"return\", \"value\" -> [\"items\" -> {[\"base\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"index\" -> [\"type\" -> \"literal\", \"value\" -> 1], \"type\" -> \"index\"], [\"base\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"from\" -> [\"type\" -> \"first\"], \"to\" -> [\"type\" -> \"last\"], \"type\" -> \"range\"], [\"base\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"index\" -> [\"type\" -> \"last\"], \"type\" -> \"index\"], [\"base\" -> [\"base\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"from\" -> [\"type\" -> \"literal\", \"value\" -> 2], \"to\" -> [\"type\" -> \"literal\", \"value\" -> 3], \"type\" -> \"range\"], \"index\" -> [\"type\" -> \"first\"], \"type\" -> \"index\"]}, \"type\" -> \"list\"]]}",
        "return {a[1], a[^..$], a[$], a[2..3][^]};");
    assertTree(
        "{[\"type\" -> \"return\", \"value\" -> [\"items\" -> {[\"items\" -> {}, \"type\" -> \"list\"], [\"items\" -> {[\"type\" -> \"literal\", \"value\" -> 1], [\"expr\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"type\" -> \"splice\"]}, \"type\" -> \"list\"], [\"entries\" -> {}, \"type\" -> \"map\"], [\"entries\" -> {[\"key\" -> [\"type\" -> \"literal\", \"value\" -> \"a\"], \"value\" -> [\"type\" -> \"literal\", \"value\" -> 1]], [\"key\" -> [\"name\" -> \"b\", \"type\" -> \"variable\"], \"value\" -> [\"name\" -> \"c\", \"type\" -> \"variable\"]]}, \"type\" -> \"map\"]}, \"type\" -> \"list\"]]}",
        "return {{}, {1, @a}, [], [\"a\" -> 1, b -> c]};");
    assertTree(
        "{[\"expr\" -> [\"target\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"type\" -> \"assign\", \"value\" -> [\"type\" -> \"literal\", \"value\" -> 1]], \"type\" -> \"expr\"], [\"expr\" -> [\"target\" -> [\"object\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"property\" -> [\"type\" -> \"literal\", \"value\" -> \"b\"], \"type\" -> \"prop\"], \"type\" -> \"assign\", \"value\" -> [\"type\" -> \"literal\", \"value\" -> 2]], \"type\" -> \"expr\"], [\"expr\" -> [\"target\" -> [\"base\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"index\" -> [\"type\" -> \"literal\", \"value\" -> 1], \"type\" -> \"index\"], \"type\" -> \"assign\", \"value\" -> [\"type\" -> \"literal\", \"value\" -> 3]], \"type\" -> \"expr\"], [\"expr\" -> [\"target\" -> [\"base\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"from\" -> [\"type\" -> \"literal\", \"value\" -> 1], \"to\" -> [\"type\" -> \"literal\", \"value\" -> 2], \"type\" -> \"range\"], \"type\" -> \"assign\", \"value\" -> [\"items\" -> {}, \"type\" -> \"list\"]], \"type\" -> \"expr\"], [\"expr\" -> [\"target\" -> [\"base\" -> [\"base\" -> [\"name\" -> \"l\", \"type\" -> \"variable\"], \"index\" -> [\"type\" -> \"first\"], \"type\" -> \"index\"], \"index\" -> [\"type\" -> \"literal\", \"value\" -> 1], \"type\" -> \"index\"], \"type\" -> \"assign\", \"value\" -> [\"type\" -> \"literal\", \"value\" -> 4]], \"type\" -> \"expr\"], [\"expr\" -> [\"target\" -> [\"object\" -> [\"type\" -> \"literal\", \"value\" -> #0], \"property\" -> [\"type\" -> \"literal\", \"value\" -> \"p\"], \"type\" -> \"prop\"], \"type\" -> \"assign\", \"value\" -> [\"target\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"type\" -> \"assign\", \"value\" -> [\"type\" -> \"literal\", \"value\" -> 5]]], \"type\" -> \"expr\"]}",
        "a = 1;", "a.b = 2;", "a[1] = 3;", "a[1..2] = {};", "l[^][1] = 4;", "$p = a = 5;");
    assertTree(
        "{[\"expr\" -> [\"target\" -> [\"items\" -> {[\"kind\" -> \"required\", \"var\" -> \"a\"], [\"kind\" -> \"optional\", \"var\" -> \"b\"], [\"default\" -> [\"type\" -> \"literal\", \"value\" -> 1], \"kind\" -> \"optional\", \"var\" -> \"c\"], [\"kind\" -> \"rest\", \"var\" -> \"d\"]}, \"type\" -> \"scatter\"], \"type\" -> \"assign\", \"value\" -> [\"name\" -> \"args\", \"type\" -> \"variable\"]], \"type\" -> \"expr\"], [\"expr\" -> [\"target\" -> [\"items\" -> {[\"kind\" -> \"required\", \"var\" -> \"e\"], [\"kind\" -> \"required\", \"var\" -> \"f\"]}, \"type\" -> \"scatter\"], \"type\" -> \"assign\", \"value\" -> [\"name\" -> \"g\", \"type\" -> \"variable\"]], \"type\" -> \"expr\"]}",
        "{a, ?b, ?c = 1, @d} = args;", "{e, f} = g;");
    assertTree(
        "{[\"type\" -> \"return\", \"value\" -> [\"items\" -> {[\"alternate\" -> [\"name\" -> \"c\", \"type\" -> \"variable\"], \"condition\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"consequent\" -> [\"name\" -> \"b\", \"type\" -> \"variable\"], \"type\" -> \"conditional\"], [\"expr\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"type\" -> \"catch\"], [\"codes\" -> {[\"type\" -> \"literal\", \"value\" -> E_PERM], [\"expr\" -> [\"name\" -> \"b\", \"type\" -> \"variable\"], \"type\" -> \"splice\"]}, \"default\" -> [\"type\" -> \"literal\", \"value\" -> 0], \"expr\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"type\" -> \"catch\"], [\"default\" -> [\"type\" -> \"literal\", \"value\" -> 1], \"expr\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"type\" -> \"catch\"]}, \"type\" -> \"list\"]]}",
        "return {a ? b | c, `a ! ANY', `a ! E_PERM, @b => 0', `a ! ANY => 1'};");
    assertTree(
        "{[\"arms\" -> {[\"body\" -> {}, \"condition\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"]]}, \"type\" -> \"if\"], [\"arms\" -> {[\"body\" -> {[\"type\" -> \"return\"]}, \"condition\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"]], [\"body\" -> {}, \"condition\" -> [\"name\" -> \"b\", \"type\" -> \"variable\"]]}, \"else\" -> {[\"type\" -> \"return\", \"value\" -> [\"type\" -> \"literal\", \"value\" -> 1]]}, \"type\" -> \"if\"]}",
        "if (a)", "endif", "if (a)", "return;", "elseif (b)", "else", "return 1;", "endif");
    assertTree(
        "{[\"arms\" -> {[\"body\" -> {[\"expr\" -> [\"target\" -> [\"name\" -> \"x\", \"type\" -> \"variable\"], \"type\" -> \"assign\", \"value\" -> [\"type\" -> \"literal\", \"value\" -> 1]], \"type\" -> \"expr\"]}, \"condition\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"]]}, \"else\" -> {[\"arms\" -> {[\"body\" -> {[\"expr\" -> [\"target\" -> [\"name\" -> \"x\", \"type\" -> \"variable\"], \"type\" -> \"assign\", \"value\" -> [\"type\" -> \"literal\", \"value\" -> 2]], \"type\" -> \"expr\"]}, \"condition\" -> [\"name\" -> \"b\", \"type\" -> \"variable\"]]}, \"type\" -> \"if\"]}, \"type\" -> \"if\"]}",
        "if (a)", "x = 1;", "else", "if (b)", "x = 2;", "endif", "endif");
    assertTree(
        "{[\"arms\" -> {[\"body\" -> {[\"expr\" -> [\"target\" -> [\"name\" -> \"x\", \"type\" -> \"variable\"], \"type\" -> \"assign\", \"value\" -> [\"type\" -> \"literal\", \"value\" -> 1]], \"type\" -> \"expr\"]}, \"condition\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"]]}, \"type\" -> \"if\"]}",
        "if (a)", "x = 1;", "else", "endif");
    assertTree(
        "{[\"body\" -> {[\"type\" -> \"break\"]}, \"expr\" -> [\"name\" -> \"l\", \"type\" -> \"variable\"], \"type\" -> \"for\", \"var\" -> \"v\"], [\"body\" -> {}, \"expr\" -> [\"name\" -> \"l\", \"type\" -> \"variable\"], \"index\" -> \"k\", \"type\" -> \"for\", \"var\" -> \"v\"], [\"body\" -> {[\"type\" -> \"continue\"]}, \"from\" -> [\"type\" -> \"literal\", \"value\" -> 1], \"to\" -> [\"name\" -> \"n\", \"type\" -> \"variable\"], \"type\" -> \"for_range\", \"var\" -> \"i\"], [\"body\" -> {}, \"condition\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"type\" -> \"while\"], [\"body\" -> {[\"name\" -> \"w\", \"type\" -> \"break\"], [\"name\" -> \"w\", \"type\" -> \"continue\"]}, \"condition\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"name\" -> \"w\", \"type\" -> \"while\"]}",
        "for v in (l)", "break;", "endfor", "for v, k in (l)", "endfor", "for i in [1..n]", "continue;", "endfor", "while (a)", "endwhile", "while w (a)", "break w;", "continue w;", "endwhile");
    assertTree(
        "{[\"body\" -> {[\"type\" -> \"return\"]}, \"delay\" -> [\"type\" -> \"literal\", \"value\" -> 0], \"type\" -> \"fork\"], [\"body\" -> {}, \"delay\" -> [\"type\" -> \"literal\", \"value\" -> 5], \"type\" -> \"fork\", \"var\" -> \"t\"]}",
        "fork (0)", "return;", "endfork", "fork t (5)", "endfork");
    assertTree(
        "{[\"body\" -> {[\"type\" -> \"return\"]}, \"excepts\" -> {[\"body\" -> {}, \"codes\" -> {[\"type\" -> \"literal\", \"value\" -> E_PERM], [\"expr\" -> [\"name\" -> \"codes\", \"type\" -> \"variable\"], \"type\" -> \"splice\"]}, \"var\" -> \"e\"], [\"body\" -> {[\"type\" -> \"return\", \"value\" -> [\"type\" -> \"literal\", \"value\" -> 1]]}]}, \"type\" -> \"try_except\"], [\"body\" -> {[\"type\" -> \"return\"]}, \"finally\" -> {}, \"type\" -> \"try_finally\"]}",
        "try", "return;", "except e (E_PERM, @codes)", "except (ANY)", "return 1;", "endtry", "try", "return;", "finally", "endtry");
    assertTree(
        "{[\"expr\" -> [\"type\" -> \"literal\", \"value\" -> \"a comment\"], \"type\" -> \"expr\"], [\"type\" -> \"return\", \"value\" -> [\"type\" -> \"literal\", \"value\" -> 1]]}",
        "\"a comment\";", "return 1;");
    assertTree(
        "{[\"type\" -> \"return\", \"value\" -> [\"type\" -> \"literal\", \"value\" -> 1]]}",
        ";", "return 1;", ";");
  }

  @Test
  void parseAstBinaryOperatorSpellings() {
    String[] operators = {
      "+", "-", "*", "/", "%", "^", "&&", "||", "==", "!=", "<", "<=", ">", ">=", "in", "|.", "&.",
      "^.", "<<", ">>"
    };
    List<String> sources = new ArrayList<>();
    List<String> nodes = new ArrayList<>();
    for (String operator : operators) {
      sources.add("a " + operator + " b");
      nodes.add("[\"lhs\" -> [\"name\" -> \"a\", \"type\" -> \"variable\"], \"op\" -> \"" + operator
          + "\", \"rhs\" -> [\"name\" -> \"b\", \"type\" -> \"variable\"], \"type\" -> \"binary\"]");
    }
    assertTree(
        "{[\"type\" -> \"return\", \"value\" -> [\"items\" -> {" + String.join(", ", nodes)
            + "}, \"type\" -> \"list\"]]}",
        "return {" + String.join(", ", sources) + "};");
  }

  @Test
  void parseAstArgumentAndCompileErrors() {
    assertEquals("E_TYPE", literal("`parse_ast(\"return 1;\") ! ANY'"));
    assertEquals("E_TYPE", literal("`parse_ast({\"return 1;\", 2}) ! ANY'"));
    assertEquals(
        "{E_INVARG, \"Line 2:  syntax error\", {\"Line 2:  syntax error\"}}",
        ((StringValue) run("""
            try
              parse_ast({"x = 1;", "return +;"});
              return "no error";
            except e (E_INVARG)
              return toliteral(e[1..3]);
            endtry""")).text());
    assertEquals(
        "{E_INVARG, \"Line 1:  No enclosing loop for `break' statement\", {\"Line 1:  No enclosing loop for `break' statement\", \"Line 2:  Unknown built-in function: no_such_function\"}}",
        ((StringValue) run("""
            try
              parse_ast({"break;", "no_such_function();"});
              return "no error";
            except e (E_INVARG)
              return toliteral(e[1..3]);
            endtry""")).text());
  }

  @Test
  void validateAst() throws InterruptedException {
    assertEquals("{1, 1}", literal("""
        {validate_ast({}), validate_ast(parse_ast({"if (a)", "x = 1;", "elseif (b)", "for v, k in ([\\"a\\" -> 1])", "break;", "endfor", "else", "while w (x < 3)", "continue w;", "endwhile", "endif", "fork t (0)", "endfork", "try", "{a, ?b = 2, @c} = args;", "except e (E_PERM, @codes)", "return e;", "endtry", "try", "x = `y ! ANY';", "finally", "l[2..$] = {};", "endtry", "return a ? -b | c:d(@e);"}))}"""));
    assertEquals("{0, 0, 0, 0, 0, 0, 0}", literal(
        "{validate_ast(1), validate_ast(\"x\"), validate_ast([\"type\" -> \"return\"]), validate_ast({1}), validate_ast({[]}), validate_ast({[\"type\" -> \"bogus\"]}), validate_ast({[\"type\" -> \"if\", \"arms\" -> {}]})}"));
    assertEquals("1", literal(
        "validate_ast({[\"type\" -> \"return\", \"note\" -> 7, \"value\" -> [\"type\" -> \"literal\", \"value\" -> 1, \"line\" -> 3]], [\"type\" -> \"while\", \"condition\" -> [\"type\" -> \"literal\", \"value\" -> 1], \"body\" -> {[\"type\" -> \"break\"]}]})"));
    assertEquals("{1, 0}", ((StringValue) runOnLargeStack("""
        r = {};
        for n in ({998, 999})
          e = ["type" -> "literal", "value" -> 1];
          for i in [1..n]
            e = ["type" -> "unary", "op" -> "!", "expr" -> e];
          endfor
          r = {@r, validate_ast({["type" -> "expr", "expr" -> e]})};
        endfor
        return toliteral(r);""")).text());
  }

  @Test
  void unparseAstUsesVerbCodeLayout() {
    assertEquals(
        "{\"if (a)\", \"  x = 1;\", \"elseif (b)\", \"  for v, k in ([\\\"a\\\" -> 1, 2.5 -> #3])\", \"    break;\", \"  endfor\", \"else\", \"  while outer (x < 10)\", \"    while (1)\", \"      break outer;\", \"    endwhile\", \"    continue outer;\", \"  endwhile\", \"endif\", \"for i in [1..10]\", \"endfor\", \"fork (5)\", \"  player:tell(\\\"hi\\\");\", \"endfork\", \"fork task (0)\", \"endfork\", \"try\", \"  x = this.(name);\", \"except e (E_PERM, @codes)\", \"  return e;\", \"except (ANY)\", \"  return;\", \"endtry\", \"try\", \"  $foo:(name)(@args);\", \"finally\", \"  x = $bar.baz;\", \"endtry\", \"{a, ?b = 2, ?c, @d} = args;\", \"x = `y[1] ! E_RANGE => 0';\", \"y = `z ! ANY';\", \"l[2..$] = {};\", \"l[^][1] = \\\"a \\\\\\\"quoted\\\\\\\" \\\\\\\\ string\\\";\", \"z = x ? y | -z;\", \"return (1 + 2) * 3 ^ 2 % 4 == !x || y in l && ~z;\"}",
        literal("""
            unparse_ast(parse_ast({"if (a)", "x = 1;", "elseif (b)", "for v, k in ([\\"a\\" -> 1, 2.5 -> #3])", "break;", "endfor", "else", "while outer (x < 10)", "while (1)", "break outer;", "endwhile", "continue outer;", "endwhile", "endif", "for i in [1..10]", "endfor", "fork (5)", "player:tell(\\"hi\\");", "endfork", "fork task (0)", "endfork", "try", "x = this.(name);", "except e (E_PERM, @codes)", "return e;", "except (ANY)", "return;", "endtry", "try", "$foo:(name)(@args);", "finally", "x = $bar.baz;", "endtry", "{a, ?b = 2, ?c, @d} = args;", "x = `y[1] ! E_RANGE => 0';", "y = `z ! ANY';", "l[2..$] = {};", "l[^][1] = \\"a \\\\\\"quoted\\\\\\" \\\\\\\\ string\\";", "z = x ? y | -z;", "return (1 + 2) * 3 ^ 2 % 4 == !x || y in l && ~z;"}))"""));
    assertEquals(
        "{{\"if (a)\", \"  return 1 + 2 * 3 - -x;\", \"endif\"}, {\"if (a)\", \"  return (1 + (2 * 3)) - (-x);\", \"endif\"}, {\"if (a)\", \"return 1 + 2 * 3 - -x;\", \"endif\"}, {\"if (a)\", \"return (1 + (2 * 3)) - (-x);\", \"endif\"}, {\"if (a)\", \"return 1 + 2 * 3 - -x;\", \"endif\"}}",
        ((StringValue) run("""
            ast = parse_ast({"if (a)", "return 1 + 2 * 3 - -x;", "endif"});
            return toliteral({unparse_ast(ast), unparse_ast(ast, 1), unparse_ast(ast, 0, 0), unparse_ast(ast, 1, 0), unparse_ast(ast, "", {})});""")).text());
    assertEquals(
        "{\"return {1e+20, 0.1, 1e-10, 100000.0, 1.0, 3.14159, 1e+300, 1.23456789012346e+17, 9223372036854775807, \\\"\\\", \\\"back\\\\\\\\slash\\\"};\"}",
        literal("unparse_ast(parse_ast({\"return {1e20, 0.1, 1.0e-10, 100000.0, 1.0, 3.14159, 1e300, 123456789012345678.0, 9223372036854775807, \\\"\\\", \\\"back\\\\\\\\slash\\\"};\"}))"));
  }

  @Test
  void unparseAstOfHandBuiltTrees() {
    assertEquals(
        "{\"player = Foo;\", \"return {Foo, true, INT};\"}",
        literal("unparse_ast({[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"assign\", \"target\" -> [\"type\" -> \"variable\", \"name\" -> \"PLAYER\"], \"value\" -> [\"type\" -> \"variable\", \"name\" -> \"Foo\"]]], [\"type\" -> \"return\", \"value\" -> [\"type\" -> \"list\", \"items\" -> {[\"type\" -> \"variable\", \"name\" -> \"foo\"], [\"type\" -> \"variable\", \"name\" -> \"TRUE\"], [\"type\" -> \"variable\", \"name\" -> \"Int\"]}]]})"));
    assertEquals(
        "{\"return;\", \"while (1)\", \"  break;\", \"  continue;\", \"endwhile\", \"if (1)\", \"endif\", \"`x ! ANY';\", \"{?a} = args;\", \"fork (0)\", \"endfork\", \"for v in (l)\", \"endfor\", \"try\", \"except (ANY)\", \"endtry\"}",
        literal("unparse_ast({[\"type\" -> \"return\"], [\"type\" -> \"while\", \"condition\" -> [\"type\" -> \"literal\", \"value\" -> 1], \"body\" -> {[\"type\" -> \"break\"], [\"type\" -> \"continue\"]}], [\"type\" -> \"if\", \"arms\" -> {[\"condition\" -> [\"type\" -> \"literal\", \"value\" -> 1], \"body\" -> {}]}], [\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"catch\", \"expr\" -> [\"type\" -> \"variable\", \"name\" -> \"x\"]]], [\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"assign\", \"target\" -> [\"type\" -> \"scatter\", \"items\" -> {[\"kind\" -> \"optional\", \"var\" -> \"a\"]}], \"value\" -> [\"type\" -> \"variable\", \"name\" -> \"args\"]]], [\"type\" -> \"fork\", \"delay\" -> [\"type\" -> \"literal\", \"value\" -> 0], \"body\" -> {}], [\"type\" -> \"for\", \"var\" -> \"v\", \"expr\" -> [\"type\" -> \"variable\", \"name\" -> \"l\"], \"body\" -> {}], [\"type\" -> \"try_except\", \"body\" -> {}, \"excepts\" -> {[\"body\" -> {}]}]})"));
    assertEquals(
        "{\"if (a)\", \"else\", \"  if (b)\", \"  endif\", \"endif\", \"if (a)\", \"endif\"}",
        literal("unparse_ast({[\"type\" -> \"if\", \"arms\" -> {[\"condition\" -> [\"type\" -> \"variable\", \"name\" -> \"a\"], \"body\" -> {}]}, \"else\" -> {[\"type\" -> \"if\", \"arms\" -> {[\"condition\" -> [\"type\" -> \"variable\", \"name\" -> \"b\"], \"body\" -> {}]}]}], [\"type\" -> \"if\", \"arms\" -> {[\"condition\" -> [\"type\" -> \"variable\", \"name\" -> \"a\"], \"body\" -> {}]}, \"else\" -> {}]})"));
    assertEquals(
        "{\"return 1;\"}",
        literal("unparse_ast({[\"type\" -> \"return\", \"line\" -> 12, \"value\" -> [\"type\" -> \"literal\", \"value\" -> 1, \"note\" -> {}]]})"));
    assertEquals(
        "{E_TYPE, E_TYPE, E_INVARG, {}}",
        literal("{`unparse_ast(1) ! ANY', `unparse_ast([\"type\" -> \"return\"]) ! ANY', `unparse_ast({1}) ! ANY', unparse_ast({})}"));
    assertEquals(
        "{E_INVARG, \"Invalid AST at [1]: expected map, found integer\", 0}",
        ((StringValue) run("""
            try
              unparse_ast({1});
              return "no error";
            except e (E_INVARG)
              return toliteral(e[1..3]);
            endtry""")).text());
  }

  /** Runs each tree through unparse_ast() and validate_ast(), returning {valid, message} pairs. */
  private static List<String> shapeResults(String trees) {
    ListValue results = (ListValue) run("lit = [\"type\" -> \"literal\", \"value\" -> 1];\n"
        + "v = [\"type\" -> \"variable\", \"name\" -> \"a\"];\n"
        + "trees = " + trees + ";\n"
        + """
          r = {};
          for t in (trees)
            try
              unparse_ast(t);
              r = {@r, {validate_ast(t), "no error"}};
            except e (E_INVARG)
              r = {@r, {validate_ast(t), e[2]}};
            endtry
          endfor
          return r;""");
    List<String> pairs = new ArrayList<>();
    for (MooValue pair : results.elements()) {
      List<MooValue> elements = ((ListValue) pair).elements();
      pairs.add(((IntegerValue) elements.get(0)).value() + " " + ((StringValue) elements.get(1)).text());
    }
    return pairs;
  }

  @Test
  void unparseAstShapeErrorsSayWhere() {
    assertEquals(
        List.of(
            "0 Invalid AST at [1]: expected map, found integer",
            "0 Invalid AST at [1]: missing \"type\"",
            "0 Invalid AST at [1]: missing \"type\"",
            "0 Invalid AST at [2]: \"bogus\" is not a statement",
            "0 Invalid AST at [1]: \"literal\" is not a statement",
            "0 Invalid AST at [1]: missing \"expr\"",
            "0 Invalid AST at [1].value: \"return\" is not an expression",
            "0 Invalid AST at [1].arms[2].condition.lhs: expected map, found string",
            "0 Invalid AST at [1].arms[1].body[1]: missing \"type\"",
            "0 Invalid AST at [1].body: expected list, found map",
            "0 Invalid AST at [1]: missing \"body\"",
            "0 Invalid AST at [1].index: expected a variable name",
            "0 Invalid AST at [1].expr.entries[1]: missing \"value\"",
            "0 Invalid AST at [1].expr.entries[1]: expected map, found integer",
            "0 Invalid AST at [1].expr.args[2]: missing \"expr\""),
        shapeResults("{{1}, {[]}, {[\"type\" -> 1]}, {[\"type\" -> \"return\"], [\"type\" -> \"bogus\"]}, {lit}, {[\"type\" -> \"expr\"]}, {[\"type\" -> \"return\", \"value\" -> [\"type\" -> \"return\"]]}, {[\"type\" -> \"if\", \"arms\" -> {[\"condition\" -> lit, \"body\" -> {}], [\"condition\" -> [\"type\" -> \"binary\", \"op\" -> \"+\", \"lhs\" -> \"x\", \"rhs\" -> lit], \"body\" -> {}]}]}, {[\"type\" -> \"if\", \"arms\" -> {[\"condition\" -> lit, \"body\" -> {[]}]}]}, {[\"type\" -> \"while\", \"condition\" -> lit, \"body\" -> [\"type\" -> \"break\"]]}, {[\"type\" -> \"while\", \"condition\" -> lit]}, {[\"type\" -> \"for\", \"var\" -> \"v\", \"expr\" -> lit, \"body\" -> {}, \"index\" -> 3]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"map\", \"entries\" -> {[\"key\" -> lit]}]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"map\", \"entries\" -> {1}]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"call\", \"function\" -> \"length\", \"args\" -> {lit, [\"type\" -> \"splice\"]}]]}}"));
  }

  @Test
  void unparseAstRejectsTreesTheParserCouldNotHaveProduced() {
    assertEquals(
        List.of(
            "0 Invalid AST at [1].arms: must not be empty",
            "0 Invalid AST at [1].excepts: must not be empty",
            "0 Invalid AST at [1].excepts[1].codes: must not be empty; leave it out to catch ANY",
            "0 Invalid AST at [1].expr.name: expected a variable name",
            "0 Invalid AST at [1].expr.name: expected a variable name",
            "0 Invalid AST at [1].expr.name: expected a variable name",
            "0 Invalid AST at [1].var: expected a variable name",
            "0 Invalid AST at [1].expr.value: a value of type list cannot be written as a literal",
            "0 Invalid AST at [1].expr.value: a value of type map cannot be written as a literal",
            "0 Invalid AST at [1].expr.value: a value of type bool cannot be written as a literal",
            "0 Invalid AST at [1].expr.op: not a binary operator",
            "0 Invalid AST at [1].expr.op: not a unary operator",
            "0 Invalid AST at [1].expr.function: not a built-in function",
            "0 Invalid AST at [1].expr.target: cannot be assigned to",
            "0 Invalid AST at [1].expr.target: cannot be assigned to",
            "0 Invalid AST at [1].expr: a scatter can only be the target of an assignment",
            "0 Invalid AST at [1].expr: a splice can only appear in an argument list or a list",
            "0 Invalid AST at [1].expr.target.items[1].kind: expected \"required\", \"optional\" or \"rest\"",
            "0 Invalid AST at [1].expr.target.items[1]: only an optional target can have a default",
            "1 no error",
            "0 Invalid AST at [1].expr.codes: must not be empty; leave it out to catch ANY",
            "0 Invalid AST at [1].expr.codes: expected list, found integer",
            "0 Invalid AST at [1].expr.target: cannot be assigned to"),
        shapeResults("{{[\"type\" -> \"if\", \"arms\" -> {}]}, {[\"type\" -> \"try_except\", \"body\" -> {}, \"excepts\" -> {}]}, {[\"type\" -> \"try_except\", \"body\" -> {}, \"excepts\" -> {[\"codes\" -> {}, \"body\" -> {}]}]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"variable\", \"name\" -> \"1x\"]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"variable\", \"name\" -> \"while\"]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"variable\", \"name\" -> 1]]}, {[\"type\" -> \"for\", \"var\" -> \"a b\", \"expr\" -> v, \"body\" -> {}]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"literal\", \"value\" -> {}]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"literal\", \"value\" -> []]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"literal\", \"value\" -> true]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"binary\", \"op\" -> \"!\", \"lhs\" -> lit, \"rhs\" -> lit]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"unary\", \"op\" -> \"+\", \"expr\" -> lit]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"call\", \"function\" -> \"no_such_function\", \"args\" -> {}]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"assign\", \"target\" -> lit, \"value\" -> lit]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"assign\", \"target\" -> [\"type\" -> \"conditional\", \"condition\" -> v, \"consequent\" -> v, \"alternate\" -> v], \"value\" -> lit]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"scatter\", \"items\" -> {}]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"splice\", \"expr\" -> v]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"assign\", \"target\" -> [\"type\" -> \"scatter\", \"items\" -> {[\"kind\" -> \"maybe\", \"var\" -> \"a\"]}], \"value\" -> v]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"assign\", \"target\" -> [\"type\" -> \"scatter\", \"items\" -> {[\"kind\" -> \"required\", \"var\" -> \"a\", \"default\" -> lit]}], \"value\" -> v]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"assign\", \"target\" -> [\"type\" -> \"scatter\", \"items\" -> {}], \"value\" -> v]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"catch\", \"expr\" -> v, \"codes\" -> {}]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"catch\", \"expr\" -> v, \"codes\" -> 5]]}, {[\"type\" -> \"expr\", \"expr\" -> [\"type\" -> \"assign\", \"target\" -> [\"type\" -> \"index\", \"base\" -> [\"type\" -> \"range\", \"base\" -> v, \"from\" -> lit, \"to\" -> lit], \"index\" -> lit], \"value\" -> lit]]}}"));
  }

  @Test
  void unparseAstNestingLimitAndLongPath() throws InterruptedException {
    ListValue results = (ListValue) runOnLargeStack("""
        r = {};
        for n in ({998, 999})
          e = ["type" -> "literal", "value" -> 1];
          for i in [1..n]
            e = ["type" -> "unary", "op" -> "!", "expr" -> e];
          endfor
          try
            r = {@r, length(unparse_ast({["type" -> "expr", "expr" -> e]})[1])};
          except err (E_INVARG)
            r = {@r, err[2]};
          endtry
        endfor
        return r;""");
    assertEquals(new IntegerValue(1000), results.elements().get(0));
    assertEquals(
        "Invalid AST at [1]" + ".expr".repeat(39) + ".e...: nested more than 1000 levels deep",
        ((StringValue) results.elements().get(1)).text());
  }
}
