package world.mongoose.banteng.world;

import java.util.List;

/**
 * An immutable WAIF property body whose identity, class, and owner are carried by its value key.
 * {@code finalized} says its class's {@code :recycle} has run: Toast calls it once per WAIF
 * (server.cc recycle_waifs), so a WAIF the verb stored somewhere is freed silently later.
 */
public record WorldWaif(List<WorldProperty> properties, boolean finalized) {
  /** Creates a WAIF body by taking an immutable snapshot of its ordered property slots. */
  public WorldWaif {
    properties = WorldProperties.copyOf(properties);
  }

  /** Creates the body of a WAIF whose {@code :recycle} has not run. */
  public WorldWaif(List<WorldProperty> properties) {
    this(properties, false);
  }

  /** This body with other property slots. */
  WorldWaif withProperties(List<WorldProperty> replacement) {
    return new WorldWaif(replacement, finalized);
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
