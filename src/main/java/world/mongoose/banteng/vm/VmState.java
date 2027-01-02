package world.mongoose.banteng.vm;

import java.util.ArrayDeque;
import world.mongoose.banteng.world.SuspendedActivation.BuiltinContinuation;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.concurrent.Callable;
import java.util.function.Function;
import java.util.function.LongBinaryOperator;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.bytecode.BytecodeProgram;
import world.mongoose.banteng.bytecode.BytecodeProgram.HandlerSpec;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.NoneValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.value.ValueSemantics;

/**
 * Explicit heap state for one MOO bytecode execution.
 *
 * <p>This is single-owner mutable task state. A scheduler worker owns an instance for one execution
 * segment, then publishes an immutable {@link VmSnapshot}; no {@code VmState} instance is shared
 * between workers or accessed concurrently.
 */
public final class VmState {
  private final Deque<Frame> frames = new ArrayDeque<>();
  private Outcome outcome = Outcome.RUNNING;
  private Optional<MooValue> returnValue = Optional.empty();
  private Optional<MooValue> pendingError = Optional.empty();
  private Optional<MooValue> uncaughtError = Optional.empty();
  private Optional<ForkRequest> forkRequest = Optional.empty();
  private OptionalDouble suspensionDelaySeconds = OptionalDouble.empty();
  private Optional<Callable<BuiltinResult>> hostWork = Optional.empty();
  private boolean awaitingHostResult;
  private Optional<VmSnapshot.PendingBuiltin> pendingBuiltin = Optional.empty();
  private MooValue taskLocal = new MapValue(Map.of());
  private TaskOrigin origin;
  private final TaskBudget budget;
  private final EffectOutbox effects = new EffectOutbox();

  /** Creates a task from immutable origin metadata and its owned resource budget. */
  public VmState(TaskOrigin origin, TaskBudget budget) {
    this.origin = Objects.requireNonNull(origin, "origin");
    this.budget = Objects.requireNonNull(budget, "budget");
    secondsLeft = budget::remainingSeconds;
  }

  public TaskBudget budget() { return budget; }

  // What every builtin call of this task is given.
  final LongSupplier secondsLeft;
  final Function<Boolean, ListValue> callersSource = this::callers;
  final LongBinaryOperator stagedOutputLength = effects::stagedBufferedOutputLength;

  public EffectOutbox effects() { return effects; }

  /** Returns the next instruction index in the active frame. */
  public int instructionPointer() {
    Frame frame = frames.peekFirst();
    return frame == null ? 0 : frame.instructionPointer;
  }

  /** Returns an immutable stack snapshot with the top operand first. */
  public List<MooValue> operandStack() {
    Frame frame = frames.peekFirst();
    return frame == null ? List.of() : frame.operandStack.topDown();
  }

  /** Returns whether execution is running, returned, or ended in a MOO error. */
  public Outcome outcome() {
    return outcome;
  }

  /** Returns the child task requested at the current fork boundary. */
  public Optional<ForkRequest> forkRequest() {
    return forkRequest;
  }

  /** Returns the timed delay requested at the current suspension boundary. */
  public OptionalDouble suspensionDelaySeconds() {
    return suspensionDelaySeconds;
  }

  /** Returns the external result that will resume the current suspended task. */
  public Optional<Callable<BuiltinResult>> hostWork() {
    return hostWork;
  }

  /** Returns whether this activation dispatches background-capable builtins to host work. */
  public boolean threadMode() {
    return currentFrame().threadMode;
  }

  /** Applies background-thread mode to this activation only. */
  public void setThreadMode(boolean enabled) {
    currentFrame().threadMode = enabled;
  }

  /** Returns the value-only builtin invocation waiting for publication authorization. */
  public Optional<VmSnapshot.PendingBuiltin> pendingBuiltin() {
    return pendingBuiltin;
  }

  /** Returns the value stored by a completed root return. */
  public Optional<MooValue> returnValue() {
    return returnValue;
  }

  /** Returns the MOO error currently being routed through handlers. */
  public Optional<MooValue> pendingError() {
    return pendingError;
  }

  /** Returns an uncaught MOO error after execution terminates. */
  public Optional<MooValue> uncaughtError() {
    return uncaughtError;
  }

  /** Returns the current task programmer. */
  public long programmer() {
    Frame frame = frames.peekFirst();
    return frame == null ? origin.programmer() : frame.programmer;
  }

  /** Returns the value set_task_local() stored for this task. */
  public MooValue taskLocal() {
    return taskLocal;
  }

  /** Replaces the value task_local() returns. */
  public void setTaskLocal(MooValue value) {
    taskLocal = value;
  }

  void abortTickExhaustion() {
    dropUncaughtReport();
    pendingError = Optional.empty();
    effects.stageOutput("Task ran out of ticks");
    outcome = Outcome.ABORTED;
  }

  void abortSecondsExhaustion() {
    dropUncaughtReport();
    pendingError = Optional.empty();
    effects.stageOutput("Task ran out of seconds");
    outcome = Outcome.SECONDS_EXHAUSTED;
  }

  void abortKilled() {
    pendingError = Optional.empty();
    outcome = Outcome.KILLED;
  }

  public void ensureRoot(BytecodeProgram program) {
    if (frames.isEmpty()) {
      MooValue receiver = origin.receiver();
      pushFrame(program, origin.locals(), new FrameOrigin(
          ReturnMode.ROOT, origin.programmer(), receiver, origin.verbLocation(),
          origin.calledVerb(), origin.fullVerbName(), Optional.empty(), OptionalLong.empty(),
          OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty(), Optional.empty(), origin.debug(), origin.player()));
    }
  }

  public long remainingTicks() {
    return budget.remainingTicks();
  }

  Frame currentFrame() {
    Frame frame = frames.peekFirst();
    if (frame == null) {
      throw new IllegalStateException("VM has no active frame");
    }
    return frame;
  }

  boolean isActive(Frame frame) {
    return frames.contains(frame);
  }

  List<Frame> activeFrames() {
    return List.copyOf(frames);
  }

  /** Named activation metadata and lifecycle continuations for the single frame push. */
  public record FrameOrigin(
      ReturnMode returnMode, long programmer, MooValue receiver, MooValue verbLocation,
      String calledVerb, String fullVerbName, Optional<MooValue> createReturnOverride,
      OptionalLong recycleTarget, OptionalLong moveObject, OptionalLong moveDestination,
      OptionalLong movePosition, Optional<AnonymousObjectValue> anonymousRecycleTarget,
      boolean debug, long player) {}

  boolean pushFrame(BytecodeProgram program, Map<String, MooValue> locals, FrameOrigin origin) {
    return pushFrame(program, locals, Frame.namedSlots(program, locals), origin);
  }

  /** Enters a frame that takes over {@code slots}; a root frame's task also keeps {@code locals}. */
  boolean pushFrame(
      BytecodeProgram program, Map<String, MooValue> locals, MooValue[] slots, FrameOrigin origin) {
    if (origin.returnMode() != ReturnMode.ROOT && frames.size() >= budget.maxStackDepth()) {
      return false;
    }
    if (origin.returnMode() == ReturnMode.ROOT) {
      Map<String, MooValue> merged = new LinkedHashMap<>(this.origin.locals());
      merged.putAll(locals);
      this.origin = new TaskOrigin(merged, this.origin.programmer(), this.origin.verbLocation(),
          this.origin.calledVerb(), this.origin.fullVerbName(), this.origin.debug(), origin.player());
    }
    frames.push(new Frame(program, slots, origin.returnMode(), origin.programmer(),
        origin.receiver(), origin.verbLocation(), origin.calledVerb(), origin.fullVerbName(),
        origin.createReturnOverride(), origin.recycleTarget(), origin.moveObject(),
        origin.moveDestination(), origin.movePosition(), origin.anonymousRecycleTarget(),
        origin.debug(), true, origin.player()));
    return true;
  }

  long callerProgrammer() {
    boolean current = true;
    for (Frame frame : frames) {
      if (current) {
        current = false;
      } else {
        return frame.programmer;
      }
    }
    return programmer();
  }

  ListValue callers() {
    return callers(false);
  }

  ListValue callers(boolean lineNumbers) {
    List<MooValue> callers = new ArrayList<>();
    boolean current = true;
    @Nullable Frame called = null;
    for (Frame frame : frames) {
      if (called != null) {
        called.builtinStackFrame(frame, lineNumbers).ifPresent(callers::add);
      }
      called = frame;
      if (!current) {
        ListValue caller = frame.callerEntry();
        if (lineNumbers) {
          int callInstruction =
              Math.max(
                  0,
                  Math.min(
                      frame.instructionPointer - 1, frame.program.instructions().size() - 1));
          caller = caller.append(
              new world.mongoose.banteng.value.MooValue.IntegerValue(
                  frame.program.instructions().get(callInstruction).sourceLine()));
        }
        callers.add(caller);
      } else {
        current = false;
      }
    }
    return new ListValue(callers);
  }

  void finishFrame(MooValue value) {
    Frame frame = currentFrame();
    if (frame.returnMode == ReturnMode.ROOT) {
      returnValue = Optional.of(value);
      outcome = Outcome.RETURNED;
      return;
    }
    frames.removeFirst();
    if (frame.returnMode == ReturnMode.EVAL) {
      currentFrame()
          .operandStack
          .push(new ListValue(List.of(new world.mongoose.banteng.value.MooValue.IntegerValue(1), value)));
    } else {
      currentFrame().operandStack.push(frame.createReturnOverride.orElse(value));
    }
  }

  boolean unwindChildFrame() {
    if (currentFrame().returnMode == ReturnMode.ROOT) {
      return false;
    }
    frames.removeFirst();
    return true;
  }

  void beginError(MooValue error) {
    pendingError = Optional.of(error);
  }

  void clearPendingError() {
    pendingError = Optional.empty();
  }

  /**
   * Keeps the report of an uncaught error until the task ends, suspends or runs out: a finally that
   * replaces the error and then kills the task still gets it sent (execute.cc run_interpreter).
   */
  void keepUncaughtReport(MooValue error, ListValue exception) {
    uncaughtError = Optional.of(error);
    returnValue = Optional.of(exception);
  }

  private void dropUncaughtReport() {
    if (uncaughtError.isPresent()) {
      uncaughtError = Optional.empty();
      returnValue = Optional.empty();
    }
  }

  /** Ends a killed task as an uncaught error when one is still to be reported. */
  void sendUncaughtReport() {
    if (uncaughtError.isPresent()) {
      outcome = Outcome.ERRORED;
    }
  }

  void failUncaught(MooValue error, ListValue exception) {
    pendingError = Optional.empty();
    uncaughtError = Optional.of(error);
    returnValue = Optional.of(exception);
    outcome = Outcome.ERRORED;
  }

  /** Ends the task after an uncaught error whose report a suspension discarded. */
  void abortSilently() {
    pendingError = Optional.empty();
    outcome = Outcome.KILLED;
  }

  /**
   * Toast keeps an uncaught error's report in a variable that every run_interpreter call clears
   * (execute.cc:3103-3106) and keeps 0 on the stack, so a finally that suspends loses the report.
   */
  private void discardUncaughtReports() {
    dropUncaughtReport();
    for (Frame frame : frames) {
      if (frame.finallyContinuations.stream().noneMatch(VmSnapshot.Uncaught.class::isInstance)) {
        continue;
      }
      List<VmSnapshot.FinallyState> kept = frame.finallyContinuations.stream()
          .map(reason -> reason instanceof VmSnapshot.Uncaught
              ? new VmSnapshot.Uncaught(new IntegerValue(0)) : reason)
          .toList();
      frame.finallyContinuations.clear();
      frame.finallyContinuations.addAll(kept);
    }
  }

  void setProgrammer(long programmer) {
    currentFrame().programmer = programmer;
  }

  void requestFork(BytecodeProgram program, double delaySeconds) {
    Frame frame = currentFrame();
    forkRequest =
        Optional.of(
            new ForkRequest(
                program,
                frame.namedLocals(),
                frame.programmer,
                frame.verbLocation,
                frame.calledVerb,
                frame.fullVerbName,
                frame.debug,
                delaySeconds, frame.player));
    outcome = Outcome.FORKED;
  }

  /** Binds the assigned child ID before copying the fork's environment. */
  public VmSnapshot.Fork continueAfterFork(IntegerValue taskId) {
    if (outcome != Outcome.FORKED || forkRequest.isEmpty()) {
      throw new IllegalStateException("VM is not at a fork boundary");
    }
    ForkRequest request = forkRequest.orElseThrow();
    Map<String, MooValue> childLocals = new LinkedHashMap<>(request.locals());
    Frame frame = currentFrame();
    // The compiler emits the fork's named binding immediately after FORK.
    var binding = frame.program.instructions().get(frame.instructionPointer);
    if (binding.opcode() == BytecodeProgram.Opcode.STORE_LOCAL) {
      childLocals.put(frame.program.variableSpellings().get(Math.toIntExact(binding.operand().orElseThrow())), taskId);
    }
    forkRequest = Optional.empty();
    currentFrame().operandStack.push(taskId);
    outcome = Outcome.RUNNING;
    return new VmSnapshot.Fork(request.program(), childLocals, request.programmer(),
        request.verbLocation(), request.calledVerb(), request.fullVerbName(),
        request.debug(), request.delaySeconds(), request.player());
  }

  void refuseFork() {
    if (outcome != Outcome.FORKED) {
      throw new IllegalStateException("VM is not at a fork boundary");
    }
    forkRequest = Optional.empty();
    outcome = Outcome.RUNNING;
  }

  void suspend(OptionalDouble delaySeconds, Optional<Callable<BuiltinResult>> externalWork) {
    if (delaySeconds.isPresent() == externalWork.isPresent()) {
      throw new IllegalArgumentException("suspension requires exactly one wake source");
    }
    suspensionDelaySeconds = delaySeconds;
    hostWork = externalWork;
    awaitingHostResult = externalWork.isPresent();
    discardUncaughtReports();
    outcome = Outcome.SUSPENDED;
  }

  /** Resumes this exact captured VM and supplies the suspended builtin's value. */
  public void resume(MooValue value) {
    if (outcome != Outcome.SUSPENDED) {
      throw new IllegalStateException("VM is not suspended");
    }
    suspensionDelaySeconds = OptionalDouble.empty();
    hostWork = Optional.empty();
    awaitingHostResult = false;
    currentFrame().operandStack.push(value);
    outcome = Outcome.RUNNING;
  }

  void resumeError() {
    if (outcome != Outcome.SUSPENDED) {
      throw new IllegalStateException("VM is not suspended");
    }
    suspensionDelaySeconds = OptionalDouble.empty();
    hostWork = Optional.empty();
    awaitingHostResult = false;
    outcome = Outcome.RUNNING;
  }

  void yieldBuiltin(VmSnapshot.PendingBuiltin request) {
    if (outcome != Outcome.RUNNING || pendingBuiltin.isPresent()) {
      throw new IllegalStateException("VM cannot yield another builtin request");
    }
    pendingBuiltin = Optional.of(request);
    outcome = Outcome.PENDING_BUILTIN;
  }

  VmSnapshot.PendingBuiltin authorizePendingBuiltin() {
    if (outcome != Outcome.PENDING_BUILTIN || pendingBuiltin.isEmpty()) {
      throw new IllegalStateException("VM has no pending builtin request");
    }
    VmSnapshot.PendingBuiltin request = pendingBuiltin.orElseThrow();
    pendingBuiltin = Optional.empty();
    outcome = Outcome.RUNNING;
    return request;
  }

  /** Captures this task as value-only state for retry or checkpoint storage. */
  public VmSnapshot snapshot() {
    return snapshot(TaskBudget.currentThreadCpuNanos());
  }

  VmSnapshot snapshot(long currentThreadCpuNanos) {
    TaskBudget.Capture captured = budget.capture(currentThreadCpuNanos);

    List<VmSnapshot.Frame> frameSnapshots = new ArrayList<>(frames.size());
    for (Frame frame : frames) {
      frameSnapshots.add(snapshot(frame));
    }
    Optional<VmSnapshot.Fork> forkSnapshot =
        forkRequest.map(
            request ->
                new VmSnapshot.Fork(
                    request.program(),
                    request.locals(),
                    request.programmer(),
                    request.verbLocation(),
                    request.calledVerb(),
                    request.fullVerbName(),
                    request.debug(),
                    request.delaySeconds(), request.player()));
    return new VmSnapshot(
        origin.locals(),
        origin.programmer(),
        origin.verbLocation(),
        origin.calledVerb(),
        origin.fullVerbName(),
        frameSnapshots,
        List.copyOf(effects.output),
        List.copyOf(effects.connectionOptionRequests),
        List.copyOf(effects.bootPlayerTargets),
        List.copyOf(effects.forcedInputRequests),
        List.copyOf(effects.notificationRequests),
        List.copyOf(effects.checkpointRequests),
        List.copyOf(effects.logLines),
        List.copyOf(effects.anonymousCollectionDeferrals),
        outcome,
        returnValue,
        pendingError,
        uncaughtError,
        forkSnapshot,
        suspensionDelaySeconds,
        awaitingHostResult,
        pendingBuiltin,
        taskLocal,
        captured.remainingTicks(),
        captured.elapsedCpuNanos(),
        captured.remainingCpuNanos(),
        captured.maxStackDepth(), origin.player());
  }

  /** Restores a task from a value-only retry or checkpoint snapshot. */
  public static VmState restore(VmSnapshot snapshot) {
    return restore(snapshot, TaskBudget.restore(
        snapshot.remainingTicks(), snapshot.elapsedCpuNanos(),
        snapshot.remainingCpuNanos(), snapshot.maxStackDepth()));
  }

  /** Restores a suspended task with a fresh background execution budget. */
  public static VmState restoreBackground(
      VmSnapshot snapshot, long remainingTicks, long secondsLimit, long maxStackDepth) {
    return restore(snapshot, new TaskBudget(remainingTicks, secondsLimit, maxStackDepth));
  }

  private static VmState restore(VmSnapshot snapshot, TaskBudget budget) {
    VmState state = new VmState(
        new TaskOrigin(snapshot.initialLocals(), snapshot.initialProgrammer(),
            snapshot.initialVerbLocation(), snapshot.initialCalledVerb(), snapshot.initialFullVerbName(),
            snapshot.frames().isEmpty() || snapshot.frames().getLast().debug(), snapshot.initialPlayer()),
        budget);
    for (VmSnapshot.Frame frame : snapshot.frames()) {
      state.frames.addLast(restore(frame));
    }
    state.effects.output.addAll(snapshot.output());
    state.effects.connectionOptionRequests.addAll(snapshot.connectionOptionRequests());
    state.effects.bootPlayerTargets.addAll(snapshot.bootPlayerTargets());
    state.effects.forcedInputRequests.addAll(snapshot.forcedInputRequests());
    state.effects.notificationRequests.addAll(snapshot.notificationRequests());
    state.effects.checkpointRequests.addAll(snapshot.checkpointRequests());
    state.effects.logLines.addAll(snapshot.logLines());
    state.effects.anonymousCollectionDeferrals.addAll(snapshot.anonymousCollectionDeferrals());
    state.outcome = snapshot.outcome();
    state.returnValue = snapshot.returnValue();
    state.pendingError = snapshot.pendingError();
    state.uncaughtError = snapshot.uncaughtError();
    state.forkRequest =
        snapshot
            .forkRequest()
            .map(
                request ->
                    new ForkRequest(
                        request.program(),
                        request.locals(),
                        request.programmer(),
                        request.verbLocation(),
                        request.calledVerb(),
                        request.fullVerbName(),
                        request.debug(),
                        request.delaySeconds(), request.player()));
    state.suspensionDelaySeconds = snapshot.suspensionDelaySeconds();
    state.awaitingHostResult = snapshot.awaitingHostResult();
    state.hostWork = Optional.empty();
    state.pendingBuiltin = snapshot.pendingBuiltin();
    state.taskLocal = snapshot.taskLocal();
    return state;
  }

  private static VmSnapshot.Frame snapshot(Frame frame) {
    List<VmSnapshot.HandlerState> handlers = new ArrayList<>(frame.handlers.size());
    for (ActiveHandler handler : frame.handlers) {
      handlers.add(
          new VmSnapshot.HandlerState(
              handler.specification,
              handler.operandDepth,
              VmSnapshot.HandlerPhase.valueOf(handler.phase.name()), handler.selector));
    }
    List<VmSnapshot.FinallyState> finallyStates =
        List.copyOf(frame.finallyContinuations);
    List<VmSnapshot.IndexState> indexStates =
        new ArrayList<>(frame.indexCollections.size());
    for (IndexContext context : frame.indexCollections) {
      indexStates.add(
          new VmSnapshot.IndexState(
              context.collection(), context.key(), context.operandDepth()));
    }
    Map<Integer, VmSnapshot.LoopState> loops = new LinkedHashMap<>();
    frame.loops().forEach(
        (instruction, cursor) ->
            loops.put(instruction, cursor.snapshot()));
    return new VmSnapshot.Frame(
        frame.program,
        frame.operandStack.topDown(),
        indexStates,
        frame.namedLocals(),
        handlers,
        finallyStates,
        loops,
        VmSnapshot.ReturnMode.valueOf(frame.returnMode.name()),
        frame.receiver,
        frame.verbLocation,
        frame.calledVerb,
        frame.fullVerbName,
        frame.createReturnOverride,
        frame.recycleTarget,
        frame.moveObject,
        frame.moveDestination,
        frame.movePosition,
        frame.programmer,
        frame.debug,
        frame.threadMode,
        frame.instructionPointer,
        frame.anonymousRecycleTarget,
        frame.builtinContinuation, frame.player, frame.temporary);
  }

  private static Frame restore(VmSnapshot.Frame snapshot) {
    Frame frame =
        new Frame(
            snapshot.program(),
            restoredSlots(snapshot),
            ReturnMode.valueOf(snapshot.returnMode().name()),
            snapshot.programmer(),
            snapshot.receiver(),
            snapshot.verbLocation(),
            snapshot.calledVerb(),
            snapshot.fullVerbName(),
            snapshot.createReturnOverride(),
            snapshot.recycleTarget(),
            snapshot.moveObject(),
            snapshot.moveDestination(),
            snapshot.movePosition(),
            snapshot.anonymousRecycleTarget(),
            snapshot.debug(),
            snapshot.threadMode(), snapshot.player());
    frame.builtinContinuation = snapshot.builtinContinuation();
    frame.temporary = snapshot.temporary();
    frame.operandStack.restoreTopDown(snapshot.operandStack());
    for (VmSnapshot.IndexState index : snapshot.indexCollections()) {
      frame.indexCollections.add(
          new IndexContext(index.collection(), index.key(), index.operandDepth()));
    }
    for (VmSnapshot.HandlerState handler : snapshot.handlers()) {
      ActiveHandler restored =
          new ActiveHandler(handler.specification(), handler.operandDepth());
      restored.phase = HandlerPhase.valueOf(handler.phase().name());
      restored.selector = handler.selector();
      frame.handlers.add(restored);
    }
    frame.finallyContinuations.addAll(snapshot.finallyStates());
    snapshot
        .loops()
        .forEach(
            (instruction, loop) -> {
              LoopCursor cursor =
                  switch (loop) {
                    case VmSnapshot.CollectionLoop collection ->
                        new CollectionCursor(
                            collection.kind(), collection.base(), collection.next());
                    case VmSnapshot.RangeLoop range ->
                        new RangeCursor(range.kind(), range.next(), range.end());
                  };
              frame.startLoop(instruction, cursor);
            });
    frame.instructionPointer = snapshot.instructionPointer();
    return frame;
  }

  /** A saved frame's variables; a built-in variable it does not name was cleared. */
  private static MooValue[] restoredSlots(VmSnapshot.Frame snapshot) {
    List<String> names = snapshot.program().variableNames();
    Map<String, MooValue> normalized = normalizedLocals(snapshot.locals());
    MooValue[] slots = new MooValue[names.size()];
    for (int slot = 0; slot < slots.length; slot++) {
      slots[slot] = normalized.getOrDefault(names.get(slot), NoneValue.NONE);
    }
    return slots;
  }

  private static Map<String, MooValue> normalizedLocals(Map<String, MooValue> locals) {
    Map<String, MooValue> normalized = new LinkedHashMap<>();
    locals.forEach((name, value) -> normalized.put(name.toLowerCase(Locale.ROOT), value));
    return normalized;
  }

  /** Initial runtime constants for importing older named activation environments. */
  public static Map<String, MooValue> constantLocals(BytecodeProgram program) {
    Map<String, MooValue> constants = new LinkedHashMap<>();
    for (int slot = 0; slot < Frame.CONSTANT_VALUES.length; slot++) {
      MooValue value = Frame.CONSTANT_VALUES[slot];
      if (value != NoneValue.NONE) constants.put(program.variableSpellings().get(slot), value);
    }
    return constants;
  }

  static final class Frame {
    private static final MooValue[] CONSTANT_VALUES = constantValues();

    /**
     * Goes on at {@code target}, dropping the loops and finally bodies it lies outside, as Toast
     * does by cutting its runtime stack (execute.cc unwind_stack).
     */
    void leaveTo(int target) {
      leaveTo(target, finallyContinuations.isEmpty() ? 0 : program.finallyBodiesAround(target));
    }

    /** Runs a handler's finally body, which ends by going on with {@code reason}. */
    void runFinally(ActiveHandler handler, VmSnapshot.FinallyState reason) {
      cutOperands(handler.operandDepth);
      int target = handler.specification.finallyTarget();
      leaveTo(target, finallyContinuations.isEmpty() ? 0 : program.finallyBodiesAround(target) - 1);
      finallyContinuations.push(reason);
    }

    void cutOperands(int depth) {
      while (operandStack.size() > depth) {
        operandStack.pop();
      }
      while (!indexCollections.isEmpty() && indexCollections.getFirst().operandDepth() > depth) {
        indexCollections.pop();
      }
    }

    private void leaveTo(int target, int finallyBodies) {
      while (finallyContinuations.size() > finallyBodies) {
        finallyContinuations.pop();
      }
      if (loops != null) {
        recentLoopAt = -1;
        loops.keySet().removeIf(iterate -> target < iterate
            || target >= program.instructions().get(iterate).operand().orElseThrow());
      }
      instructionPointer = target;
    }

    /** A fresh variable table holding only the built-in constants. */
    static MooValue[] constantSlots(BytecodeProgram program) {
      MooValue[] slots = new MooValue[program.variableNames().size()];
      int constants = Math.min(slots.length, CONSTANT_VALUES.length);
      System.arraycopy(CONSTANT_VALUES, 0, slots, 0, constants);
      java.util.Arrays.fill(slots, constants, slots.length, NoneValue.NONE);
      return slots;
    }

    /** A fresh variable table with the constants and the variables {@code locals} names. */
    static MooValue[] namedSlots(BytecodeProgram program, Map<String, MooValue> locals) {
      MooValue[] slots = constantSlots(program);
      Map<String, MooValue> normalized = normalizedLocals(locals);
      for (int slot = 0; slot < slots.length; slot++) {
        MooValue value = normalized.get(program.variableNames().get(slot));
        if (value != null) slots[slot] = value;
      }
      return slots;
    }

    private static MooValue[] constantValues() {
      MooValue[] values = new MooValue[24];
      java.util.Arrays.fill(values, NoneValue.NONE);
      int[] slots = {0, 1, 2, 3, 4, 16, 17, 18, 19, 20, 21};
      MooValue.Type[] types = {MooValue.Type.INTEGER, MooValue.Type.OBJECT,
          MooValue.Type.STRING, MooValue.Type.LIST, MooValue.Type.ERROR, MooValue.Type.INTEGER,
          MooValue.Type.FLOAT, MooValue.Type.MAP, MooValue.Type.ANONYMOUS, MooValue.Type.WAIF,
          MooValue.Type.BOOLEAN};
      for (int index = 0; index < slots.length; index++) {
        values[slots[index]] = new MooValue.IntegerValue(types[index].code());
      }
      values[22] = MooValue.BooleanValue.TRUE;
      values[23] = MooValue.BooleanValue.FALSE;
      return values;
    }

    final BytecodeProgram program;
    final OperandStack operandStack = new OperandStack();
    final FrameStack<IndexContext> indexCollections = new FrameStack<>();
    /** One value per slot of the program; {@link NoneValue#NONE} is an unassigned variable. */
    final MooValue[] locals;
    final FrameStack<ActiveHandler> handlers = new FrameStack<>();
    final FrameStack<VmSnapshot.FinallyState> finallyContinuations = new FrameStack<>();
    /** The loops in progress by the position of their instruction. */
    private @Nullable Map<Integer, LoopCursor> loops;
    private int recentLoopAt = -1;
    private @Nullable LoopCursor recentLoop;

    @Nullable LoopCursor loopAt(int instruction) {
      if (instruction != recentLoopAt) {
        recentLoop = loops == null ? null : loops.get(instruction);
        recentLoopAt = instruction;
      }
      return recentLoop;
    }

    Map<Integer, LoopCursor> loops() {
      return loops == null ? Map.of() : loops;
    }

    void startLoop(int instruction, LoopCursor cursor) {
      recentLoopAt = -1;
      if (loops == null) loops = new LinkedHashMap<>();
      loops.put(instruction, cursor);
    }

    void endLoop(int instruction) {
      recentLoopAt = -1;
      if (loops != null) loops.remove(instruction);
    }
    final ReturnMode returnMode;
    Optional<BuiltinContinuation> builtinContinuation = Optional.empty();
    Optional<MooValue> temporary = Optional.empty();
    final MooValue receiver;
    final MooValue verbLocation;
    final String calledVerb;
    final String fullVerbName;
    final Optional<MooValue> createReturnOverride;
    final OptionalLong recycleTarget;
    final OptionalLong moveObject;
    final OptionalLong moveDestination;
    final OptionalLong movePosition;
    final Optional<AnonymousObjectValue> anonymousRecycleTarget;
    final boolean debug;
    final long player;
    long programmer;
    boolean threadMode;
    int instructionPointer;

    private @Nullable ListValue callerEntry;

    /** What callers() shows for this frame; only its programmer can change. */
    ListValue callerEntry() {
      ListValue entry = callerEntry;
      if (entry == null || ((ObjectValue) entry.elements().get(2)).value() != programmer) {
        entry = new ListValue(List.of(receiver, StringValue.of(calledVerb),
            new ObjectValue(programmer), verbLocation, new ObjectValue(player)));
        callerEntry = entry;
      }
      return entry;
    }

    Optional<ListValue> builtinStackFrame(Frame parent, boolean lines) {
      return VmSnapshot.builtinStackFrame(builtinContinuation,
          VmSnapshot.ReturnMode.valueOf(returnMode.name()), createReturnOverride.isPresent(),
          recycleTarget.isPresent() || anonymousRecycleTarget.isPresent(),
          parent.program, parent.instructionPointer, new ObjectValue(player),
          Map.of(), lines, false);
    }

    MooValue localOrDefault(int slot, MooValue fallback) {
      MooValue value = locals[slot];
      return value == NoneValue.NONE ? fallback : value;
    }

    Map<String, MooValue> namedLocals() {
      Map<String, MooValue> named = new LinkedHashMap<>();
      for (int slot = 0; slot < locals.length; slot++) {
        MooValue value = locals[slot];
        if (value != NoneValue.NONE) named.put(program.variableSpellings().get(slot), value);
      }
      return named;
    }

    Frame(
        BytecodeProgram program,
        MooValue[] locals,
        ReturnMode returnMode,
        long programmer,
        MooValue receiver,
        MooValue verbLocation,
        String calledVerb,
        String fullVerbName,
        Optional<MooValue> createReturnOverride,
        OptionalLong recycleTarget,
        OptionalLong moveObject,
        OptionalLong moveDestination,
        OptionalLong movePosition,
        Optional<AnonymousObjectValue> anonymousRecycleTarget,
        boolean debug,
        boolean threadMode, long player) {
      this.player = player;
      this.program = program;
      this.locals = locals;
      this.returnMode = returnMode;
      this.programmer = programmer;
      this.receiver = receiver;
      this.verbLocation = verbLocation;
      this.calledVerb = Objects.requireNonNull(calledVerb, "calledVerb");
      this.fullVerbName = Objects.requireNonNull(fullVerbName, "fullVerbName");
      this.createReturnOverride = createReturnOverride;
      this.recycleTarget = recycleTarget;
      this.moveObject = moveObject;
      this.moveDestination = moveDestination;
      this.movePosition = movePosition;
      this.anonymousRecycleTarget = anonymousRecycleTarget;
      this.debug = debug;
      this.threadMode = threadMode;
    }
  }

  static final class ActiveHandler {
    final HandlerSpec specification;
    final int operandDepth;
    HandlerPhase phase = HandlerPhase.TRY;
    Optional<ListValue> selector = Optional.empty();

    ActiveHandler(HandlerSpec specification, int operandDepth) {
      this.specification = specification;
      this.operandDepth = operandDepth;
    }
  }

  /** Immutable child state captured when a fork instruction queues work. */
  public record ForkRequest(
      BytecodeProgram program,
      Map<String, MooValue> locals,
      long programmer,
      MooValue verbLocation,
      String calledVerb,
      String fullVerbName,
      boolean debug,
      double delaySeconds, long player) {
    public ForkRequest {
      locals = Collections.unmodifiableMap(new LinkedHashMap<>(locals));
      Objects.requireNonNull(calledVerb, "calledVerb");
      Objects.requireNonNull(fullVerbName, "fullVerbName");
    }
  }

  record IndexContext(MooValue collection, Optional<MooValue> key, int operandDepth) {}

  sealed interface LoopCursor permits CollectionCursor, RangeCursor {
    VmSnapshot.LoopState snapshot();
  }

  static final class CollectionCursor implements LoopCursor {
    final VmSnapshot.CollectionKind kind;
    final MooValue base;
    Optional<MooValue> next;
    // A map's entries and where the next one is expected; only the key in next is saved.
    private @Nullable List<Map.Entry<MooValue, MooValue>> entries;
    private int position;

    List<Map.Entry<MooValue, MooValue>> mapEntries() {
      List<Map.Entry<MooValue, MooValue>> ordered = entries;
      if (ordered == null) {
        ordered = ((MooValue.MapValue) base).orderedEntries();
        entries = ordered;
      }
      return ordered;
    }

    /** Moves to the map entry {@code next} names and returns its index. */
    @SuppressWarnings("ReferenceEquality") // the expected entry holds the very key in next
    int seek() {
      List<Map.Entry<MooValue, MooValue>> ordered = mapEntries();
      MooValue key = next.orElseThrow();
      if (position >= ordered.size() || ordered.get(position).getKey() != key) {
        position = 0;
        while (ValueSemantics.STANDARD.compare(ordered.get(position).getKey(), key, false) != 0) {
          if (++position == ordered.size()) {
            throw new IllegalStateException("map loop cursor is not a key in its base");
          }
        }
      }
      return position++;
    }

    CollectionCursor(
        VmSnapshot.CollectionKind kind, MooValue base, Optional<MooValue> next) {
      this.kind = kind;
      this.base = base;
      this.next = next;
    }

    @Override
    public VmSnapshot.CollectionLoop snapshot() {
      return new VmSnapshot.CollectionLoop(kind, base, next);
    }
  }

  static final class RangeCursor implements LoopCursor {
    final VmSnapshot.RangeKind kind;
    MooValue next;
    MooValue end;

    RangeCursor(VmSnapshot.RangeKind kind, MooValue next, MooValue end) {
      this.kind = kind;
      this.next = next;
      this.end = end;
    }

    /** Gives the loop variable its next value, unless this needs more than a plain step. */
    boolean advance(MooValue[] locals, BytecodeProgram.Instruction instruction) {
      long value;
      long last;
      if (next instanceof MooValue.IntegerValue from && end instanceof MooValue.IntegerValue to) {
        value = from.value();
        last = to.value();
      } else if (next instanceof ObjectValue from && end instanceof ObjectValue to) {
        value = from.value();
        last = to.value();
      } else {
        return false;
      }
      if (value > last || value == Long.MAX_VALUE || instruction.localSlots().size() != 1) {
        return false;
      }
      locals[instruction.localSlots().getFirst()] = next;
      next = kind == VmSnapshot.RangeKind.INTEGER
          ? new MooValue.IntegerValue(value + 1) : new ObjectValue(value + 1);
      return true;
    }

    @Override
    public VmSnapshot.RangeLoop snapshot() {
      return new VmSnapshot.RangeLoop(kind, next, end);
    }
  }

  public enum ReturnMode {
    ROOT,
    EVAL,
    VERB,
    MOVE_ACCEPT,
    MOVE_EXIT,
    MOVE_ENTER
  }

  enum HandlerPhase {
    TRY,
    CATCH
  }

  /** Terminal status held directly in VM state. */
  public enum Outcome {
    RUNNING,
    FORKED,
    SUSPENDED,
    PENDING_BUILTIN,
    RETURNED,
    ERRORED,
    ABORTED,
    SECONDS_EXHAUSTED,
    KILLED
  }
}
