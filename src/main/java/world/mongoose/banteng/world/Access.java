package world.mongoose.banteng.world;

import java.util.Optional;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;

/** Shared permission grants for owned verb and property metadata. */
public final class Access {
  private Access() {}

  private static boolean allows(WorldTxn world, long actor, long owner, boolean flag) {
    return actor == owner || world.isWizard(actor) || flag;
  }

  public static boolean canRead(WorldTxn world, long actor, long owner, VerbPerms perms) {
    return allows(world, actor, owner, perms.readable());
  }

  public static boolean canRead(WorldTxn world, long actor, long owner, PropertyPerms perms) {
    return allows(world, actor, owner, perms.readable());
  }

  public static boolean canWrite(WorldTxn world, long actor, long owner, VerbPerms perms) {
    return allows(world, actor, owner, perms.writable());
  }

  public static boolean canWrite(WorldTxn world, long actor, long owner, PropertyPerms perms) {
    return allows(world, actor, owner, perms.writable());
  }

  public static boolean canExecute(WorldTxn world, long actor, long owner, VerbPerms perms) {
    return allows(world, actor, owner, perms.executable());
  }

  /**
   * The receiver checks shared by Toast's bf_add_prop and bf_add_verb: anything but a numbered
   * object (Toast {@code is_obj()}, anonymous objects included) is E_TYPE, an invalid one is
   * E_INVARG, and the programmer must be able to write the object and name only itself as owner
   * unless a wizard.
   */
  public static Optional<ErrorValue> resolveOwnershipPreamble(
      MooValue receiver, long newOwner, WorldTxn world, long programmer) {
    if (!(receiver instanceof ObjectValue object)) {
      return Optional.of(ErrorValue.E_TYPE);
    }
    WorldObject target = world.object(object.value()).orElse(null);
    if (target == null) {
      return Optional.of(ErrorValue.E_INVARG);
    }
    boolean wizard = world.isWizard(programmer);
    boolean writable =
        target.owner() == programmer || wizard || ObjectFlags.isWritable(target.flags());
    return writable && (newOwner == programmer || wizard)
        ? Optional.empty()
        : Optional.of(ErrorValue.E_PERM);
  }
}
