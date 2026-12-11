package world.mongoose.banteng.builtin.family;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import world.mongoose.banteng.builtin.BuiltinCall;
import world.mongoose.banteng.builtin.BuiltinCatalog;
import world.mongoose.banteng.builtin.BuiltinHosts;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.world.WorldObject;
import world.mongoose.banteng.world.WorldTxn;

/** exec() argument checks in Toast exec.cc bf_exec order. */
final class ExecBuiltinTest {
  private static final long WIZARD = 1;
  private static final long PROGRAMMER = 2;

  private static BuiltinResult exec(long programmer, MooValue... arguments) {
    BuiltinCatalog catalog = new BuiltinCatalog(BuiltinHosts.builder().build());
    WorldTxn root =
        new WorldTxn(
            List.of(WIZARD, PROGRAMMER),
            List.of(
                new WorldObject(1, "Wizard", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of()),
                new WorldObject(2, "Programmer", 2, 2, -1, -1, List.of(), List.of(), List.of(), List.of())));
    try (WorldTxn world = root.begin()) {
      return catalog.invoke(
          catalog.spec("exec").orElseThrow(),
          new BuiltinCall(
              List.of(arguments),
              world,
              programmer,
              new MapValue(Map.of()),
              0,
              60_000,
              5,
              new ObjectValue(programmer),
              programmer,
              _lineNumbers -> new ListValue(List.of()),
              true,
              (_connectionId, queuedBytes) -> queuedBytes,
              catalog.hosts()));
    }
  }

  private static ListValue command(String... parts) {
    return new ListValue(
        java.util.Arrays.stream(parts).map(StringValue::of).map(MooValue.class::cast).toList());
  }

  private static void assertRaised(BuiltinResult result, String message) {
    BuiltinResult.RaisedError raised = assertInstanceOf(BuiltinResult.RaisedError.class, result);
    assertEquals(ErrorValue.E_INVARG, raised.error());
    assertEquals(StringValue.of(message), raised.details().elements().getFirst());
    assertEquals(new IntegerValue(0), raised.details().elements().get(1));
  }

  @Test
  void rejectsNonStringAndEmptyCommandsBeforePermissions() {
    assertEquals(
        new BuiltinResult.ErrorResult(ErrorValue.E_INVARG),
        exec(PROGRAMMER, new ListValue(List.of(new IntegerValue(1)))));
    assertEquals(new BuiltinResult.ErrorResult(ErrorValue.E_INVARG), exec(PROGRAMMER, command()));
  }

  @Test
  void rejectsPathsThatLeaveTheExecutablesDirectory() {
    for (String path : List.of("", "/test_io", "./test_io", "../test_io", "foo/../../test_io")) {
      assertRaised(exec(PROGRAMMER, command(path)), "Invalid path");
    }
  }

  @Test
  void rejectsInvalidEnvironmentAndInputBeforePermissions() {
    assertEquals(
        new BuiltinResult.ErrorResult(ErrorValue.E_INVARG),
        exec(PROGRAMMER, command("x"), StringValue.of(""), new ListValue(List.of(new IntegerValue(1)))));
    assertEquals(
        new BuiltinResult.ErrorResult(ErrorValue.E_INVARG),
        exec(PROGRAMMER, command("x"), StringValue.of("1~ZZ23~0A")));
    assertEquals(
        new BuiltinResult.ErrorResult(ErrorValue.E_INVARG),
        exec(PROGRAMMER, command("x"), StringValue.of("a~00b")));
  }

  @Test
  void requiresAWizard() {
    assertEquals(new BuiltinResult.ErrorResult(ErrorValue.E_PERM), exec(PROGRAMMER, command("foobar")));
  }

  @Test
  void reportsMissingExecutablesAndDirectories() {
    assertRaised(exec(WIZARD, command("no-such-program-for-banteng-tests")), "Does not exist");
  }
}
