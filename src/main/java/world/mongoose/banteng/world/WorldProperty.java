package world.mongoose.banteng.world;

import java.util.Locale;
import java.util.Objects;
import world.mongoose.banteng.value.MooValue;

/** An immutable persisted property definition or inherited value slot. */
public record WorldProperty(
    String name,
    MooValue value,
    long owner,
    PropertyPerms perms,
    boolean clear,
    boolean defined) {
  /** Creates a property slot with its exact persisted metadata. */
  public WorldProperty {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(value, "value");
    Objects.requireNonNull(perms, "perms");
  }

  /** Reports whether an intrinsic object property reserves this name. */
  public static boolean isReservedName(String name) {
    if (name.isEmpty()) {
      return false;
    }
    // Asked at every property read, so the length and the first letter settle most names.
    boolean possible = switch (name.charAt(0) | 0x20) {
      case 'n' -> name.length() == 4;
      case 'o' -> name.length() == 5;
      case 'p' -> name.length() == 10;
      case 'w' -> name.length() == 1 || name.length() == 6;
      case 'r', 'f', 'a' -> name.length() == 1;
      case 'l' -> name.length() == 8 || name.length() == 9;
      case 'c' -> name.length() == 8;
      default -> false;
    };
    return possible && switch (name.toLowerCase(Locale.ROOT)) {
      case "name", "owner", "programmer", "wizard", "r", "w", "f", "a", "location",
          "last_move", "contents" -> true;
      default -> false;
    };
  }
}
