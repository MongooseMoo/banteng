package world.mongoose.banteng.world;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.StringValue;

/** Immutable property slots and their collectible-bearing subset. */
final class WorldProperties extends AbstractList<WorldProperty> implements RandomAccess {
  private final List<WorldProperty> properties;
  private final List<WorldProperty> collectibleProperties;
  private final int definitionCount;
  /** One for all the bodies that came from each other by changing values, except WAIF defaults. */
  private final Object layout;
  // Bodies that differ only in values share it.
  private volatile @Nullable PropertyIndex slotsByName;
  private volatile @Nullable ListValue definedNames;
  // The distinct slot owners, computed when a recycle first asks.
  private volatile long @Nullable [] owners;

  private WorldProperties(List<WorldProperty> properties) {
    this.properties = List.copyOf(properties);
    int definitions = 0;
    for (int index = 0; index < this.properties.size(); index++) {
      WorldProperty property = this.properties.get(index);
      if (property.defined() && definitions == index) definitions++;
    }
    definitionCount = definitions;
    layout = new Object();
    collectibleProperties = collectible(this.properties);
  }

  private static List<WorldProperty> collectible(List<WorldProperty> properties) {
    ArrayList<WorldProperty> roots = null;
    for (int index = 0; index < properties.size(); index++) {
      WorldProperty property = properties.get(index);
      if (property.value().containsCollectibleReferences()) {
        if (roots == null) roots = new ArrayList<>();
        roots.add(property);
      }
    }
    return roots == null ? List.of() : List.copyOf(roots);
  }

  /** {@code before} with one slot changed to another of the same name and definition. */
  private WorldProperties(WorldProperties before, int slot, WorldProperty changed) {
    WorldProperty[] slots = before.properties.toArray(WorldProperty[]::new);
    WorldProperty old = slots[slot];
    slots[slot] = changed;
    properties = List.of(slots);
    definitionCount = before.definitionCount;
    layout = WaifPropdefs.isWaifPropertyName(changed.name()) ? new Object() : before.layout;
    slotsByName = before.slotsByName;
    definedNames = before.definedNames;
    if (old.owner() == changed.owner()) owners = before.owners;
    collectibleProperties =
        old.value().containsCollectibleReferences() || changed.value().containsCollectibleReferences()
            ? collectible(properties) : before.collectibleProperties;
  }

  /** These slots with another value in one of them, which is no longer clear. */
  WorldProperties withValue(int slot, MooValue value) {
    WorldProperty old = properties.get(slot);
    return new WorldProperties(this, slot, new WorldProperty(
        old.name(), value, old.owner(), old.perms(), false, old.defined()));
  }

  static WorldProperties copyOf(List<WorldProperty> properties) {
    return properties instanceof WorldProperties owned ? owned : new WorldProperties(properties);
  }

  List<WorldProperty> collectibleProperties() {
    return collectibleProperties;
  }

  // -2 until computed; -1 when an uncleared slot references a WAIF.
  private volatile long unclearedBytesWithoutWaifs = -2;

  long unclearedBytesWithoutWaifs() {
    long bytes = unclearedBytesWithoutWaifs;
    if (bytes != -2) return bytes;
    bytes = 0;
    for (WorldProperty property : properties) {
      if (property.clear()) continue;
      if (property.value().containsWaifReferences()) {
        bytes = -1;
        break;
      }
      bytes += property.value().valueBytesWithoutWaifProperties();
    }
    unclearedBytesWithoutWaifs = bytes;
    return bytes;
  }

  /** The names of the slots the holder defines, as properties() returns them. */
  ListValue definedNames() {
    ListValue names = definedNames;
    if (names == null) {
      List<MooValue> defined = new ArrayList<>();
      for (WorldProperty property : properties) {
        if (property.defined()) defined.add(StringValue.of(property.name()));
      }
      names = new ListValue(defined);
      definedNames = names;
    }
    return names;
  }

  /** The number of the holder's own definitions, which come before its inherited slots. */
  int definitionCount() {
    return definitionCount;
  }

  /** The first slot of a name: the one the name means when several ancestors define it. */
  @Nullable WorldProperty findByName(String name) {
    int slot = slotOf(name);
    return slot < 0 ? null : properties.get(slot);
  }

  /** Whether the two are known to have the same slots and the same defaults for WAIFs. */
  @SuppressWarnings("ReferenceEquality") // the layout is a mark, not a value
  boolean sharesLayout(WorldProperties other) {
    return layout == other.layout;
  }

  /** The position of the first slot of a name, or -1. */
  int slotOf(String name) {
    if (slotsByName == null && properties.size() < MIN_INDEXED) {
      for (int slot = 0; slot < properties.size(); slot++) {
        if (properties.get(slot).name().equalsIgnoreCase(name)) return slot;
      }
      return -1;
    }
    return byName().slotOf(name);
  }

  private static final int MIN_INDEXED = 6;

  /** Whether two slots have one name, which bars the holder from being a new parent. */
  boolean repeatsName() {
    return !properties.isEmpty() && byName().count() != properties.size();
  }

  boolean hasOwner(long owner) {
    long[] distinct = owners;
    if (distinct == null) {
      distinct = distinctOwners();
      owners = distinct;
    }
    for (long candidate : distinct) {
      if (candidate == owner) return true;
    }
    return false;
  }

  private long[] distinctOwners() {
    long[] distinct = new long[2];
    int count = 0;
    for (int slot = 0; slot < properties.size(); slot++) {
      long owner = properties.get(slot).owner();
      int at = count - 1;
      while (at >= 0 && distinct[at] != owner) at--;
      if (at >= 0) continue;
      if (count == distinct.length) distinct = Arrays.copyOf(distinct, 2 * count);
      distinct[count++] = owner;
    }
    return Arrays.copyOf(distinct, count);
  }

  private PropertyIndex byName() {
    PropertyIndex index = slotsByName;
    if (index == null) {
      index = new PropertyIndex(properties);
      slotsByName = index;
    }
    return index;
  }

  /** Folds case by String.equalsIgnoreCase's per-character rule; unchanged names are returned as is. */
  static String folded(String name) {
    for (int index = 0; index < name.length(); index++) {
      char character = name.charAt(index);
      if (fold(character) != character) {
        char[] characters = name.toCharArray();
        for (int rest = index; rest < characters.length; rest++) {
          characters[rest] = fold(characters[rest]);
        }
        return new String(characters);
      }
    }
    return name;
  }

  private static char fold(char character) {
    // ASCII gives the same result without the Unicode case tables.
    if (character < 0x80) {
      return character >= 'A' && character <= 'Z' ? (char) (character + ('a' - 'A')) : character;
    }
    return Character.toLowerCase(Character.toUpperCase(character));
  }

  @Override
  public WorldProperty get(int index) {
    return properties.get(index);
  }

  @Override
  public int size() {
    return properties.size();
  }
}
