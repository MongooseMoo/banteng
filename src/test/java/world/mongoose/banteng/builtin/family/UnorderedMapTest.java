package world.mongoose.banteng.builtin.family;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The expected orders were printed by a g++ program using std::unordered_map. */
final class UnorderedMapTest {
  @Test
  void listsKeysInTheOrderOfLibstdcxx() {
    UnorderedMap<String> map = new UnorderedMap<>();
    for (long key = 1; key <= 16; key++) {
      map.put(key, "value " + key);
    }
    assertEquals(
        List.of(16L, 15L, 14L, 1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L, 12L, 13L), map.keys());

    map.remove(3);
    map.remove(7);
    for (long key : List.of(30L, 43L, 59L)) {
      map.put(key, "value " + key);
    }
    assertEquals(
        List.of(16L, 15L, 43L, 14L, 59L, 30L, 1L, 2L, 4L, 5L, 6L, 8L, 9L, 10L, 11L, 12L, 13L),
        map.keys());
    assertEquals("value 43", map.get(43));
    assertNull(map.get(3));
  }

  @Test
  void replacingAValueKeepsItsPlace() {
    UnorderedMap<String> map = new UnorderedMap<>();
    map.put(1, "a");
    map.put(2, "b");
    map.put(1, "c");
    assertEquals(List.of(2L, 1L), map.keys());
    assertEquals("c", map.get(1));
    assertEquals(2, map.size());
  }
}
