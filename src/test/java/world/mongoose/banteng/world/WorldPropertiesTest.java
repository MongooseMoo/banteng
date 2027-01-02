package world.mongoose.banteng.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.WaifValue;

final class WorldPropertiesTest {
  private static WorldProperty slot(String name, MooValue value, boolean defined) {
    return new WorldProperty(name, value, 3, new PropertyPerms(5), true, defined);
  }

  @Test
  void aChangedValueLeavesTheNamesAndTheOriginalAlone() {
    for (int size : new int[] {3, 40}) {
      List<WorldProperty> slots = new ArrayList<>();
      for (int index = 0; index < size; index++) {
        slots.add(slot("Name" + index, new IntegerValue(index), index < 2));
      }
      slots.add(slot("name1", new IntegerValue(-1), false));
      WorldProperties before = WorldProperties.copyOf(slots);
      assertTrue(before.repeatsName());
      int found = before.slotOf("NAME1");
      assertEquals(1, found);
      assertEquals(-1, before.slotOf("name"));

      WorldProperties after = before.withValue(found, new IntegerValue(99));

      assertEquals(new IntegerValue(1), before.get(1).value());
      assertTrue(before.get(1).clear());
      slots.set(1, new WorldProperty("Name1", new IntegerValue(99), 3, new PropertyPerms(5), false, true));
      WorldProperties rebuilt = WorldProperties.copyOf(slots);
      assertEquals(rebuilt, after);
      assertEquals(rebuilt.findByName("nAmE1"), after.findByName("nAmE1"));
      assertEquals(rebuilt.definedNames(), after.definedNames());
      assertEquals(rebuilt.definitionCount(), after.definitionCount());
      assertEquals(rebuilt.unclearedBytesWithoutWaifs(), after.unclearedBytesWithoutWaifs());
      assertTrue(after.sharesLayout(before));
      assertFalse(rebuilt.sharesLayout(before));
      MooValue waif = new WaifValue(new ObjectValue(2), new ObjectValue(1));
      WorldProperties holding = after.withValue(0, waif);
      assertEquals(List.of(holding.get(0)), holding.collectibleProperties());
      assertEquals(List.of(), holding.withValue(0, new IntegerValue(5)).collectibleProperties());
      assertTrue(after.hasOwner(3));
      assertFalse(after.hasOwner(4));
    }
  }

  @Test
  void aNewDefaultForWaifsIsANewLayout() {
    WorldProperties before = WorldProperties.copyOf(
        List.of(slot(":kind", new IntegerValue(1), true), slot("size", new IntegerValue(2), true)));
    assertTrue(before.withValue(1, new IntegerValue(3)).sharesLayout(before));
    assertFalse(before.withValue(0, new IntegerValue(3)).sharesLayout(before));
  }

  @Test
  void onlyTheServersOwnNamesAreReserved() {
    for (String name : List.of("name", "owner", "programmer", "wizard", "r", "w", "f", "a",
        "location", "last_move", "contents")) {
      assertTrue(WorldProperty.isReservedName(name), name);
      assertTrue(WorldProperty.isReservedName(name.toUpperCase(Locale.ROOT)), name);
      assertFalse(WorldProperty.isReservedName(name + "s"), name);
      assertFalse(WorldProperty.isReservedName("_" + name), name);
    }
    for (String name : List.of("", "b", "nope", "other", "waters", "contains", "lastmoved")) {
      assertFalse(WorldProperty.isReservedName(name), name);
    }
  }
}
