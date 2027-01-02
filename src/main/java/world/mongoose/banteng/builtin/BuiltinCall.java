package world.mongoose.banteng.builtin;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.LongBinaryOperator;
import java.util.function.LongSupplier;
import world.mongoose.banteng.value.ListElements;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.world.WorldTxn;

/** The complete context for one builtin invocation. */
public record BuiltinCall(
    List<MooValue> arguments,
    WorldTxn world,
    long programmer,
    MooValue taskLocal,
    long taskId,
    long remainingTicks,
    LongSupplier secondsLeft,
    MooValue receiver,
    long callerProgrammer,
    Function<Boolean, ListValue> callers,
    boolean threadMode,
    LongBinaryOperator stagedBufferedOutputLength,
    BuiltinHosts hosts) {
  /** Takes immutable ownership of the invocation context. */
  public BuiltinCall {
    arguments = ListElements.copyOf(arguments);
    Objects.requireNonNull(world, "world");
    Objects.requireNonNull(taskLocal, "taskLocal");
    Objects.requireNonNull(secondsLeft, "secondsLeft");
    Objects.requireNonNull(receiver, "receiver");
    Objects.requireNonNull(callers, "callers");
    Objects.requireNonNull(stagedBufferedOutputLength, "stagedBufferedOutputLength");
    Objects.requireNonNull(hosts, "hosts");
  }

  /** A call whose remaining seconds were measured before it. */
  public BuiltinCall(
      List<MooValue> arguments, WorldTxn world, long programmer, MooValue taskLocal, long taskId,
      long remainingTicks, long remainingSeconds, MooValue receiver, long callerProgrammer,
      Function<Boolean, ListValue> callers, boolean threadMode,
      LongBinaryOperator stagedBufferedOutputLength, BuiltinHosts hosts) {
    this(arguments, world, programmer, taskLocal, taskId, remainingTicks, () -> remainingSeconds,
        receiver, callerProgrammer, callers, threadMode, stagedBufferedOutputLength, hosts);
  }

  /** Measures the task's remaining seconds, which reads the thread's CPU time. */
  public long remainingSeconds() {
    return secondsLeft.getAsLong();
  }

  /** Reuses the current task context for another builtin invocation. */
  public BuiltinCall withArguments(List<MooValue> replacement) {
    return new BuiltinCall(replacement, world, programmer, taskLocal, taskId, remainingTicks,
        secondsLeft, receiver, callerProgrammer, callers, threadMode, stagedBufferedOutputLength, hosts);
  }
}
