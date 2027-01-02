package world.mongoose.banteng.world;

import java.util.List;
import org.jspecify.annotations.Nullable;

/** Where the first property slot of each name is. Names that differ only in case are one name. */
final class PropertyIndex {
  /** The names, case folded, each at the first free place from the one its hash gives. */
  private final @Nullable String[] names;
  private final int[] slots;
  private int count;

  PropertyIndex(List<WorldProperty> properties) {
    // At least half the places stay free, so a search for a missing name ends soon.
    int places = Integer.highestOneBit(Math.max(4, properties.size())) * 4;
    names = new String[places];
    slots = new int[places];
    for (int slot = 0; slot < properties.size(); slot++) {
      String name = WorldProperties.folded(properties.get(slot).name());
      int place = placeOf(name);
      if (names[place] == null) {
        names[place] = name;
        slots[place] = slot;
        count++;
      }
    }
  }

  /** How many names there are. */
  int count() {
    return count;
  }

  /** The first slot of a name, or -1. */
  int slotOf(String name) {
    // A name already in lower case, as nearly all are, needs no folding when it is here.
    int place = placeOf(name);
    if (names[place] == null) {
      place = placeOf(WorldProperties.folded(name));
    }
    return names[place] == null ? -1 : slots[place];
  }

  /** The place that holds a folded name, or the free place where it would go. */
  private int placeOf(String name) {
    // Names that are numbers have hashes close together, so the bits are mixed.
    int place = (name.hashCode() * 0x9E3779B9) >>> (Integer.numberOfLeadingZeros(names.length) + 1);
    String held = names[place];
    while (held != null && !held.equals(name)) {
      place = (place + 1) & (names.length - 1);
      held = names[place];
    }
    return place;
  }
}
