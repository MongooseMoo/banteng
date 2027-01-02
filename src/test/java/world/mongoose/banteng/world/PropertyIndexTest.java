package world.mongoose.banteng.world;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import world.mongoose.banteng.value.MooValue.IntegerValue;

final class PropertyIndexTest {
  @Test
  void everyNameIsFoundAtItsFirstSlotInAnyCase() {
    Random random = new Random(3);
    for (int size : new int[] {0, 1, 7, 8, 9, 300, 5000}) {
      List<WorldProperty> properties = new ArrayList<>();
      Map<String, Integer> first = new HashMap<>();
      for (int slot = 0; slot < size; slot++) {
        String name = switch (random.nextInt(4)) {
          case 0 -> Integer.toString(random.nextInt(4 * size));
          case 1 -> "Prop_" + random.nextInt(size);
          case 2 -> ":prop_" + random.nextInt(size);
          default -> "";
        };
        properties.add(
            new WorldProperty(name, new IntegerValue(slot), 1, new PropertyPerms(0), false, true));
        first.putIfAbsent(name.toLowerCase(Locale.ROOT), slot);
      }
      PropertyIndex index = new PropertyIndex(properties);
      assertEquals(first.size(), index.count());
      first.forEach((name, slot) -> {
        assertEquals(slot, index.slotOf(name));
        assertEquals(slot, index.slotOf(name.toUpperCase(Locale.ROOT)));
      });
      for (int missing = 0; missing < 100; missing++) {
        assertEquals(-1, index.slotOf("none" + missing));
        assertEquals(-1, index.slotOf("NONE" + missing));
      }
    }
  }
}
