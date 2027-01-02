package world.mongoose.banteng.builtin;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.value.MooValue;

/**
 * Complete production contract and implementation for one canonical builtin.
 *
 * @param ofArguments the implementation again when it is quick, has no effects and looks at nothing
 *     but its arguments, so that the interpreter can run it without building a {@link BuiltinCall}
 */
public record BuiltinSpec(
    String name,
    List<CallShape> callShapes,
    BuiltinPermissionRule permission,
    boolean irrevocable,
    BuiltinHandler implementation,
    @Nullable Function<List<MooValue>, BuiltinResult> ofArguments) {
  public BuiltinSpec {
    name = Objects.requireNonNull(name, "name").toLowerCase(Locale.ROOT);
    if (name.isBlank()) {
      throw new IllegalArgumentException("blank builtin name");
    }
    callShapes = List.copyOf(callShapes);
    if (callShapes.isEmpty()) {
      throw new IllegalArgumentException("builtin has no call shape: " + name);
    }
    Objects.requireNonNull(permission, "permission");
    Objects.requireNonNull(implementation, "implementation");
    if (ofArguments != null && (irrevocable || !permission.equals(BuiltinPermissionRule.ANY))) {
      throw new IllegalArgumentException("builtin needs more than its arguments: " + name);
    }
  }
}
