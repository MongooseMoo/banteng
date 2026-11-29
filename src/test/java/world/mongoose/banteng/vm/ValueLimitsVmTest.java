package world.mongoose.banteng.vm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import world.mongoose.banteng.builtin.BuiltinCatalog;
import world.mongoose.banteng.builtin.BuiltinHosts;
import world.mongoose.banteng.bytecode.BytecodeProgram;
import world.mongoose.banteng.bytecode.MooCompiler;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.world.ObjectFlags;
import world.mongoose.banteng.world.PropertyPerms;
import world.mongoose.banteng.world.WorldObject;
import world.mongoose.banteng.world.WorldProperty;
import world.mongoose.banteng.world.WorldTxn;

/**
 * Toast's max_string_concat, max_list_value_bytes and max_map_value_bytes checks (execute.cc
 * OP_INDEXSET, EOP_RANGESET, OP_MAP_INSERT; list.cc and crypto.cc TRY_STREAM builtins), with every
 * limit at Toast's 1021 minimum.
 */
final class ValueLimitsVmTest {
  private static final Map<String, MooValue> LOCALS = Map.of(
      "big", StringValue.of("a".repeat(1_022)),
      "fit", StringValue.of("a".repeat(1_021)),
      "lit", StringValue.of("a".repeat(1_020)),
      "half", StringValue.of("a".repeat(700)),
      "bytes", StringValue.of("a".repeat(300)),
      "wide", new ListValue(java.util.Collections.nCopies(100, new IntegerValue(1))));

  @Test
  void mapIndexSetChecksTheMapLimit() {
    assertRaisesQuota("m = []; for i in [1..1000] m[i] = i; endfor return m;");
  }

  @Test
  void mapIndexSetPastTheLimitAbortsWhenNotCatchable() {
    VmState state = run("m = []; try for i in [1..1000] m[i] = i; endfor "
        + "except (ANY) return 0; endtry", false);
    assertEquals(VmState.Outcome.SECONDS_EXHAUSTED, state.outcome());
  }

  @Test
  void listIndexSetChecksTheListLimit() {
    assertRaisesListQuota("x = {0}; x[1] = wide; return x;");
  }

  @Test
  void listRangeSetChecksTheListLimit() {
    assertRaisesListQuota("x = {0}; x[1..1] = wide; return x;");
  }

  @Test
  void mapRangeSetChecksTheMapLimit() {
    assertRaisesQuota("m = [1 -> 1, 2 -> half]; m[1..1] = [1 -> half]; return m;");
  }

  @Test
  void mapLiteralChecksEachPartialMap() {
    assertRaisesQuota("return [1 -> big];");
    // The first insertion is already too large, although the finished map would fit.
    assertRaisesQuota("return [1 -> big, 1 -> 0];");
  }

  @Test
  void mapLiteralSizesAReplacedKeyOnce() {
    assertReturns(new IntegerValue(1), "return length([1 -> half, 1 -> half]);");
  }

  @Test
  void decodeBinaryChecksTheListLimit() {
    assertRaisesListQuota("return decode_binary(bytes, 1);");
    assertReturns(new IntegerValue(1), "return length(decode_binary(bytes));");
  }

  @Test
  void stringBuildingBuiltinsCheckTheStringLimit() {
    assertReturns(new IntegerValue(1_021), "return length(tostr(fit));");
    assertRaisesQuota("return tostr(big);");
    assertRaisesQuota("return tostr(fit, \"a\");");
    assertRaisesQuota("return toliteral(lit);");
    assertRaisesQuota("return strsub(half, \"a\", \"aa\");");
    assertRaisesQuota("return chr(big);");
    assertRaisesQuota("return encode_binary(big);");
    assertRaisesQuota("x = {}; for i in [1..400] x = {@x, 1}; endfor return encode_binary(x);");
  }

  @Test
  void binaryEncodersRaiseTheQuotaBeforeALaterInvalidElement() {
    assertRaisesQuota("return encode_binary(big, -1);");
    assertRaisesQuota("return chr(big, -1);");
    assertReturns(ErrorValue.E_INVARG, "return `encode_binary(\"a\", -1) ! ANY';");
  }

  @Test
  void valueHashesCheckTheLiteralBeforeTheAlgorithmAndKey() {
    assertRaisesQuota("return value_hash(lit);");
    assertRaisesQuota("return value_hash(lit, \"bogus\");");
    assertRaisesQuota("return value_hmac(lit, \"key\");");
    assertRaisesQuota("return value_hmac(lit, \"~ZZ\");");
  }

  /** The list limit stays high so argument lists and list literals cannot raise the quota. */
  private static void assertRaisesQuota(String code) {
    assertReturns(ErrorValue.E_QUOTA, "try " + code + " except e (ANY) return e[1]; endtry");
  }

  private static void assertRaisesListQuota(String code) {
    String guarded = "try " + code + " except e (ANY) return e[1]; endtry";
    VmState state = run(guarded, true, 1);
    assertEquals(VmState.Outcome.RETURNED, state.outcome(), code);
    assertEquals(ErrorValue.E_QUOTA, state.returnValue().orElseThrow(), code);
  }

  private static void assertReturns(MooValue expected, String code) {
    VmState state = run(code, true);
    assertEquals(VmState.Outcome.RETURNED, state.outcome(), code);
    assertEquals(expected, state.returnValue().orElseThrow(), code);
  }

  private static VmState run(String code, boolean catchable) {
    return run(code, catchable, 1_000_000);
  }

  private static VmState run(String code, boolean catchable, long listLimit) {
    WorldObject system = new WorldObject(0, "System", ObjectFlags.FLAG_WIZARD, 0, -1, -1,
        List.of(), List.of(), List.of(),
        List.of(property("server_options", new ObjectValue(1))));
    WorldObject options = new WorldObject(1, "Options", 0, 0, -1, -1, List.of(), List.of(), List.of(),
        List.of(property("max_string_concat", new IntegerValue(1)),
            property("max_list_value_bytes", new IntegerValue(listLimit)),
            property("max_map_value_bytes", new IntegerValue(1)),
            property("max_concat_catchable", new IntegerValue(catchable ? 1 : 0))));
    BytecodeProgram program = new MooCompiler().compile(code);
    VmState state = new VmState(new TaskOrigin(LOCALS, 0, new ObjectValue(0), "", "", true),
        new TaskBudget(60_000, 5, 50));
    BuiltinCatalog builtins = new BuiltinCatalog(BuiltinHosts.builder().build());
    try (WorldTxn transaction = new WorldTxn(List.of(), List.of(system, options)).begin()) {
      new MooVm().execute(program, state, transaction, builtins, builtins.hosts(), 0);
    }
    return state;
  }

  private static WorldProperty property(String name, MooValue value) {
    return new WorldProperty(name, value, 0, new PropertyPerms(0), false, true);
  }
}
