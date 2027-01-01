package world.mongoose.banteng.vm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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
