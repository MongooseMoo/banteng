package world.mongoose.banteng.builtin.family;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

final class StdSortTest {
  /** Length, number of distinct keys, then the comparisons and order g++'s std::sort gave. */
  private static final int[][] MEASURED = {
      {17, 1, 52, 1_498_360_072}, {17, 3, 72, 973_476_206}, {17, 1_000, 86, -2_025_758_356},
      {40, 1, 143, 1_513_693_460}, {40, 3, 177, 1_588_915_342}, {40, 1_000, 278, -1_086_118_878},
      {300, 1, 1_927, -738_298_070}, {300, 3, 1_792, 684_422_966},
      {300, 1_000, 2_951, -2_139_849_586}};

  @Test
  void takesTheStepsOfLibstdcxx() {
    for (int[] measured : MEASURED) {
      int[] order = IntStream.range(0, measured[0]).toArray();
      int[] comparisons = {0};
      StdSort.sort(order, (left, right) -> {
        comparisons[0]++;
        return key(left, measured[1]) < key(right, measured[1]);
      });
      assertEquals(measured[2], comparisons[0], Arrays.toString(measured));
      assertEquals(measured[3], hash(order), Arrays.toString(measured));
    }
  }

  @Test
  void sortsWhenQuicksortGivesWayToHeapsort() {
    int[] keys = medianOfThreeKiller(4_000);
    int[] order = IntStream.range(0, keys.length).toArray();
    int[] comparisons = {0};
    StdSort.sort(order, (left, right) -> {
      comparisons[0]++;
      return keys[left] / 3 < keys[right] / 3;
    });
    // Also measured with g++'s std::sort.
    assertEquals(80_447, comparisons[0]);
    assertEquals(1_233_098_302, hash(order));
  }

  @Test
  void keepsEveryElementWhenTheComparisonContradictsItself() {
    int[] order = IntStream.range(0, 500).toArray();
    StdSort.sort(order, (left, right) -> true);
    assertEquals(
        IntStream.range(0, 500).boxed().toList(), Arrays.stream(order).sorted().boxed().toList());
  }

  private static int hash(int[] order) {
    int hash = 0;
    for (int index : order) {
      hash = hash * 31 + index;
    }
    return hash;
  }

  private static int key(int index, int distinct) {
    return (index * 7_919 + 13) % distinct;
  }

  /** An order of 1 to {@code length} that makes each median of three a poor pivot. */
  private static int[] medianOfThreeKiller(int length) {
    int half = length / 2;
    int[] keys = new int[length];
    for (int index = 1; index <= half; index++) {
      keys[index - 1] = index % 2 == 1 ? index : half + index - 1;
      keys[half + index - 1] = 2 * index;
    }
    return keys;
  }
}
