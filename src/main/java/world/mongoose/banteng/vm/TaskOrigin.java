package world.mongoose.banteng.vm;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;

/** Immutable initial task environment and dispatch metadata. */
public record TaskOrigin(Map<String, MooValue> locals, long programmer, MooValue verbLocation,
    String calledVerb, String fullVerbName, boolean debug, long player) {
  public TaskOrigin(Map<String, MooValue> locals, long programmer, MooValue verbLocation,
      String calledVerb, String fullVerbName, boolean debug) {
    this(locals, programmer, verbLocation, calledVerb, fullVerbName, debug, initialPlayer(locals));
  }

  public static long initialPlayer(Map<String, MooValue> locals) {
    return local(locals, "player").orElse(new ObjectValue(-1)) instanceof ObjectValue player
        ? player.value() : -1;
  }

  /** The task's own {@code this}, or #-1 when its environment has none. */
  MooValue receiver() {
    return local(locals, "this").orElse(new ObjectValue(-1));
  }

  private static Optional<MooValue> local(Map<String, MooValue> locals, String name) {
    return locals.entrySet().stream()
        .filter(entry -> entry.getKey().equalsIgnoreCase(name))
        .map(Map.Entry::getValue)
        .findFirst();
  }

  public TaskOrigin {
    locals = Collections.unmodifiableMap(new LinkedHashMap<>(locals));
    Objects.requireNonNull(calledVerb, "calledVerb");
    Objects.requireNonNull(fullVerbName, "fullVerbName");
  }

  public static MooValue inferVerbLocation(Map<String, MooValue> locals) {
    return local(locals, "this").filter(ObjectValue.class::isInstance).orElse(new ObjectValue(-1));
  }

  public static String calledVerb(Map<String, MooValue> locals) {
    return locals.get("verb") instanceof StringValue verb ? verb.text() : "";
  }
}
