package world.mongoose.banteng.vm;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import world.mongoose.banteng.builtin.BuiltinCatalog;
import world.mongoose.banteng.builtin.BuiltinHosts;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.bytecode.BytecodeProgram;
import world.mongoose.banteng.bytecode.BytecodeProgram.Instruction;
import world.mongoose.banteng.bytecode.BytecodeProgram.Opcode;
import world.mongoose.banteng.bytecode.MooCompiler;
import world.mongoose.banteng.syntax.Ast;
import world.mongoose.banteng.syntax.MooParser;
import world.mongoose.banteng.syntax.MooUnparser;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.BooleanValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.FloatValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.value.MooValue.WaifValue;
import world.mongoose.banteng.value.ValueSemantics;
import world.mongoose.banteng.world.ArgSpec;
import world.mongoose.banteng.world.PropertyPerms;
import world.mongoose.banteng.world.VerbPerms;
import world.mongoose.banteng.world.ObjectFlags;
import world.mongoose.banteng.world.WorldAnonymousObject;
import world.mongoose.banteng.world.WorldObject;
import world.mongoose.banteng.world.WorldProperty;
import world.mongoose.banteng.world.WorldTxn;
import world.mongoose.banteng.world.WorldVerb;
import org.junit.jupiter.api.Test;

final class MooVmTest {
  @Test
  void nonDebugActivationTurnsFailuresIntoValuesWithoutEnteringHandlers() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                "try x = 1 + \"wrong\"; except (ANY) return \"caught\"; endtry "
                    + "return {x, raise(E_PERM), 7};");
    VmState state =
        new VmState(new TaskOrigin(Map.of("this", new ObjectValue(-1), "player", new ObjectValue(8)), 8, new ObjectValue(-1),
        TaskOrigin.calledVerb(Map.of("this", new ObjectValue(-1), "player", new ObjectValue(8))), TaskOrigin.calledVerb(Map.of("this", new ObjectValue(-1), "player", new ObjectValue(8))), false), new TaskBudget(10_000, 5, 64));

    try (WorldTxn transaction = new WorldTxn(List.of(), List.of()).begin()) {
      new MooVm().execute(program, state, transaction, new BuiltinCatalog(BuiltinHosts.builder().build()), BuiltinHosts.builder().build(), 1);
    }

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(ErrorValue.E_TYPE, ErrorValue.E_PERM, new IntegerValue(7))),
        state.returnValue().orElseThrow());
  }

  @Test
  void nonDebugActivationContinuesAfterARejectedArgumentList() {
    WorldObject system = new WorldObject(0, "System", 0, 0, -1, -1, List.of(), List.of(), List.of(),
        List.of(new WorldProperty("server_options", new ObjectValue(1), 0, new PropertyPerms(0), false, true)));
    WorldObject options = new WorldObject(1, "Options", 0, 0, -1, -1, List.of(), List.of(), List.of(),
        List.of(new WorldProperty("max_list_value_bytes", new IntegerValue(1100), 0, new PropertyPerms(0), false, true),
            new WorldProperty("max_concat_catchable", new IntegerValue(1), 0, new PropertyPerms(0), false, true)));
    var program = new MooCompiler().compile("mark = 0; result = equal(x, x, mark = 1); return {result, mark};");
    var state = new VmState(new TaskOrigin(Map.of("x", text("x".repeat(600))), 0,
        new ObjectValue(0), "", "", false), new TaskBudget(60_000, 5, 50));
    executeAndClose(program, state, new WorldTxn(List.of(), List.of(system, options)),
        new BuiltinCatalog(BuiltinHosts.builder().build()));
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new ListValue(List.of(ErrorValue.E_TYPE, new IntegerValue(1))),
        state.returnValue().orElseThrow());
  }

  @Test
  void sqliteDistinguishesEmptyQueriesFromEmptyPreparedStatements() {
    var program = new MooCompiler().compile("""
        set_thread_mode(0);
        db = sqlite_open(":memory:");
        r = {sqlite_execute(db, "", {}), sqlite_execute(db, "  -- comment", {1}),
             sqlite_query(db, ""), sqlite_query(db, " ; ")};
        sqlite_close(db);
        return r;
        """);
    WorldObject wizard = new WorldObject(0, "Wizard", ObjectFlags.FLAG_WIZARD, 0, -1, -1,
        List.of(), List.of(), List.of(), List.of());
    VmState state = new VmState(new TaskOrigin(Map.of(), 0, new ObjectValue(0), "", "", true),
        new TaskBudget(60_000, 5, 50));
    executeAndClose(program, state, new WorldTxn(List.of(), List.of(wizard)),
        new BuiltinCatalog(BuiltinHosts.builder().build()));
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new ListValue(List.of(text("not an error"), text("not an error"),
        new ListValue(List.of()), new ListValue(List.of()))), state.returnValue().orElseThrow());
  }

  @Test
  void sqliteHandlesAreTakenByTheirLow32Bits() {
    var program = new MooCompiler().compile("""
        db = sqlite_open(":memory:");
        same = sqlite_info(db + 4294967296) == sqlite_info(db);
        try
          sqlite_close(db + 4294967301);
        except e (ANY)
        endtry
        sqlite_close(db + 4294967296);
        return {same, e[1..3], sqlite_handles()};
        """);
    WorldObject wizard = new WorldObject(0, "Wizard", ObjectFlags.FLAG_WIZARD, 0, -1, -1,
        List.of(), List.of(), List.of(), List.of());
    VmState state = new VmState(new TaskOrigin(Map.of(), 0, new ObjectValue(0), "", "", true),
        new TaskBudget(60_000, 5, 50));
    executeAndClose(program, state, new WorldTxn(List.of(), List.of(wizard)),
        new BuiltinCatalog(BuiltinHosts.builder().build()));
    assertEquals("{1, {E_INVARG, \"Invalid database handle\", 6}, {}}",
        state.returnValue().orElseThrow().toLiteral());
  }

  @Test
  void calledVerbUsesItsOwnDebugPermission() {
    WorldVerb nonDebug =
        new WorldVerb(
            "work",
            1,
            new VerbPerms(4),
            ArgSpec.NONE,
            -1,
            ArgSpec.NONE,
            "x = 1 + \"wrong\"; return {\"continued\", x};");
    WorldObject subject =
        new WorldObject(
            1, "subject", 1, 1, -1, -1, List.of(), List.of(), List.of(nonDebug), List.of());
    WorldTxn world = new WorldTxn(List.of(), List.of(subject));
    VmState state =
        new VmState(new TaskOrigin(Map.of("subject", new ObjectValue(1), "this", new ObjectValue(1)), 1, new ObjectValue(1),
        TaskOrigin.calledVerb(Map.of("subject", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("subject", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler().compile("return subject:work();"),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(text("continued"), ErrorValue.E_TYPE)),
        state.returnValue().orElseThrow());
  }

  @Test
  void structuredCatchReceivesCompleteDefaultErrorAndTraceback() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "try x = 1 / 0; except e (ANY) "
                        + "return {length(e), e[1], e[2], e[3], length(e[4]), "
                        + "length(e[4][1]), e[4][1][6]}; endtry"));
    VmState state =
        new VmState(new TaskOrigin(Map.of("this", new ObjectValue(-1), "player", new ObjectValue(8)), 8, new ObjectValue(-1),
        TaskOrigin.calledVerb(Map.of("this", new ObjectValue(-1), "player", new ObjectValue(8))), TaskOrigin.calledVerb(Map.of("this", new ObjectValue(-1), "player", new ObjectValue(8))), true), new TaskBudget(60_000, 5, 50));

    try (WorldTxn transaction = new WorldTxn(List.of(), List.of()).begin()) {
      new MooVm().execute(program, state, transaction, new BuiltinCatalog(BuiltinHosts.builder().build()), BuiltinHosts.builder().build(), 1);
    }

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(4),
                ErrorValue.E_DIV,
                StringValue.of("Division by zero"),
                new IntegerValue(0),
                new IntegerValue(1),
                new IntegerValue(6),
                new IntegerValue(1))),
        state.returnValue().orElseThrow());
  }

  @Test
  void ordinaryProgrammerCannotAssignProgrammerOrWizardBuiltInFlags() {
    WorldObject programmer =
        new WorldObject(
            1,
            "programmer",
            ObjectFlags.FLAG_PROGRAMMER,
            1,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            List.of());
    WorldTxn root = new WorldTxn(List.of(1L), List.of(programmer));
    MooVm vm = new MooVm();

    for (String property : List.of("wizard", "programmer")) {
      BytecodeProgram program =
          new MooCompiler()
              .compile(
                  MooParser.parse(
                      "try player."
                          + property
                          + " = 1; return E_NONE; except error (ANY) return error[1]; endtry"));
      VmState state =
          new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1)), 1, new ObjectValue(1),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

      try (WorldTxn transaction = root.begin()) {
        vm.execute(program, state, transaction, new BuiltinCatalog(BuiltinHosts.builder().build()), BuiltinHosts.builder().build(), 1);
        assertEquals(ObjectFlags.FLAG_PROGRAMMER, transaction.object(1).orElseThrow().flags());
      }

      assertEquals(VmState.Outcome.RETURNED, state.outcome());
      assertEquals(ErrorValue.E_PERM, state.returnValue().orElseThrow());
    }
  }

  @Test
  void registeredDefaultYinPreservesItsValueAndSuspensionThreshold() {
    BytecodeProgram program = new MooCompiler().compile(MooParser.parse("return yin();"));
    MooVm vm = new MooVm();
    WorldTxn root = new WorldTxn(List.of(), List.of());

    try (WorldTxn transaction = root.begin()) {
      VmState noYield = new VmState(new TaskOrigin(Map.of(), -1, new ObjectValue(-1), TaskOrigin.calledVerb(Map.of()), TaskOrigin.calledVerb(Map.of()), true),
        new TaskBudget(2_001, 5, 50));
      vm.execute(program, noYield, transaction, new BuiltinCatalog(BuiltinHosts.builder().build()), BuiltinHosts.builder().build(), 1);
      assertEquals(VmState.Outcome.RETURNED, noYield.outcome());
      assertEquals(new IntegerValue(0), noYield.returnValue().orElseThrow());

      VmState yielded = new VmState(new TaskOrigin(Map.of(), -1, new ObjectValue(-1), TaskOrigin.calledVerb(Map.of()), TaskOrigin.calledVerb(Map.of()), true),
        new TaskBudget(2_000, 5, 50));
      vm.execute(program, yielded, transaction, new BuiltinCatalog(BuiltinHosts.builder().build()), BuiltinHosts.builder().build(), 1);
      assertEquals(VmState.Outcome.SUSPENDED, yielded.outcome());
      assertEquals(0.0, yielded.suspensionDelaySeconds().orElseThrow());
    }
  }

  @Test
  void finalStraightLineReadsDropAnonymousAndWaifLocalsRegardlessOfSpelling() {
    WaifValue waif = new WaifValue(new ObjectValue(9), new ObjectValue(3));
    AnonymousObjectValue anonymous = new AnonymousObjectValue();

    for (Map.Entry<String, MooValue> example :
        Map.of(
                "waif", waif,
                "renamed_waif", waif,
                "anon", anonymous,
                "renamed_anon", anonymous)
            .entrySet()) {
      Map<String, MooValue> locals = suspendedLocalsAfterRead(example.getKey(), example.getValue());

      assertFalse(locals.containsKey(example.getKey()), example.getKey());
      assertEquals(example.getValue(), locals.get("preserved"), example.getKey());
    }
  }

  @Test
  void finalStraightLineReadDropsAListContainingAnAnonymousReference() {
    AnonymousObjectValue anonymous = new AnonymousObjectValue();
    ListValue containing = new ListValue(List.of(new IntegerValue(1), anonymous));

    Map<String, MooValue> locals = suspendedLocalsAfterRead("payload", containing);

    assertFalse(locals.containsKey("payload"));
    assertEquals(containing, locals.get("preserved"));
  }

  @Test
  void finalStraightLineReadDropsAMapContainingAWaifKey() {
    WaifValue waif = new WaifValue(new ObjectValue(9), new ObjectValue(3));
    MapValue containing = new MapValue(Map.of(waif, new IntegerValue(1)));

    Map<String, MooValue> locals = suspendedLocalsAfterRead("payload", containing);

    assertFalse(locals.containsKey("payload"));
    assertEquals(containing, locals.get("preserved"));
  }

  @Test
  void finalStraightLineReadDropsAMapContainingAnAnonymousValue() {
    AnonymousObjectValue anonymous = new AnonymousObjectValue();
    MapValue containing = new MapValue(Map.of(text("ordinary"), anonymous));

    Map<String, MooValue> locals = suspendedLocalsAfterRead("payload", containing);

    assertFalse(locals.containsKey("payload"));
    assertEquals(containing, locals.get("preserved"));
  }

  @Test
  void finalStraightLineReadsDropOrdinaryLocalsRegardlessOfSpelling() {
    MooValue ordinary =
        new ListValue(
            List.of(
                new IntegerValue(17),
                new MapValue(Map.of(text("ordinary"), new ObjectValue(3)))));

    for (String name : List.of("waif", "anon", "ordinary")) {
      Map<String, MooValue> locals = suspendedLocalsAfterRead(name, ordinary);

      assertFalse(locals.containsKey(name), name);
      assertEquals(ordinary, locals.get("preserved"), name);
    }
  }

  @Test
  void nonFinalReadRetainsAnonymousLocalAcrossSuspension() {
    AnonymousObjectValue anonymous = new AnonymousObjectValue();
    BytecodeProgram program =
        new MooCompiler().compile("preserved = subject; suspend(60); preserved = subject;");
    VmState state = new VmState(new TaskOrigin(Map.of("subject", anonymous), 3, new ObjectValue(0),
        TaskOrigin.calledVerb(Map.of("subject", anonymous)), TaskOrigin.calledVerb(Map.of("subject", anonymous)), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(program, state, new WorldTxn(List.of(), List.of()), new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.SUSPENDED, state.outcome());
    Map<String, MooValue> locals = state.snapshot().frames().getFirst().locals();
    assertEquals(anonymous, locals.get("subject"));
    assertEquals(anonymous, locals.get("preserved"));
  }

  @Test
  void routesSuspendedHostMooErrorDetailsThroughTheCapturedHandler() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "try return all_members(1, {1}); "
                        + "except error (E_INVARG) return error; endtry"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));
    MooVm vm = new MooVm();
    WorldTxn root = new WorldTxn(List.of(), List.of());
    StringValue message =
        StringValue.of("host failure");

    try (WorldTxn transaction = root.begin()) {
      vm.execute(program, state, transaction, new BuiltinCatalog(BuiltinHosts.builder().build()), BuiltinHosts.builder().build(), 1);
      assertEquals(VmState.Outcome.SUSPENDED, state.outcome());

      vm.resumeWithError(
          state,
          BuiltinResult.raised(
              ErrorValue.E_INVARG, message, new IntegerValue(17)),
          transaction);
      vm.execute(program, state, transaction, new BuiltinCatalog(BuiltinHosts.builder().build()), BuiltinHosts.builder().build(), 1);
    }

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                ErrorValue.E_INVARG,
                message,
                new IntegerValue(17),
                new ListValue(
                    List.of(
                        new ListValue(
                            List.of(
                                new ObjectValue(-1),
                                StringValue.of(new byte[0]),
                                new ObjectValue(-1),
                                new ObjectValue(-1),
                                new ObjectValue(-1),
                                new IntegerValue(1))))))),
        state.returnValue().orElseThrow());
  }

  @Test
  void executesDynamicSourceThroughParserCompilerAndExplicitVmState() {
    byte[] source = StringValue.of("return 1 + 1;").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.Binary addition =
        assertInstanceOf(Ast.Binary.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 13, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 12, 1, 8), addition.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    assertEquals("0 PUSH_INTEGER 1\n1 PUSH_INTEGER 1\n2 ADD\n3 RETURN", program.disassemble());
    assertEquals(0, state.instructionPointer());
    assertTrue(state.operandStack().isEmpty());
    assertEquals(VmState.Outcome.RUNNING, state.outcome());
    assertTrue(state.returnValue().isEmpty());

    new PureVmFixture().execute(program, state);

    assertEquals(4, state.instructionPointer());
    assertTrue(state.operandStack().isEmpty());
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(2), state.returnValue().orElseThrow());
  }

  @Test
  void executesToastBitwiseOperatorsAndShiftBoundaries() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "return {1 &. 2, 1 |. 2, 1 ^. 3, ~0, 1 << 63, ~0 >> 63, 1 << 64, "
                        + "`1 &. 1.0 ! E_TYPE => E_TYPE', "
                        + "`1 << -1 ! E_INVARG => E_INVARG', "
                        + "`1 >> 65 ! E_INVARG => E_INVARG'};"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(0),
                new IntegerValue(3),
                new IntegerValue(2),
                new IntegerValue(-1),
                new IntegerValue(Long.MIN_VALUE),
                new IntegerValue(1),
                new IntegerValue(0),
                ErrorValue.E_TYPE,
                ErrorValue.E_INVARG,
                ErrorValue.E_INVARG)),
        state.returnValue().orElseThrow());
    assertTrue(program.disassemble().contains("BITAND"));
    assertTrue(program.disassemble().contains("BITOR"));
    assertTrue(program.disassemble().contains("BITXOR"));
    assertTrue(program.disassemble().contains("BITSHL"));
    assertTrue(program.disassemble().contains("BITSHR"));
    assertTrue(program.disassemble().contains("COMPLEMENT"));
  }

  @Test
  void ordersFullWidthObjectsInScalarAndMapComparisons() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "values = [#0 -> \"small\", #4294967296 -> \"large\"]; "
                        + "return {#0 < #4294967296, #4294967296 > #0, "
                        + "length(values), values[#0], values[#4294967296]};"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        program, state, new WorldTxn(List.of(), List.of()), new BuiltinCatalog(BuiltinHosts.builder().build()));

    MooValue large = StringValue.of("large");
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(1),
                new IntegerValue(1),
                new IntegerValue(2),
                StringValue.of("small"),
                large)),
        state.returnValue().orElseThrow());
  }

  @Test
  void abortsAtZeroBeforeDispatchingTheCountedInstruction() {
    BytecodeProgram program = new MooCompiler().compile(MooParser.parse("x = 1; return x;"));
    VmState state = new VmState(new TaskOrigin(Map.of(), -1, new ObjectValue(-1),
        "", "", true), new TaskBudget(1, 0, 50));

    assertEquals(
        "0 PUSH_INTEGER 1\n1 DUP\n2 STORE_LOCAL 24\n3 POP\n4 PUSH_CLEAR 24\n5 RETURN",
        program.disassemble());

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.ABORTED, state.outcome());
    assertEquals(2, state.instructionPointer());
    assertEquals(0, state.budget().remainingTicks());
    assertTrue(state.returnValue().isEmpty());
    assertEquals(List.of("Task ran out of ticks"), state.effects().output());
  }

  @Test
  void tickExhaustionBypassesAnActiveAnyHandler() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "try i = 0; while (1) i = i + 1; endwhile "
                        + "except (ANY) return \"caught\"; endtry return \"completed\";"));
    VmState state = new VmState(new TaskOrigin(Map.of(), -1, new ObjectValue(-1),
        "", "", true), new TaskBudget(3, 0, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.ABORTED, state.outcome());
    assertEquals(0, state.budget().remainingTicks());
    assertTrue(state.returnValue().isEmpty());
    assertEquals(List.of("Task ran out of ticks"), state.effects().output());
  }

  @Test
  void uncatchableBuiltinConstructionLimitAbortsAsSecondsExhaustion() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "try return random_bytes(10000); "
                        + "except (ANY) return \"caught\"; endtry"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));
    WorldObject system =
        new WorldObject(
            0,
            "System",
            0,
            1,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new WorldProperty(
                    "server_options",
                    new ObjectValue(3),
                    1,
                    new PropertyPerms(0),
                    false,
                    true)));
    WorldObject options =
        new WorldObject(
            3,
            "Options",
            0,
            1,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new WorldProperty(
                    "max_string_concat",
                    new IntegerValue(1_021),
                    1,
                    new PropertyPerms(0),
                    false,
                    true)));

    executeAndClose(
        program,
        state,
        new WorldTxn(List.of(), List.of(system, options)),
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.SECONDS_EXHAUSTED, state.outcome());
    assertTrue(state.returnValue().isEmpty());
    assertEquals(List.of("Task ran out of seconds"), state.effects().output());
  }

  @Test
  void builtinArgumentListConstructionEnforcesTheCatchableListValueLimit() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "try x = {}; for i in [1..90] x = setadd(x, i); endfor "
                        + "return E_NONE; except error (E_QUOTA) return error[1]; endtry"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));
    WorldObject system =
        new WorldObject(
            0,
            "System",
            0,
            1,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new WorldProperty(
                    "server_options",
                    new ObjectValue(3),
                    1,
                    new PropertyPerms(0),
                    false,
                    true)));
    WorldObject options =
        new WorldObject(
            3,
            "Options",
            0,
            1,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new WorldProperty(
                    "max_list_value_bytes",
                    new IntegerValue(1_488),
                    1,
                    new PropertyPerms(0),
                    false,
                    true),
                new WorldProperty(
                    "max_concat_catchable",
                    new IntegerValue(1),
                    1,
                    new PropertyPerms(0),
                    false,
                    true)));

    executeAndClose(
        program,
        state,
        new WorldTxn(List.of(), List.of(system, options)),
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(ErrorValue.E_QUOTA, state.returnValue().orElseThrow());
  }

  @Test
  void comparesErrorValuesByTheirNumericCodes() {
    byte[] source = StringValue.of("return E_NONE < E_TYPE;").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.Binary comparison =
        assertInstanceOf(Ast.Binary.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 23, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 22, 1, 8), comparison.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        "0 PUSH_ERROR E_NONE\n1 PUSH_ERROR E_TYPE\n2 LESS_THAN\n3 RETURN",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(1), state.returnValue().orElseThrow());
  }

  @Test
  void comparesTwoBooleansRelationallyAsTheSameDefaultZeroValue() {
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "return {false < true, false <= true, false > true, false >= true, "
                        + "true < false, true <= false, true > false, true >= false};"));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(0),
                new IntegerValue(1),
                new IntegerValue(0),
                new IntegerValue(1),
                new IntegerValue(0),
                new IntegerValue(1),
                new IntegerValue(0),
                new IntegerValue(1))),
        state.returnValue().orElseThrow());
  }

  @Test
  void comparesTwoAnonymousValuesRelationallyAsTheSameDefaultZeroValue() {
    Map<String, MooValue> locals =
        Map.of("first", new AnonymousObjectValue(), "second", new AnonymousObjectValue());
    VmState state = new VmState(new TaskOrigin(locals, 0, new ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "return {first < second, first <= second, first > second, first >= second, "
                        + "second < first, second <= first, second > first, second >= first};"));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(0),
                new IntegerValue(1),
                new IntegerValue(0),
                new IntegerValue(1),
                new IntegerValue(0),
                new IntegerValue(1),
                new IntegerValue(0),
                new IntegerValue(1))),
        state.returnValue().orElseThrow());
  }

  @Test
  void chrProducesTheRequestedLatin1ByteThroughBuiltinDispatch() {
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler().compile(MooParser.parse("return encode_binary(chr(200));")),
        state,
        new WorldTxn(List.of(), List.of()),
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        StringValue.of("~C8"),
        state.returnValue().orElseThrow());
  }

  @Test
  void objectMapKeysUseToastComparatorIdentityThroughBuiltinDispatch() {
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "mapping = [#0 -> \"small\", #4294967296 -> \"large\"]; "
                        + "return {length(mapping), mapping[#0], mapping[#4294967296]};")),
        state,
        new WorldTxn(List.of(), List.of()),
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(2),
                StringValue.of("small"),
                StringValue.of("large"))),
        state.returnValue().orElseThrow());
  }

  @Test
  void executesIfBranchThroughTheCompleteControlFlowPipeline() {
    byte[] source = StringValue.of("if (1) return 2; endif").bytes();
    Ast.Program syntax = parse(source);
    Ast.If ifStatement = assertInstanceOf(Ast.If.class, syntax.statements().getFirst());
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, ifStatement.body().getFirst());
    assertEquals(new Ast.SourceSpan(0, 22, 1, 1), ifStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 16, 1, 8), returnStatement.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 JUMP_IF_FALSE 5
        2 PUSH_INTEGER 2
        3 RETURN
        4 JUMP 5
        5 PUSH_INTEGER 0
        6 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(2), state.returnValue().orElseThrow());
  }

  @Test
  void executesTernaryThroughTheCompleteControlFlowPipeline() {
    byte[] source = StringValue.of("return 1 ? 2 | 3;").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.Ternary ternary =
        assertInstanceOf(Ast.Ternary.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 17, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 16, 1, 8), ternary.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 JUMP_IF_FALSE 4
        2 PUSH_INTEGER 2
        3 JUMP 5
        4 PUSH_INTEGER 3
        5 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(2), state.returnValue().orElseThrow());
  }

  @Test
  void executesNamedWhileBreakAndContinueThroughTheCompleteControlFlowPipeline() {
    byte[] source =
        StringValue.of("""
        x = 0;
        y = 0;
        while loop (x < 6)
          x = x + 1;
          if (x == 2)
            continue loop;
          endif
          y = y + 1;
          if (x == 4)
            break loop;
          endif
        endwhile
        return {x, y};""").bytes();
    Ast.Program syntax = parse(source);
    Ast.While whileStatement = assertInstanceOf(Ast.While.class, syntax.statements().get(2));
    assertEquals("loop", whileStatement.loopVariable().orElseThrow());
    assertEquals(StringValue.of(source).text(), MooUnparser.unparse(syntax));

    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));
    new PureVmFixture().execute(new MooCompiler().compile(syntax), state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(new IntegerValue(4), new IntegerValue(3))),
        state.returnValue().orElseThrow());
  }

  @Test
  void executesUnnamedWhileBreakAndContinueThroughTheCompleteControlFlowPipeline() {
    byte[] source =
        StringValue.of("""
        x = 0;
        y = 0;
        while (x < 6)
          x = x + 1;
          if (x == 2)
            continue;
          endif
          y = y + 1;
          if (x == 4)
            break;
          endif
        endwhile
        return {x, y};""").bytes();
    Ast.Program syntax = parse(source);
    Ast.While whileStatement = assertInstanceOf(Ast.While.class, syntax.statements().get(2));
    assertTrue(whileStatement.loopVariable().isEmpty());
    assertEquals(StringValue.of(source).text(), MooUnparser.unparse(syntax));

    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));
    new PureVmFixture().execute(new MooCompiler().compile(syntax), state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(new IntegerValue(4), new IntegerValue(3))),
        state.returnValue().orElseThrow());
  }

  @Test
  void iteratesStringBytesThroughTheCompleteControlFlowPipeline() {
    byte[] source =
        StringValue.of("""
        x = {};
        for i in ("12345")
          x = {@x, i};
        endfor
        return x;""").bytes();
    Ast.Program syntax = parse(source);
    Ast.For forStatement = assertInstanceOf(Ast.For.class, syntax.statements().get(1));
    assertEquals("i", forStatement.variable());
    assertInstanceOf(Ast.StringLiteral.class, forStatement.iterable());
    assertInstanceOf(Ast.ExpressionStatement.class, forStatement.body().getFirst());
    assertEquals(
        """
        x = {};
        for i in ("12345")
          x = {@x, i};
        endfor
        return x;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 BUILD_LIST 0
        1 DUP
        2 STORE_LOCAL 24
        3 POP
        4 PUSH_STRING 12345
        5 ITERATE 14 i
        6 PUSH_CLEAR 24
        7 LIST_EXTEND 1
        8 LOAD_LOCAL 25
        9 LIST_APPEND 0
        10 DUP
        11 STORE_LOCAL 24
        12 POP
        13 JUMP 5
        14 LEAVE_LOOP 5
        15 PUSH_CLEAR 24
        16 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                StringValue.of(new byte[] {'1'}),
                StringValue.of(new byte[] {'2'}),
                StringValue.of(new byte[] {'3'}),
                StringValue.of(new byte[] {'4'}),
                StringValue.of(new byte[] {'5'}))),
        state.returnValue().orElseThrow());
  }

  @Test
  void iteratesIntegerRangesThroughTheCompleteControlFlowPipeline() {
    byte[] source =
        StringValue.of("""
        ascending = 0;
        for i in [1..5]
          ascending = ascending + i;
        endfor
        reversed = 0;
        for i in [5..1]
          reversed = reversed + i;
        endfor
        single = 0;
        for i in [3..3]
          single = i;
        endfor
        return {ascending, reversed, single};""").bytes();
    Ast.Program syntax = parse(source);
    Ast.For ascending = assertInstanceOf(Ast.For.class, syntax.statements().get(1));
    assertEquals(new Ast.IntegerLiteral(1), ascending.iterable());
    assertEquals(new Ast.IntegerLiteral(5), ascending.rangeEnd().orElseThrow());
    assertEquals(StringValue.of(source).text(), MooUnparser.unparse(syntax));

    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));
    new PureVmFixture().execute(new MooCompiler().compile(syntax), state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(new IntegerValue(15), new IntegerValue(0), new IntegerValue(3))),
        state.returnValue().orElseThrow());
  }

  @Test
  void bindsStringBytesAndIndexesThroughTheCompleteControlFlowPipeline() {
    byte[] source =
        StringValue.of("""
        x = {};
        for i, j in ("12")
          x = {@x, {i, j}};
        endfor
        return x;""").bytes();
    Ast.Program syntax = parse(source);
    Ast.For forStatement = assertInstanceOf(Ast.For.class, syntax.statements().get(1));
    assertEquals("i", forStatement.variable());
    assertEquals("j", forStatement.indexVariable().orElseThrow());
    assertInstanceOf(Ast.StringLiteral.class, forStatement.iterable());
    assertInstanceOf(Ast.ExpressionStatement.class, forStatement.body().getFirst());
    assertEquals(
        """
        x = {};
        for i, j in ("12")
          x = {@x, {i, j}};
        endfor
        return x;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 BUILD_LIST 0
        1 DUP
        2 STORE_LOCAL 24
        3 POP
        4 PUSH_STRING 12
        5 ITERATE 17 i,j
        6 PUSH_CLEAR 24
        7 LIST_EXTEND 1
        8 LOAD_LOCAL 25
        9 LIST_APPEND 1
        10 LOAD_LOCAL 26
        11 LIST_APPEND 0
        12 LIST_APPEND 0
        13 DUP
        14 STORE_LOCAL 24
        15 POP
        16 JUMP 5
        17 LEAVE_LOOP 5
        18 PUSH_CLEAR 24
        19 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new ListValue(
                    List.of(StringValue.of(new byte[] {'1'}), new IntegerValue(1))),
                new ListValue(
                    List.of(StringValue.of(new byte[] {'2'}), new IntegerValue(2))))),
        state.returnValue().orElseThrow());
  }

  @Test
  void iteratesMapValuesInKeyOrderThroughTheCompleteControlFlowPipeline() {
    byte[] source =
        StringValue.of("""
        x = {};
        for v in (["b" -> 2, "a" -> 1])
          x = {@x, v};
        endfor
        return x;""").bytes();
    Ast.Program syntax = parse(source);
    Ast.For forStatement = assertInstanceOf(Ast.For.class, syntax.statements().get(1));
    assertEquals("v", forStatement.variable());
    assertTrue(forStatement.indexVariable().isEmpty());
    assertInstanceOf(Ast.MapLiteral.class, forStatement.iterable());
    assertInstanceOf(Ast.ExpressionStatement.class, forStatement.body().getFirst());
    assertEquals(
        """
        x = {};
        for v in (["b" -> 2, "a" -> 1])
          x = {@x, v};
        endfor
        return x;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 BUILD_LIST 0
        1 DUP
        2 STORE_LOCAL 24
        3 POP
        4 PUSH_INTEGER 2
        5 PUSH_STRING b
        6 PUSH_INTEGER 1
        7 PUSH_STRING a
        8 BUILD_MAP 2
        9 ITERATE 18 v
        10 PUSH_CLEAR 24
        11 LIST_EXTEND 1
        12 LOAD_LOCAL 25
        13 LIST_APPEND 0
        14 DUP
        15 STORE_LOCAL 24
        16 POP
        17 JUMP 9
        18 LEAVE_LOOP 9
        19 PUSH_CLEAR 24
        20 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(new IntegerValue(1), new IntegerValue(2))),
        state.returnValue().orElseThrow());
  }

  @Test
  void bindsMapValuesAndKeysThroughTheCompleteControlFlowPipeline() {
    byte[] source =
        StringValue.of("""
        x = {};
        for v, k in (["b" -> 2, "a" -> 1])
          x = {@x, {v, k}};
        endfor
        return x;""").bytes();
    Ast.Program syntax = parse(source);
    Ast.For forStatement = assertInstanceOf(Ast.For.class, syntax.statements().get(1));
    assertEquals("v", forStatement.variable());
    assertEquals("k", forStatement.indexVariable().orElseThrow());
    assertInstanceOf(Ast.MapLiteral.class, forStatement.iterable());
    assertInstanceOf(Ast.ExpressionStatement.class, forStatement.body().getFirst());
    assertEquals(
        """
        x = {};
        for v, k in (["b" -> 2, "a" -> 1])
          x = {@x, {v, k}};
        endfor
        return x;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 BUILD_LIST 0
        1 DUP
        2 STORE_LOCAL 24
        3 POP
        4 PUSH_INTEGER 2
        5 PUSH_STRING b
        6 PUSH_INTEGER 1
        7 PUSH_STRING a
        8 BUILD_MAP 2
        9 ITERATE 21 v,k
        10 PUSH_CLEAR 24
        11 LIST_EXTEND 1
        12 LOAD_LOCAL 25
        13 LIST_APPEND 1
        14 LOAD_LOCAL 26
        15 LIST_APPEND 0
        16 LIST_APPEND 0
        17 DUP
        18 STORE_LOCAL 24
        19 POP
        20 JUMP 9
        21 LEAVE_LOOP 9
        22 PUSH_CLEAR 24
        23 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new ListValue(
                    List.of(new IntegerValue(1), StringValue.of(new byte[] {'a'}))),
                new ListValue(
                    List.of(new IntegerValue(2), StringValue.of(new byte[] {'b'}))))),
        state.returnValue().orElseThrow());
  }

  @Test
  void breaksNamedForLoopThroughTheCompleteControlFlowPipeline() {
    byte[] source =
        StringValue.of("""
        x = {};
        for i in ({1, 2, 3})
          if (i > 2)
            break i;
          endif
          x = {@x, i};
        endfor
        return x;""").bytes();
    Ast.Program syntax = parse(source);
    Ast.For forStatement = assertInstanceOf(Ast.For.class, syntax.statements().get(1));
    Ast.If ifStatement = assertInstanceOf(Ast.If.class, forStatement.body().getFirst());
    Ast.Break breakStatement = assertInstanceOf(Ast.Break.class, ifStatement.body().getFirst());
    assertEquals("i", breakStatement.loopVariable().orElseThrow());
    assertEquals(
        """
        x = {};
        for i in ({1, 2, 3})
          if (i > 2)
            break i;
          endif
          x = {@x, i};
        endfor
        return x;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 BUILD_LIST 0
        1 DUP
        2 STORE_LOCAL 24
        3 POP
        4 PUSH_INTEGER 1
        5 LIST_APPEND 1
        6 PUSH_INTEGER 2
        7 LIST_APPEND 0
        8 PUSH_INTEGER 3
        9 LIST_APPEND 0
        10 ITERATE 25 i
        11 LOAD_LOCAL 25
        12 PUSH_INTEGER 2
        13 GREATER_THAN
        14 JUMP_IF_FALSE 17
        15 JUMP 25
        16 JUMP 17
        17 PUSH_CLEAR 24
        18 LIST_EXTEND 1
        19 LOAD_LOCAL 25
        20 LIST_APPEND 0
        21 DUP
        22 STORE_LOCAL 24
        23 POP
        24 JUMP 10
        25 LEAVE_LOOP 10
        26 PUSH_CLEAR 24
        27 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(new IntegerValue(1), new IntegerValue(2))),
        state.returnValue().orElseThrow());
  }

  @Test
  void breaksForLoopNamedByItsSecondVariableThroughTheCompleteControlFlowPipeline() {
    byte[] source =
        StringValue.of("""
        x = {};
        for i, j in ({"1", "2", "3", "4", "5"})
          if (j > 2)
            break j;
          endif
          x = {@x, i};
        endfor
        return x;""").bytes();
    Ast.Program syntax = parse(source);
    Ast.For forStatement = assertInstanceOf(Ast.For.class, syntax.statements().get(1));
    assertEquals("j", forStatement.indexVariable().orElseThrow());
    Ast.If ifStatement = assertInstanceOf(Ast.If.class, forStatement.body().getFirst());
    Ast.Break breakStatement = assertInstanceOf(Ast.Break.class, ifStatement.body().getFirst());
    assertEquals("j", breakStatement.loopVariable().orElseThrow());
    assertEquals(
        """
        x = {};
        for i, j in ({"1", "2", "3", "4", "5"})
          if (j > 2)
            break j;
          endif
          x = {@x, i};
        endfor
        return x;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 BUILD_LIST 0
        1 DUP
        2 STORE_LOCAL 24
        3 POP
        4 PUSH_STRING 1
        5 LIST_APPEND 1
        6 PUSH_STRING 2
        7 LIST_APPEND 0
        8 PUSH_STRING 3
        9 LIST_APPEND 0
        10 PUSH_STRING 4
        11 LIST_APPEND 0
        12 PUSH_STRING 5
        13 LIST_APPEND 0
        14 ITERATE 29 i,j
        15 LOAD_LOCAL 25
        16 PUSH_INTEGER 2
        17 GREATER_THAN
        18 JUMP_IF_FALSE 21
        19 JUMP 29
        20 JUMP 21
        21 PUSH_CLEAR 24
        22 LIST_EXTEND 1
        23 LOAD_LOCAL 26
        24 LIST_APPEND 0
        25 DUP
        26 STORE_LOCAL 24
        27 POP
        28 JUMP 14
        29 LEAVE_LOOP 14
        30 PUSH_CLEAR 24
        31 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                StringValue.of(new byte[] {'1'}), StringValue.of(new byte[] {'2'}))),
        state.returnValue().orElseThrow());
  }

  @Test
  void continuesNamedForLoopThroughTheCompleteControlFlowPipeline() {
    byte[] source =
        StringValue.of("""
        x = {};
        for i in ({1, 2, 3, 4, 5})
          if (i < 3)
            continue i;
          endif
          x = {@x, i};
        endfor
        return x;""").bytes();
    Ast.Program syntax = parse(source);
    Ast.For forStatement = assertInstanceOf(Ast.For.class, syntax.statements().get(1));
    Ast.If ifStatement = assertInstanceOf(Ast.If.class, forStatement.body().getFirst());
    Ast.Continue continueStatement =
        assertInstanceOf(Ast.Continue.class, ifStatement.body().getFirst());
    assertEquals("i", continueStatement.loopVariable().orElseThrow());
    assertEquals(
        """
        x = {};
        for i in ({1, 2, 3, 4, 5})
          if (i < 3)
            continue i;
          endif
          x = {@x, i};
        endfor
        return x;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 BUILD_LIST 0
        1 DUP
        2 STORE_LOCAL 24
        3 POP
        4 PUSH_INTEGER 1
        5 LIST_APPEND 1
        6 PUSH_INTEGER 2
        7 LIST_APPEND 0
        8 PUSH_INTEGER 3
        9 LIST_APPEND 0
        10 PUSH_INTEGER 4
        11 LIST_APPEND 0
        12 PUSH_INTEGER 5
        13 LIST_APPEND 0
        14 ITERATE 29 i
        15 LOAD_LOCAL 25
        16 PUSH_INTEGER 3
        17 LESS_THAN
        18 JUMP_IF_FALSE 21
        19 JUMP 14
        20 JUMP 21
        21 PUSH_CLEAR 24
        22 LIST_EXTEND 1
        23 LOAD_LOCAL 25
        24 LIST_APPEND 0
        25 DUP
        26 STORE_LOCAL 24
        27 POP
        28 JUMP 14
        29 LEAVE_LOOP 14
        30 PUSH_CLEAR 24
        31 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(new IntegerValue(3), new IntegerValue(4), new IntegerValue(5))),
        state.returnValue().orElseThrow());
  }

  @Test
  void comparesStringOrderingCaseInsensitively() {
    byte[] source = StringValue.of("return \"a\" < \"B\";").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.Binary comparison =
        assertInstanceOf(Ast.Binary.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 17, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 16, 1, 8), comparison.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals("0 PUSH_STRING a\n1 PUSH_STRING B\n2 LESS_THAN\n3 RETURN", program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(1), state.returnValue().orElseThrow());
  }

  @Test
  void concatenatesListsThroughTheCompleteCollectionPipeline() {
    byte[] source = StringValue.of("return {1, 2} + {3, 4};").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.Binary addition =
        assertInstanceOf(Ast.Binary.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 23, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 22, 1, 8), addition.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 LIST_APPEND 1
        2 PUSH_INTEGER 2
        3 LIST_APPEND 0
        4 PUSH_INTEGER 3
        5 LIST_APPEND 1
        6 PUSH_INTEGER 4
        7 LIST_APPEND 0
        8 ADD
        9 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(1),
                new IntegerValue(2),
                new IntegerValue(3),
                new IntegerValue(4))),
        state.returnValue().orElseThrow());
  }

  @Test
  void appendsAValueToAListThroughTheCompleteCollectionPipeline() {
    byte[] source = StringValue.of("return {1, 2} + 3;").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.Binary addition =
        assertInstanceOf(Ast.Binary.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 18, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 17, 1, 8), addition.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 LIST_APPEND 1
        2 PUSH_INTEGER 2
        3 LIST_APPEND 0
        4 PUSH_INTEGER 3
        5 ADD
        6 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(new IntegerValue(1), new IntegerValue(2), new IntegerValue(3))),
        state.returnValue().orElseThrow());
  }

  @Test
  void bindsARestVariableThroughTheCompleteScatterPipeline() {
    byte[] source =
        StringValue.of("{a, b, @c} = {1, 2, 3, 4, 5}; return {a, b, c};").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement assignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().getFirst());
    Ast.Assignment assignment =
        assertInstanceOf(Ast.Assignment.class, assignmentStatement.expression());
    assertInstanceOf(Ast.ScatterTarget.class, assignment.target());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(1),
                new IntegerValue(2),
                new ListValue(
                    List.of(
                        new IntegerValue(3),
                        new IntegerValue(4),
                        new IntegerValue(5))))),
        state.returnValue().orElseThrow());
  }

  @Test
  void bindsAPresentOptionalVariableThroughTheCompleteScatterPipeline() {
    byte[] source =
        StringValue.of("{a, ?b, c} = {1, 2, 3}; return {a, b, c};").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement assignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().getFirst());
    Ast.Assignment assignment =
        assertInstanceOf(Ast.Assignment.class, assignmentStatement.expression());
    assertInstanceOf(Ast.ScatterTarget.class, assignment.target());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(new IntegerValue(1), new IntegerValue(2), new IntegerValue(3))),
        state.returnValue().orElseThrow());
  }

  @Test
  void bindsADefaultForAMissingOptionalThroughTheCompleteScatterPipeline() {
    byte[] source =
        StringValue.of("{a, ?b = 99, c} = {1, 2}; return {a, b, c};").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement assignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().getFirst());
    Ast.Assignment assignment =
        assertInstanceOf(Ast.Assignment.class, assignmentStatement.expression());
    assertInstanceOf(Ast.ScatterTarget.class, assignment.target());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(new IntegerValue(1), new IntegerValue(99), new IntegerValue(2))),
        state.returnValue().orElseThrow());
  }

  @Test
  void evaluatesMapValuesBeforeKeysThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("trace = 0; mapping = [(trace = 1) -> (trace = 2)]; return trace;").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement mappingStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().get(1));
    Ast.Assignment mappingAssignment =
        assertInstanceOf(Ast.Assignment.class, mappingStatement.expression());
    Ast.MapLiteral map = assertInstanceOf(Ast.MapLiteral.class, mappingAssignment.value());
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().get(2));
    assertEquals(new Ast.SourceSpan(21, 49, 1, 22), map.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(51, 64, 1, 52), returnStatement.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 0
        1 DUP
        2 STORE_LOCAL 24
        3 POP
        4 PUSH_INTEGER 2
        5 DUP
        6 STORE_LOCAL 24
        7 PUSH_INTEGER 1
        8 DUP
        9 STORE_LOCAL 24
        10 BUILD_MAP 1
        11 DUP
        12 STORE_LOCAL 25
        13 POP
        14 PUSH_CLEAR 24
        15 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(1), state.returnValue().orElseThrow());
  }

  @Test
  void findsAValueInAMapThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("return 2 in [\"a\" -> 1, \"b\" -> 2, \"c\" -> 3];").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.Binary membership =
        assertInstanceOf(Ast.Binary.class, returnStatement.value().orElseThrow());
    Ast.MapLiteral map = assertInstanceOf(Ast.MapLiteral.class, membership.right());
    assertEquals(new Ast.SourceSpan(0, 43, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 42, 1, 8), membership.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(12, 42, 1, 13), map.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 2
        1 PUSH_INTEGER 1
        2 PUSH_STRING a
        3 PUSH_INTEGER 2
        4 PUSH_STRING b
        5 PUSH_INTEGER 3
        6 PUSH_STRING c
        7 BUILD_MAP 3
        8 IN
        9 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(2), state.returnValue().orElseThrow());
  }

  @Test
  void returnsAnInclusiveListRangeThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("return {\"one\", \"two\", \"three\"}[3..3];").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.RangeAccess range =
        assertInstanceOf(Ast.RangeAccess.class, returnStatement.value().orElseThrow());
    Ast.ListLiteral list = assertInstanceOf(Ast.ListLiteral.class, range.collection());
    Ast.IntegerLiteral start = assertInstanceOf(Ast.IntegerLiteral.class, range.start());
    Ast.IntegerLiteral end = assertInstanceOf(Ast.IntegerLiteral.class, range.end());
    assertEquals(new Ast.SourceSpan(0, 37, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 36, 1, 8), range.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 30, 1, 8), list.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(31, 32, 1, 32), start.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(34, 35, 1, 35), end.span().orElseThrow());
    assertEquals(
        "return {\"one\", \"two\", \"three\"}[3..3];", MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_STRING one
        1 LIST_APPEND 1
        2 PUSH_STRING two
        3 LIST_APPEND 0
        4 PUSH_STRING three
        5 LIST_APPEND 0
        6 ENTER_INDEX
        7 PUSH_INTEGER 3
        8 PUSH_INTEGER 3
        9 RANGE
        10 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(StringValue.of("three"))),
        state.returnValue().orElseThrow());
  }

  @Test
  void returnsAnEmptyListForAnInvertedRangeThroughTheCompleteCollectionPipeline() {
    byte[] source = StringValue.of("return {1, 2, 3}[17..12];").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.RangeAccess range =
        assertInstanceOf(Ast.RangeAccess.class, returnStatement.value().orElseThrow());
    Ast.ListLiteral list = assertInstanceOf(Ast.ListLiteral.class, range.collection());
    Ast.IntegerLiteral start = assertInstanceOf(Ast.IntegerLiteral.class, range.start());
    Ast.IntegerLiteral end = assertInstanceOf(Ast.IntegerLiteral.class, range.end());
    assertEquals(new Ast.SourceSpan(0, 25, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 24, 1, 8), range.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 16, 1, 8), list.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(17, 19, 1, 18), start.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(21, 23, 1, 22), end.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 LIST_APPEND 1
        2 PUSH_INTEGER 2
        3 LIST_APPEND 0
        4 PUSH_INTEGER 3
        5 LIST_APPEND 0
        6 ENTER_INDEX
        7 PUSH_INTEGER 17
        8 PUSH_INTEGER 12
        9 RANGE
        10 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new ListValue(List.of()), state.returnValue().orElseThrow());
  }

  @Test
  void emptySequenceBoundariesProduceZeroBeforeRangeAndIndexValidation() {
    Map<String, MooValue> ranges =
        Map.of(
            "return {}[1..$];", new ListValue(List.of()),
            "return {}[^..-1];", new ListValue(List.of()),
            "return \"\"[1..$];", StringValue.of(""),
            "return \"\"[^..-1];", StringValue.of(""),
            "return {7}[^..$];", new ListValue(List.of(new IntegerValue(7))),
            "return \"x\"[^..$];", StringValue.of("x"));
    for (Map.Entry<String, MooValue> test : ranges.entrySet()) {
      VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

      new PureVmFixture().execute(new MooCompiler().compile(parse(test.getKey())), state);

      assertEquals(VmState.Outcome.RETURNED, state.outcome(), test.getKey());
      assertEquals(test.getValue(), state.returnValue().orElseThrow(), test.getKey());
    }

    for (String source :
        List.of(
            "return {}[^];",
            "return {}[$];",
            "return \"\"[^];",
            "return \"\"[$];",
            "return [][^];",
            "return [][$];")) {
      VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

      new PureVmFixture().execute(new MooCompiler().compile(parse(source)), state);

      assertEquals(VmState.Outcome.ERRORED, state.outcome(), source);
      assertEquals(ErrorValue.E_RANGE, state.uncaughtError().orElseThrow(), source);
    }
  }

  @Test
  void replacesAListRangeThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("l = {1, 2, 3}; l[2..3] = {6, 7, 8, 9}; return l;").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement initialAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().getFirst());
    Ast.Assignment initialAssignment =
        assertInstanceOf(Ast.Assignment.class, initialAssignmentStatement.expression());
    Ast.ListLiteral initialList = assertInstanceOf(Ast.ListLiteral.class, initialAssignment.value());
    Ast.ExpressionStatement rangeAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().get(1));
    Ast.Assignment rangeAssignment =
        assertInstanceOf(Ast.Assignment.class, rangeAssignmentStatement.expression());
    Ast.ListLiteral replacement = assertInstanceOf(Ast.ListLiteral.class, rangeAssignment.value());
    Ast.Return returnStatement = assertInstanceOf(Ast.Return.class, syntax.statements().get(2));
    assertEquals("RangeTarget", rangeAssignment.target().getClass().getSimpleName());
    assertEquals(new Ast.SourceSpan(4, 13, 1, 5), initialList.span().orElseThrow());
    assertEquals(
        new Ast.SourceSpan(15, 38, 1, 16), rangeAssignmentStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(25, 37, 1, 26), replacement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(39, 48, 1, 40), returnStatement.span().orElseThrow());
    assertEquals(
        """
        l = {1, 2, 3};
        l[2..3] = {6, 7, 8, 9};
        return l;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 LIST_APPEND 1
        2 PUSH_INTEGER 2
        3 LIST_APPEND 0
        4 PUSH_INTEGER 3
        5 LIST_APPEND 0
        6 DUP
        7 STORE_LOCAL 24
        8 POP
        9 PUSH_CLEAR 24
        10 ENTER_INDEX
        11 PUSH_INTEGER 2
        12 PUSH_INTEGER 3
        13 PUSH_INTEGER 6
        14 LIST_APPEND 1
        15 PUSH_INTEGER 7
        16 LIST_APPEND 0
        17 PUSH_INTEGER 8
        18 LIST_APPEND 0
        19 PUSH_INTEGER 9
        20 LIST_APPEND 0
        21 PUT_TEMP
        22 SET_RANGE
        23 STORE_LOCAL 24
        24 PUSH_TEMP
        25 POP
        26 PUSH_CLEAR 24
        27 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertTrue(state.uncaughtError().isEmpty());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(1),
                new IntegerValue(6),
                new IntegerValue(7),
                new IntegerValue(8),
                new IntegerValue(9))),
        state.returnValue().orElseThrow());
  }

  @Test
  void insertsAtAnInvertedListRangeThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("l = {1, 6, 7, 8, 9}; l[2..1] = {10, \"foo\"}; return l;").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement initialAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().getFirst());
    Ast.Assignment initialAssignment =
        assertInstanceOf(Ast.Assignment.class, initialAssignmentStatement.expression());
    Ast.ListLiteral initialList = assertInstanceOf(Ast.ListLiteral.class, initialAssignment.value());
    Ast.ExpressionStatement rangeAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().get(1));
    Ast.Assignment rangeAssignment =
        assertInstanceOf(Ast.Assignment.class, rangeAssignmentStatement.expression());
    Ast.ListLiteral replacement = assertInstanceOf(Ast.ListLiteral.class, rangeAssignment.value());
    Ast.Return returnStatement = assertInstanceOf(Ast.Return.class, syntax.statements().get(2));
    assertEquals("RangeTarget", rangeAssignment.target().getClass().getSimpleName());
    assertEquals(new Ast.SourceSpan(4, 19, 1, 5), initialList.span().orElseThrow());
    assertEquals(
        new Ast.SourceSpan(21, 43, 1, 22), rangeAssignmentStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(31, 42, 1, 32), replacement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(44, 53, 1, 45), returnStatement.span().orElseThrow());
    assertEquals(
        """
        l = {1, 6, 7, 8, 9};
        l[2..1] = {10, "foo"};
        return l;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 LIST_APPEND 1
        2 PUSH_INTEGER 6
        3 LIST_APPEND 0
        4 PUSH_INTEGER 7
        5 LIST_APPEND 0
        6 PUSH_INTEGER 8
        7 LIST_APPEND 0
        8 PUSH_INTEGER 9
        9 LIST_APPEND 0
        10 DUP
        11 STORE_LOCAL 24
        12 POP
        13 PUSH_CLEAR 24
        14 ENTER_INDEX
        15 PUSH_INTEGER 2
        16 PUSH_INTEGER 1
        17 PUSH_INTEGER 10
        18 LIST_APPEND 1
        19 PUSH_STRING foo
        20 LIST_APPEND 0
        21 PUT_TEMP
        22 SET_RANGE
        23 STORE_LOCAL 24
        24 PUSH_TEMP
        25 POP
        26 PUSH_CLEAR 24
        27 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertTrue(state.uncaughtError().isEmpty());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(1),
                new IntegerValue(10),
                StringValue.of("foo"),
                new IntegerValue(6),
                new IntegerValue(7),
                new IntegerValue(8),
                new IntegerValue(9))),
        state.returnValue().orElseThrow());
  }

  @Test
  void assignsANestedStringRangeThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("l = {1, 10, \"foo\", 6, 7, 8, 9}; l[3][2..$] = \"u\"; return l;").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement initialAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().getFirst());
    Ast.Assignment initialAssignment =
        assertInstanceOf(Ast.Assignment.class, initialAssignmentStatement.expression());
    Ast.ListLiteral initialList = assertInstanceOf(Ast.ListLiteral.class, initialAssignment.value());
    Ast.ExpressionStatement rangeAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().get(1));
    Ast.Assignment rangeAssignment =
        assertInstanceOf(Ast.Assignment.class, rangeAssignmentStatement.expression());
    Ast.RangeTarget target = assertInstanceOf(Ast.RangeTarget.class, rangeAssignment.target());
    Ast.IndexAccess parent = assertInstanceOf(Ast.IndexAccess.class, target.collection());
    Ast.IntegerLiteral parentIndex = assertInstanceOf(Ast.IntegerLiteral.class, parent.index());
    Ast.IntegerLiteral start = assertInstanceOf(Ast.IntegerLiteral.class, target.start());
    Ast.LastIndex end = assertInstanceOf(Ast.LastIndex.class, target.end());
    Ast.StringLiteral replacement =
        assertInstanceOf(Ast.StringLiteral.class, rangeAssignment.value());
    Ast.Return returnStatement = assertInstanceOf(Ast.Return.class, syntax.statements().get(2));
    assertInstanceOf(Ast.Identifier.class, parent.collection());
    assertEquals(new Ast.SourceSpan(4, 30, 1, 5), initialList.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(32, 49, 1, 33), rangeAssignmentStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(32, 36, 1, 33), parent.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(34, 35, 1, 35), parentIndex.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(37, 38, 1, 38), start.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(40, 41, 1, 41), end.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(45, 48, 1, 46), replacement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(50, 59, 1, 51), returnStatement.span().orElseThrow());
    assertEquals(
        """
        l = {1, 10, "foo", 6, 7, 8, 9};
        l[3][2..$] = "u";
        return l;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 LIST_APPEND 1
        2 PUSH_INTEGER 10
        3 LIST_APPEND 0
        4 PUSH_STRING foo
        5 LIST_APPEND 0
        6 PUSH_INTEGER 6
        7 LIST_APPEND 0
        8 PUSH_INTEGER 7
        9 LIST_APPEND 0
        10 PUSH_INTEGER 8
        11 LIST_APPEND 0
        12 PUSH_INTEGER 9
        13 LIST_APPEND 0
        14 DUP
        15 STORE_LOCAL 24
        16 POP
        17 PUSH_CLEAR 24
        18 ENTER_INDEX
        19 PUSH_INTEGER 3
        20 INDEX 1
        21 ENTER_INDEX
        22 PUSH_INTEGER 2
        23 LAST
        24 PUSH_STRING u
        25 PUT_TEMP
        26 SET_RANGE
        27 SET_PARENT_INDEX
        28 STORE_LOCAL 24
        29 PUSH_TEMP
        30 POP
        31 PUSH_CLEAR 24
        32 RETURN""",
        program.disassemble());
    assertEquals(Opcode.SET_PARENT_INDEX, program.instructions().get(27).opcode());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertTrue(state.uncaughtError().isEmpty());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(1),
                new IntegerValue(10),
                StringValue.of("fu"),
                new IntegerValue(6),
                new IntegerValue(7),
                new IntegerValue(8),
                new IntegerValue(9))),
        state.returnValue().orElseThrow());
  }

  @Test
  void assignsANestedListIndexThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("l = {{1, 2}, {1, 2}}; l[1][2] = 9; return l;").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement assignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().get(1));
    Ast.Assignment assignment =
        assertInstanceOf(Ast.Assignment.class, assignmentStatement.expression());
    Ast.IndexTarget target = assertInstanceOf(Ast.IndexTarget.class, assignment.target());
    Ast.IndexAccess parent = assertInstanceOf(Ast.IndexAccess.class, target.collection());
    assertInstanceOf(Ast.Identifier.class, parent.collection());
    assertEquals(
        """
        l = {{1, 2}, {1, 2}};
        l[1][2] = 9;
        return l;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 LIST_APPEND 1
        2 PUSH_INTEGER 2
        3 LIST_APPEND 0
        4 LIST_APPEND 1
        5 PUSH_INTEGER 1
        6 LIST_APPEND 1
        7 PUSH_INTEGER 2
        8 LIST_APPEND 0
        9 LIST_APPEND 0
        10 DUP
        11 STORE_LOCAL 24
        12 POP
        13 PUSH_CLEAR 24
        14 ENTER_INDEX
        15 PUSH_INTEGER 1
        16 INDEX 1
        17 ENTER_INDEX
        18 PUSH_INTEGER 2
        19 PUSH_INTEGER 9
        20 PUT_TEMP
        21 SET_INDEX
        22 SET_PARENT_INDEX
        23 STORE_LOCAL 24
        24 PUSH_TEMP
        25 POP
        26 PUSH_CLEAR 24
        27 RETURN""",
        program.disassemble());
    assertEquals(Opcode.SET_PARENT_INDEX, program.instructions().get(22).opcode());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertTrue(state.uncaughtError().isEmpty());
    assertEquals(
        new ListValue(
            List.of(
                new ListValue(List.of(new IntegerValue(1), new IntegerValue(9))),
                new ListValue(List.of(new IntegerValue(1), new IntegerValue(2))))),
        state.returnValue().orElseThrow());
  }

  @Test
  void assignsThroughArbitrarilyNestedListAndMapPathsWithCopyOnWrite() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "x = [1 -> { [1 -> 1] }]; y = x; x[1][1][1] = 9; return {x, y};"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertTrue(state.uncaughtError().isEmpty());
    assertEquals(
        new ListValue(
            List.of(
                new MapValue(
                    Map.of(
                        new IntegerValue(1),
                        new ListValue(
                            List.of(
                                new MapValue(
                                    Map.of(new IntegerValue(1), new IntegerValue(9))))))),
                new MapValue(
                    Map.of(
                        new IntegerValue(1),
                        new ListValue(
                            List.of(
                                new MapValue(
                                    Map.of(new IntegerValue(1), new IntegerValue(1))))))))),
        state.returnValue().orElseThrow());
  }

  @Test
  void assignsAnInvertedListRangeThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("t = {1, 2, 3, 4, 5, 6, 7}; t[7..1] = {\"a\", \"b\", \"c\"}; return t;").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement initialAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().getFirst());
    Ast.Assignment initialAssignment =
        assertInstanceOf(Ast.Assignment.class, initialAssignmentStatement.expression());
    Ast.ListLiteral initialList = assertInstanceOf(Ast.ListLiteral.class, initialAssignment.value());
    Ast.ExpressionStatement rangeAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().get(1));
    Ast.Assignment rangeAssignment =
        assertInstanceOf(Ast.Assignment.class, rangeAssignmentStatement.expression());
    Ast.RangeTarget target = assertInstanceOf(Ast.RangeTarget.class, rangeAssignment.target());
    Ast.IntegerLiteral start = assertInstanceOf(Ast.IntegerLiteral.class, target.start());
    Ast.IntegerLiteral end = assertInstanceOf(Ast.IntegerLiteral.class, target.end());
    Ast.ListLiteral replacement = assertInstanceOf(Ast.ListLiteral.class, rangeAssignment.value());
    Ast.Return returnStatement = assertInstanceOf(Ast.Return.class, syntax.statements().get(2));
    assertInstanceOf(Ast.Identifier.class, target.collection());
    assertEquals(new Ast.SourceSpan(4, 25, 1, 5), initialList.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(27, 53, 1, 28), rangeAssignmentStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(29, 30, 1, 30), start.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(32, 33, 1, 33), end.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(37, 52, 1, 38), replacement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(54, 63, 1, 55), returnStatement.span().orElseThrow());
    assertEquals(
        """
        t = {1, 2, 3, 4, 5, 6, 7};
        t[7..1] = {"a", "b", "c"};
        return t;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 LIST_APPEND 1
        2 PUSH_INTEGER 2
        3 LIST_APPEND 0
        4 PUSH_INTEGER 3
        5 LIST_APPEND 0
        6 PUSH_INTEGER 4
        7 LIST_APPEND 0
        8 PUSH_INTEGER 5
        9 LIST_APPEND 0
        10 PUSH_INTEGER 6
        11 LIST_APPEND 0
        12 PUSH_INTEGER 7
        13 LIST_APPEND 0
        14 DUP
        15 STORE_LOCAL 24
        16 POP
        17 PUSH_CLEAR 24
        18 ENTER_INDEX
        19 PUSH_INTEGER 7
        20 PUSH_INTEGER 1
        21 PUSH_STRING a
        22 LIST_APPEND 1
        23 PUSH_STRING b
        24 LIST_APPEND 0
        25 PUSH_STRING c
        26 LIST_APPEND 0
        27 PUT_TEMP
        28 SET_RANGE
        29 STORE_LOCAL 24
        30 PUSH_TEMP
        31 POP
        32 PUSH_CLEAR 24
        33 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertTrue(state.uncaughtError().isEmpty());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(1),
                new IntegerValue(2),
                new IntegerValue(3),
                new IntegerValue(4),
                new IntegerValue(5),
                new IntegerValue(6),
                StringValue.of("a"),
                StringValue.of("b"),
                StringValue.of("c"),
                new IntegerValue(2),
                new IntegerValue(3),
                new IntegerValue(4),
                new IntegerValue(5),
                new IntegerValue(6),
                new IntegerValue(7))),
        state.returnValue().orElseThrow());
  }

  @Test
  void appendsAStringRangeThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("s = \"foobar\"; s[7..12] = \"baz\"; return s;").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement initialAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().getFirst());
    Ast.Assignment initialAssignment =
        assertInstanceOf(Ast.Assignment.class, initialAssignmentStatement.expression());
    Ast.StringLiteral initialString =
        assertInstanceOf(Ast.StringLiteral.class, initialAssignment.value());
    Ast.ExpressionStatement rangeAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().get(1));
    Ast.Assignment rangeAssignment =
        assertInstanceOf(Ast.Assignment.class, rangeAssignmentStatement.expression());
    Ast.RangeTarget target = assertInstanceOf(Ast.RangeTarget.class, rangeAssignment.target());
    Ast.IntegerLiteral start = assertInstanceOf(Ast.IntegerLiteral.class, target.start());
    Ast.IntegerLiteral end = assertInstanceOf(Ast.IntegerLiteral.class, target.end());
    Ast.StringLiteral replacement =
        assertInstanceOf(Ast.StringLiteral.class, rangeAssignment.value());
    Ast.Return returnStatement = assertInstanceOf(Ast.Return.class, syntax.statements().get(2));
    assertInstanceOf(Ast.Identifier.class, target.collection());
    assertEquals(new Ast.SourceSpan(4, 12, 1, 5), initialString.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(14, 31, 1, 15), rangeAssignmentStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(16, 17, 1, 17), start.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(19, 21, 1, 20), end.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(25, 30, 1, 26), replacement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(32, 41, 1, 33), returnStatement.span().orElseThrow());
    assertEquals(
        """
        s = "foobar";
        s[7..12] = "baz";
        return s;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_STRING foobar
        1 DUP
        2 STORE_LOCAL 24
        3 POP
        4 PUSH_CLEAR 24
        5 ENTER_INDEX
        6 PUSH_INTEGER 7
        7 PUSH_INTEGER 12
        8 PUSH_STRING baz
        9 PUT_TEMP
        10 SET_RANGE
        11 STORE_LOCAL 24
        12 PUSH_TEMP
        13 POP
        14 PUSH_CLEAR 24
        15 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertTrue(state.uncaughtError().isEmpty());
    assertEquals(
        StringValue.of("foobarbaz"),
        state.returnValue().orElseThrow());
  }

  @Test
  void prependsAStringRangeThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("s = \"fubarbaz\"; s[1..0] = \"test\"; return s;").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement initialAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().getFirst());
    Ast.Assignment initialAssignment =
        assertInstanceOf(Ast.Assignment.class, initialAssignmentStatement.expression());
    Ast.StringLiteral initialString =
        assertInstanceOf(Ast.StringLiteral.class, initialAssignment.value());
    Ast.ExpressionStatement rangeAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().get(1));
    Ast.Assignment rangeAssignment =
        assertInstanceOf(Ast.Assignment.class, rangeAssignmentStatement.expression());
    Ast.RangeTarget target = assertInstanceOf(Ast.RangeTarget.class, rangeAssignment.target());
    Ast.IntegerLiteral start = assertInstanceOf(Ast.IntegerLiteral.class, target.start());
    Ast.IntegerLiteral end = assertInstanceOf(Ast.IntegerLiteral.class, target.end());
    Ast.StringLiteral replacement =
        assertInstanceOf(Ast.StringLiteral.class, rangeAssignment.value());
    Ast.Return returnStatement = assertInstanceOf(Ast.Return.class, syntax.statements().get(2));
    assertInstanceOf(Ast.Identifier.class, target.collection());
    assertEquals(new Ast.SourceSpan(4, 14, 1, 5), initialString.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(16, 33, 1, 17), rangeAssignmentStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(18, 19, 1, 19), start.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(21, 22, 1, 22), end.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(26, 32, 1, 27), replacement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(34, 43, 1, 35), returnStatement.span().orElseThrow());
    assertEquals(
        """
        s = "fubarbaz";
        s[1..0] = "test";
        return s;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_STRING fubarbaz
        1 DUP
        2 STORE_LOCAL 24
        3 POP
        4 PUSH_CLEAR 24
        5 ENTER_INDEX
        6 PUSH_INTEGER 1
        7 PUSH_INTEGER 0
        8 PUSH_STRING test
        9 PUT_TEMP
        10 SET_RANGE
        11 STORE_LOCAL 24
        12 PUSH_TEMP
        13 POP
        14 PUSH_CLEAR 24
        15 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertTrue(state.uncaughtError().isEmpty());
    assertEquals(
        StringValue.of("testfubarbaz"),
        state.returnValue().orElseThrow());
  }

  @Test
  void assignsAnInvertedStringRangeThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("s = \"1234567\"; s[7..1] = \"abc\"; return s;").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement initialAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().getFirst());
    Ast.Assignment initialAssignment =
        assertInstanceOf(Ast.Assignment.class, initialAssignmentStatement.expression());
    Ast.StringLiteral initialString =
        assertInstanceOf(Ast.StringLiteral.class, initialAssignment.value());
    Ast.ExpressionStatement rangeAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().get(1));
    Ast.Assignment rangeAssignment =
        assertInstanceOf(Ast.Assignment.class, rangeAssignmentStatement.expression());
    Ast.RangeTarget target = assertInstanceOf(Ast.RangeTarget.class, rangeAssignment.target());
    Ast.IntegerLiteral start = assertInstanceOf(Ast.IntegerLiteral.class, target.start());
    Ast.IntegerLiteral end = assertInstanceOf(Ast.IntegerLiteral.class, target.end());
    Ast.StringLiteral replacement =
        assertInstanceOf(Ast.StringLiteral.class, rangeAssignment.value());
    Ast.Return returnStatement = assertInstanceOf(Ast.Return.class, syntax.statements().get(2));
    assertInstanceOf(Ast.Identifier.class, target.collection());
    assertEquals(new Ast.SourceSpan(4, 13, 1, 5), initialString.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(15, 31, 1, 16), rangeAssignmentStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(17, 18, 1, 18), start.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(20, 21, 1, 21), end.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(25, 30, 1, 26), replacement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(32, 41, 1, 33), returnStatement.span().orElseThrow());
    assertEquals(
        """
        s = "1234567";
        s[7..1] = "abc";
        return s;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_STRING 1234567
        1 DUP
        2 STORE_LOCAL 24
        3 POP
        4 PUSH_CLEAR 24
        5 ENTER_INDEX
        6 PUSH_INTEGER 7
        7 PUSH_INTEGER 1
        8 PUSH_STRING abc
        9 PUT_TEMP
        10 SET_RANGE
        11 STORE_LOCAL 24
        12 PUSH_TEMP
        13 POP
        14 PUSH_CLEAR 24
        15 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertTrue(state.uncaughtError().isEmpty());
    assertEquals(
        StringValue.of("123456abc234567"),
        state.returnValue().orElseThrow());
  }

  @Test
  void returnsAnInclusiveStringRangeThroughTheCompleteCollectionPipeline() {
    byte[] source = StringValue.of("return \"foobar\"[3..3];").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.RangeAccess range =
        assertInstanceOf(Ast.RangeAccess.class, returnStatement.value().orElseThrow());
    Ast.StringLiteral string = assertInstanceOf(Ast.StringLiteral.class, range.collection());
    Ast.IntegerLiteral start = assertInstanceOf(Ast.IntegerLiteral.class, range.start());
    Ast.IntegerLiteral end = assertInstanceOf(Ast.IntegerLiteral.class, range.end());
    assertEquals(new Ast.SourceSpan(0, 22, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 21, 1, 8), range.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 15, 1, 8), string.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(16, 17, 1, 17), start.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(19, 20, 1, 20), end.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_STRING foobar
        1 ENTER_INDEX
        2 PUSH_INTEGER 3
        3 PUSH_INTEGER 3
        4 RANGE
        5 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        StringValue.of("o"),
        state.returnValue().orElseThrow());
  }

  @Test
  void returnsAnEmptyStringForAnInvertedRangeThroughTheCompleteCollectionPipeline() {
    byte[] source = StringValue.of("return \"foobar\"[15..12];").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.RangeAccess range =
        assertInstanceOf(Ast.RangeAccess.class, returnStatement.value().orElseThrow());
    Ast.StringLiteral string = assertInstanceOf(Ast.StringLiteral.class, range.collection());
    Ast.IntegerLiteral start = assertInstanceOf(Ast.IntegerLiteral.class, range.start());
    Ast.IntegerLiteral end = assertInstanceOf(Ast.IntegerLiteral.class, range.end());
    assertEquals(new Ast.SourceSpan(0, 24, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 23, 1, 8), range.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 15, 1, 8), string.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(16, 18, 1, 17), start.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(20, 22, 1, 21), end.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_STRING foobar
        1 ENTER_INDEX
        2 PUSH_INTEGER 15
        3 PUSH_INTEGER 12
        4 RANGE
        5 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(StringValue.of(new byte[0]), state.returnValue().orElseThrow());
  }

  @Test
  void returnsAFullMapRangeThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("return [1 -> 1, 2 -> 2, 3 -> 3, 4 -> 4, 5 -> 5, 6 -> 6, 7 -> 7][^..$];").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.RangeAccess range =
        assertInstanceOf(Ast.RangeAccess.class, returnStatement.value().orElseThrow());
    Ast.MapLiteral map = assertInstanceOf(Ast.MapLiteral.class, range.collection());
    Ast.FirstIndex first = assertInstanceOf(Ast.FirstIndex.class, range.start());
    Ast.LastIndex last = assertInstanceOf(Ast.LastIndex.class, range.end());
    assertEquals(new Ast.SourceSpan(0, 70, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 69, 1, 8), range.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 63, 1, 8), map.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(64, 65, 1, 65), first.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(67, 68, 1, 68), last.span().orElseThrow());
    assertEquals(
        "return [1 -> 1, 2 -> 2, 3 -> 3, 4 -> 4, 5 -> 5, 6 -> 6, 7 -> 7][^..$];",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 PUSH_INTEGER 1
        2 PUSH_INTEGER 2
        3 PUSH_INTEGER 2
        4 PUSH_INTEGER 3
        5 PUSH_INTEGER 3
        6 PUSH_INTEGER 4
        7 PUSH_INTEGER 4
        8 PUSH_INTEGER 5
        9 PUSH_INTEGER 5
        10 PUSH_INTEGER 6
        11 PUSH_INTEGER 6
        12 PUSH_INTEGER 7
        13 PUSH_INTEGER 7
        14 BUILD_MAP 7
        15 ENTER_INDEX
        16 FIRST
        17 LAST
        18 RANGE
        19 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertTrue(state.uncaughtError().isEmpty());
    assertEquals(
        new MapValue(
            Map.of(
                new IntegerValue(1), new IntegerValue(1),
                new IntegerValue(2), new IntegerValue(2),
                new IntegerValue(3), new IntegerValue(3),
                new IntegerValue(4), new IntegerValue(4),
                new IntegerValue(5), new IntegerValue(5),
                new IntegerValue(6), new IntegerValue(6),
                new IntegerValue(7), new IntegerValue(7))),
        state.returnValue().orElseThrow());
  }

  @Test
  void rejectsACollectionValuedMapRangeEndThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("return [1 -> 1, 2 -> 2, 3 -> 3, 4 -> 4, 5 -> 5][1..[]];").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.RangeAccess range =
        assertInstanceOf(Ast.RangeAccess.class, returnStatement.value().orElseThrow());
    assertInstanceOf(Ast.MapLiteral.class, range.collection());
    assertInstanceOf(Ast.IntegerLiteral.class, range.start());
    assertInstanceOf(Ast.MapLiteral.class, range.end());
    assertEquals(
        "return [1 -> 1, 2 -> 2, 3 -> 3, 4 -> 4, 5 -> 5][1..[]];",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 PUSH_INTEGER 1
        2 PUSH_INTEGER 2
        3 PUSH_INTEGER 2
        4 PUSH_INTEGER 3
        5 PUSH_INTEGER 3
        6 PUSH_INTEGER 4
        7 PUSH_INTEGER 4
        8 PUSH_INTEGER 5
        9 PUSH_INTEGER 5
        10 BUILD_MAP 5
        11 ENTER_INDEX
        12 PUSH_INTEGER 1
        13 BUILD_MAP 0
        14 RANGE
        15 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.ERRORED, state.outcome());
    assertEquals(ErrorValue.E_TYPE, state.uncaughtError().orElseThrow());
  }

  @Test
  void assignsAnExactMapRangeThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of(
                "t = [1 -> 1, 2 -> 2, 3 -> 3, 4 -> 4, 5 -> 5, 6 -> 6, 7 -> 7]; "
                    + "t[2..4] = [2 -> \"two\", 3 -> \"three\", 4 -> \"four\"]; return t;")
            .bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement initialAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().getFirst());
    Ast.Assignment initialAssignment =
        assertInstanceOf(Ast.Assignment.class, initialAssignmentStatement.expression());
    Ast.MapLiteral initialMap = assertInstanceOf(Ast.MapLiteral.class, initialAssignment.value());
    Ast.ExpressionStatement rangeAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().get(1));
    Ast.Assignment rangeAssignment =
        assertInstanceOf(Ast.Assignment.class, rangeAssignmentStatement.expression());
    Ast.MapLiteral replacement = assertInstanceOf(Ast.MapLiteral.class, rangeAssignment.value());
    Ast.Return returnStatement = assertInstanceOf(Ast.Return.class, syntax.statements().get(2));
    assertEquals("RangeTarget", rangeAssignment.target().getClass().getSimpleName());
    assertEquals(new Ast.SourceSpan(4, 60, 1, 5), initialMap.span().orElseThrow());
    assertEquals(
        new Ast.SourceSpan(62, 112, 1, 63), rangeAssignmentStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(72, 111, 1, 73), replacement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(113, 122, 1, 114), returnStatement.span().orElseThrow());
    assertEquals(
        """
        t = [1 -> 1, 2 -> 2, 3 -> 3, 4 -> 4, 5 -> 5, 6 -> 6, 7 -> 7];
        t[2..4] = [2 -> "two", 3 -> "three", 4 -> "four"];
        return t;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 PUSH_INTEGER 1
        2 PUSH_INTEGER 2
        3 PUSH_INTEGER 2
        4 PUSH_INTEGER 3
        5 PUSH_INTEGER 3
        6 PUSH_INTEGER 4
        7 PUSH_INTEGER 4
        8 PUSH_INTEGER 5
        9 PUSH_INTEGER 5
        10 PUSH_INTEGER 6
        11 PUSH_INTEGER 6
        12 PUSH_INTEGER 7
        13 PUSH_INTEGER 7
        14 BUILD_MAP 7
        15 DUP
        16 STORE_LOCAL 24
        17 POP
        18 PUSH_CLEAR 24
        19 ENTER_INDEX
        20 PUSH_INTEGER 2
        21 PUSH_INTEGER 4
        22 PUSH_STRING two
        23 PUSH_INTEGER 2
        24 PUSH_STRING three
        25 PUSH_INTEGER 3
        26 PUSH_STRING four
        27 PUSH_INTEGER 4
        28 BUILD_MAP 3
        29 PUT_TEMP
        30 SET_RANGE
        31 STORE_LOCAL 24
        32 PUSH_TEMP
        33 POP
        34 PUSH_CLEAR 24
        35 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertTrue(state.uncaughtError().isEmpty());
    assertEquals(
        new MapValue(
            Map.of(
                new IntegerValue(1), new IntegerValue(1),
                new IntegerValue(2),
                    StringValue.of("two"),
                new IntegerValue(3),
                    StringValue.of("three"),
                new IntegerValue(4),
                    StringValue.of("four"),
                new IntegerValue(5), new IntegerValue(5),
                new IntegerValue(6), new IntegerValue(6),
                new IntegerValue(7), new IntegerValue(7))),
        state.returnValue().orElseThrow());
  }

  @Test
  void rejectsACollectionValuedMapRangeAssignmentEndThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("t = [1 -> 1]; t[1..[]] = [\"1\" -> \"1\"]; return t;").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement initialAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().getFirst());
    Ast.Assignment initialAssignment =
        assertInstanceOf(Ast.Assignment.class, initialAssignmentStatement.expression());
    assertInstanceOf(Ast.MapLiteral.class, initialAssignment.value());
    Ast.ExpressionStatement rangeAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().get(1));
    Ast.Assignment rangeAssignment =
        assertInstanceOf(Ast.Assignment.class, rangeAssignmentStatement.expression());
    assertEquals("RangeTarget", rangeAssignment.target().getClass().getSimpleName());
    assertInstanceOf(Ast.MapLiteral.class, rangeAssignment.value());
    assertInstanceOf(Ast.Return.class, syntax.statements().get(2));
    assertEquals(
        """
        t = [1 -> 1];
        t[1..[]] = ["1" -> "1"];
        return t;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 PUSH_INTEGER 1
        2 BUILD_MAP 1
        3 DUP
        4 STORE_LOCAL 24
        5 POP
        6 PUSH_CLEAR 24
        7 ENTER_INDEX
        8 PUSH_INTEGER 1
        9 BUILD_MAP 0
        10 PUSH_STRING 1
        11 PUSH_STRING 1
        12 BUILD_MAP 1
        13 PUT_TEMP
        14 SET_RANGE
        15 STORE_LOCAL 24
        16 PUSH_TEMP
        17 POP
        18 PUSH_CLEAR 24
        19 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.ERRORED, state.outcome());
    assertEquals(ErrorValue.E_TYPE, state.uncaughtError().orElseThrow());
  }

  @Test
  void appendsAnInvertedMapRangeThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of(
                "t = [1 -> 1, 2 -> 2, 3 -> 3, 4 -> 4, 5 -> 5, 6 -> 6, 7 -> 7]; "
                    + "t[7..1] = [\"a\" -> \"a\", \"b\" -> \"b\", \"c\" -> \"c\"]; return t;")
            .bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement initialAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().getFirst());
    Ast.Assignment initialAssignment =
        assertInstanceOf(Ast.Assignment.class, initialAssignmentStatement.expression());
    Ast.MapLiteral initialMap = assertInstanceOf(Ast.MapLiteral.class, initialAssignment.value());
    Ast.ExpressionStatement rangeAssignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().get(1));
    Ast.Assignment rangeAssignment =
        assertInstanceOf(Ast.Assignment.class, rangeAssignmentStatement.expression());
    Ast.MapLiteral replacement = assertInstanceOf(Ast.MapLiteral.class, rangeAssignment.value());
    Ast.Return returnStatement = assertInstanceOf(Ast.Return.class, syntax.statements().get(2));
    assertEquals("RangeTarget", rangeAssignment.target().getClass().getSimpleName());
    assertEquals(new Ast.SourceSpan(4, 60, 1, 5), initialMap.span().orElseThrow());
    assertEquals(
        new Ast.SourceSpan(62, 109, 1, 63), rangeAssignmentStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(72, 108, 1, 73), replacement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(110, 119, 1, 111), returnStatement.span().orElseThrow());
    assertEquals(
        """
        t = [1 -> 1, 2 -> 2, 3 -> 3, 4 -> 4, 5 -> 5, 6 -> 6, 7 -> 7];
        t[7..1] = ["a" -> "a", "b" -> "b", "c" -> "c"];
        return t;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 PUSH_INTEGER 1
        2 PUSH_INTEGER 2
        3 PUSH_INTEGER 2
        4 PUSH_INTEGER 3
        5 PUSH_INTEGER 3
        6 PUSH_INTEGER 4
        7 PUSH_INTEGER 4
        8 PUSH_INTEGER 5
        9 PUSH_INTEGER 5
        10 PUSH_INTEGER 6
        11 PUSH_INTEGER 6
        12 PUSH_INTEGER 7
        13 PUSH_INTEGER 7
        14 BUILD_MAP 7
        15 DUP
        16 STORE_LOCAL 24
        17 POP
        18 PUSH_CLEAR 24
        19 ENTER_INDEX
        20 PUSH_INTEGER 7
        21 PUSH_INTEGER 1
        22 PUSH_STRING a
        23 PUSH_STRING a
        24 PUSH_STRING b
        25 PUSH_STRING b
        26 PUSH_STRING c
        27 PUSH_STRING c
        28 BUILD_MAP 3
        29 PUT_TEMP
        30 SET_RANGE
        31 STORE_LOCAL 24
        32 PUSH_TEMP
        33 POP
        34 PUSH_CLEAR 24
        35 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertTrue(state.uncaughtError().isEmpty());
    assertEquals(
        new MapValue(
            Map.ofEntries(
                Map.entry(new IntegerValue(1), new IntegerValue(1)),
                Map.entry(new IntegerValue(2), new IntegerValue(2)),
                Map.entry(new IntegerValue(3), new IntegerValue(3)),
                Map.entry(new IntegerValue(4), new IntegerValue(4)),
                Map.entry(new IntegerValue(5), new IntegerValue(5)),
                Map.entry(new IntegerValue(6), new IntegerValue(6)),
                Map.entry(new IntegerValue(7), new IntegerValue(7)),
                Map.entry(
                    StringValue.of("a"),
                    StringValue.of("a")),
                Map.entry(
                    StringValue.of("b"),
                    StringValue.of("b")),
                Map.entry(
                    StringValue.of("c"),
                    StringValue.of("c")))),
        state.returnValue().orElseThrow());
  }

  @Test
  void returnsAnEmptyMapForAnInvertedRangeThroughTheCompleteCollectionPipeline() {
    byte[] source = StringValue.of("return [1 -> 1][6..2];").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.RangeAccess range =
        assertInstanceOf(Ast.RangeAccess.class, returnStatement.value().orElseThrow());
    Ast.MapLiteral map = assertInstanceOf(Ast.MapLiteral.class, range.collection());
    Ast.IntegerLiteral start = assertInstanceOf(Ast.IntegerLiteral.class, range.start());
    Ast.IntegerLiteral end = assertInstanceOf(Ast.IntegerLiteral.class, range.end());
    assertEquals(new Ast.SourceSpan(0, 22, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 21, 1, 8), range.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 15, 1, 8), map.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(16, 17, 1, 17), start.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(19, 20, 1, 20), end.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 PUSH_INTEGER 1
        2 BUILD_MAP 1
        3 ENTER_INDEX
        4 PUSH_INTEGER 6
        5 PUSH_INTEGER 2
        6 RANGE
        7 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new MapValue(Map.of()), state.returnValue().orElseThrow());
  }

  @Test
  void indexesTheFirstMapKeyThroughTheCompleteCollectionPipeline() {
    byte[] source = StringValue.of("return [1 -> 1][^];").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.IndexAccess index =
        assertInstanceOf(Ast.IndexAccess.class, returnStatement.value().orElseThrow());
    Ast.MapLiteral map = assertInstanceOf(Ast.MapLiteral.class, index.collection());
    Ast.FirstIndex first = assertInstanceOf(Ast.FirstIndex.class, index.index());
    assertEquals(new Ast.SourceSpan(0, 19, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 18, 1, 8), index.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 15, 1, 8), map.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(16, 17, 1, 17), first.span().orElseThrow());
    assertEquals("return [1 -> 1][^];", MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 PUSH_INTEGER 1
        2 BUILD_MAP 1
        3 ENTER_INDEX
        4 FIRST
        5 INDEX
        6 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(1), state.returnValue().orElseThrow());
  }

  @Test
  void indexesTheLastMapKeyThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("return [1 -> 1, 2 -> 2, 3 -> 3, 4 -> 4, 5 -> 5, 6 -> 6, 7 -> 7][$];").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.IndexAccess index =
        assertInstanceOf(Ast.IndexAccess.class, returnStatement.value().orElseThrow());
    Ast.MapLiteral map = assertInstanceOf(Ast.MapLiteral.class, index.collection());
    Ast.LastIndex last = assertInstanceOf(Ast.LastIndex.class, index.index());
    assertEquals(new Ast.SourceSpan(0, 67, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 66, 1, 8), index.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 63, 1, 8), map.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(64, 65, 1, 65), last.span().orElseThrow());
    assertEquals(
        "return [1 -> 1, 2 -> 2, 3 -> 3, 4 -> 4, 5 -> 5, 6 -> 6, 7 -> 7][$];",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 PUSH_INTEGER 1
        2 PUSH_INTEGER 2
        3 PUSH_INTEGER 2
        4 PUSH_INTEGER 3
        5 PUSH_INTEGER 3
        6 PUSH_INTEGER 4
        7 PUSH_INTEGER 4
        8 PUSH_INTEGER 5
        9 PUSH_INTEGER 5
        10 PUSH_INTEGER 6
        11 PUSH_INTEGER 6
        12 PUSH_INTEGER 7
        13 PUSH_INTEGER 7
        14 BUILD_MAP 7
        15 ENTER_INDEX
        16 LAST
        17 INDEX
        18 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(7), state.returnValue().orElseThrow());
  }

  @Test
  void indexesTheFirstListValueThroughTheCompleteCollectionPipeline() {
    byte[] source = StringValue.of("return {1, 2, 3}[^];").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.IndexAccess index =
        assertInstanceOf(Ast.IndexAccess.class, returnStatement.value().orElseThrow());
    Ast.ListLiteral list = assertInstanceOf(Ast.ListLiteral.class, index.collection());
    Ast.FirstIndex first = assertInstanceOf(Ast.FirstIndex.class, index.index());
    assertEquals(new Ast.SourceSpan(0, 20, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 19, 1, 8), index.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 16, 1, 8), list.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(17, 18, 1, 18), first.span().orElseThrow());
    assertEquals("return {1, 2, 3}[^];", MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 LIST_APPEND 1
        2 PUSH_INTEGER 2
        3 LIST_APPEND 0
        4 PUSH_INTEGER 3
        5 LIST_APPEND 0
        6 ENTER_INDEX
        7 FIRST
        8 INDEX
        9 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(1), state.returnValue().orElseThrow());
  }

  @Test
  void indexesTheLastListValueThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("return {1, 2, 3, 4, 5, 6, 7}[$];").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.IndexAccess index =
        assertInstanceOf(Ast.IndexAccess.class, returnStatement.value().orElseThrow());
    Ast.ListLiteral list = assertInstanceOf(Ast.ListLiteral.class, index.collection());
    Ast.LastIndex last = assertInstanceOf(Ast.LastIndex.class, index.index());
    assertEquals(new Ast.SourceSpan(0, 32, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 31, 1, 8), index.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 28, 1, 8), list.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(29, 30, 1, 30), last.span().orElseThrow());
    assertEquals("return {1, 2, 3, 4, 5, 6, 7}[$];", MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 LIST_APPEND 1
        2 PUSH_INTEGER 2
        3 LIST_APPEND 0
        4 PUSH_INTEGER 3
        5 LIST_APPEND 0
        6 PUSH_INTEGER 4
        7 LIST_APPEND 0
        8 PUSH_INTEGER 5
        9 LIST_APPEND 0
        10 PUSH_INTEGER 6
        11 LIST_APPEND 0
        12 PUSH_INTEGER 7
        13 LIST_APPEND 0
        14 ENTER_INDEX
        15 LAST
        16 INDEX
        17 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(7), state.returnValue().orElseThrow());
  }

  @Test
  void indexesTheLastStringByteThroughTheCompleteCollectionPipeline() {
    byte[] source = StringValue.of("return \"foobar\"[$];").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.IndexAccess index =
        assertInstanceOf(Ast.IndexAccess.class, returnStatement.value().orElseThrow());
    Ast.StringLiteral string = assertInstanceOf(Ast.StringLiteral.class, index.collection());
    Ast.LastIndex last = assertInstanceOf(Ast.LastIndex.class, index.index());
    assertEquals(new Ast.SourceSpan(0, 19, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 18, 1, 8), index.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 15, 1, 8), string.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(16, 17, 1, 17), last.span().orElseThrow());
    assertEquals("return \"foobar\"[$];", MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_STRING foobar
        1 ENTER_INDEX
        2 LAST
        3 INDEX
        4 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertTrue(state.uncaughtError().isEmpty());
    assertEquals(
        StringValue.of("r"),
        state.returnValue().orElseThrow());
  }

  @Test
  void indexesTheFirstStringByteThroughTheCompleteCollectionPipeline() {
    byte[] source = StringValue.of("return \"foobar\"[^];").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.IndexAccess index =
        assertInstanceOf(Ast.IndexAccess.class, returnStatement.value().orElseThrow());
    Ast.StringLiteral string = assertInstanceOf(Ast.StringLiteral.class, index.collection());
    Ast.FirstIndex first = assertInstanceOf(Ast.FirstIndex.class, index.index());
    assertEquals(new Ast.SourceSpan(0, 19, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 18, 1, 8), index.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 15, 1, 8), string.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(16, 17, 1, 17), first.span().orElseThrow());
    assertEquals("return \"foobar\"[^];", MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_STRING foobar
        1 ENTER_INDEX
        2 FIRST
        3 INDEX
        4 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        StringValue.of("f"),
        state.returnValue().orElseThrow());
  }

  @Test
  void assignsAnIndexedObjectPropertyAndReturnsTheAssignedValue() {
    WorldProperty numbers =
        new WorldProperty(
            "numbers",
            new ListValue(List.of(new IntegerValue(1), new IntegerValue(2))),
            1,
            new PropertyPerms(0),
            false,
            true);
    WorldObject wizard =
        new WorldObject(
            1,
            "wizard",
            4,
            1,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            List.of(numbers));
    WorldTxn world = new WorldTxn(List.of(1L), List.of(wizard));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndCommit(
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "assigned = this.numbers[2] = 9; return {assigned, this.numbers};")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    ListValue updated =
        new ListValue(List.of(new IntegerValue(1), new IntegerValue(9)));
    assertEquals(
        new ListValue(List.of(new IntegerValue(9), updated)), state.returnValue().orElseThrow());
    try (WorldTxn transaction = world.begin()) {
      assertEquals(updated, transaction.readObjectProperty(1, "numbers").orElseThrow());
    }
  }

  @Test
  void assignsTheFirstStringByteThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("s = \"foobar\"; s[^] = \"x\"; return s;").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement assignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().get(1));
    Ast.Assignment assignment =
        assertInstanceOf(Ast.Assignment.class, assignmentStatement.expression());
    Ast.IndexTarget target = assertInstanceOf(Ast.IndexTarget.class, assignment.target());
    Ast.FirstIndex first = assertInstanceOf(Ast.FirstIndex.class, target.index());
    assertEquals(new Ast.SourceSpan(14, 25, 1, 15), assignmentStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(14, 24, 1, 15), assignment.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(16, 17, 1, 17), first.span().orElseThrow());
    assertEquals(
        """
        s = "foobar";
        s[^] = "x";
        return s;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_STRING foobar
        1 DUP
        2 STORE_LOCAL 24
        3 POP
        4 PUSH_CLEAR 24
        5 ENTER_INDEX
        6 FIRST
        7 PUSH_STRING x
        8 PUT_TEMP
        9 SET_INDEX
        10 STORE_LOCAL 24
        11 PUSH_TEMP
        12 POP
        13 PUSH_CLEAR 24
        14 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        StringValue.of("xoobar"),
        state.returnValue().orElseThrow());
  }

  @Test
  void assignsTheFirstListValueThroughTheCompleteCollectionPipeline() {
    byte[] source =
        StringValue.of("t = {1, 2, 3}; t[^] = 9; return t;").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement assignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().get(1));
    Ast.Assignment assignment =
        assertInstanceOf(Ast.Assignment.class, assignmentStatement.expression());
    Ast.IndexTarget target = assertInstanceOf(Ast.IndexTarget.class, assignment.target());
    Ast.FirstIndex first = assertInstanceOf(Ast.FirstIndex.class, target.index());
    assertEquals(new Ast.SourceSpan(15, 24, 1, 16), assignmentStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(15, 23, 1, 16), assignment.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(17, 18, 1, 18), first.span().orElseThrow());
    assertEquals(
        """
        t = {1, 2, 3};
        t[^] = 9;
        return t;""",
        MooUnparser.unparse(syntax));

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        """
        0 PUSH_INTEGER 1
        1 LIST_APPEND 1
        2 PUSH_INTEGER 2
        3 LIST_APPEND 0
        4 PUSH_INTEGER 3
        5 LIST_APPEND 0
        6 DUP
        7 STORE_LOCAL 24
        8 POP
        9 PUSH_CLEAR 24
        10 ENTER_INDEX
        11 FIRST
        12 PUSH_INTEGER 9
        13 PUT_TEMP
        14 SET_INDEX
        15 STORE_LOCAL 24
        16 PUSH_TEMP
        17 POP
        18 PUSH_CLEAR 24
        19 RETURN""",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(new IntegerValue(9), new IntegerValue(2), new IntegerValue(3))),
        state.returnValue().orElseThrow());
  }

  @Test
  void returnsInterruptErrorThroughTheCompleteLiteralPipeline() {
    byte[] source = StringValue.of("return E_INTRPT;").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.ErrorLiteral errorLiteral =
        assertInstanceOf(Ast.ErrorLiteral.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 16, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 15, 1, 8), errorLiteral.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    assertEquals("0 PUSH_ERROR E_INTRPT\n1 RETURN", program.disassemble());

    new PureVmFixture().execute(program, state);

    MooValue returned = state.returnValue().orElseThrow();
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(MooValue.Type.ERROR, returned.type());
    assertEquals(18, ((ErrorValue) returned).code());
    assertEquals("E_INTRPT", returned.toLiteral());
    assertFalse(returned.isTruthy());
  }

  @Test
  void returnsIntegerThroughTheCompleteLiteralPipeline() {
    byte[] source = StringValue.of("return 42;").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.IntegerLiteral integerLiteral =
        assertInstanceOf(Ast.IntegerLiteral.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 10, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 9, 1, 8), integerLiteral.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals("0 PUSH_INTEGER 42\n1 RETURN", program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    MooValue returned = state.returnValue().orElseThrow();
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(MooValue.Type.INTEGER, returned.type());
    assertEquals("42", returned.toLiteral());
    assertTrue(returned.isTruthy());
  }

  @Test
  void wrapsIntegerLiteralAtTheSignedBoundaryThroughTheCompleteLiteralPipeline() {
    byte[] source = StringValue.of("return 9223372036854775808;").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.IntegerLiteral integerLiteral =
        assertInstanceOf(Ast.IntegerLiteral.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 27, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 26, 1, 8), integerLiteral.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        "0 PUSH_INTEGER -9223372036854775808\n1 RETURN", program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    MooValue returned = state.returnValue().orElseThrow();
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(MooValue.Type.INTEGER, returned.type());
    assertEquals("-9223372036854775808", returned.toLiteral());
    assertTrue(returned.isTruthy());
  }

  @Test
  void returnsFloatThroughTheCompleteLiteralPipeline() {
    byte[] source = StringValue.of("return 3.5;").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.FloatLiteral floatLiteral =
        assertInstanceOf(Ast.FloatLiteral.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 11, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 10, 1, 8), floatLiteral.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        "0 PUSH_FLOAT " + Double.doubleToRawLongBits(3.5) + "\n1 RETURN",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    MooValue returned = state.returnValue().orElseThrow();
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(MooValue.Type.FLOAT, returned.type());
    assertEquals("3.5", returned.toLiteral());
    assertTrue(returned.isTruthy());
  }

  @Test
  void returnsObjectThroughTheCompleteLiteralPipeline() {
    byte[] source = StringValue.of("return #2;").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.ObjectLiteral objectLiteral =
        assertInstanceOf(Ast.ObjectLiteral.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 10, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 9, 1, 8), objectLiteral.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals("0 PUSH_OBJECT 2\n1 RETURN", program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    MooValue returned = state.returnValue().orElseThrow();
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(MooValue.Type.OBJECT, returned.type());
    assertEquals("#2", returned.toLiteral());
    assertFalse(returned.isTruthy());
  }

  @Test
  void wrapsObjectLiteralAtTheSignedBoundaryThroughTheCompleteLiteralPipeline() {
    byte[] source = StringValue.of("return #9223372036854775808;").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.ObjectLiteral objectLiteral =
        assertInstanceOf(Ast.ObjectLiteral.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 28, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 27, 1, 8), objectLiteral.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        "0 PUSH_OBJECT -9223372036854775808\n1 RETURN", program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    MooValue returned = state.returnValue().orElseThrow();
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(MooValue.Type.OBJECT, returned.type());
    assertEquals("#-9223372036854775808", returned.toLiteral());
    assertFalse(returned.isTruthy());
  }

  @Test
  void returnsLatin1StringThroughTheCompleteLiteralPipeline() {
    byte[] source = StringValue.of("return \"é\";").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.StringLiteral stringLiteral =
        assertInstanceOf(Ast.StringLiteral.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 11, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 10, 1, 8), stringLiteral.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals("0 PUSH_STRING é\n1 RETURN", program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    MooValue returned = state.returnValue().orElseThrow();
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(MooValue.Type.STRING, returned.type());
    assertEquals("\"é\"", returned.toLiteral());
    assertTrue(returned.isTruthy());
    assertArrayEquals(new byte[] {(byte) 0xE9}, ((StringValue) returned).bytes());
  }

  @Test
  void returnsEmptyListThroughTheCompleteLiteralPipeline() {
    byte[] source = StringValue.of("return {};").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.ListLiteral listLiteral =
        assertInstanceOf(Ast.ListLiteral.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 10, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 9, 1, 8), listLiteral.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals("0 BUILD_LIST 0\n1 RETURN", program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    MooValue returned = state.returnValue().orElseThrow();
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(MooValue.Type.LIST, returned.type());
    assertEquals("{}", returned.toLiteral());
    assertFalse(returned.isTruthy());
    assertEquals(new ListValue(List.of()), returned);
  }

  @Test
  void returnsEmptyMapThroughTheCompleteLiteralPipeline() {
    byte[] source = StringValue.of("return [];").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.MapLiteral mapLiteral =
        assertInstanceOf(Ast.MapLiteral.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 10, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 9, 1, 8), mapLiteral.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals("0 BUILD_MAP 0\n1 RETURN", program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    MooValue returned = state.returnValue().orElseThrow();
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(MooValue.Type.MAP, returned.type());
    assertEquals("[]", returned.toLiteral());
    assertFalse(returned.isTruthy());
    assertEquals(new MapValue(Map.of()), returned);
  }

  @Test
  void negatesIntegerTruthThroughTheCompleteLiteralPipeline() {
    byte[] source = StringValue.of("return !0;").bytes();
    Ast.Program syntax = parse(source);
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().getFirst());
    Ast.Unary truth =
        assertInstanceOf(Ast.Unary.class, returnStatement.value().orElseThrow());
    Ast.IntegerLiteral integerLiteral =
        assertInstanceOf(Ast.IntegerLiteral.class, truth.operand());
    assertEquals(new Ast.SourceSpan(0, 10, 1, 1), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 9, 1, 8), truth.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(8, 9, 1, 9), integerLiteral.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals("0 PUSH_INTEGER 0\n1 NOT\n2 RETURN", program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    MooValue returned = state.returnValue().orElseThrow();
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(MooValue.Type.INTEGER, returned.type());
    assertEquals("1", returned.toLiteral());
    assertTrue(returned.isTruthy());
  }

  @Test
  void assignsAndLoadsLocalThroughTheCompleteVariablePipeline() {
    byte[] source = StringValue.of("x = 7; return x;").bytes();
    Ast.Program syntax = parse(source);
    Ast.ExpressionStatement assignmentStatement =
        assertInstanceOf(Ast.ExpressionStatement.class, syntax.statements().get(0));
    Ast.Assignment assignment =
        assertInstanceOf(Ast.Assignment.class, assignmentStatement.expression());
    Ast.Return returnStatement =
        assertInstanceOf(Ast.Return.class, syntax.statements().get(1));
    Ast.Identifier loaded =
        assertInstanceOf(Ast.Identifier.class, returnStatement.value().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 6, 1, 1), assignmentStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(0, 5, 1, 1), assignment.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(7, 16, 1, 8), returnStatement.span().orElseThrow());
    assertEquals(new Ast.SourceSpan(14, 15, 1, 15), loaded.span().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    assertEquals(
        "0 PUSH_INTEGER 7\n1 DUP\n2 STORE_LOCAL 24\n3 POP\n4 PUSH_CLEAR 24\n5 RETURN",
        program.disassemble());
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    MooValue returned = state.returnValue().orElseThrow();
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(7), returned);
  }

  @Test
  void evaluatesExactSqliteTypePrerequisiteExpression() {
    BytecodeProgram program =
        new MooCompiler().compile(MooParser.parse("return typeof({}) == LIST;"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(1), state.returnValue().orElseThrow());
  }

  @Test
  void resolvesIntegerAndStringTypeConstantsAfterLocalLookup() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(MooParser.parse("return {typeof(1) == INT, typeof(\"x\") == STR};"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(new IntegerValue(1), new IntegerValue(1))),
        state.returnValue().orElseThrow());
  }

  @Test
  void resolvesFloatTypeConstantAfterLocalLookup() {
    BytecodeProgram program =
        new MooCompiler().compile(MooParser.parse("return typeof(1.0) == FLOAT;"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    executeAndClose(program, state, new WorldTxn(List.of(), List.of()), new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(1), state.returnValue().orElseThrow());
  }

  @Test
  void resolvesObjectTypeConstantAfterLocalLookup() {
    BytecodeProgram program =
        new MooCompiler().compile(MooParser.parse("return typeof(#0) == OBJ;"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    executeAndClose(program, state, new WorldTxn(List.of(), List.of()), new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(1), state.returnValue().orElseThrow());
  }

  @Test
  void resolvesToastBooleanValuesAndAllTypeConstantsThroughTheVm() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "return {NUM, INT, ERR, MAP, ANON, BOOL, typeof(true), typeof(false), "
                        + "true == 1, false == 0, true == false, !true, !false, "
                        + "toint(true), toint(false), toobj(true), toobj(false), "
                        + "tostr(true), tostr(false), toliteral(true), toliteral(false)};"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(0),
                new IntegerValue(0),
                new IntegerValue(3),
                new IntegerValue(10),
                new IntegerValue(12),
                new IntegerValue(14),
                new IntegerValue(14),
                new IntegerValue(14),
                new IntegerValue(1),
                new IntegerValue(1),
                new IntegerValue(0),
                new IntegerValue(0),
                new IntegerValue(1),
                new IntegerValue(1),
                new IntegerValue(0),
                new ObjectValue(1),
                new ObjectValue(0),
                StringValue.of("true"),
                StringValue.of("false"),
                StringValue.of("true"),
                StringValue.of("false"))),
        state.returnValue().orElseThrow());

    BytecodeProgram values =
        new MooCompiler().compile(MooParser.parse("return {true, false};"));
    VmState valuesState = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));
    new PureVmFixture().execute(values, valuesState);
    assertEquals(
        new ListValue(List.of(BooleanValue.TRUE, BooleanValue.FALSE)),
        valuesState.returnValue().orElseThrow());
  }

  @Test
  void appliesToastBooleanTruthAndRejectsBooleanToFloatConversion() {
    BytecodeProgram truth =
        new MooCompiler().compile(MooParser.parse("return {true && 7 || 9, false && 7 || 9};"));
    VmState truthState = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(truth, truthState);

    assertEquals(
        new ListValue(List.of(new IntegerValue(7), new IntegerValue(9))),
        truthState.returnValue().orElseThrow());

    BytecodeProgram conversion =
        new MooCompiler().compile(MooParser.parse("return `tofloat(true) ! ANY';"));
    VmState conversionState = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));
    new PureVmFixture().execute(conversion, conversionState);
    assertEquals(ErrorValue.E_TYPE, conversionState.returnValue().orElseThrow());
  }

  @Test
  void evaluatesToastAndOrWithSharedLeftAssociativePrecedence() {
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture()
        .execute(new MooCompiler().compile(MooParser.parse("return 1 || 1 && 0;")), state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(0), state.returnValue().orElseThrow());
  }

  @Test
  void integerZeroRaisedToNegativeExponentRaisesDivisionError() {
    BytecodeProgram program = new MooCompiler().compile(MooParser.parse("return 0 ^ -1;"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.ERRORED, state.outcome());
    assertEquals(ErrorValue.E_DIV, state.uncaughtError().orElseThrow());
  }

  @Test
  void evaluatesStructuralListMembershipAndRejectsNonListRightOperand() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "return {{1, {2}} in {{0}, {1, {2}}}, " + "{1, {3}} in {{0}, {1, {2}}}};"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(new IntegerValue(2), new IntegerValue(0))),
        state.returnValue().orElseThrow());

    BytecodeProgram invalid = new MooCompiler().compile(MooParser.parse("return 1 in 1;"));
    VmState invalidState = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(invalid, invalidState);

    assertEquals(VmState.Outcome.ERRORED, invalidState.outcome());
    assertEquals(ErrorValue.E_TYPE, invalidState.uncaughtError().orElseThrow());
  }

  @Test
  void findsCaseInsensitiveSubstringMembershipAtOneBasedBytePosition() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "return {\"bar\" in \"foobar\", \"BAR\" in \"foobar\", "
                        + "\"\" in \"foobar\", \"xyz\" in \"foobar\"};"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(4),
                new IntegerValue(4),
                new IntegerValue(1),
                new IntegerValue(0))),
        state.returnValue().orElseThrow());
  }

  @Test
  void stopsAtForkBoundaryBeforeParentReturnAndCapturesChildDelayAndLocals() {
    ListValue captured =
        new ListValue(
            List.of(
                new IntegerValue(7),
                StringValue.of("captured")));
    BytecodeProgram program =
        new MooCompiler().compile(MooParser.parse("fork (1) return marker; endfork return 99;"));
    VmState state = new VmState(new TaskOrigin(Map.of("marker", captured), 8, TaskOrigin.inferVerbLocation(Map.of("marker", captured)),
        TaskOrigin.calledVerb(Map.of("marker", captured)), TaskOrigin.calledVerb(Map.of("marker", captured)), true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.FORKED, state.outcome());
    assertTrue(state.returnValue().isEmpty());
    VmState.ForkRequest request = state.forkRequest().orElseThrow();
    assertEquals(program.forkVectors().getFirst(), request.program());
    assertEquals(1.0, request.delaySeconds());
    assertEquals(
        Map.ofEntries(
            Map.entry("NUM", new IntegerValue(0)),
            Map.entry("OBJ", new IntegerValue(1)),
            Map.entry("STR", new IntegerValue(2)),
            Map.entry("LIST", new IntegerValue(4)),
            Map.entry("ERR", new IntegerValue(3)),
            Map.entry("INT", new IntegerValue(0)),
            Map.entry("FLOAT", new IntegerValue(9)),
            Map.entry("MAP", new IntegerValue(10)),
            Map.entry("ANON", new IntegerValue(12)),
            Map.entry("WAIF", new IntegerValue(13)),
            Map.entry("BOOL", new IntegerValue(14)),
            Map.entry("true", BooleanValue.TRUE),
            Map.entry("false", BooleanValue.FALSE),
            Map.entry("marker", captured)),
        request.locals());
    assertEquals(8, request.programmer());

    state.continueAfterFork(new IntegerValue(41));
    new PureVmFixture().execute(program, state);
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(99), state.returnValue().orElseThrow());

    VmState child = new VmState(new TaskOrigin(request.locals(), request.programmer(), TaskOrigin.inferVerbLocation(request.locals()),
        TaskOrigin.calledVerb(request.locals()), TaskOrigin.calledVerb(request.locals()), true), new TaskBudget(60_000, 5, 50));
    new PureVmFixture().execute(request.program(), child);
    assertEquals(VmState.Outcome.RETURNED, child.outcome());
    assertEquals(captured, child.returnValue().orElseThrow());
  }

  @Test
  void subtractsTwoFloatsWithoutNumericPromotion() {
    BytecodeProgram program = new MooCompiler().compile(MooParser.parse("return 11.0 - 5.5;"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new FloatValue(5.5), state.returnValue().orElseThrow());
  }

  @Test
  void rejectsMixedFloatIntegerArithmeticAndOrdering() {
    for (String source : new String[] {"return 1.0 + 1;", "return 5.5 > 5;"}) {
      BytecodeProgram program = new MooCompiler().compile(parse(source));
      VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

      new PureVmFixture().execute(program, state);

      assertEquals(VmState.Outcome.ERRORED, state.outcome(), source);
      assertEquals(ErrorValue.E_TYPE, state.uncaughtError().orElseThrow(), source);
    }
  }

  @Test
  void promotesMixedIntegerFloatArithmeticEqualityAndOrderingWhenConfigured() {
    Map<String, MooValue> cases =
        Map.ofEntries(
            Map.entry("return 1 + 0.5;", new FloatValue(1.5)),
            Map.entry("return 1.5 - 1;", new FloatValue(0.5)),
            Map.entry("return 2 * 1.5;", new FloatValue(3.0)),
            Map.entry("return 5 / 2.0;", new FloatValue(2.5)),
            Map.entry("return 5 % 2.0;", new FloatValue(1.0)),
            Map.entry("return 2 ^ 3.0;", new FloatValue(8.0)),
            Map.entry("return 1 == 1.0;", new IntegerValue(1)),
            Map.entry("return {1} == {1.0};", new IntegerValue(1)),
            Map.entry("return 1 in {1.0};", new IntegerValue(1)),
            Map.entry("return 1.5 > 1;", new IntegerValue(1)),
            Map.entry("return true == 1;", new IntegerValue(1)),
            Map.entry("return false == 0;", new IntegerValue(1)));
    PureVmFixture vm = new PureVmFixture(new ValueSemantics(true));

    for (Map.Entry<String, MooValue> test : cases.entrySet()) {
      BytecodeProgram program = new MooCompiler().compile(MooParser.parse(test.getKey()));
      VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

      vm.execute(program, state);

      assertEquals(VmState.Outcome.RETURNED, state.outcome(), test.getKey());
      assertEquals(test.getValue(), state.returnValue().orElseThrow(), test.getKey());
    }
  }

  @Test
  void unorderedFloatRelationsAndEqualityPreservePrimitiveSemantics() {
    Map<Opcode, IntegerValue> expected =
        Map.of(
            Opcode.LESS_THAN, new IntegerValue(0),
            Opcode.LESS_THAN_OR_EQUAL, new IntegerValue(0),
            Opcode.GREATER_THAN, new IntegerValue(0),
            Opcode.GREATER_THAN_OR_EQUAL, new IntegerValue(0),
            Opcode.EQUAL, new IntegerValue(0),
            Opcode.NOT_EQUAL, new IntegerValue(1));

    for (double[] operands :
        List.of(
            new double[] {Double.NaN, 1.0},
            new double[] {1.0, Double.NaN},
            new double[] {Double.NaN, Double.NaN})) {
      for (Map.Entry<Opcode, IntegerValue> test : expected.entrySet()) {
        BytecodeProgram program =
            new BytecodeProgram(
                List.of(
                    new Instruction(
                        Opcode.PUSH_FLOAT, Double.doubleToRawLongBits(operands[0])),
                    new Instruction(
                        Opcode.PUSH_FLOAT, Double.doubleToRawLongBits(operands[1])),
                    new Instruction(test.getKey()),
                    new Instruction(Opcode.RETURN)));
        VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

        new PureVmFixture().execute(program, state);

        assertEquals(VmState.Outcome.RETURNED, state.outcome(), test.getKey().name());
        assertEquals(test.getValue(), state.returnValue().orElseThrow(), test.getKey().name());
      }
    }
  }

  @Test
  void floatDivisionAndModuloByZeroRaiseDivisionError() {
    for (String source : new String[] {"return 1.0 / 0.0;", "return 1.0 % -0.0;"}) {
      BytecodeProgram program = new MooCompiler().compile(parse(source));
      VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

      new PureVmFixture().execute(program, state);

      assertEquals(VmState.Outcome.ERRORED, state.outcome(), source);
      assertEquals(ErrorValue.E_DIV, state.uncaughtError().orElseThrow(), source);
    }
  }

  @Test
  void floatModuloUsesDivisorSign() {
    for (String source : new String[] {"return -15.0 % 4.0;", "return 15.0 % -4.0;"}) {
      BytecodeProgram program = new MooCompiler().compile(parse(source));
      VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

      new PureVmFixture().execute(program, state);

      double expected = source.contains("-15.0") ? 1.0 : -1.0;
      assertEquals(VmState.Outcome.RETURNED, state.outcome(), source);
      assertEquals(new FloatValue(expected), state.returnValue().orElseThrow(), source);
    }
  }

  @Test
  void integerDivisionAndModuloUsePinnedToastBoundaries() {
    for (Map.Entry<String, Long> test :
        Map.of(
                "return -9223372036854775807 / -1;", Long.MAX_VALUE,
                "return -9223372036854775808 / -1;", Long.MIN_VALUE,
                "return -15 % -4;", -3L,
                "return -15 % 4;", 1L,
                "return 15 % -4;", -1L,
                "return 15 % 4;", 3L)
            .entrySet()) {
      BytecodeProgram program = new MooCompiler().compile(MooParser.parse(test.getKey()));
      VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

      new PureVmFixture().execute(program, state);

      assertEquals(VmState.Outcome.RETURNED, state.outcome(), test.getKey());
      assertEquals(
          new IntegerValue(test.getValue()), state.returnValue().orElseThrow(), test.getKey());
    }
  }

  @Test
  void floatBaseIntegerPowerUsesFloatErrorBoundaries() {
    BytecodeProgram finite = new MooCompiler().compile(MooParser.parse("return 2.0 ^ 3;"));
    VmState finiteState = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(finite, finiteState);

    assertEquals(VmState.Outcome.RETURNED, finiteState.outcome());
    assertEquals(new FloatValue(8.0), finiteState.returnValue().orElseThrow());

    String[] sources = {"return 0.0 ^ -1;", "return 1.0e308 ^ 2;", "return 2 ^ 3.0;"};
    ErrorValue[] errors = {ErrorValue.E_DIV, ErrorValue.E_FLOAT, ErrorValue.E_TYPE};
    for (int index = 0; index < sources.length; index++) {
      BytecodeProgram program = new MooCompiler().compile(MooParser.parse(sources[index]));
      VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

      new PureVmFixture().execute(program, state);

      assertEquals(VmState.Outcome.ERRORED, state.outcome(), sources[index]);
      assertEquals(errors[index], state.uncaughtError().orElseThrow(), sources[index]);
    }
  }

  @Test
  void catchExpressionStillBindsBareErrorValue() {
    BytecodeProgram program = new MooCompiler().compile(MooParser.parse("return `1.0 + 1 ! ANY';"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(ErrorValue.E_TYPE, state.returnValue().orElseThrow());
  }

  @Test
  void bindsAStringMessageInStructuredExceptionsThroughTheCompletePipeline() {
    byte[] source =
        StringValue.of("try 1 / 0; except error (E_DIV) return error[2]; endtry").bytes();
    Ast.Program syntax = parse(source);
    Ast.Try tryStatement = assertInstanceOf(Ast.Try.class, syntax.statements().getFirst());
    assertEquals("error", tryStatement.exceptClauses().getFirst().variable().orElseThrow());

    BytecodeProgram program = new MooCompiler().compile(syntax);
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertInstanceOf(StringValue.class, state.returnValue().orElseThrow());
  }

  @Test
  void concatenatesOwnedStringBytesBeforeEquality() {
    BytecodeProgram program =
        new MooCompiler().compile(MooParser.parse("return \"10\" == \"1\" + \"0\";"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(1), state.returnValue().orElseThrow());
  }

  @Test
  void splicesListsIntoListConstructionBeforeRecursiveEquality() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "x = {1, 2.0}; y = {#3, \"four\"}; "
                        + "return {1, 2.0, #3, \"four\"} == {@x, @y};"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(1), state.returnValue().orElseThrow());
  }

  @Test
  void constructsUpdatesAndRecursivelyComparesMaps() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "x = []; x[1] = 2.0; x[#3] = \"four\"; "
                        + "return [1 -> 2.0, #3 -> \"four\"] == x;"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(1), state.returnValue().orElseThrow());
  }

  @Test
  void keepsMapsAndListsUnequal() {
    BytecodeProgram program = new MooCompiler().compile(MooParser.parse("return [] == {};"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(0), state.returnValue().orElseThrow());
  }

  @Test
  void recursivelyComparesNestedListsAndMaps() {
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "return {{1, [\"Key\" -> {\"Alpha\"}]} "
                        + "== {1, [\"key\" -> {\"alpha\"}]}, {1, {2}} == {1, {3}}};"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    new PureVmFixture().execute(program, state);

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(new IntegerValue(1), new IntegerValue(0))),
        state.returnValue().orElseThrow());
  }

  @Test
  void invalidSpliceOperandsAndCollectionMapKeysRaiseTypeError() {
    for (String source :
        new String[] {
          "return `{@1} ! ANY';",
          "return `[{} -> 1] ! ANY';",
          "map = []; return `map[{}] = 1 ! ANY';"
        }) {
      BytecodeProgram program = new MooCompiler().compile(parse(source));
      VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

      new PureVmFixture().execute(program, state);

      assertEquals(VmState.Outcome.RETURNED, state.outcome(), source);
      assertEquals(ErrorValue.E_TYPE, state.returnValue().orElseThrow(), source);
    }
  }

  @Test
  void readsStaticAndComputedBuiltInPropertiesThroughTheSameOwner() {
    WorldObject systemObject =
        new WorldObject(
            0, "System Object", 7, 0, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldTxn world = new WorldTxn(List.of(0L), List.of(systemObject));
    BytecodeProgram program =
        new MooCompiler()
            .compile(
                MooParser.parse("name = \"name\"; return {#0.(name), #0.(\"name\") == #0.name};"));
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    executeAndClose(program, state, world, new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                StringValue.of("System Object"),
                new IntegerValue(1))),
        state.returnValue().orElseThrow());
  }

  @Test
  void computedPropertyNamesRaiseTheFrozenErrors() {
    WorldObject systemObject =
        new WorldObject(
            0, "System Object", 7, 0, -1, -1, List.of(), List.of(), List.of(), List.of());
    String[] sources = {"return #0.(\"nonexistent_prop_xyz\");", "return #0.(1);"};
    ErrorValue[] errors = {ErrorValue.E_PROPNF, ErrorValue.E_TYPE};

    for (int index = 0; index < sources.length; index++) {
      WorldTxn world = new WorldTxn(List.of(0L), List.of(systemObject));
      BytecodeProgram program = new MooCompiler().compile(MooParser.parse(sources[index]));
      VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

      executeAndClose(program, state, world, new BuiltinCatalog(BuiltinHosts.builder().build()));

      assertEquals(VmState.Outcome.ERRORED, state.outcome(), sources[index]);
      assertEquals(errors[index], state.uncaughtError().orElseThrow(), sources[index]);
    }
  }

  @Test
  void caughtErrorsDiscardOnlyPartialGuardedOperands() {
    String source =
        """
        return {
          `max(1, @5) ! E_TYPE => 11',
          `#0.(max(@5)) ! E_TYPE => 22',
          {1, @`max(@5) ! E_TYPE => {2, 3}', 4}
        };
        """;
    VmState state = new VmState(new TaskOrigin(java.util.Map.of(), 0, new world.mongoose.banteng.value.MooValue.ObjectValue(-1),
        "", "", true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler().compile(parse(source)),
        state,
        new WorldTxn(List.of(), List.of()),
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(11),
                new IntegerValue(22),
                new ListValue(
                    List.of(
                        new IntegerValue(1),
                        new IntegerValue(2),
                        new IntegerValue(3),
                        new IntegerValue(4))))),
        state.returnValue().orElseThrow());
  }

  @Test
  void multipleInheritanceVerbLookupAndPassFollowCanonicalAncestorOrder() {
    WorldVerb rootVerb = new WorldVerb(
        "which",
        1,
        new VerbPerms(4),
        ArgSpec.NONE,
        -1,
        ArgSpec.NONE,
        "return \"root\";");
    WorldVerb leftVerb =
        new WorldVerb(
            "which",
            2,
            new VerbPerms(4),
            ArgSpec.NONE,
            -1,
            ArgSpec.NONE,
            "return {\"left\", pass()};");
    WorldVerb rightVerb = new WorldVerb(
        "which",
        3,
        new VerbPerms(4),
        ArgSpec.NONE,
        -1,
        ArgSpec.NONE,
        "return \"right\";");
    WorldObject root =
        new WorldObject(
            1, "root", 0, 1, -1, List.of(), List.of(), List.of(2L, 3L), List.of(rootVerb), List.of());
    WorldObject left =
        new WorldObject(
            2, "left", 0, 2, -1, List.of(1L), List.of(), List.of(4L), List.of(leftVerb), List.of());
    WorldObject right =
        new WorldObject(
            3,
            "right",
            0,
            3,
            -1,
            List.of(1L),
            List.of(),
            List.of(4L),
            List.of(rightVerb),
            List.of());
    WorldObject child =
        new WorldObject(
            4,
            "child",
            0,
            4,
            -1,
            List.of(2L, 3L),
            List.of(),
            List.of(),
            List.of(),
            List.of());
    WorldTxn world = new WorldTxn(List.of(), List.of(root, left, right, child));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(4), "this", new ObjectValue(4)), 4, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(4), "this", new ObjectValue(4))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(4), "this", new ObjectValue(4))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(4), "this", new ObjectValue(4))), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler().compile(MooParser.parse("return #4:which();")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                StringValue.of("left"),
                StringValue.of("root"))),
        state.returnValue().orElseThrow());
  }

  @Test
  void passCarriesOverTheCommandVariablesButNoOthers() {
    WorldObject parent = new WorldObject(1, "parent", 0, 1, -1, List.of(), List.of(), List.of(2L),
        List.of(new WorldVerb("which", 1, new VerbPerms(12), ArgSpec.NONE, -1, ArgSpec.NONE,
            "try return {dobjstr, args, mine}; except e (ANY) return {dobjstr, args, e[2]}; endtry")),
        List.of());
    WorldObject child = new WorldObject(2, "child", 0, 1, -1, List.of(1L), List.of(), List.of(),
        List.of(new WorldVerb("which", 1, new VerbPerms(12), ArgSpec.NONE, -1, ArgSpec.NONE,
            "mine = 5; dobjstr = \"lamp\"; return pass(7);")),
        List.of());
    WorldTxn world = new WorldTxn(List.of(), List.of(parent, child));
    VmState state = new VmState(
        new TaskOrigin(Map.of(), 1, new ObjectValue(-1), "", "", true), new TaskBudget(60_000, 5, 50));

    executeAndClose(new MooCompiler().compile(MooParser.parse("return #2:which();")), state, world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(
        new ListValue(List.of(StringValue.of("lamp"), new ListValue(List.of(new IntegerValue(7))),
            StringValue.of("Variable not found: mine"))),
        state.returnValue().orElseThrow());
  }

  @Test
  void passNeverFallsThroughIntoALaterSiblingSubtree() {
    WorldVerb leftVerb = new WorldVerb(
        "which",
        2,
        new VerbPerms(12),
        ArgSpec.NONE,
        -1,
        ArgSpec.NONE,
        "return pass();");
    WorldVerb rightVerb = new WorldVerb(
        "which",
        3,
        new VerbPerms(4),
        ArgSpec.NONE,
        -1,
        ArgSpec.NONE,
        "return \"wrong sibling\";");
    WorldObject root =
        new WorldObject(
            1, "root", 0, 1, -1, List.of(), List.of(), List.of(2L, 3L), List.of(), List.of());
    WorldObject left =
        new WorldObject(
            2, "left", 0, 2, -1, List.of(1L), List.of(), List.of(4L), List.of(leftVerb), List.of());
    WorldObject right =
        new WorldObject(
            3,
            "right",
            0,
            3,
            -1,
            List.of(1L),
            List.of(),
            List.of(4L),
            List.of(rightVerb),
            List.of());
    WorldObject child =
        new WorldObject(
            4, "child", 0, 4, -1, List.of(2L, 3L), List.of(), List.of(), List.of(), List.of());
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(4), "this", new ObjectValue(4)), 4, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(4), "this", new ObjectValue(4))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(4), "this", new ObjectValue(4))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(4), "this", new ObjectValue(4))), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler()
            .compile(MooParser.parse("return `#4:which() ! E_VERBNF => \"none\"';")),
        state,
        new WorldTxn(List.of(), List.of(root, left, right, child)),
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(
        StringValue.of("none"),
        state.returnValue().orElseThrow());
  }

  @Test
  void verbCallOnAnInvalidObjectRaisesInvalidIndirectionUnlessObjProtoIsValid() {
    // Toast execute.cc OP_CALL_VERB and call_verb2: no valid receiver gives E_INVIND; an invalid
    // object receiver dispatches through a valid $obj_proto.
    WorldVerb probe =
        new WorldVerb("probe", 1, new VerbPerms(4), ArgSpec.NONE, -1, ArgSpec.NONE, "return this;");
    WorldObject system =
        new WorldObject(0, "system", 0, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject player =
        new WorldObject(1, "player", 0, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject prototype =
        new WorldObject(2, "prototype", 0, 1, -1, -1, List.of(), List.of(), List.of(probe), List.of());
    Map<String, MooValue> variables =
        Map.of("player", new ObjectValue(1), "this", new ObjectValue(1));
    VmState state =
        new VmState(new TaskOrigin(variables, 1, TaskOrigin.inferVerbLocation(variables),
            TaskOrigin.calledVerb(variables), TaskOrigin.calledVerb(variables), true),
            new TaskBudget(60_000, 5, 50));
    executeAndClose(
        new MooCompiler().compile(MooParser.parse("return `#99:probe() ! ANY';")),
        state,
        new WorldTxn(List.of(), List.of(system, player, prototype)),
        new BuiltinCatalog(BuiltinHosts.builder().build()));
    assertEquals(ErrorValue.E_INVIND, state.returnValue().orElseThrow());

    WorldObject systemWithPrototype =
        new WorldObject(
            0, "system", 0, 1, -1, -1, List.of(), List.of(), List.of(),
            List.of(new WorldProperty(
                "obj_proto", new ObjectValue(2), 1, new PropertyPerms(1), false, true)));
    VmState protoState =
        new VmState(new TaskOrigin(variables, 1, TaskOrigin.inferVerbLocation(variables),
            TaskOrigin.calledVerb(variables), TaskOrigin.calledVerb(variables), true),
            new TaskBudget(60_000, 5, 50));
    executeAndClose(
        new MooCompiler().compile(MooParser.parse("return `#99:probe() ! ANY';")),
        protoState,
        new WorldTxn(List.of(), List.of(systemWithPrototype, player, prototype)),
        new BuiltinCatalog(BuiltinHosts.builder().build()));
    assertEquals(new ObjectValue(99), protoState.returnValue().orElseThrow());

    // Toast execute.cc OP_GET_PROP: a property read on an invalid object gives E_INVIND.
    VmState propertyState =
        new VmState(new TaskOrigin(variables, 1, TaskOrigin.inferVerbLocation(variables),
            TaskOrigin.calledVerb(variables), TaskOrigin.calledVerb(variables), true),
            new TaskBudget(60_000, 5, 50));
    executeAndClose(
        new MooCompiler().compile(MooParser.parse("return `#99.location ! ANY';")),
        propertyState,
        new WorldTxn(List.of(), List.of(system, player, prototype)),
        new BuiltinCatalog(BuiltinHosts.builder().build()));
    assertEquals(ErrorValue.E_INVIND, propertyState.returnValue().orElseThrow());
  }

  @Test
  void passFromALocationWithoutParentsRaisesInvalidIndirection() {
    WorldVerb verb = new WorldVerb(
        "which",
        1,
        new VerbPerms(12),
        ArgSpec.NONE,
        -1,
        ArgSpec.NONE,
        "return pass();");
    WorldObject object =
        new WorldObject(
            1, "root", 0, 1, -1, -1, List.of(), List.of(), List.of(verb), List.of());
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler()
            .compile(MooParser.parse("return `#1:which() ! E_INVIND => \"none\"';")),
        state,
        new WorldTxn(List.of(), List.of(object)),
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(
        StringValue.of("none"),
        state.returnValue().orElseThrow());
  }

  @Test
  void passAtMaximumDepthReturnsTheErrorAndContinuesWithoutSkippingInstructions() {
    WorldVerb inherited = new WorldVerb("inspect", 1, new VerbPerms(4), ArgSpec.NONE, -1, ArgSpec.NONE, "return 99;");
    WorldObject parent = new WorldObject(1, "parent", 0, 1, -1, List.of(), List.of(),
        List.of(2L), List.of(inherited), List.of());
    WorldObject child = new WorldObject(2, "child", 0, 2, -1, List.of(1L), List.of(),
        List.of(), List.of(), List.of());
    for (String dispatch : List.of("pass()", "call_function(\"pass\")")) {
      VmState state = new VmState(new TaskOrigin(Map.of("this", new ObjectValue(2),
          "verb", StringValue.of("inspect")), 2, new ObjectValue(2),
        TaskOrigin.calledVerb(Map.of("this", new ObjectValue(2),
          "verb", StringValue.of("inspect"))), TaskOrigin.calledVerb(Map.of("this", new ObjectValue(2),
          "verb", StringValue.of("inspect"))), false), new TaskBudget(60_000, 5, 1));
      executeAndClose(new MooCompiler().compile("return {" + dispatch + ", 7};"), state,
          new WorldTxn(List.of(), List.of(parent, child)),
          new BuiltinCatalog(BuiltinHosts.builder().build()));
      assertEquals(VmState.Outcome.RETURNED, state.outcome());
      assertEquals(new ListValue(List.of(ErrorValue.E_MAXREC, new IntegerValue(7))),
          state.returnValue().orElseThrow(), dispatch);
    }
  }

  @Test
  void anonymousVerbCallsAndPassRetainAnonymousReceiverAndLocation() {
    AnonymousObjectValue identity = new AnonymousObjectValue();
    WorldVerb parentVerb = new WorldVerb(
        "which",
        1,
        new VerbPerms(4),
        ArgSpec.NONE,
        -1,
        ArgSpec.NONE,
        "return this;");
    WorldVerb anonymousVerb =
        new WorldVerb(
            "which",
            1,
            new VerbPerms(4),
            ArgSpec.NONE,
            -1,
            ArgSpec.NONE,
            "return {this, pass()};");
    WorldObject parent =
        new WorldObject(
            1, "parent", 0, 1, -1, -1, List.of(), List.of(), List.of(parentVerb), List.of());
    WorldAnonymousObject anonymous =
        new WorldAnonymousObject("anonymous", 0, 1, List.of(1L), List.of(anonymousVerb), List.of());
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1), "anon", identity), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1), "anon", identity)),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1), "anon", identity)), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1), "anon", identity)), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler().compile(MooParser.parse("return anon:which();")),
        state,
        new WorldTxn(
            List.of(),
            List.of(parent),
            Map.of(identity, anonymous),
            Map.of(),
            List.of(),
            1),
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(
        new ListValue(List.of(identity, identity)), state.returnValue().orElseThrow());
  }

  @Test
  void passLeavesTheChildVerbsOwnVariablesBehindHoweverItIsCalled() {
    for (String dispatch : List.of("pass()", "call_function(\"pass\")",
        "call_function(\"call_function\", \"pass\")")) {
      AnonymousObjectValue identity = new AnonymousObjectValue();
      WorldVerb parentVerb = new WorldVerb("inspect", 1, new VerbPerms(4), ArgSpec.NONE, -1, ArgSpec.NONE, "return subject;");
      WorldVerb childVerb =
          new WorldVerb("inspect", 2, new VerbPerms(4), ArgSpec.NONE, -1, ArgSpec.NONE, "subject = args[1]; subject; return " + dispatch + ";");
      WorldObject parent =
          new WorldObject(
              1, "parent", 0, 1, -1, -1, List.of(), List.of(2L), List.of(parentVerb), List.of());
      WorldObject child =
          new WorldObject(
              2,
              "child",
              0,
              2,
              -1,
              List.of(1L),
              List.of(),
              List.of(),
              List.of(childVerb),
              List.of());
      VmState state =
          new VmState(new TaskOrigin(Map.of(
                  "player", new ObjectValue(2),
                  "this", new ObjectValue(2),
                  "subject", identity), 2, TaskOrigin.inferVerbLocation(Map.of(
                  "player", new ObjectValue(2),
                  "this", new ObjectValue(2),
                  "subject", identity)),
        TaskOrigin.calledVerb(Map.of(
                  "player", new ObjectValue(2),
                  "this", new ObjectValue(2),
                  "subject", identity)), TaskOrigin.calledVerb(Map.of(
                  "player", new ObjectValue(2),
                  "this", new ObjectValue(2),
                  "subject", identity)), true), new TaskBudget(60_000, 5, 50));

      executeAndClose(
          new MooCompiler().compile(MooParser.parse("return #2:inspect(subject);")),
          state,
          new WorldTxn(List.of(), List.of(parent, child)),
          new BuiltinCatalog(BuiltinHosts.builder().build()));

      assertEquals(VmState.Outcome.RETURNED, state.outcome());
      assertEquals(ErrorValue.E_VARNF, state.returnValue().orElseThrow());
    }
  }

  @Test
  void primitiveVerbCallsUseSystemPrototypeAndRetainPrimitiveThis() {
    WorldVerb inspect = new WorldVerb(
        "inspect",
        1,
        new VerbPerms(4),
        ArgSpec.NONE,
        -1,
        ArgSpec.NONE,
        "return this;");
    WorldObject system =
        new WorldObject(
            0,
            "system",
            4,
            1,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            List.of(new WorldProperty(
                "list_proto",
                new ObjectValue(2),
                1,
                new PropertyPerms(0),
                false,
                false)));
    WorldObject prototype =
        new WorldObject(
            2, "list prototype", 0, 1, -1, -1, List.of(), List.of(), List.of(inspect), List.of());
    ListValue receiver = new ListValue(List.of(new IntegerValue(7), new IntegerValue(8)));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1), "value", receiver), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1), "value", receiver)),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1), "value", receiver)), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1), "value", receiver)), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler().compile(MooParser.parse("return value:inspect();")),
        state,
        new WorldTxn(List.of(), List.of(system, prototype)),
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(receiver, state.returnValue().orElseThrow());
  }

  @Test
  void primitiveVerbCallsDistinguishMissingPrototypeFromMissingVerb() {
    WorldObject systemWithoutPrototype =
        new WorldObject(
            0, "system", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject systemWithPrototype =
        new WorldObject(
            0,
            "system",
            4,
            1,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            List.of(new WorldProperty(
                "int_proto",
                new ObjectValue(2),
                1,
                new PropertyPerms(0),
                false,
                false)));
    WorldObject prototype =
        new WorldObject(
            2, "integer prototype", 0, 1, -1, -1, List.of(), List.of(), List.of(), List.of());

    List<WorldTxn> worlds =
        List.of(
            new WorldTxn(List.of(), List.of(systemWithoutPrototype)),
            new WorldTxn(List.of(), List.of(systemWithPrototype, prototype)));
    List<ErrorValue> expectedErrors = List.of(ErrorValue.E_TYPE, ErrorValue.E_VERBNF);
    for (int index = 0; index < worlds.size(); index++) {
      WorldTxn world = worlds.get(index);
      VmState state =
          new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));
      executeAndClose(
          new MooCompiler().compile(MooParser.parse("return 123:missing();")),
          state,
          world,
          new BuiltinCatalog(BuiltinHosts.builder().build()));

      assertEquals(VmState.Outcome.ERRORED, state.outcome());
      assertEquals(expectedErrors.get(index), state.uncaughtError().orElseThrow());
    }
  }

  @Test
  void passFromPrimitivePrototypeRetainsPrimitiveReceiver() {
    WorldVerb inherited = new WorldVerb(
        "length",
        1,
        new VerbPerms(4),
        ArgSpec.NONE,
        -1,
        ArgSpec.NONE,
        "return length(this);");
    WorldVerb override = new WorldVerb(
        "length",
        1,
        new VerbPerms(4),
        ArgSpec.NONE,
        -1,
        ArgSpec.NONE,
        "return pass();");
    WorldObject system =
        new WorldObject(
            0,
            "system",
            4,
            1,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            List.of(new WorldProperty(
                "list_proto",
                new ObjectValue(3),
                1,
                new PropertyPerms(0),
                false,
                false)));
    WorldObject base =
        new WorldObject(
            2, "base", 0, 1, -1, -1, List.of(), List.of(3L), List.of(inherited), List.of());
    WorldObject prototype =
        new WorldObject(
            3, "list prototype", 0, 1, -1, 2, List.of(), List.of(), List.of(override), List.of());
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler().compile(MooParser.parse("return {1, 2, 3}:length();")),
        state,
        new WorldTxn(List.of(), List.of(system, base, prototype)),
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new IntegerValue(3), state.returnValue().orElseThrow());
  }

  @Test
  void createRunsInitializeWithSuppliedArgumentsAndReturnsTheCreatedObject() {
    WorldProperty marker =
        new WorldProperty("marker", new IntegerValue(0), 1, new PropertyPerms(0), false, true);
    WorldVerb initialize =
        new WorldVerb(
            "initialize",
            1,
            new VerbPerms(4),
            ArgSpec.NONE,
            -1,
            ArgSpec.NONE,
            "this.marker = args[1]; return 999;");
    WorldObject parent =
        new WorldObject(
            0,
            "parent",
            128,
            0,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(initialize),
            List.of(marker));
    WorldObject wizard =
        new WorldObject(1, "wizard", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldTxn world = new WorldTxn(List.of(1L), List.of(parent, wizard));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndCommit(
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "created = create(#0, {42}); return {created, created.marker};")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(
        new ListValue(List.of(new ObjectValue(2), new IntegerValue(42))),
        state.returnValue().orElseThrow());
  }

  @Test
  void createReturnOverrideCannotCollideWithAnOrdinaryLegalLocalName() {
    WorldVerb initialize =
        new WorldVerb(
            "initialize",
            1,
            new VerbPerms(4),
            ArgSpec.NONE,
            -1,
            ArgSpec.NONE,
            "__banteng_create_result = 77; return __banteng_create_result;");
    WorldVerb ordinary =
        new WorldVerb(
            "ordinary",
            1,
            new VerbPerms(4),
            ArgSpec.NONE,
            -1,
            ArgSpec.NONE,
            "__banteng_create_result = 88; return __banteng_create_result;");
    WorldObject parent =
        new WorldObject(
            0,
            "parent",
            128,
            0,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(initialize, ordinary),
            List.of());
    WorldObject wizard =
        new WorldObject(1, "wizard", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler()
            .compile(MooParser.parse("return {#0:ordinary(), create(#0)};")),
        state,
        new WorldTxn(List.of(1L), List.of(parent, wizard)),
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(
        new ListValue(List.of(new IntegerValue(88), new ObjectValue(2))),
        state.returnValue().orElseThrow());
  }

  @Test
  void verbFramesSkipNonExecutableMatchesPopulateLocalsAndScopeProgrammer() {
    WorldVerb executable =
        new WorldVerb(
            "Mi*XeD",
            7,
            new VerbPerms(4),
            ArgSpec.NONE,
            -1,
            ArgSpec.NONE,
            "set_task_perms(#9); "
                + "return {this, player, caller, verb, args, argstr, create(#-1)};");
    WorldVerb nonExecutable = new WorldVerb(
        "mixed",
        8,
        new VerbPerms(8),
        ArgSpec.NONE,
        -1,
        ArgSpec.NONE,
        "return 0;");
    WorldObject parent =
        new WorldObject(
            1, "parent", 0, 1, -1, -1, List.of(), List.of(2L), List.of(executable), List.of());
    WorldObject child =
        new WorldObject(
            2, "child", 0, 2, -1, 1, List.of(), List.of(), List.of(nonExecutable), List.of());
    WorldObject player =
        new WorldObject(3, "player", 0, 3, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject caller =
        new WorldObject(4, "caller", 0, 4, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject verbOwner =
        new WorldObject(7, "verb owner", 4, 7, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject delegatedProgrammer =
        new WorldObject(9, "delegated", 0, 9, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldTxn world =
        new WorldTxn(
            List.of(), List.of(parent, child, player, caller, verbOwner, delegatedProgrammer));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(3), "this", new ObjectValue(4)), 3, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(3), "this", new ObjectValue(4))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(3), "this", new ObjectValue(4))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(3), "this", new ObjectValue(4))), true), new TaskBudget(60_000, 5, 50));

    executeAndCommit(
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "result = #2:(\"MIXED\")(42); after = create(#-1); "
                        + "return {result, after};")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new ListValue(
                    List.of(
                        new ObjectValue(2),
                        new ObjectValue(3),
                        new ObjectValue(4),
                        StringValue.of("MIXED"),
                        new ListValue(List.of(new IntegerValue(42))),
                        StringValue.of(new byte[0]),
                        new ObjectValue(10))),
                new ObjectValue(11))),
        state.returnValue().orElseThrow());
    try (WorldTxn view = world.begin()) {
      assertEquals(9, view.object(10).orElseThrow().owner());
      assertEquals(3, view.object(11).orElseThrow().owner());
    }
  }

  @Test
  void nestedVerbAndEvalThreadModesStartEnabledWithoutLeakingToCallers() {
    WorldVerb mode =
        new WorldVerb(
            "mode",
            1,
            new VerbPerms(4),
            ArgSpec.NONE,
            -1,
            ArgSpec.NONE,
            "before = set_thread_mode(); "
                + "evaluated = eval(\"inside = set_thread_mode(); set_thread_mode(1); "
                + "return {inside, set_thread_mode()};\"); "
                + "after_eval = set_thread_mode(); set_thread_mode(1); "
                + "return {before, evaluated, after_eval, set_thread_mode()};");
    WorldObject object =
        new WorldObject(
            1, "mode object", 6, 1, -1, -1, List.of(), List.of(), List.of(mode), List.of());
    WorldTxn world = new WorldTxn(List.of(1L), List.of(object));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "set_thread_mode(0); nested = #1:mode(); "
                        + "return {nested, set_thread_mode()};")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new ListValue(
                    List.of(
                        new IntegerValue(1),
                        new ListValue(
                            List.of(
                                new IntegerValue(1),
                                new ListValue(
                                    List.of(new IntegerValue(1), new IntegerValue(1))))),
                        new IntegerValue(1),
                        new IntegerValue(1))),
                new IntegerValue(0))),
        state.returnValue().orElseThrow());
  }

  @Test
  void nonDebugEvalAtMaximumStackDepthPreservesAssignmentAndContinues() {
    WorldObject programmer =
        new WorldObject(
            7, "programmer", 6, 7, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldTxn world = new WorldTxn(List.of(7L), List.of(programmer));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(7), "this", new ObjectValue(7)), 7, new ObjectValue(7),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(7), "this", new ObjectValue(7))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(7), "this", new ObjectValue(7))), false), new TaskBudget(10_000, 5, 1));

    executeAndClose(
        new MooCompiler().compile("x = eval(\"return 1;\"); y = 2; return {x, y};"),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(ErrorValue.E_MAXREC, new IntegerValue(2))),
        state.returnValue().orElseThrow());
  }

  @Test
  void evalUsesFreshToastPredefinedVariables() {
    WorldObject programmer =
        new WorldObject(
            7, "programmer", 6, 7, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldTxn world = new WorldTxn(List.of(7L), List.of(programmer));
    MooValue source = StringValue.of("source");
    VmState state =
        new VmState(new TaskOrigin(Map.of(
                "player", new ObjectValue(3),
                "this", new ObjectValue(7),
                "caller", new ObjectValue(5),
                "verb", StringValue.of("outer"),
                "args", new ListValue(List.of(source)),
                "argstr", source), 7, TaskOrigin.inferVerbLocation(Map.of(
                "player", new ObjectValue(3),
                "this", new ObjectValue(7),
                "caller", new ObjectValue(5),
                "verb", StringValue.of("outer"),
                "args", new ListValue(List.of(source)),
                "argstr", source)),
        TaskOrigin.calledVerb(Map.of(
                "player", new ObjectValue(3),
                "this", new ObjectValue(7),
                "caller", new ObjectValue(5),
                "verb", StringValue.of("outer"),
                "args", new ListValue(List.of(source)),
                "argstr", source)), TaskOrigin.calledVerb(Map.of(
                "player", new ObjectValue(3),
                "this", new ObjectValue(7),
                "caller", new ObjectValue(5),
                "verb", StringValue.of("outer"),
                "args", new ListValue(List.of(source)),
                "argstr", source)), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "return eval(\"return {player, caller, this, dobj, iobj, "
                        + "dobjstr, iobjstr, argstr, prepstr, verb, args};\");")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    MooValue emptyString = StringValue.of(new byte[0]);
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(1),
                new ListValue(
                    List.of(
                        new ObjectValue(3),
                        new ObjectValue(7),
                        new ObjectValue(-1),
                        new ObjectValue(-1),
                        new ObjectValue(-1),
                        emptyString,
                        emptyString,
                        emptyString,
                        emptyString,
                        emptyString,
                        new ListValue(List.of()))))),
        state.returnValue().orElseThrow());
  }

  @Test
  void callersReturnsCallerFramesAndOptionallyAppendsSourceLines() {
    WorldVerb inspect =
        new WorldVerb("inspect", 1, new VerbPerms(4), ArgSpec.NONE, -1, ArgSpec.NONE,
            "return {callers(), callers(1), call_function(\"callers\", 1), "
                + "call_function(\"call_function\", \"callers\", 1)};");
    WorldObject object =
        new WorldObject(
            1, "caller object", 4, 1, -1, -1, List.of(), List.of(), List.of(inspect), List.of());
    WorldTxn world = new WorldTxn(List.of(1L), List.of(object));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler().compile(MooParser.parse("unused = 1;\nreturn #1:inspect();")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    List<MooValue> fields =
        List.of(new ObjectValue(1), StringValue.of(new byte[0]), new ObjectValue(1),
            new ObjectValue(1), new ObjectValue(1));
    List<MooValue> numberedFields = new ArrayList<>(fields);
    numberedFields.add(new IntegerValue(2));
    ListValue caller = new ListValue(List.of(new ListValue(fields)));
    ListValue numbered = new ListValue(List.of(new ListValue(numberedFields)));
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new ListValue(List.of(caller, numbered, numbered, numbered)),
        state.returnValue().orElseThrow());
  }

  @Test
  void callersIncludesTheSuspendedEvalBuiltinContinuation() {
    WorldObject wizard =
        new WorldObject(
            1, "wizard", 6, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldTxn world = new WorldTxn(List.of(1L), List.of(wizard));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler()
            .compile(MooParser.parse("return eval(\"return {callers(), callers(1)};\");")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    ListValue evalBuiltin =
        new ListValue(
            List.of(
                new ObjectValue(-1),
                StringValue.of("eval"),
                new ObjectValue(-1),
                new ObjectValue(-1),
                new ObjectValue(1)));
    ListValue root =
        new ListValue(
            List.of(
                new ObjectValue(1),
                StringValue.of(new byte[0]),
                new ObjectValue(1),
                new ObjectValue(1),
                new ObjectValue(1)));
    ListValue evalBuiltinWithLine =
        new ListValue(
            List.of(
                new ObjectValue(-1),
                StringValue.of("eval"),
                new ObjectValue(-1),
                new ObjectValue(-1),
                new ObjectValue(1),
                new IntegerValue(2)));
    ListValue rootWithLine =
        new ListValue(
            List.of(
                new ObjectValue(1),
                StringValue.of(new byte[0]),
                new ObjectValue(1),
                new ObjectValue(1),
                new ObjectValue(1),
                new IntegerValue(1)));
    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                new IntegerValue(1),
                new ListValue(
                    List.of(
                        new ListValue(List.of(evalBuiltin, root)),
                        new ListValue(
                            List.of(evalBuiltinWithLine, rootWithLine)))))),
        state.returnValue().orElseThrow());
  }

  @Test
  void nestedVerbCallsInheritCommandParsingLocals() {
    WorldVerb inspect =
        new WorldVerb(
            "inspect",
            1,
            new VerbPerms(4),
            ArgSpec.NONE,
            -1,
            ArgSpec.NONE,
            "return {argstr, dobj, dobjstr, prepstr, iobj, iobjstr};");
    WorldObject object =
        new WorldObject(
            1, "object", 4, 1, -1, -1, List.of(), List.of(), List.of(inspect), List.of());
    WorldTxn world = new WorldTxn(List.of(1L), List.of(object));
    VmState state =
        new VmState(new TaskOrigin(Map.of(
                "player", new ObjectValue(1),
                "this", new ObjectValue(1),
                "argstr", text("widget in box"),
                "dobj", new ObjectValue(2),
                "dobjstr", text("widget"),
                "prepstr", text("in"),
                "iobj", new ObjectValue(3),
                "iobjstr", text("box")), 1, TaskOrigin.inferVerbLocation(Map.of(
                "player", new ObjectValue(1),
                "this", new ObjectValue(1),
                "argstr", text("widget in box"),
                "dobj", new ObjectValue(2),
                "dobjstr", text("widget"),
                "prepstr", text("in"),
                "iobj", new ObjectValue(3),
                "iobjstr", text("box"))),
        TaskOrigin.calledVerb(Map.of(
                "player", new ObjectValue(1),
                "this", new ObjectValue(1),
                "argstr", text("widget in box"),
                "dobj", new ObjectValue(2),
                "dobjstr", text("widget"),
                "prepstr", text("in"),
                "iobj", new ObjectValue(3),
                "iobjstr", text("box"))), TaskOrigin.calledVerb(Map.of(
                "player", new ObjectValue(1),
                "this", new ObjectValue(1),
                "argstr", text("widget in box"),
                "dobj", new ObjectValue(2),
                "dobjstr", text("widget"),
                "prepstr", text("in"),
                "iobj", new ObjectValue(3),
                "iobjstr", text("box"))), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler().compile(MooParser.parse("return #1:inspect();")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(
            List.of(
                text("widget in box"),
                new ObjectValue(2),
                text("widget"),
                text("in"),
                new ObjectValue(3),
                text("box"))),
        state.returnValue().orElseThrow());
  }

  @Test
  void movePositionSurvivesDestinationAcceptVerbContinuation() {
    WorldVerb accept = new WorldVerb(
        "accept",
        1,
        new VerbPerms(4),
        ArgSpec.NONE,
        -1,
        ArgSpec.NONE,
        "return 1;");
    WorldObject room =
        new WorldObject(
            0, "room", 0, 1, -1, -1, List.of(2L, 3L), List.of(), List.of(accept), List.of());
    WorldObject wizard =
        new WorldObject(
            1, "wizard", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject first =
        new WorldObject(
            2, "first", 0, 1, 0, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject second =
        new WorldObject(
            3, "second", 0, 1, 0, -1, List.of(), List.of(), List.of(), List.of());
    WorldTxn world = new WorldTxn(List.of(1L), List.of(room, wizard, first, second));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndCommit(
        new MooCompiler().compile(MooParser.parse("move(#3, #0, 1); return #0.contents;")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(new ObjectValue(3), new ObjectValue(2))),
        state.returnValue().orElseThrow());
    assertEquals(
        List.of(3L, 2L),
        assertInstanceOf(WorldObject.class, world.snapshot().objects().get(0L)).contents());
  }

  @Test
  void newWaifUsesCallingVerbReceiverAsClassAndProgrammerAsOwner() {
    WorldVerb constructor =
        new WorldVerb(
            "new",
            1,
            new VerbPerms(4),
            ArgSpec.NONE,
            -1,
            ArgSpec.NONE,
            "set_task_perms(caller_perms()); player = caller_perms(); return new_waif();");
    WorldObject wizard =
        new WorldObject(
            1, "wizard", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject waifClass =
        new WorldObject(
            7, "waif class", 0, 1, -1, -1, List.of(), List.of(), List.of(constructor), List.of());
    WorldTxn world = new WorldTxn(List.of(1L), List.of(wizard, waifClass));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler().compile(MooParser.parse("return #7:new();")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    WaifValue waif = assertInstanceOf(WaifValue.class, state.returnValue().orElseThrow());
    assertEquals(new ObjectValue(7), waif.classObject());
    assertEquals(new ObjectValue(1), waif.owner());
  }

  @Test
  void waifPropertyAliasesUseTransactionOwnedStateThroughTheCompletePipeline() {
    WorldVerb constructor =
        new WorldVerb(
            "new",
            1,
            new VerbPerms(4),
            ArgSpec.NONE,
            -1,
            ArgSpec.NONE,
            "set_task_perms(caller_perms()); player = caller_perms(); return new_waif();");
    WorldObject wizard =
        new WorldObject(
            1, "wizard", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject waifClass =
        new WorldObject(
            7,
            "waif class",
            0,
            1,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(constructor),
            List.of(new WorldProperty(
                ":marker",
                new IntegerValue(0),
                1,
                new PropertyPerms(0),
                false,
                true)));
    WorldTxn world = new WorldTxn(List.of(1L), List.of(wizard, waifClass));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndCommit(
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "waif = #7:new(); alias = waif; waif.marker = 7; alias.marker = 42; "
                        + "return {waif == alias, waif.marker, alias.class == #7};")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(new IntegerValue(1), new IntegerValue(42), new IntegerValue(1))),
        state.returnValue().orElseThrow());
    try (WorldTxn view = world.begin()) {
      assertEquals(1, view.snapshot().waifs().size());
    }
  }

  @Test
  void recyclingWaifClassMakesExistingInstanceReportNothingAsItsClass() {
    WorldVerb constructor =
        new WorldVerb(
            "new",
            1,
            new VerbPerms(4),
            ArgSpec.NONE,
            -1,
            ArgSpec.NONE,
            "set_task_perms(caller_perms()); player = caller_perms(); return new_waif();");
    WorldObject wizard =
        new WorldObject(
            1, "wizard", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject waifClass =
        new WorldObject(
            7, "waif class", 0, 1, -1, -1, List.of(), List.of(), List.of(constructor), List.of());
    WorldTxn world = new WorldTxn(List.of(1L), List.of(wizard, waifClass));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndCommit(
        new MooCompiler()
            .compile(MooParser.parse("waif = #7:new(); recycle(#7); return waif.class;")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(new ObjectValue(-1), state.returnValue().orElseThrow());
  }

  @Test
  void waifValuesFollowClassPropertyAddDeleteAndRenameLikeToast() {
    WorldVerb constructor =
        new WorldVerb(
            "new",
            1,
            new VerbPerms(4),
            ArgSpec.NONE,
            -1,
            ArgSpec.NONE,
            "set_task_perms(caller_perms()); player = caller_perms(); return new_waif();");
    WorldObject wizard =
        new WorldObject(
            1, "wizard", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject waifClass =
        new WorldObject(
            7,
            "waif class",
            0,
            1,
            -1,
            -1,
            List.of(),
            List.of(8L),
            List.of(constructor),
            List.of(new WorldProperty(
                ":foo", new IntegerValue(1), 1, new PropertyPerms(3), false, true)));
    WorldObject childClass =
        new WorldObject(
            8,
            "child class",
            0,
            1,
            -1,
            7,
            List.of(),
            List.of(),
            List.of(),
            List.of(new WorldProperty(
                ":foo", new IntegerValue(1), 1, new PropertyPerms(3), true, false)));
    WorldTxn world = new WorldTxn(List.of(1L), List.of(wizard, waifClass, childClass));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndCommit(
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "w = #7:new(); w.foo = 5; d = #8:new(); d.foo = 6; "
                        + "add_property(#7, \":x\", 3, {#1, \"rw\"}); r1 = w.foo; "
                        + "set_property_info(#7, \":foo\", {#1, \"rw\", \":bar\"}); "
                        + "r2 = {w.x, w.bar, `w.foo ! ANY', d.bar}; "
                        + "set_property_info(#7, \":bar\", {#1, \"rw\", \"plain\"}); "
                        + "r3 = {`w.bar ! ANY', `d.bar ! ANY'}; "
                        + "set_property_info(#7, \"plain\", {#1, \"rw\", \":bar\"}); "
                        + "r4 = {w.bar, d.bar}; w.bar = 9; "
                        + "delete_property(#7, \":bar\"); r5 = `w.bar ! ANY'; "
                        + "try w.bar = 1; r6 = 0; except e (ANY) r6 = e[1]; endtry "
                        + "add_property(#7, \":bar\", 1, {#1, \"rw\"}); "
                        + "return {r1, r2, r3, r4, r5, r6, w.bar, w.x};")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(
        VmState.Outcome.RETURNED, state.outcome(), () -> state.uncaughtError().toString());
    assertEquals(
        new ListValue(List.of(
            new IntegerValue(5),
            new ListValue(List.of(
                // d's class cache was dropped by add_property before the rename, so d still holds
                // the old ":foo" propdef and its 6 is lost (waif.cc waif_rename_propdef).
                new IntegerValue(3), new IntegerValue(5), ErrorValue.E_PROPNF, new IntegerValue(1))),
            new ListValue(List.of(ErrorValue.E_PROPNF, ErrorValue.E_PROPNF)),
            new ListValue(List.of(new IntegerValue(1), new IntegerValue(1))),
            ErrorValue.E_PROPNF,
            ErrorValue.E_PROPNF,
            new IntegerValue(1),
            new IntegerValue(3))),
        state.returnValue().orElseThrow());
  }

  @Test
  void propertiesAndVerbsOfAnAnonymousChildListOnlyItsOwnDefinitions() {
    WorldObject wizard =
        new WorldObject(
            1, "wizard", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject parent =
        new WorldObject(
            7, "parent", 0, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldTxn world = new WorldTxn(List.of(1L), List.of(wizard, parent));
    Map<String, MooValue> locals = Map.of("player", new ObjectValue(1), "this", new ObjectValue(1));
    VmState state =
        new VmState(new TaskOrigin(locals, 1, TaskOrigin.inferVerbLocation(locals),
        TaskOrigin.calledVerb(locals), TaskOrigin.calledVerb(locals), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "add_property(#7, \"p\", 17, {#1, \"r\"}); "
                        + "add_verb(#7, {#1, \"rxd\", \"v\"}, {\"this\", \"none\", \"this\"}); "
                        + "a = create(#7, 1); "
                        + "return {properties(a), verbs(a)};")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(
        VmState.Outcome.RETURNED, state.outcome(), () -> state.uncaughtError().toString());
    assertEquals(
        new ListValue(List.of(new ListValue(List.of()), new ListValue(List.of()))),
        state.returnValue().orElseThrow());
  }

  @Test
  void propertyAndVerbBuiltinsCheckObjectKindsAndDescendantsLikeToast() {
    WorldObject wizard =
        new WorldObject(
            1, "wizard", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject parent =
        new WorldObject(
            7, "parent", 0, 1, -1, -1, List.of(), List.of(8L), List.of(), List.of());
    WorldObject child =
        new WorldObject(
            8, "child", 0, 9, -1, 7, List.of(), List.of(), List.of(), List.of());
    WorldObject other =
        new WorldObject(
            9, "other", 0, 9, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldTxn world = new WorldTxn(List.of(1L), List.of(wizard, parent, child, other));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "r = {`add_property(#8, \"foobar\", 0, {#1, \"rw\"}) ! ANY', "
                        + "`add_property(#7, \"foobar\", 0, {#1, \"\"}) ! ANY', "
                        + "`add_property(#999, \"y\", 1, {#1, \"q\", \"y\"}) ! ANY', "
                        + "`add_property(#7, \"y\", 1, {#1, \"r\", \"y\"}) ! ANY'}; "
                        + "add_property(#8, \"cx\", 0, {#1, \"rc\"}); "
                        + "add_property(#8, \"nx\", 0, {#1, \"r\"}); "
                        + "r = {@r, property_info(#8, \"cx\")[1], property_info(#8, \"nx\")[1]}; "
                        + "a = create(#7, 1); "
                        + "return {@r, `add_property(a, \"z\", 1, {#1, \"r\"}) ! ANY', "
                        + "`add_verb(a, {#1, \"rx\", \"y\"}, {\"this\", \"none\", \"this\"}) ! ANY', "
                        + "`set_verb_code(a, \"x\", {}) ! ANY', `set_verb_code(a, 0, {}) ! ANY', "
                        + "`verb_info(a, \"x\") ! ANY', `verb_code(a, \"x\") ! ANY', verbs(a)};")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(
        VmState.Outcome.RETURNED, state.outcome(), () -> state.uncaughtError().toString());
    assertEquals(
        new ListValue(List.of(
            new IntegerValue(0),
            ErrorValue.E_INVARG,
            ErrorValue.E_INVARG,
            ErrorValue.E_TYPE,
            new ObjectValue(9),
            new ObjectValue(1),
            ErrorValue.E_TYPE,
            ErrorValue.E_TYPE,
            ErrorValue.E_TYPE,
            ErrorValue.E_TYPE,
            ErrorValue.E_VERBNF,
            ErrorValue.E_VERBNF,
            new ListValue(List.of()))),
        state.returnValue().orElseThrow());
  }

  @Test
  void newWaifRejectsAnonymousCallingReceiverWithInvalidArgument() {
    WorldVerb constructor = new WorldVerb(
        "new",
        1,
        new VerbPerms(12),
        ArgSpec.NONE,
        -1,
        ArgSpec.NONE,
        "return new_waif();");
    WorldObject wizard =
        new WorldObject(
            1, "wizard", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject parent =
        new WorldObject(
            7, "parent", 0, 1, -1, -1, List.of(), List.of(), List.of(constructor), List.of());
    WorldTxn world = new WorldTxn(List.of(1L), List.of(wizard, parent));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler()
            .compile(MooParser.parse("anonymous = create(#7, 1); return anonymous:new();")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.ERRORED, state.outcome());
    assertEquals(ErrorValue.E_INVARG, state.uncaughtError().orElseThrow());
  }

  @Test
  void createWithAnonymousFlagCommitsAnonymousIdentityWithoutPermanentAllocation() {
    WorldObject parent =
        new WorldObject(
            0, "anonymous parent", 0, 0, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject programmer =
        new WorldObject(
            1, "programmer", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldTxn world = new WorldTxn(List.of(1L), List.of(parent, programmer));
    VmState state =
        new VmState(new TaskOrigin(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndCommit(
        new MooCompiler().compile(MooParser.parse("return create(#0, 1);")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    AnonymousObjectValue identity =
        assertInstanceOf(AnonymousObjectValue.class, state.returnValue().orElseThrow());
    try (WorldTxn view = world.begin()) {
      assertEquals(2, view.objectCount());
      assertEquals(1, view.maximumObjectId());
      assertEquals(0, view.anonymousObject(identity).orElseThrow().parent());
      assertEquals(1, view.anonymousObject(identity).orElseThrow().owner());
      assertTrue(view.object(0).orElseThrow().children().isEmpty());
    }
  }

  @Test
  void anonymousOwnerIsIntrinsicAndWizardControlled() {
    AnonymousObjectValue identity = new AnonymousObjectValue();
    WorldObject parent =
        new WorldObject(0, "parent", 0, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject wizard =
        new WorldObject(1, "wizard", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject programmer =
        new WorldObject(2, "programmer", 2, 2, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject replacement =
        new WorldObject(3, "replacement", 0, 3, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldAnonymousObject anonymous =
        new WorldAnonymousObject("anonymous", 0, 2, List.of(0L), List.of(), List.of());
    WorldTxn world =
        new WorldTxn(
            List.of(),
            List.of(parent, wizard, programmer, replacement),
            Map.of(identity, anonymous),
            Map.of(),
            List.of(),
            3);

    VmState wizardWrite =
        new VmState(new TaskOrigin(Map.of("subject", identity, "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("subject", identity, "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("subject", identity, "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("subject", identity, "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));
    executeAndCommit(
        new MooCompiler().compile("subject.owner = #3; return subject.owner;"),
        wizardWrite,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));
    assertEquals(new ObjectValue(3), wizardWrite.returnValue().orElseThrow());
    try (WorldTxn view = world.begin()) {
      assertEquals(3, view.anonymousObject(identity).orElseThrow().owner());
    }

    VmState programmerWrite =
        new VmState(new TaskOrigin(Map.of("subject", identity, "this", new ObjectValue(2)), 2, TaskOrigin.inferVerbLocation(Map.of("subject", identity, "this", new ObjectValue(2))),
        TaskOrigin.calledVerb(Map.of("subject", identity, "this", new ObjectValue(2))), TaskOrigin.calledVerb(Map.of("subject", identity, "this", new ObjectValue(2))), true), new TaskBudget(60_000, 5, 50));
    executeAndClose(
        new MooCompiler().compile("subject.owner = #2;"),
        programmerWrite,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));
    assertEquals(ErrorValue.E_PERM, programmerWrite.uncaughtError().orElseThrow());

    VmState wrongType =
        new VmState(new TaskOrigin(Map.of("subject", identity, "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("subject", identity, "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("subject", identity, "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("subject", identity, "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));
    executeAndClose(
        new MooCompiler().compile("subject.owner = 1;"),
        wrongType,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));
    assertEquals(ErrorValue.E_TYPE, wrongType.uncaughtError().orElseThrow());

    VmState programmerFlag =
        new VmState(new TaskOrigin(Map.of("subject", identity, "this", new ObjectValue(2)), 2, TaskOrigin.inferVerbLocation(Map.of("subject", identity, "this", new ObjectValue(2))),
        TaskOrigin.calledVerb(Map.of("subject", identity, "this", new ObjectValue(2))), TaskOrigin.calledVerb(Map.of("subject", identity, "this", new ObjectValue(2))), true), new TaskBudget(60_000, 5, 50));
    executeAndClose(
        new MooCompiler().compile("subject.wizard = 0;"),
        programmerFlag,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));
    assertEquals(ErrorValue.E_PERM, programmerFlag.uncaughtError().orElseThrow());

    VmState wizardFlag =
        new VmState(new TaskOrigin(Map.of("subject", identity, "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("subject", identity, "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("subject", identity, "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("subject", identity, "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));
    executeAndClose(
        new MooCompiler().compile("subject.wizard = 0;"),
        wizardFlag,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));
    assertEquals(ErrorValue.E_INVARG, wizardFlag.uncaughtError().orElseThrow());
  }

  @Test
  void caughtErrorTracebackAlwaysInvalidatesAnonymousReceiverAndLocation() {
    AnonymousObjectValue identity = new AnonymousObjectValue();
    WorldVerb boom = new WorldVerb(
        "boom",
        1,
        new VerbPerms(12),
        ArgSpec.NONE,
        -1,
        ArgSpec.NONE,
        "return 1 / 0;");
    WorldObject parent =
        new WorldObject(
            0, "parent", 0, 1, -1, -1, List.of(), List.of(), List.of(boom), List.of());
    WorldObject wizard =
        new WorldObject(1, "wizard", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldAnonymousObject anonymous =
        new WorldAnonymousObject("anonymous", 0, 1, List.of(0L), List.of(), List.of());
    WorldTxn world =
        new WorldTxn(
            List.of(),
            List.of(parent, wizard),
            Map.of(identity, anonymous),
            Map.of(),
            List.of(),
            1);
    VmState state =
        new VmState(new TaskOrigin(Map.of("subject", identity, "player", new ObjectValue(1), "this", new ObjectValue(1)), 1, TaskOrigin.inferVerbLocation(Map.of("subject", identity, "player", new ObjectValue(1), "this", new ObjectValue(1))),
        TaskOrigin.calledVerb(Map.of("subject", identity, "player", new ObjectValue(1), "this", new ObjectValue(1))), TaskOrigin.calledVerb(Map.of("subject", identity, "player", new ObjectValue(1), "this", new ObjectValue(1))), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(
        new MooCompiler()
            .compile(
                "try subject:boom(); except error (ANY) "
                    + "value = error[4][1][1]; "
                    + "return {typeof(value), valid(value), toliteral(value)}; endtry"),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(new IntegerValue(12), new IntegerValue(0), text("*anonymous*"))),
        state.returnValue().orElseThrow());
  }

  @Test
  void anonymousRecycleInvalidatesBeforeHookAndRejectsNestedRecycleOnce() {
    AnonymousObjectValue identity = new AnonymousObjectValue();
    WorldVerb recycle =
        new WorldVerb(
            "recycle",
            1,
            new VerbPerms(12),
            ArgSpec.NONE,
            -1,
            ArgSpec.NONE,
            "#0.recycle_called = #0.recycle_called + 1; recycle(this);");
    WorldObject parent =
        new WorldObject(
            0,
            "anonymous parent",
            0,
            1,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(recycle),
            List.of(
                new WorldProperty(
                    "recycle_called",
                    new IntegerValue(0),
                    1,
                    new PropertyPerms(0),
                    false,
                    true)));
    WorldObject programmer =
        new WorldObject(
            1, "programmer", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldAnonymousObject anonymous =
        new WorldAnonymousObject("anonymous", 1, 0, List.of(0L), List.of(), List.of());
    WorldTxn world =
        new WorldTxn(
            List.of(1L),
            List.of(parent, programmer),
            Map.of(identity, anonymous),
            Map.of(),
            List.of(),
            1);
    VmState state =
        new VmState(new TaskOrigin(Map.of(
                "player", new ObjectValue(1),
                "this", new ObjectValue(1),
                "subject", identity), 1, TaskOrigin.inferVerbLocation(Map.of(
                "player", new ObjectValue(1),
                "this", new ObjectValue(1),
                "subject", identity)),
        TaskOrigin.calledVerb(Map.of(
                "player", new ObjectValue(1),
                "this", new ObjectValue(1),
                "subject", identity)), TaskOrigin.calledVerb(Map.of(
                "player", new ObjectValue(1),
                "this", new ObjectValue(1),
                "subject", identity)), true), new TaskBudget(60_000, 5, 50));

    executeAndCommit(
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "return {`recycle(subject) ! E_INVARG => 1', "
                        + "#0.recycle_called, valid(subject)};")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(new IntegerValue(1), new IntegerValue(1), new IntegerValue(0))),
        state.returnValue().orElseThrow());
    try (WorldTxn view = world.begin()) {
      assertTrue(view.anonymousObject(identity).isEmpty());
    }
  }

  @Test
  void anonymousRecycleHookCanSaveTheNowInvalidTypedIdentity() {
    AnonymousObjectValue identity = new AnonymousObjectValue();
    WorldVerb recycle = new WorldVerb(
        "recycle",
        1,
        new VerbPerms(4),
        ArgSpec.NONE,
        -1,
        ArgSpec.NONE,
        "#0.keep = this;");
    WorldObject parent =
        new WorldObject(
            0,
            "anonymous parent",
            0,
            1,
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(recycle),
            List.of(new WorldProperty(
                "keep",
                new IntegerValue(0),
                1,
                new PropertyPerms(0),
                false,
                true)));
    WorldObject programmer =
        new WorldObject(
            1, "programmer", 4, 1, -1, -1, List.of(), List.of(), List.of(), List.of());
    WorldAnonymousObject anonymous =
        new WorldAnonymousObject("anonymous", 1, 0, List.of(0L), List.of(), List.of());
    WorldTxn world =
        new WorldTxn(
            List.of(1L),
            List.of(parent, programmer),
            Map.of(identity, anonymous),
            Map.of(),
            List.of(),
            1);
    VmState state =
        new VmState(new TaskOrigin(Map.of(
                "player", new ObjectValue(1),
                "this", new ObjectValue(1),
                "subject", identity), 1, TaskOrigin.inferVerbLocation(Map.of(
                "player", new ObjectValue(1),
                "this", new ObjectValue(1),
                "subject", identity)),
        TaskOrigin.calledVerb(Map.of(
                "player", new ObjectValue(1),
                "this", new ObjectValue(1),
                "subject", identity)), TaskOrigin.calledVerb(Map.of(
                "player", new ObjectValue(1),
                "this", new ObjectValue(1),
                "subject", identity)), true), new TaskBudget(60_000, 5, 50));

    executeAndCommit(
        new MooCompiler()
            .compile(
                MooParser.parse(
                    "recycle(subject); return {typeof(#0.keep) == ANON, valid(#0.keep)};")),
        state,
        world,
        new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.RETURNED, state.outcome());
    assertEquals(
        new ListValue(List.of(new IntegerValue(1), new IntegerValue(0))),
        state.returnValue().orElseThrow());
    try (WorldTxn view = world.begin()) {
      assertEquals(identity, view.readObjectProperty(0, "keep").orElseThrow());
      assertTrue(view.anonymousObject(identity).isEmpty());
    }
  }

  @Test
  void recycleObjectRewritesEveryTopologyRecordInOneSnapshot() {
    WorldObject target =
        new WorldObject(1, "target", 1, 0, 10, 3, List.of(2L), List.of(4L), List.of(), List.of());
    WorldObject content =
        new WorldObject(2, "content", 0, 0, 1, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject parent =
        new WorldObject(
            3, "parent", 0, 0, -1, -1, List.of(), List.of(7L, 1L, 6L), List.of(), List.of());
    WorldObject child =
        new WorldObject(4, "child", 0, 0, -1, 1, List.of(), List.of(), List.of(), List.of());
    WorldObject location =
        new WorldObject(
            10, "location", 0, 0, -1, -1, List.of(8L, 1L, 9L), List.of(), List.of(), List.of());
    WorldObject siblingSix =
        new WorldObject(6, "six", 0, 0, -1, 3, List.of(), List.of(), List.of(), List.of());
    WorldObject siblingSeven =
        new WorldObject(7, "seven", 0, 0, -1, 3, List.of(), List.of(), List.of(), List.of());
    WorldObject contentEight =
        new WorldObject(8, "eight", 0, 0, 10, -1, List.of(), List.of(), List.of(), List.of());
    WorldObject contentNine =
        new WorldObject(9, "nine", 0, 0, 10, -1, List.of(), List.of(), List.of(), List.of());
    WorldTxn root =
        new WorldTxn(
            List.of(1L),
            List.of(
                target,
                content,
                parent,
                child,
                siblingSix,
                siblingSeven,
                contentEight,
                contentNine,
                location));
    try (WorldTxn world = root.begin()) {
      assertTrue(world.recycleObject(1).isOk());

      assertTrue(world.object(1).isEmpty());
      assertEquals(List.of(), world.players());
      assertEquals(-1, world.object(2).orElseThrow().location());
      assertEquals(3, world.object(4).orElseThrow().parent());
      assertEquals(List.of(8L, 9L), world.object(10).orElseThrow().contents());
      // Toast db_change_parents appends a moved child with setadd.
      assertEquals(List.of(7L, 6L, 4L), world.object(3).orElseThrow().children());
      assertTrue(world.commit().isCommitted());
    }
  }

  private static void executeAndClose(
      BytecodeProgram program, VmState state, WorldTxn root, BuiltinCatalog builtins) {
    try (WorldTxn transaction = root.begin()) {
      executeWithAuthorizedIrrevocables(program, state, transaction, builtins);
    }
  }

  private static void executeAndCommit(
      BytecodeProgram program, VmState state, WorldTxn root, BuiltinCatalog builtins) {
    try (WorldTxn transaction = root.begin()) {
      executeWithAuthorizedIrrevocables(program, state, transaction, builtins);
      assertTrue(transaction.commit().isCommitted());
    }
  }

  private static void executeWithAuthorizedIrrevocables(
      BytecodeProgram program, VmState state, WorldTxn transaction, BuiltinCatalog builtins) {
    MooVm vm = new MooVm();
    vm.execute(program, state, transaction, builtins, builtins.hosts(), 0);
    while (state.outcome() == VmState.Outcome.PENDING_BUILTIN) {
      vm.authorizePendingBuiltin(state, transaction, builtins, builtins.hosts(), 0);
      vm.execute(program, state, transaction, builtins, builtins.hosts(), 0);
    }
  }

  private static Map<String, MooValue> suspendedLocalsAfterRead(String name, MooValue value) {
    BytecodeProgram program = new MooCompiler().compile("preserved = " + name + "; suspend(60);");
    VmState state = new VmState(new TaskOrigin(Map.of(name, value), 3, new ObjectValue(0),
        TaskOrigin.calledVerb(Map.of(name, value)), TaskOrigin.calledVerb(Map.of(name, value)), true), new TaskBudget(60_000, 5, 50));

    executeAndClose(program, state, new WorldTxn(List.of(), List.of()), new BuiltinCatalog(BuiltinHosts.builder().build()));

    assertEquals(VmState.Outcome.SUSPENDED, state.outcome(), name);
    return state.snapshot().frames().getFirst().locals();
  }

  private static StringValue text(String value) {
    return StringValue.of(value);
  }

  private static Ast.Program parse(byte[] source) {
    return MooParser.parse(StringValue.of(source).text());
  }

  private static Ast.Program parse(String source) {
    return MooParser.parse(source);
  }
}
