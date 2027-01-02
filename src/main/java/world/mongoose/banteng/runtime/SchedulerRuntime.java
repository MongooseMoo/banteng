package world.mongoose.banteng.runtime;

import java.util.List;
import java.util.Optional;
import world.mongoose.banteng.builtin.BuiltinCatalog;
import world.mongoose.banteng.builtin.BuiltinHosts;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.vm.MooVm;
import world.mongoose.banteng.vm.VmSnapshot;
import world.mongoose.banteng.vm.VmState;
import world.mongoose.banteng.world.WorldSnapshot;
import world.mongoose.banteng.world.WorldTxn;

/** Runtime callbacks used by the deterministic publication scheduler. */
public interface SchedulerRuntime {
  boolean loginTimeoutIsCurrent(long connectionId, long generation);
  MooRuntime.AttemptContext openAttempt(
      WorldTxn transaction, long taskId, boolean irrevocableAuthorized);
  /** Does what Toast's main loop does after each task: booted, recycled, switched players. */
  void finishAttempt(MooRuntime.AttemptContext context);
  BuiltinHosts builtinHosts(MooRuntime.AttemptContext context);
  MooRuntime.RuntimeStep execute(MooRuntime.AttemptContext context,
      MooRuntime.RuntimeContinuation continuation, Optional<VmSnapshot> completedVm);
  void collectAfterAnonymousFinalization(MooRuntime.AttemptContext context,
      AnonymousObjectValue target, List<MooValue> otherTaskRoots,
      boolean startNextFinalizationWave);
  VmState startBackgroundTask(MooRuntime.AttemptContext context, VmSnapshot initial);
  MooVm vm();
  BuiltinCatalog builtins();
  long nanoTime();
  Optional<MooRuntime.RuntimeStep> startLaggingTask(MooRuntime.AttemptContext context,
      VmSnapshot initial, VmSnapshot completed, long player, double elapsedSeconds);
  /** The traceback of a task that ran out of ticks or seconds, as its player is told of it. */
  List<String> timeoutTraceback(
      MooRuntime.AttemptContext context, VmSnapshot timedOut, long player);
  void logError(String line);
  void publishVmState(MooRuntime.AttemptContext context,
      VmState task, long taskPlayer, boolean collectAfterCompletion,
      List<MooValue> otherTaskRoots);
  MooRuntime.RuntimeStep startUncaughtError(MooRuntime.AttemptContext context, VmState state);
  Optional<List<String>> suspendedInputOutput(MooRuntime.AttemptContext context,
      MooRuntime.RuntimeContinuation continuation, VmState state);
  void writeConnectionOutput(long connectionId, List<String> output);
  void writeDetachedOutput(
      MooRuntime.AttemptContext context, long player, List<String> output);
  boolean sessionsAreCurrent(MooRuntime.AttemptContext context);
  void publishAttempt(MooRuntime.AttemptContext context, WorldSnapshot committedWorld);
  /** Closes connections and writes checkpoints, after the task's output and its own suspension. */
  void publishDeferred(MooRuntime.AttemptContext context, WorldSnapshot committedWorld);
  List<MooRuntime.RuntimeStep> takeSpawnedSteps(MooRuntime.AttemptContext context);
  /** Records a task that ended by an internal failure rather than a MOO error. Never throws. */
  void reportTaskFailure(long taskId, Throwable failure);
}
