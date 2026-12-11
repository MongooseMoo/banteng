package world.mongoose.banteng.world;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import org.jspecify.annotations.Nullable;

/** Immutable property slots and their collectible-bearing subset. */
final class WorldProperties extends AbstractList<WorldProperty> implements RandomAccess {
  private final List<WorldProperty> properties;
  private final List<WorldProperty> collectibleProperties;
  private volatile @Nullable Map<String, WorldProperty> propertiesByName;

  private WorldProperties(List<WorldProperty> properties) {
    this.properties = List.copyOf(properties);
    ArrayList<WorldProperty> roots = null;
    for (int index = 0; index < this.properties.size(); index++) {
      WorldProperty property = this.properties.get(index);
      if (property.value().containsCollectibleReferences()) {
        if (roots == null) roots = new ArrayList<>();
        roots.add(property);
      }
    }
    collectibleProperties = roots == null ? List.of() : List.copyOf(roots);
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

  @Nullable WorldProperty findByName(String name) {
    if (properties.isEmpty()) return null;
    Map<String, WorldProperty> index = propertiesByName;
    if (index == null) {
      index = new HashMap<>();
      for (WorldProperty property : properties) index.putIfAbsent(folded(property.name()), property);
      propertiesByName = index;
    }
    return index.get(folded(name));
  }

  /** Folds case by String.equalsIgnoreCase's per-character rule; unchanged names are returned as is. */
  private static String folded(String name) {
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
