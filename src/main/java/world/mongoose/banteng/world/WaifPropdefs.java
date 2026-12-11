package world.mongoose.banteng.world;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.LongFunction;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.value.MooValue;

/**
 * Toast waif.cc's WAIF propdef lists. A WAIF's slots are its propdef list as of its last access,
 * each slot named by the defining property's name String. Toast compares those names by pointer
 * (waif.cc update_waif_propdefs); Banteng compares the String instances, which add_property, the
 * compiler's per-program literals and database loading share the way Toast shares pointers.
 */
public final class WaifPropdefs {
  private WaifPropdefs() {}

  /** Reports whether a property name is a WAIF property name (Toast WAIF_PROP_PREFIX). */
  public static boolean isWaifPropertyName(String name) {
    return name.startsWith(":");
  }

  /**
   * Toast waif.cc gen_waif_propdefs: the colon-named property definitions of the class and its
   * ancestors, in db_ancestors(class, true) order and each object's definition order.
   */
  public static List<WorldProperty> of(long classId, LongFunction<@Nullable WorldObject> objects) {
    List<WorldProperty> definitions = new ArrayList<>();
    collect(classId, objects, new HashSet<>(), definitions);
    return definitions;
  }

  private static void collect(
      long objectId,
      LongFunction<@Nullable WorldObject> objects,
      Set<Long> visited,
      List<WorldProperty> definitions) {
    if (!visited.add(objectId)) {
      return;
    }
    WorldObject object = objects.apply(objectId);
    if (object == null) {
      return;
    }
    for (WorldProperty property : object.properties()) {
      if (property.defined() && isWaifPropertyName(property.name())) {
        definitions.add(property);
      }
    }
    for (long parentId : object.parents()) {
      collect(parentId, objects, visited, definitions);
    }
  }

  /** Fresh slots for a new WAIF of a class with these propdefs: every slot clear. */
  public static List<WorldProperty> clearSlots(List<WorldProperty> definitions) {
    List<WorldProperty> slots = new ArrayList<>(definitions.size());
    for (WorldProperty definition : definitions) {
      slots.add(slot(definition, null));
    }
    return slots;
  }

  /**
   * Toast waif.cc update_waif_propdefs (485-536): carries the WAIF's values from its old slots to
   * the class's current propdefs. Walking both lists, a name present in both (same instance) keeps
   * its value; old names skipped to reach the next new name are deleted; a new name not found
   * later in the old list is inserted clear. A propdef deleted and added again under another String
   * instance is a different propdef, so its value is lost.
   */
  @SuppressWarnings("ReferenceEquality") // Toast compares propdef name pointers, not contents.
  public static List<WorldProperty> reconcile(
      List<WorldProperty> oldSlots, List<WorldProperty> definitions) {
    int count = definitions.size();
    MooValue[] carried = new MooValue[count];
    int a = 0;
    int b = 0;
    while (b < count) {
      if (a >= oldSlots.size()) {
        break;
      }
      String name = definitions.get(b).name();
      if (oldSlots.get(a).name() == name) {
        WorldProperty old = oldSlots.get(a);
        if (!old.clear()) {
          carried[b] = old.value();
        }
        a++;
        b++;
        continue;
      }
      int found = a + 1;
      while (found < oldSlots.size() && oldSlots.get(found).name() != name) {
        found++;
      }
      if (found != oldSlots.size()) {
        a = found;
        continue;
      }
      b++;
    }
    List<WorldProperty> slots = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      slots.add(slot(definitions.get(index), carried[index]));
    }
    return slots;
  }

  /** Whether two lists name the same propdefs (name instances) in the same order. */
  @SuppressWarnings("ReferenceEquality") // Propdef identity is the name instance.
  public static boolean sameNames(List<WorldProperty> left, List<WorldProperty> right) {
    if (left.size() != right.size()) {
      return false;
    }
    for (int index = 0; index < left.size(); index++) {
      if (left.get(index).name() != right.get(index).name()) {
        return false;
      }
    }
    return true;
  }

  /** Whether two slot lists are the same propdefs (by name instance) with the same value instances. */
  @SuppressWarnings("ReferenceEquality") // Propdef identity is the name instance.
  public static boolean sameSlots(List<WorldProperty> left, List<WorldProperty> right) {
    if (left.size() != right.size()) {
      return false;
    }
    for (int index = 0; index < left.size(); index++) {
      WorldProperty l = left.get(index);
      WorldProperty r = right.get(index);
      if (l.name() != r.name()
          || l.value() != r.value()
          || l.clear() != r.clear()
          || l.owner() != r.owner()
          || !l.perms().equals(r.perms())) {
        return false;
      }
    }
    return true;
  }

  private static WorldProperty slot(WorldProperty definition, @Nullable MooValue value) {
    return new WorldProperty(
        definition.name(),
        value == null ? definition.value() : value,
        definition.owner(),
        definition.perms(),
        value == null,
        false);
  }
}
