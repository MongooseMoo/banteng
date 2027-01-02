package world.mongoose.banteng.vm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import world.mongoose.banteng.bytecode.BytecodeProgram;
import world.mongoose.banteng.bytecode.MooCompiler;
import world.mongoose.banteng.value.MooValue.ObjectValue;

/**
 * The small loop stops whenever the ticks left are a multiple of 1024, whatever it is in the middle
 * of. So a program started with each number of ticks in turn stops at each of its places once, and
 * goes on in the whole interpreter with what the small loop had got to.
 */
final class FastOpsTest {
  @ParameterizedTest
  @CsvSource(delimiter = '~', quoteCharacter = '`', value = {
      "s = 0; for i in [1..9] s = s + i * 2 - 1; endfor return {s, i};~{81, 9}",
      "a = 7; b = 3; return {a < b, a <= b, a > b, a >= b, a == b, a != b, !a, !(a - 7)};"
          + "~{0, 0, 1, 1, 0, 1, 0, 1}",
      "l = {1, {2, 3}, \"abc\"}; return {l[1] + l[2][1] + l[2][2], l[3][2], l[$][1], l[^]};"
          + "~{6, \"b\", \"a\", 1}",
      "x = y = {4, 5}; x[2] = y[1] + 1 + (y[2] - (3 - (2 - 1))); return {x, y};~{{4, 8}, {4, 5}}",
      "return {1 + (2 + (3 + (4 + (5 + 6)))), {{{1}}, 2, 3, 4, 5}};~{21, {{{1}}, 2, 3, 4, 5}}",
      "r = {}; i = 0; while (i < 5) i = i + 1; if (i == 2) continue; elseif (i == 5) break; endif"
          + " r = {@r, i, r}; endwhile return length(r);~6",
      "r = {}; for c in [#1..#3] r = {@r, c}; endfor return {r[2], 1 || 0, 0 || 2, r && 3};"
          + "~{#2, 1, 2, 3}",
      "return {`1 + \"a\" ! ANY', `{1}[2] ! ANY', `undefined ! ANY', `1[1] ! ANY', `{}[1] + 2 ! ANY'};"
          + "~{E_TYPE, E_RANGE, E_VARNF, E_TYPE, E_RANGE}",
      "return {1.5 + 2.0, \"a\" + \"b\", 2.0 > 1.0, \"A\" == \"a\", #1 == #1, {1} == {1}};"
          + "~{3.5, \"ab\", 1, 1, 1, 1}",
      "l = {3, 4}; return {length(l) + max(1, length(\"abc\"), 2), typeof(l) == LIST, toint(\"7\"),"
          + " index(\"abc\", \"c\"), {@l, abs(-5)}};~{5, 1, 7, 3, {3, 4, 5}}",
      "return {`length(1) ! ANY', `length() ! ANY', `length({}, 2) ! ANY', `abs(\"a\") ! ANY',"
          + " `#-1.name ! ANY', `(1).(\"x\") ! ANY', length(@{{1}})};"
          + "~{E_TYPE, E_ARGS, E_ARGS, E_TYPE, E_INVIND, E_TYPE, 1}",
  })
  void goesOnFromWhereverItStops(String source, String expected) {
    BytecodeProgram program = new MooCompiler().compile(source);
    long spent = -1;
    for (int over = 1; over <= 300; over++) {
      long ticks = 4L * 1024 + over;
      VmState state = new VmState(
          new TaskOrigin(Map.of(), 0, new ObjectValue(0), "", "", true),
          new TaskBudget(ticks, 5, 50));

      new PureVmFixture().execute(program, state);

      String when = "with " + over + " ticks before it stops";
      assertEquals(VmState.Outcome.RETURNED, state.outcome(), when);
      assertEquals(expected, state.returnValue().orElseThrow().toLiteral(), when);
      long used = ticks - state.budget().remainingTicks();
      if (spent < 0) spent = used;
      assertEquals(spent, used, when);
    }
  }
}
