package world.mongoose.banteng.world;

import java.util.List;

/** An immutable WAIF property body whose identity, class, and owner are carried by its value key. */
public record WorldWaif(List<WorldProperty> properties) {
  /** Creates a WAIF body by taking an immutable snapshot of its ordered property slots. */
  public WorldWaif {
    properties = WorldProperties.copyOf(properties);
  }

  /**
   * The bytes of the values in its uncleared slots when none references a WAIF, else -1: the
   * body is immutable, so this part of Toast's waif_bytes is computed once.
   */
  public long unclearedBytesWithoutWaifs() {
    return slots().unclearedBytesWithoutWaifs();
  }

  /** Property roots which can retain anonymous objects or WAIFs. */
  public List<WorldProperty> collectibleProperties() {
    return slots().collectibleProperties();
  }

  /** The slots as the constructor stored them. */
  private WorldProperties slots() {
    if (properties instanceof WorldProperties slots) {
      return slots;
    }
    throw new IllegalStateException("WAIF slots were not stored by the constructor");
  }
}
