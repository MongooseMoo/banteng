package world.mongoose.banteng.vm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import world.mongoose.banteng.bytecode.BytecodeProgram;
import world.mongoose.banteng.bytecode.MooCompiler;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;

/** Toast execute.cc raise_error, unwind_stack and run_interpreter's handler information. */
final class FinallyUnwindingTest {
  private final PureVmFixture vm = new PureVmFixture();

  @Test
  void anUncaughtErrorRunsEveryFinallyAndKeepsItsReport() {
    VmState state = run("try try try raise(E_PERM, \"first\"); finally x = 1; endtry "
        + "except (E_DIV) x = 5; endtry finally x = 2; endtry");

    assertEquals(VmState.Outcome.ERRORED, state.outcome());
    assertEquals(ErrorValue.E_PERM, state.uncaughtError().orElseThrow());
    ListValue report = (ListValue) state.returnValue().orElseThrow();
    assertEquals(StringValue.of("first"), report.elements().get(1));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "try 1/0; finally suspend(0); endtry",
      "try try 1/0; finally suspend(0); endtry finally x = 1; endtry",
      "try try 1/0; finally x = 1; endtry finally suspend(0); endtry",
      "try try 1/0; finally suspend(0); endtry except (E_PERM) return 7; endtry"})
  void aFinallyThatSuspendsDiscardsTheUncaughtReport(String source) {
    BytecodeProgram program = new MooCompiler().compile(source);
    VmState state = state();
    vm.execute(program, state);
    assertEquals(VmState.Outcome.SUSPENDED, state.outcome());
    assertEquals(
        List.of(new VmSnapshot.Uncaught(new IntegerValue(0))),
        state.snapshot().frames().getFirst().finallyStates());

    VmState resumed = VmState.restore(state.snapshot());
    resumed.resume(new IntegerValue(0));
    vm.execute(program, resumed);

    assertEquals(VmState.Outcome.KILLED, resumed.outcome());
    assertTrue(resumed.uncaughtError().isEmpty());
  }

  @Test
  void anErrorThatAnOuterHandlerCatchesSurvivesASuspendedFinally() {
    BytecodeProgram program = new MooCompiler().compile(
        "try try raise(E_PERM, \"kept\"); finally suspend(0); endtry "
            + "except e (E_PERM) return e[2]; endtry");
    VmState state = state();
    vm.execute(program, state);
    VmState resumed = VmState.restore(state.snapshot());
    resumed.resume(new IntegerValue(0));
    vm.execute(program, resumed);

    assertEquals(VmState.Outcome.RETURNED, resumed.outcome());
    assertEquals(StringValue.of("kept"), resumed.returnValue().orElseThrow());
  }

  /** Break and continue run each finally they pass and drop the loops and handlers they leave. */
  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "for x in [1..2] for y in ({1, 2, 3}) t = {@t, y}; if (y == 2) continue x; endif endfor endfor"
          + " | {1, 2, 1, 2}",
      "for x in [1..2] try for y in ({1, 2, 3}) t = {@t, y}; if (y == 2) raise(E_DIV); endif endfor"
          + " except (E_DIV) endtry endfor | {1, 2, 1, 2}",
      "for x in [1..2] for y in [1..2] try t = {@t, y}; break; finally t = {@t, 9}; endtry endfor"
          + " endfor | {1, 9, 1, 9}",
      "for x in [1..2] for y in [1..2] try t = {@t, y}; break x; finally t = {@t, 9}; endtry"
          + " endfor endfor | {1, 9}",
      "for x in [1..2] try t = {@t, x}; finally try t = {@t, 8}; finally break; endtry endtry endfor"
          + " | {1, 8}",
      "for x in [1..2] try try t = {@t, x}; return t; finally continue; endtry finally t = {@t, 9};"
          + " endtry endfor | {1, 9, 2, 9}",
      "for x in [1..2] try try 1/0; finally t = {@t, x}; raise(E_PERM); endtry except (E_PERM)"
          + " t = {@t, 7}; endtry endfor | {1, 7, 2, 7}",
      "for x in [1..1] try break; except (E_DIV) t = {@t, 6}; endtry endfor `1/0 ! E_PERM => 1';"
          + " | {}"})
  void leavingABlockRunsItsFinallyAndDropsItsLoops(String body, String expected) {
    boolean raises = body.endsWith("=> 1';");
    VmState state = run("t = {}; " + body + " return t;");

    if (raises) {
      assertEquals(ErrorValue.E_DIV, state.uncaughtError().orElseThrow());
    } else {
      assertEquals(VmState.Outcome.RETURNED, state.outcome());
      assertEquals(expected, state.returnValue().orElseThrow().toLiteral());
    }
  }

  @Test
  void aBreakInterruptedByASuspendedFinallyGoesOnAfterwards() {
    BytecodeProgram program = new MooCompiler().compile(
        "t = {}; for x in [1..2] for y in ({5, 6}) try t = {@t, x, y}; break; "
            + "finally suspend(0); endtry endfor endfor return t;");
    VmState state = state();
    vm.execute(program, state);
    while (state.outcome() == VmState.Outcome.SUSPENDED) {
      state = VmState.restore(state.snapshot());
      state.resume(new IntegerValue(0));
      vm.execute(program, state);
    }

    assertEquals("{1, 5, 2, 5}", state.returnValue().orElseThrow().toLiteral());
  }

  @Test
  void aNamedWhileKeepsItsConditionsValue() {
    assertEquals("{3, 2, 1, 0}", run("t = {}; n = 4; while item (n = n - 1) t = {@t, item}; endwhile "
        + "return {@t, item};").returnValue().orElseThrow().toLiteral());
  }

  @Test
  void aLoopOverTheWrongTypeIsSkippedWithoutTheDebugFlag() {
    VmState state = new VmState(new TaskOrigin(Map.of(), 0, new ObjectValue(-1), "", "", false),
        new TaskBudget(60_000, 5, 50));
    vm.execute(new MooCompiler().compile(
        "t = {}; for x in (5) t = {1}; endfor for x in [1..\"a\"] t = {2}; endfor return t;"), state);

    assertEquals("{}", state.returnValue().orElseThrow().toLiteral());
  }

  private VmState run(String source) {
    VmState state = state();
    vm.execute(new MooCompiler().compile(source), state);
    return state;
  }

  private static VmState state() {
    return new VmState(new TaskOrigin(Map.of(), 0, new ObjectValue(-1), "", "", true),
        new TaskBudget(60_000, 5, 50));
  }
}
