package world.mongoose.banteng.vm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import world.mongoose.banteng.builtin.BuiltinCatalog;
import world.mongoose.banteng.builtin.BuiltinHosts;
import world.mongoose.banteng.bytecode.MooCompiler;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.world.PropertyPerms;
import world.mongoose.banteng.world.WorldObject;
import world.mongoose.banteng.world.WorldProperty;
import world.mongoose.banteng.world.WorldTxn;

/** Error messages and values carried by caught errors, following ToastStunt's execute.cc. */
final class ErrorValueDetailsTest {

  @Test
  void addTypeMismatchNamesWantedTypeAndCarriesTypeCodes() {
    assertCaught("\"ARGSTR:\" + {}", ErrorValue.E_TYPE,
        "Type mismatch (expected string; got list)", codes(List.of(130), 4));
    assertCaught("\"a\" + 1", ErrorValue.E_TYPE,
        "Type mismatch (expected string; got integer)", codes(List.of(130), 0));
    assertCaught("1 + \"a\"", ErrorValue.E_TYPE,
        "Type mismatch (expected integer; got string)", codes(List.of(0), 2));
    assertCaught("#1 + \"a\"", ErrorValue.E_TYPE,
        "Type mismatch (expected string; got object)", codes(List.of(130), 1));
    assertCaught("1 + 1.0", ErrorValue.E_TYPE,
        "Type mismatch (expected integer; got float)", codes(List.of(0), 9));
    assertCaught("1.0 + #1", ErrorValue.E_TYPE,
        "Type mismatch (expected float; got object)", codes(List.of(9), 1));
    assertCaught("#1 + 1", ErrorValue.E_TYPE,
        "Type mismatch (expected integer; got object)", codes(List.of(0), 1));
    assertCaught("[] + 1.5", ErrorValue.E_TYPE,
        "Type mismatch (expected float; got map)", codes(List.of(9), 10));
    assertCaught("#1 + #2", ErrorValue.E_TYPE,
        "Type mismatch (expected integer, float or string; got object)",
        codes(List.of(0, 9, 130), 1));
  }

  @Test
  void missingVerbNamesReceiverAndVerb() {
    assertCaught("#0:conformance_no_such_verb()", ErrorValue.E_VERBNF,
        "Verb not found: #0:conformance_no_such_verb()",
        pair(new ObjectValue(0), "conformance_no_such_verb"));
    assertCaught("v = \"x\\\"y\"; #0:(v)(1, 2)", ErrorValue.E_VERBNF,
        "Verb not found: #0:x\"y()", pair(new ObjectValue(0), "x\"y"));
  }

  @Test
  void missingIntegerPrototypeVerbUsesShortMessageForMinusOne() {
    assertCaught("(-1):conformance_no_such_verb()", ErrorValue.E_VERBNF,
        "Verb not found: conformance_no_such_verb",
        pair(new IntegerValue(-1), "conformance_no_such_verb"));
    assertCaught("123:conformance_no_such_verb()", ErrorValue.E_VERBNF,
        "Verb not found: 123:conformance_no_such_verb()",
        pair(new IntegerValue(123), "conformance_no_such_verb"));
  }

  @Test
  void missingPropertyNamesReceiverAndProperty() {
    assertCaught("return #1.conformance_missing_property", ErrorValue.E_PROPNF,
        "Property not found: #1.conformance_missing_property",
        pair(new ObjectValue(1), "conformance_missing_property"));
    assertCaught("#1.(\"conformance_missing_property\") = 5", ErrorValue.E_PROPNF,
        "Property not found: #1.conformance_missing_property",
        pair(new ObjectValue(1), "conformance_missing_property"));
    assertEquals(
        new ListValue(List.of(
            StringValue.of("Property not found: *anonymous*.conformance_missing_property"),
            new IntegerValue(1))),
        run("try return object.conformance_missing_property; except e (E_PROPNF) "
            + "return {e[2], e[3] == {object, \"conformance_missing_property\"}}; endtry"));
  }

  @Test
  void stringAsIntermediateAssignmentCollectionRaisesTypeMismatch() {
    MooValue expected = codes(List.of(132, 138, 141), 2);
    assertCaught("s = \"abc\"; s[1][1] = \"z\"", ErrorValue.E_TYPE,
        "Type mismatch (expected list, map or waif; got string)", expected);
    assertCaught("s = \"abc\"; s[1][1..0] = \"z\"", ErrorValue.E_TYPE,
        "Type mismatch (expected list, map or waif; got string)", expected);
    assertCaught("s = \"Root Class\"; s[174][3..0] = 3", ErrorValue.E_TYPE,
        "Type mismatch (expected list, map or waif; got string)", expected);
    assertCaught("l = {\"abc\"}; l[1][1][1] = \"z\"", ErrorValue.E_TYPE,
        "Type mismatch (expected list, map or waif; got string)", expected);
    assertEquals(
        new ListValue(List.of(
            new ListValue(List.of(StringValue.of("zbc"))), StringValue.of("z"))),
        run("l = {\"abc\"}; l[1][1] = \"z\"; return {l, l[1][1]};"));
    assertEquals(
        new ListValue(List.of(StringValue.of("zabc"))),
        run("l = {\"abc\"}; l[1][1..0] = \"z\"; return l;"));
  }

  private static void assertCaught(
      String statement, ErrorValue error, String message, MooValue value) {
    assertEquals(
        new ListValue(List.of(error, StringValue.of(message), value)),
        run("try %s; except e (ANY) return e[1..3]; endtry return \"noerr\";".formatted(statement)),
        statement);
  }

  private static ListValue codes(List<Integer> expected, int actual) {
    return new ListValue(List.of(
        new ListValue(expected.stream().<MooValue>map(IntegerValue::new).toList()),
        new IntegerValue(actual)));
  }

  private static ListValue pair(MooValue receiver, String name) {
    return new ListValue(List.of(receiver, StringValue.of(name)));
  }

  private static MooValue run(String source) {
    WorldObject system = new WorldObject(0, "System Object", 0, 0, -1, -1, List.of(), List.of(),
        List.of(), List.of(new WorldProperty(
            "int_proto", new ObjectValue(2), 0, new PropertyPerms(0), false, true)));
    WorldObject root = new WorldObject(
        1, "Root Class", 0, 0, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject prototype = new WorldObject(
        2, "integer prototype", 0, 0, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldTxn world = new WorldTxn(List.of(), List.of(system, root, prototype));
    BuiltinCatalog builtins = new BuiltinCatalog(BuiltinHosts.builder().build());
    try (WorldTxn transaction = world.begin()) {
      AnonymousObjectValue anonymous = transaction.createAnonymousObject(-1, 0);
      VmState state = new VmState(
          new TaskOrigin(Map.of("object", anonymous), 0, new ObjectValue(-1), "", "", true),
          new TaskBudget(60_000, 5, 50));
      new MooVm().execute(
          new MooCompiler().compile(source), state, transaction, builtins, builtins.hosts(), 0);
      return state.returnValue().orElseThrow();
    }
  }
}
