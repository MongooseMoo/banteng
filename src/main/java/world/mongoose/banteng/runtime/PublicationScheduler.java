package world.mongoose.banteng.runtime;

import world.mongoose.banteng.vm.TaskOrigin;
import world.mongoose.banteng.vm.TaskBudget;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import jdk.jfr.FlightRecorder;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.builtin.BuiltinCall;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.builtin.family.HostBuiltins;
import world.mongoose.banteng.bytecode.BytecodeProgram;
import world.mongoose.banteng.persistence.DurableTaskCodec;
import world.mongoose.banteng.world.DurableTask;
import world.mongoose.banteng.world.QueuedTask;
import world.mongoose.banteng.world.SuspendedActivation;
import world.mongoose.banteng.world.SuspendedTask;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.vm.VmSnapshot;
import world.mongoose.banteng.vm.VmState;
import world.mongoose.banteng.world.WorldTxn;

/**
 * Runs tasks one at a time in the order {@link TaskRegistry} gives, each as one world transaction.
 *
 * <p>The task whose turn it is runs directly. Spare threads run the tasks likely to come next
 * early, without side effects; such a run counts only if, when its turn comes, nothing it read has
 * changed.
 */
public final class PublicationScheduler implements AutoCloseable {
  private final WorldTxn committedWorld;
  private final java.util.function.Supplier<? extends SchedulerRuntime> runtime;
  private final TaskRegistry taskRegistry;
  private final int workers;
  private final ThreadPoolExecutor executor;
  /** Runs threaded builtins, so that slow host work never takes a thread from MOO tasks. */
  private final HostPool hostPool;
  /** Server work that runs before any queued task, as Toast's main loop does between tasks. */
  @GuardedBy("this")
  private final ArrayDeque<Entry> system = new ArrayDeque<>();
  /** The task whose turn it is. */
  @GuardedBy("this")
  private @Nullable Entry turn;
  @GuardedBy("this")
  private final Map<Long, Speculation> speculations = new HashMap<>();
  /**
   * Who waits for each task's output. Not guarded by this scheduler: the registry drops lines
   * while it holds its own lock, which is always taken after this one.
   */
  private final Map<Long, Ingress> ingress = new ConcurrentHashMap<>();
  @GuardedBy("this")
  private final Map<MooRuntime.FinalizationControl, Long> activeFinalizations =
      new LinkedHashMap<>();
  @GuardedBy("this")
  private long nextTicket;
  @GuardedBy("this")
  private long nextTaskId;
  @GuardedBy("this")
  private boolean restoredTasksActivated;
  @GuardedBy("this")
  private boolean timerStarted;
  @GuardedBy("this")
  private boolean closed;

  /** One early run of a task. */
  private static final class Speculation {
    private final TaskRegistry.Next next;
    private final Entry entry;
    private @Nullable Attempt attempt;
    /** Its turn came while it was running; its own thread goes on with the turn. */
    private boolean claimed;
    /** Its task was killed or changed. */
    private boolean abandoned;

    private Speculation(TaskRegistry.Next next, Entry entry) {
      this.next = next;
      this.entry = entry;
    }
  }

  private record Turn(Entry entry, Optional<Attempt> attempt) {}

  /** Constructs the scheduler around the app's deferred runtime reference. */
  public PublicationScheduler(
      WorldTxn committedWorld, java.util.function.Supplier<? extends SchedulerRuntime> runtime,
      int workers, TaskRegistry taskRegistry) {
    this.committedWorld = Objects.requireNonNull(committedWorld, "committedWorld");
    this.runtime = Objects.requireNonNull(runtime, "runtime");
    this.taskRegistry = Objects.requireNonNull(taskRegistry, "taskRegistry");
    if (workers < 1) {
      throw new IllegalArgumentException("workers must be positive");
    }
    this.workers = workers;
    hostPool = new HostPool(workers);
    executor =
        new ThreadPoolExecutor(
            workers,
            workers,
            0,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(Math.multiplyExact(workers, 4)),
            Thread.ofPlatform().name("moo-vm-", 0).factory(),
            new ThreadPoolExecutor.AbortPolicy());
  }

  /** Queues the database's tasks, which wait until {@link #activateRestoredTasks}. */
  public void restoreTasks(List<DurableTask> restoredTasks) {
    if (taskRegistry.size() != 0) {
      throw new IllegalStateException("durable tasks have already been restored");
    }
    if (restoredTasks.isEmpty()) {
      return;
    }
    taskRegistry.hold();
    for (DurableTask task : restoredTasks) {
      switch (task) {
        case QueuedTask queued -> restoreQueuedTask(queued);
        case SuspendedTask suspended -> restoreSuspendedTask(suspended);
      }
    }
  }

  /** Starts restored tasks after the first published slice of {@code server_started}. */
  synchronized void activateRestoredTasks() {
    if (closed) {
      return;
    }
    if (restoredTasksActivated) {
      throw new IllegalStateException("restored tasks have already been activated");
    }
    restoredTasksActivated = true;
    taskRegistry.release();
    advance();
  }

  BuiltinResult threadPool(BuiltinCall call) {
    hostPool.resize(
        call.arguments().size() == 3
            ? Math.toIntExact(((IntegerValue) call.arguments().get(2)).value())
            : 0);
    return BuiltinResult.value(new IntegerValue(1));
  }

  private void restoreQueuedTask(QueuedTask restored) {
    BytecodeProgram program = DurableTaskCodec.restoreQueuedProgram(restored);
    VmState state =
        new VmState(new TaskOrigin(restored.initialLocals(), restored.programmer(), restored.verbLocation(),
        restored.calledVerb(), restored.fullVerbName(), restored.debug(), restored.taskPlayer()), new TaskBudget(MooRuntime.DEFAULT_BACKGROUND_TICKS, MooRuntime.DEFAULT_BACKGROUND_SECONDS, MooRuntime.DEFAULT_MAX_STACK_DEPTH));
    state.ensureRoot(program);
    state.setThreadMode(restored.threadMode());
    VmSnapshot snapshot = state.snapshot();
    TaskRegistry.Work work =
        new TaskRegistry.Work(
            restored.taskId(),
            program,
            snapshot,
            restored.taskPlayer(),
            Optional.empty(),
            Optional.empty(),
            true);
    restore(work, restored.scheduledEpochSecond(), Optional.empty(), restored);
  }

  private synchronized void restore(
      TaskRegistry.Work work, long startSecond, Optional<BuiltinResult> wake, DurableTask saved) {
    nextTaskId = Math.max(nextTaskId, Math.addExact(work.taskId(), 1));
    taskRegistry.restore(work, new TaskRegistry.Start(startSecond, 0), wake, saved);
  }

  private void restoreSuspendedTask(SuspendedTask restored) {
    if (restored.functionId() != 0) {
      throw new IllegalArgumentException(
          "unsupported v17 function id " + restored.functionId() + " for task " + restored.taskId());
    }
    if (restored.maxStackDepth() < 1) {
      throw new IllegalArgumentException("invalid v17 maximum stack depth for task " + restored.taskId());
    }

    List<VmSnapshot.Frame> rootToCurrent = new ArrayList<>();
    for (int activationIndex = 0;
        activationIndex < restored.activations().size();
        activationIndex++) {
      SuspendedActivation activation = restored.activations().get(activationIndex);
      int vector = activationIndex == 0 ? restored.rootActivationVector() : -1;
      rootToCurrent.add(
          DurableTaskCodec.importActivation(activation, vector, activationIndex == 0));
    }
    Collections.reverse(rootToCurrent);
    VmSnapshot.Frame root = rootToCurrent.getLast();
    VmSnapshot snapshot =
        new VmSnapshot(
            root.locals(),
            root.programmer(),
            root.verbLocation(),
            root.calledVerb(),
            root.fullVerbName(),
            rootToCurrent,
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            VmState.Outcome.SUSPENDED,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            OptionalDouble.of(0.0),
            false,
            Optional.empty(),
            restored.taskLocal(),
            MooRuntime.DEFAULT_BACKGROUND_TICKS,
            0,
            TimeUnit.SECONDS.toNanos(MooRuntime.DEFAULT_BACKGROUND_SECONDS),
            restored.maxStackDepth(), root.player());
    SuspendedActivation current = restored.activations().getLast();
    TaskRegistry.Work work =
        new TaskRegistry.Work(
            restored.taskId(),
            snapshot.frames().getFirst().program(),
            snapshot,
            current.taskPlayer(),
            Optional.empty(),
            Optional.empty(),
            false);
    BuiltinResult wake =
        restored.interruptionStatus().isPresent()
            ? BuiltinResult.error(ErrorValue.E_INTRPT)
            : restored.resumeValue() instanceof ErrorValue error
                ? BuiltinResult.error(error)
                : BuiltinResult.value(restored.resumeValue());
    restore(work, restored.scheduledEpochSecond(), Optional.of(wake), restored);
  }

  List<DurableTask> durableTasks() {
    return taskRegistry.durableTasks();
  }

  /** kill_task(), which also ends whatever was waiting for the killed task. */
  BuiltinResult killTask(BuiltinCall call) {
    BuiltinResult result = taskRegistry.killTask(call);
    if (result instanceof BuiltinResult.Value) {
      long taskId = TaskRegistry.taskNumber(call);
      Ingress input;
      synchronized (this) {
        abandonSpeculation(taskId);
        activeFinalizations.values().remove(taskId);
        input = ingress.remove(taskId);
      }
      if (input != null) {
        input.future().completeExceptionally(
            new CancellationException("task " + taskId + " was killed"));
      }
    }
    return result;
  }

  /** Runs server work before any queued task and returns its output. */
  List<String> submit(MooRuntime.RuntimeRequest request) {
    return submitPublished(request, false).lines();
  }

  /** Like {@link #submit}, but writes the output to the connection and returns at a suspension. */
  void submitConnection(MooRuntime.RuntimeRequest request) {
    submitPublished(request, true);
  }

  MooRuntime.LoginTimeoutResult submitLoginTimeout(MooRuntime.RuntimeRequest request) {
    return submitPublished(request, false).loginTimeout().orElseThrow();
  }

  private PublishedOutput submitPublished(MooRuntime.RuntimeRequest request, boolean socketInput) {
    CompletableFuture<PublishedOutput> published = new CompletableFuture<>();
    synchronized (this) {
      if (closed && (request.operation() == MooRuntime.Operation.STARTUP
          || request.operation() == MooRuntime.Operation.TIMEOUT
          || request.operation() == MooRuntime.Operation.CLOSE)) {
        return new PublishedOutput(List.of(), request.operation() == MooRuntime.Operation.TIMEOUT
            ? Optional.of(new MooRuntime.LoginTimeoutResult.Done()) : Optional.empty());
      }
      ensureOpen();
      if (request.operation() == MooRuntime.Operation.TIMEOUT
          && !runtime.get().loginTimeoutIsCurrent(request.connectionId(), request.generation())) {
        return new PublishedOutput(List.of(), Optional.of(new MooRuntime.LoginTimeoutResult.Done()));
      }
      long taskId = nextTaskId++;
      ingress.put(taskId, new Ingress(published,
          socketInput ? OptionalLong.of(request.connectionId()) : OptionalLong.empty(),
          request.operation(), List.of(), Optional.empty()));
      system.addLast(Entry.runtime(
          nextTicket++, taskId, MooRuntime.RuntimeContinuation.ingress(request)));
      advance();
    }
    return await(published);
  }

  private static PublishedOutput await(CompletableFuture<PublishedOutput> published) {
    try {
      return published.join();
    } catch (CompletionException failure) {
      Throwable cause = failure.getCause();
      if (cause instanceof RuntimeException runtimeFailure) {
        throw runtimeFailure;
      }
      if (cause instanceof Error error) {
        throw error;
      }
      throw failure;
    }
  }

  /** Like {@link #enqueueDetached}, for a thread that may still be at work when the server closes. */
  synchronized void enqueueDetachedIfOpen(MooRuntime.RuntimeRequest request) {
    if (!closed) {
      enqueueDetached(request);
    }
  }

  synchronized void enqueueDetached(MooRuntime.RuntimeRequest request) {
    ensureOpen();
    system.addLast(Entry.runtime(
        nextTicket++, nextTaskId++, MooRuntime.RuntimeContinuation.ingress(request)));
    advance();
  }

  /**
   * Queues a line from a connection and, unless it comes from a socket, waits for its output. The
   * task's output goes to the socket as it is made, and the reader goes on to the next line.
   */
  List<String> submitLine(
      long connectionId, String line, TaskRegistry.InputKind kind, boolean socketInput) {
    TaskRegistry.Submitted submitted;
    CompletableFuture<PublishedOutput> published = new CompletableFuture<>();
    synchronized (this) {
      if (closed && socketInput) {
        return List.of();
      }
      ensureOpen();
      submitted = taskRegistry.submit(connectionId, line, () -> newInput(line, kind, published,
          socketInput ? OptionalLong.of(connectionId) : OptionalLong.empty()));
      switch (submitted) {
        case TaskRegistry.Submitted.Unconnected _ -> {
          if (socketInput) {
            return List.of();
          }
          throw new IllegalArgumentException("unknown connection #" + connectionId);
        }
        case TaskRegistry.Submitted.Flushed flushed -> {
          return flushed.report();
        }
        case TaskRegistry.Submitted.Queued queued -> {
          if (!queued.runnable()) {
            published.complete(new PublishedOutput(List.of(), Optional.empty()));
          }
          advance();
        }
      }
    }
    if (socketInput) {
      if (submitted instanceof TaskRegistry.Submitted.Queued queued) {
        taskRegistry.awaitInputRoom(queued.queue());
      }
      return List.of();
    }
    return await(published).lines();
  }

  /** force_input() for a player who need not be connected. */
  synchronized void forceInput(long player, OptionalLong connectionId, String line, boolean atFront) {
    taskRegistry.forceInput(player, newInput(line, TaskRegistry.inputKind(line, false),
        new CompletableFuture<>(), connectionId), atFront);
  }

  private synchronized TaskRegistry.Input newInput(String line, TaskRegistry.InputKind kind,
      CompletableFuture<PublishedOutput> published, OptionalLong connectionId) {
    long taskId = nextTaskId++;
    ingress.put(taskId, new Ingress(
        published, connectionId, MooRuntime.Operation.LINE, List.of(), Optional.empty()));
    return new TaskRegistry.Input(taskId, nextTicket++, line, kind, () -> {
      ingress.remove(taskId);
      published.complete(new PublishedOutput(List.of(), Optional.empty()));
    });
  }

  /** Takes the task out of a state that has reached a fork, and lets the state go on. */
  private synchronized TaskRegistry.Forked forkedTask(VmState state) {
    long taskId = nextTaskId++;
    VmSnapshot.Fork fork = state.continueAfterFork(new IntegerValue(taskId));
    VmState child = new VmState(
        new TaskOrigin(fork.locals(), fork.programmer(), fork.verbLocation(), fork.calledVerb(),
            fork.fullVerbName(), fork.debug(), fork.player()),
        new TaskBudget(MooRuntime.DEFAULT_BACKGROUND_TICKS, MooRuntime.DEFAULT_BACKGROUND_SECONDS,
            state.snapshot().maxStackDepth()));
    child.ensureRoot(fork.program());
    return new TaskRegistry.Forked(
        new TaskRegistry.Work(taskId, fork.program(), child.snapshot(), fork.player(),
            Optional.empty(), Optional.empty(), true),
        TaskRegistry.Start.after(fork.delaySeconds()));
  }

  // ---- Turns ----

  /** Starts the next turn if none is being taken, and gives spare threads something to do. */
  private synchronized void advance() {
    if (closed) {
      return;
    }
    if (turn == null) {
      Turn next = nextTurn();
      if (next != null) {
        execute(() -> runTurns(next));
      }
    }
    speculate();
  }

  @GuardedBy("this")
  private void execute(Runnable work) {
    try {
      executor.execute(work);
    } catch (RejectedExecutionException rejected) {
      if (!closed) {
        throw rejected;
      }
    }
  }

  /** Chooses whose turn it is. Returns null if nobody's, or if an early run takes the turn. */
  @GuardedBy("this")
  private @Nullable Turn nextTurn() {
    Entry entry = system.pollFirst();
    TaskRegistry.Next next = null;
    if (entry == null) {
      next = taskRegistry.take().orElse(null);
      if (next == null) {
        awaitNextStart();
        return null;
      }
    }
    Speculation early = next == null ? null : speculations.remove(next.taskId());
    if (early != null && !early.next.equals(next)) {
      abandon(early);
      early = null;
    }
    if (early != null) {
      turn = early.entry;
      if (early.attempt == null) {
        early.claimed = true;
        return null;
      }
      return new Turn(early.entry, Optional.of(early.attempt));
    }
    turn = entry != null ? entry : entryFor(Objects.requireNonNull(next));
    return new Turn(turn, Optional.empty());
  }

  @GuardedBy("this")
  private Entry entryFor(TaskRegistry.Next next) {
    return switch (next) {
      case TaskRegistry.Next.Line line -> Entry.runtime(line.input().ticket(), line.taskId(),
          MooRuntime.RuntimeContinuation.ingress(MooRuntime.RuntimeRequest.queuedLine(line)));
      case TaskRegistry.Next.Background background -> {
        TaskRegistry.Work work = background.task().work();
        Entry ready = Entry.vm(nextTicket++, work.taskId(), work.program(), work.snapshot(),
            work.taskPlayer(), work.continuation(), work.finalizationControl(),
            work.startingBackground(), Optional.empty());
        yield background.wake().map(ready::withWake).orElse(ready);
      }
    };
  }

  /** Runs one turn after another until there are none, or an early run has the next one. */
  private void runTurns(Turn first) {
    Turn current = first;
    while (current != null) {
      runTurn(current.entry(), current.attempt().orElse(null));
      synchronized (this) {
        taskRegistry.finishTurn();
        turn = null;
        if (closed) {
          return;
        }
        current = nextTurn();
        speculate();
      }
    }
  }

  private void runTurn(Entry entry, @Nullable Attempt early) {
    try {
      if (early != null && publish(early)) {
        return;
      }
      Attempt attempt = executeAttempt(entry.authorizeIrrevocable());
      if (!publish(attempt)) {
        throw new IllegalStateException("world or sessions changed during a task's turn");
      }
    } catch (Throwable failure) {
      failTask(entry.taskId(), failure);
    }
  }

  /** Runs likely next tasks early, always leaving one thread for the task whose turn it is. */
  @GuardedBy("this")
  private void speculate() {
    int spare = workers - 1;
    if (turn == null || spare == 0) {
      return;
    }
    long busy = speculations.values().stream().filter(early -> early.attempt == null).count();
    if (busy >= spare || speculations.size() >= 2 * spare) {
      return;
    }
    for (TaskRegistry.Next next : taskRegistry.peek(spare)) {
      if (busy >= spare || speculations.containsKey(next.taskId())) {
        continue;
      }
      Speculation early = new Speculation(next, entryFor(next));
      speculations.put(next.taskId(), early);
      busy++;
      execute(() -> runEarly(early));
    }
  }

  private void runEarly(Speculation early) {
    Attempt attempt = executeAttempt(early.entry);
    synchronized (this) {
      if (early.abandoned || closed) {
        attempt.transaction().close();
        return;
      }
      if (!early.claimed) {
        early.attempt = attempt;
        speculate();
        return;
      }
    }
    runTurns(new Turn(early.entry, Optional.of(attempt)));
  }

  @GuardedBy("this")
  private void abandonSpeculation(long taskId) {
    Speculation early = speculations.remove(taskId);
    if (early != null) {
      abandon(early);
    }
  }

  @GuardedBy("this")
  private void abandon(Speculation early) {
    early.abandoned = true;
    if (early.attempt != null) {
      early.attempt.transaction().close();
    }
  }

  /** Has the timer thread start the next waiting task when it is due. */
  @GuardedBy("this")
  private void awaitNextStart() {
    if (!timerStarted) {
      timerStarted = true;
      Thread.ofVirtual().name("moo-timer").start(this::runTimer);
    }
    notifyAll();
  }

  private synchronized void runTimer() {
    while (!closed) {
      long milliseconds = 0;
      if (turn == null) {
        TaskRegistry.Start next = taskRegistry.nextStart().orElse(null);
        if (next != null) {
          milliseconds = millisecondsUntil(next);
          if (milliseconds == 0) {
            advance();
            continue;
          }
        }
      }
      try {
        // Zero waits for a notice: a turn ending with nothing ready gives one.
        wait(milliseconds);
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private static long millisecondsUntil(TaskRegistry.Start start) {
    TaskRegistry.Start now = TaskRegistry.Start.now();
    if (start.compareTo(now) <= 0) {
      return 0;
    }
    long seconds = Math.min(start.seconds() - now.seconds(), TimeUnit.DAYS.toSeconds(1));
    return Math.max(1, seconds * 1_000 + Math.ceilDiv(start.micros() - now.micros(), 1_000));
  }

  private static final ThreadLocal<MooRuntime.AttemptContext> ATTEMPT = new ThreadLocal<>();

  private Attempt executeAttempt(Entry entry) {
    @Nullable TaskSegmentEvent segment = null;
    if (FlightRecorder.isInitialized()) {
      segment = new TaskSegmentEvent();
      segment.taskId = entry.taskId();
      segment.ticket = entry.ticket();
      segment.verbs = entry.snapshot()
          .filter(vm -> !vm.frames().isEmpty())
          .map(vm -> frameVerb(vm.frames().getFirst()) + " .. " + frameVerb(vm.frames().getLast()))
          .orElse("");
      segment.begin();
    }
    WorldTxn transaction = committedWorld.begin();
    MooRuntime.AttemptContext context = null;
    SegmentResult result = null;
    Throwable failure = null;
    try {
      context = runtime.get().openAttempt(
          transaction, entry.taskId(), entry.irrevocableAuthorized());
      if (entry.wakeResult().isEmpty()) {
        closeQueueAfterHook(entry, context);
      }
      ATTEMPT.set(context);
      result = executeSegment(entry, transaction, context, List.of());
      if (!result.needsIrrevocable()) {
        runtime.get().finishAttempt(context);
      }
      transaction = context.world;
    } catch (Throwable caught) {
      failure = caught;
    } finally {
      ATTEMPT.remove();
    }
    if (segment != null) {
      segment.ticks = context == null ? 0 : context.ticks;
      segment.commit();
    }
    return new Attempt(
        entry,
        transaction,
        Optional.ofNullable(context),
        Optional.ofNullable(result),
        Optional.ofNullable(failure));
  }

  /** A booted player's queue closes when user_disconnected first stops (server.cc main_loop). */
  private static void closeQueueAfterHook(Entry entry, MooRuntime.AttemptContext context) {
    entry.continuation()
        .filter(hook -> hook.transition().orElse(null)
            == MooRuntime.RuntimeTransition.BOOT_PLAYER_USER_DISCONNECTED_THEN_BOOT)
        .ifPresent(hook -> context.closed.add(
            new MooRuntime.ClosedConnection(hook.connectionId(), hook.first(), null)));
  }

  private static String frameVerb(VmSnapshot.Frame frame) {
    return frame.verbLocation() + ":" + frame.fullVerbName();
  }

  private SegmentResult executeSegment(
      Entry start, WorldTxn transaction, MooRuntime.AttemptContext context, List<VmSnapshot> retainedRoots) {
    var invocationHosts = runtime.get().builtinHosts(context);
    Optional<MooRuntime.RuntimeContinuation> continuation = start.continuation();
    Optional<MooRuntime.FinalizationControl> finalizationControl = start.finalizationControl();
    Optional<VmSnapshot> completedVm =
        start.kind() == EntryKind.RUNTIME_TRANSITION ? start.snapshot() : Optional.empty();
    Optional<BytecodeProgram> program = start.program();
    Optional<VmSnapshot> snapshot =
        start.kind() == EntryKind.VM_SEGMENT ? start.snapshot() : Optional.empty();
    long taskPlayer = start.taskPlayer();
    boolean startingBackground = start.startingBackground();
    Optional<BuiltinResult> wakeResult = start.wakeResult();
    boolean aborted = false;
    Optional<VmSnapshot> timeoutSnapshot = Optional.empty();

    if (snapshot.filter(value -> value.outcome() == VmState.Outcome.SUSPENDED).isPresent()
        && wakeResult.isEmpty() && !startingBackground) {
      return SegmentResult.boundary(program.orElseThrow(), snapshot.orElseThrow(), taskPlayer,
          continuation, finalizationControl, start.suspendedHostWork(), Optional.empty());
    }

    while (true) {
      if (program.isEmpty()) {
        Optional<MooRuntime.FinalizationControl> executingFinalization = finalizationControl;
        MooRuntime.RuntimeStep step =
            runtime.get().execute(context, continuation.orElseThrow(), completedVm);
        if (step.output().isPresent()) {
          if (executingFinalization
              .filter(
                  control -> control.kind() == MooRuntime.FinalizationKind.ANONYMOUS)
              .isPresent()) {
            MooRuntime.FinalizationControl anonymousFinalization =
                executingFinalization.orElseThrow();
            runtime.get().collectAfterAnonymousFinalization(context,
                (AnonymousObjectValue) anonymousFinalization.target(),
                taskRoots(retainedRoots),
                startsNextAnonymousFinalizationWave(anonymousFinalization));
          }
          return SegmentResult.returned(
              step.output().orElseThrow(),
              taskPlayer,
              aborted,
              timeoutSnapshot,
              executingFinalization,
              step.loginTimeout());
        }
        program = step.program();
        snapshot = step.snapshot();
        taskPlayer = step.taskPlayer();
        continuation = step.continuation();
        finalizationControl =
            continuation.flatMap(MooRuntime.RuntimeContinuation::finalizationControl);
        startingBackground = false;
        wakeResult = Optional.empty();
      }

      VmState state =
          startingBackground
              ? runtime.get().startBackgroundTask(context, snapshot.orElseThrow())
              : VmState.restore(snapshot.orElseThrow());
      VmSnapshot sliceInitial = snapshot.orElseThrow();
      long sliceStarted = runtime.get().nanoTime();
      if (wakeResult.isPresent()) {
        BuiltinResult completion = wakeResult.orElseThrow();
        if (completion instanceof BuiltinResult.ErrorResult
            || completion instanceof BuiltinResult.RaisedError) {
          runtime.get().vm().resumeWithError(state, completion, transaction);
        } else if (completion instanceof BuiltinResult.Value value) {
          state.resume(value.value());
        } else {
          throw new IllegalStateException("invalid wake result: " + completion);
        }
      }
      startingBackground = false;
      wakeResult = Optional.empty();

      while (true) {
        long ticksBefore = state.remainingTicks();
        runtime.get()
            .vm()
            .execute(
                program.orElseThrow(),
                state,
                transaction,
                runtime.get().builtins(),
                invocationHosts,
                start.taskId());
        long sliceFinished = runtime.get().nanoTime();
        context.ticks += ticksBefore - state.remainingTicks();
        runtime.get().publishVmState(context,
              state,
              taskPlayer,
              finalizationControl.isEmpty(),
              taskRoots(retainedRoots));
        if (state.outcome() == VmState.Outcome.FORKED) {
          if (!start.irrevocableAuthorized()) {
            return SegmentResult.irrevocable(finalizationControl);
          }
          boolean forked;
          synchronized (this) { // This lock is always taken before the registry's.
            forked = taskRegistry.forkWithinLimit(
                transaction, state.programmer(), () -> forkedTask(state));
          }
          if (!forked) {
            runtime.get().vm().refuseFork(state, ErrorValue.E_QUOTA, transaction);
          }
          continue;
        }
        if (state.outcome() == VmState.Outcome.PENDING_BUILTIN) {
          if (!start.irrevocableAuthorized()) {
            return SegmentResult.irrevocable(finalizationControl);
          }
          runtime.get()
              .vm()
              .authorizePendingBuiltin(
                  state, transaction, runtime.get().builtins(), invocationHosts, start.taskId());
          runtime.get().publishVmState(context,
              state,
              taskPlayer,
              finalizationControl.isEmpty(),
              taskRoots(retainedRoots));
          continue;
        }

        if (state.outcome() == VmState.Outcome.SUSPENDED
            && overLimit(state.hostWork(), state.programmer(), transaction)) {
          if (!start.irrevocableAuthorized()) {
            return SegmentResult.irrevocable(finalizationControl);
          }
          if (usesThread(state.hostWork()) && taskRegistry.atThreadLimit(transaction)) {
            runtime.get().logError("Can't create a new thread");
          }
          runtime.get().vm().resumeWithError(
              state, BuiltinResult.error(ErrorValue.E_QUOTA), transaction);
          continue;
        }

        VmSnapshot completed = state.snapshot();
        MooRuntime.FailureHook hook = MooRuntime.FailureHook.of(state.outcome());
        SegmentResult detached = null;
        Optional<MooRuntime.RuntimeStep> lag = runtime.get().startLaggingTask(context,
            sliceInitial, completed, taskPlayer, Math.max(0L, sliceFinished - sliceStarted) / 1_000_000_000.0);
        if (lag.isPresent()) {
          MooRuntime.RuntimeStep step = lag.orElseThrow();
          Entry callback = Entry.vm(start.ticket(), start.taskId(), step.program().orElseThrow(),
              step.snapshot().orElseThrow(), step.taskPlayer(), step.continuation(), Optional.empty(),
              false, Optional.empty());
          if (start.irrevocableAuthorized()) {
            callback = callback.authorizeIrrevocable();
          }
          List<VmSnapshot> lagRoots = new ArrayList<>(retainedRoots);
          lagRoots.add(completed);
          SegmentResult handled = executeSegment(callback, transaction, context, lagRoots);
          if (handled.needsIrrevocable()) {
            return SegmentResult.irrevocable(finalizationControl);
          }
          handled.output().or(handled::inputOutput)
              .ifPresent(lines -> lines.forEach(state.effects()::stageOutput));
          // The hook's own outcome replaces the run's (execute.cc run_interpreter).
          hook = hook == MooRuntime.FailureHook.NONE ? hook : context.failureHook;
          if (handled.snapshot().isPresent() && continuation.isEmpty()
              && state.outcome() != VmState.Outcome.SUSPENDED) {
            detached = handled;
          } else if (handled.snapshot().isPresent()) {
            context.spawnedSteps.add(new MooRuntime.RuntimeStep(handled.program(), handled.snapshot(),
                handled.taskPlayer(), Optional.empty(), Optional.empty(), Optional.empty(),
                handled.hostWork()));
          }
        }
        context.failureHook = hook;
        if (detached != null) {
          // The run is over, so the suspended hook goes on under its task number.
          List<String> output = state.effects().output();
          return SegmentResult.boundary(detached.program().orElseThrow(),
              detached.snapshot().orElseThrow(), detached.taskPlayer(), Optional.empty(),
              Optional.empty(), detached.hostWork(),
              output.isEmpty() ? Optional.empty() : Optional.of(output));
        }
        if (state.outcome() == VmState.Outcome.KILLED) {
          aborted = true;
        }
        if (state.outcome() == VmState.Outcome.ABORTED
            || state.outcome() == VmState.Outcome.SECONDS_EXHAUSTED) {
          aborted = true;
          if (hook != MooRuntime.FailureHook.NONE) {
            runtime.get().timeoutTraceback(context, completed, taskPlayer)
                .forEach(state.effects()::stageOutput);
            completed = state.snapshot();
          }
          boolean timeoutHandlerAborted =
              continuation
                  .flatMap(MooRuntime.RuntimeContinuation::transition)
                  .filter(transition -> transition == MooRuntime.RuntimeTransition.TASK_TIMEOUT_RETURN)
                  .isPresent();
          if (!timeoutHandlerAborted && hook != MooRuntime.FailureHook.NONE) {
            context.timeoutHook = hook;
            timeoutSnapshot = Optional.of(completed);
          }
        }
        if ((state.outcome() == VmState.Outcome.RETURNED
                || state.outcome() == VmState.Outcome.ERRORED
                || state.outcome() == VmState.Outcome.ABORTED
                || state.outcome() == VmState.Outcome.SECONDS_EXHAUSTED
                || state.outcome() == VmState.Outcome.KILLED)
            && continuation.isPresent()) {
          completedVm = Optional.of(completed);
          program = Optional.empty();
          snapshot = Optional.empty();
          break;
        }
        if (state.outcome() == VmState.Outcome.ERRORED) {
          MooRuntime.RuntimeStep uncaught = runtime.get().startUncaughtError(context, state);
          if (uncaught.output().isPresent()) {
            return SegmentResult.returned(
                uncaught.output().orElseThrow(),
                taskPlayer,
                aborted,
                timeoutSnapshot,
                finalizationControl,
                Optional.empty());
          }
          program = uncaught.program();
          snapshot = uncaught.snapshot();
          taskPlayer = uncaught.taskPlayer();
          continuation = uncaught.continuation();
          finalizationControl =
              continuation.flatMap(MooRuntime.RuntimeContinuation::finalizationControl);
          break;
        }
        if (state.outcome() == VmState.Outcome.RETURNED
            || state.outcome() == VmState.Outcome.ABORTED
            || state.outcome() == VmState.Outcome.SECONDS_EXHAUSTED
            || state.outcome() == VmState.Outcome.KILLED) {
          return SegmentResult.returned(
              completed.output(),
              taskPlayer,
              aborted,
              timeoutSnapshot,
              finalizationControl,
              Optional.empty());
        }
        if (state.outcome() == VmState.Outcome.SUSPENDED) {
          Optional<List<String>> inputOutput = continuation.flatMap(
              value -> runtime.get().suspendedInputOutput(context, value, state));
          if (inputOutput.isEmpty() && continuation.isEmpty() && !state.effects().output().isEmpty()) {
            inputOutput = Optional.of(state.effects().output());
            state.effects().clearOutput();
          }
          if (inputOutput.isPresent()) {
            continuation = continuation
                .filter(value -> value.transition().orElseThrow() == MooRuntime.RuntimeTransition.UNCAUGHT_HANDLER_RETURN)
                .map(value -> MooRuntime.RuntimeContinuation.after(
                    MooRuntime.RuntimeTransition.UNCAUGHT_HANDLER_RETURN, value.connectionId(), "", List.of(), 0, 0, false));
            completed = state.snapshot();
          }
          continuation = continuation.filter(
              value -> value.transition().orElseThrow() != MooRuntime.RuntimeTransition.SIGNAL_RETURN);
          return SegmentResult.boundary(
              program.orElseThrow(),
              completed,
              taskPlayer,
              continuation,
              finalizationControl,
              state.hostWork(),
              inputOutput);
        }
        throw new IllegalStateException("VM segment ended without an observable boundary");
      }
    }
  }

  /**
   * Whether a suspending task is refused. read() and exec() are held to neither limit, and only
   * threaded work to the limit on threads; exec() has its own limit, the process table.
   */
  private boolean overLimit(
      Optional<Callable<BuiltinResult>> hostWork, long programmer, WorldTxn transaction) {
    boolean threaded = usesThread(hostWork);
    return (hostWork.filter(HostBuiltins.ExecWait.class::isInstance).isPresent()
            && taskRegistry.atProcessLimit())
        || (threaded && taskRegistry.atThreadLimit(transaction))
        || ((threaded || hostWork.isEmpty()) && taskRegistry.atTaskLimit(transaction, programmer));
  }

  private static boolean usesThread(Optional<Callable<BuiltinResult>> hostWork) {
    return hostWork
        .filter(work -> !(work instanceof ConnectionIo.ReadWait)
            && !(work instanceof HostBuiltins.ExecWait))
        .isPresent();
  }

  /** The anonymous objects and WAIFs the stopped tasks and {@code retained} refer to. */
  private List<MooValue> taskRoots(List<VmSnapshot> retained) {
    List<MooValue> stopped = taskRegistry.collectibles();
    if (retained.isEmpty()) {
      return stopped;
    }
    List<MooValue> roots = new ArrayList<>(stopped);
    retained.forEach(task -> roots.addAll(task.collectibles()));
    return roots;
  }

  /** Ends a task by an internal failure. */
  private void failTask(long taskId, Throwable failure) {
    Ingress input;
    synchronized (this) {
      activeFinalizations.values().remove(taskId);
      input = ingress.remove(taskId);
    }
    if (input != null) {
      input.future().completeExceptionally(failure);
    }
    runtime.get().reportTaskFailure(taskId, failure);
  }

  /**
   * Makes a finished run take effect. Returns false, having changed nothing, if it must be run
   * again: it was an early run that needs its turn, or that read something since changed.
   */
  private boolean publish(Attempt attempt) throws Throwable {
    Entry entry = attempt.entry();
    boolean early = !entry.irrevocableAuthorized();
    WorldTxn transaction = attempt.transaction();
    SegmentResult segment = attempt.result().orElse(null);
    if (segment == null) {
      transaction.close();
      if (early) {
        return false;
      }
      throw attempt.failure().orElseThrow();
    }
    MooRuntime.AttemptContext context = attempt.context().orElseThrow();
    // An early run cannot see what the task whose turn it was held, so its garbage may be in use.
    if (segment.needsIrrevocable() || (early && context.foundUnreachable)
        || !runtime.get().sessionsAreCurrent(context)
        || (early && suspendsOverLimit(segment, transaction))) {
      transaction.close();
      return false;
    }
    boolean committed = transaction.commit().isCommitted();
    transaction.close();
    if (!committed) {
      WorldConflictEvent conflict = new WorldConflictEvent();
      conflict.taskId = entry.taskId();
      conflict.ticket = entry.ticket();
      conflict.cause = "WORLD_TXN";
      conflict.commit();
      return false;
    }
    runtime.get().publishAttempt(context, committedWorld.snapshot());
    synchronized (this) {
      runtime.get().takeSpawnedSteps(context).forEach(this::enqueueSpawned);
    }
    Completion completion = publishSegment(entry, segment, context);
    try {
      runtime.get().publishDeferred(context, committedWorld.snapshot());
    } catch (Throwable failure) {
      completion.future().completeExceptionally(failure);
      throw failure;
    }
    completion.future().complete(completion.output());
    return true;
  }

  private boolean suspendsOverLimit(SegmentResult segment, WorldTxn transaction) {
    return segment.snapshot().isPresent() && overLimit(segment.hostWork(),
        segment.snapshot().orElseThrow().frames().getFirst().programmer(), transaction);
  }

  /** Whoever waits for a task's output, told once everything the task did has happened. */
  private record Completion(CompletableFuture<PublishedOutput> future, PublishedOutput output) {
    static Completion none() {
      return new Completion(
          new CompletableFuture<>(), new PublishedOutput(List.of(), Optional.empty()));
    }
  }

  private Completion publishSegment(
      Entry start, SegmentResult result, MooRuntime.AttemptContext context) {
    Ingress input;
    synchronized (this) {
      input = ingress.get(start.taskId());
      if (input != null && result.loginTimeout().isPresent()) {
        input = input.withLoginTimeout(result.loginTimeout().orElseThrow());
        ingress.put(start.taskId(), input);
      }
    }
    if (result.timeoutSnapshot().isPresent()) {
      synchronized (this) {
        system.addFirst(
            Entry.runtime(
                nextTicket++,
                start.taskId(),
                MooRuntime.RuntimeContinuation.timeout(
                    result.timeoutSnapshot().orElseThrow(),
                    context.timeoutHook,
                    result.taskPlayer(),
                    result.output().orElseThrow())));
      }
      return Completion.none();
    }
    if (input != null && input.socketConnection().isPresent()) {
      Optional<List<String>> output = result.output().or(result::inputOutput);
      if (output.isPresent()) {
        runtime.get().writeConnectionOutput(input.socketConnection().orElseThrow(), output.orElseThrow());
      }
    }
    if (result.output().isPresent()) {
      List<String> output = result.output().orElseThrow();
      synchronized (this) {
        activeFinalizations.values().remove(start.taskId());
        input = ingress.remove(start.taskId());
      }
      if (input == null) {
        runtime.get().writeDetachedOutput(context, result.taskPlayer(), output);
        return Completion.none();
      }
      return new Completion(input.future(), new PublishedOutput(
          input.socketConnection().isPresent() ? List.of() : input.append(output).output(),
          input.loginTimeout()));
    }
    CompletableFuture<PublishedOutput> foreground = null;
    boolean retainedIngress = false;
    synchronized (this) {
      input = ingress.get(start.taskId());
      if (input != null && input.operation() == MooRuntime.Operation.STARTUP) {
        foreground = ingress.remove(start.taskId()).future();
      } else if (result.inputOutput().isPresent()) {
        if (input != null && (input.socketConnection().isPresent()
            || input.operation() == MooRuntime.Operation.START_SCRIPT)) {
          foreground = ingress.remove(start.taskId()).future();
        } else if (input != null) {
          ingress.put(start.taskId(), input.append(result.inputOutput().orElseThrow()));
          retainedIngress = true;
        }
      }
      registerActiveFinalization(start.taskId(), result.finalizationControl());
    }
    publishSuspension(start.taskId(), result);
    if (foreground != null) {
      return new Completion(foreground, new PublishedOutput(List.of(), Optional.empty()));
    }
    if (!retainedIngress && result.inputOutput().isPresent()) {
      runtime.get().writeDetachedOutput(
          context, result.taskPlayer(), result.inputOutput().orElseThrow());
    }
    return Completion.none();
  }

  /** Puts a stopped task where it waits. */
  private void publishSuspension(long taskId, SegmentResult result) {
    VmSnapshot snapshot = result.snapshot().orElseThrow();
    if (snapshot.outcome() != VmState.Outcome.SUSPENDED) {
      throw new IllegalStateException(
          "worker returned a non-boundary VM outcome: " + snapshot.outcome());
    }
    TaskRegistry.Work work = new TaskRegistry.Work(taskId, result.program().orElseThrow(), snapshot,
        result.taskPlayer(), result.continuation(), result.finalizationControl(), true);
    if (snapshot.suspensionDelaySeconds().isPresent()) {
      double delay = snapshot.suspensionDelaySeconds().orElseThrow();
      taskRegistry.suspend(work, delay == BuiltinResult.Suspend.UNTIL_RESUMED
          ? TaskRegistry.Start.NEVER : TaskRegistry.Start.after(delay));
      return;
    }
    Callable<BuiltinResult> hostWork = result.hostWork().orElseThrow();
    if (hostWork instanceof ConnectionIo.ReadWait read) {
      taskRegistry.startReading(read.player(), work, read.http());
      return;
    }
    FutureTask<BuiltinResult> host = new FutureTask<>(hostWork) {
      @Override
      protected void done() {
        finishHostWork(taskId, this);
      }
    };
    if (hostWork instanceof HostBuiltins.ExecWait exec) {
      // Toast keeps an exec task in exec.cc's process table, not on the background thread pool.
      taskRegistry.startExternal(work, Optional.of(exec.status()));
      // A platform thread: the Linux path blocks in native poll(), which would pin a carrier.
      Thread.ofPlatform().daemon().name("moo-exec-" + taskId).start(host);
      return;
    }
    taskRegistry.startExternal(work, Optional.empty());
    Runnable starting = hostWork instanceof BuiltinResult.CountedWork counted
        ? counted::starting : () -> {};
    if (!hostPool.execute(host, starting)) {
      taskRegistry.finishExternal(taskId, Optional.of(BuiltinResult.error(ErrorValue.E_QUOTA)));
    }
  }

  /** Wakes a task with its host work's result, unless it was killed. */
  private void finishHostWork(long taskId, FutureTask<BuiltinResult> host) {
    BuiltinResult completion;
    try {
      completion = host.resultNow();
      if (!(completion instanceof BuiltinResult.Value
          || completion instanceof BuiltinResult.ErrorResult
          || completion instanceof BuiltinResult.RaisedError)) {
        throw new IllegalStateException("host completion requires exactly one value or MOO error");
      }
    } catch (IllegalStateException failed) {
      if (taskRegistry.finishExternal(taskId, Optional.empty())) {
        failTask(taskId, host.state() == java.util.concurrent.Future.State.FAILED
            ? host.exceptionNow() : failed);
      }
      return;
    }
    if (taskRegistry.finishExternal(taskId, Optional.of(completion))) {
      advance();
    }
  }

  @GuardedBy("this")
  private void enqueueSpawned(MooRuntime.RuntimeStep step) {
    if (step.output().isPresent()) {
      return;
    }
    Optional<MooRuntime.FinalizationControl> finalizationControl =
        step.continuation().flatMap(MooRuntime.RuntimeContinuation::finalizationControl);
    if (finalizationControl.filter(activeFinalizations::containsKey).isPresent()) {
      return;
    }
    long taskId = nextTaskId++;
    registerActiveFinalization(taskId, finalizationControl);
    system.addLast(
        Entry.vm(
            nextTicket++,
            taskId,
            step.program().orElseThrow(),
            step.snapshot().orElseThrow(),
            step.taskPlayer(),
            step.continuation(),
            finalizationControl,
            false, step.suspendedHostWork()));
  }

  @GuardedBy("this")
  private void registerActiveFinalization(
      long taskId, Optional<MooRuntime.FinalizationControl> control) {
    activeFinalizations.values().remove(taskId);
    control.ifPresent(value -> activeFinalizations.putIfAbsent(value, taskId));
  }

  /** The last anonymous object being recycled looks for what only it still referred to. */
  private synchronized boolean startsNextAnonymousFinalizationWave(
      MooRuntime.FinalizationControl completing) {
    return activeFinalizations.containsKey(completing)
        && activeFinalizations.keySet().stream()
            .filter(control -> control.kind() == MooRuntime.FinalizationKind.ANONYMOUS)
            .count() == 1;
  }

  synchronized long nextTicket() {
    return nextTicket;
  }

  /** The ticket whose turn it is, or the next one to be given if it is nobody's. */
  synchronized long nextPublicationTicket() {
    return turn == null ? nextTicket : turn.ticket();
  }

  int workers() {
    return workers;
  }

  private synchronized void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("publication scheduler is closed");
    }
  }

  @Override
  public void close() {
    List<Ingress> pending;
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      pending = List.copyOf(ingress.values());
      ingress.clear();
      notifyAll();
    }
    executor.shutdownNow();
    hostPool.close();
    IllegalStateException failure = new IllegalStateException("publication scheduler is closed");
    for (Ingress input : pending) {
      if (input.operation() == MooRuntime.Operation.STARTUP
          || input.operation() == MooRuntime.Operation.CLOSE) {
        input.future().complete(new PublishedOutput(input.output(), Optional.empty()));
      } else if (input.operation() == MooRuntime.Operation.TIMEOUT) {
        input.future().complete(new PublishedOutput(
            input.output(), Optional.of(new MooRuntime.LoginTimeoutResult.Done())));
      } else {
        input.future().completeExceptionally(failure);
      }
    }
  }

  boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
    return executor.awaitTermination(timeout, unit);
  }

  enum EntryKind {
    VM_SEGMENT,
    RUNTIME_TRANSITION
  }

  private record Entry(
      long ticket,
      long taskId,
      EntryKind kind,
      Optional<BytecodeProgram> program,
      Optional<VmSnapshot> snapshot,
      long taskPlayer,
      Optional<MooRuntime.RuntimeContinuation> continuation,
      Optional<MooRuntime.FinalizationControl> finalizationControl,
      Optional<BuiltinResult> wakeResult,
      boolean startingBackground,
      boolean irrevocableAuthorized,
      Optional<Callable<BuiltinResult>> suspendedHostWork) {
    Entry {
      Objects.requireNonNull(program, "program");
      Objects.requireNonNull(snapshot, "snapshot");
      Objects.requireNonNull(continuation, "continuation");
      Objects.requireNonNull(finalizationControl, "finalizationControl");
      Objects.requireNonNull(wakeResult, "wakeResult");
      Objects.requireNonNull(suspendedHostWork, "suspendedHostWork");
      if (kind == EntryKind.VM_SEGMENT && (program.isEmpty() || snapshot.isEmpty())) {
        throw new IllegalArgumentException("VM entry requires program and snapshot values");
      }
      if (kind == EntryKind.RUNTIME_TRANSITION
          && (program.isPresent() || continuation.isEmpty())) {
        throw new IllegalArgumentException("runtime entry requires only a continuation");
      }
      if (kind == EntryKind.RUNTIME_TRANSITION && startingBackground) {
        throw new IllegalArgumentException("only VM entries can start background tasks");
      }
      if (!continuation.flatMap(MooRuntime.RuntimeContinuation::finalizationControl)
          .equals(finalizationControl)) {
        throw new IllegalArgumentException(
            "entry finalization control disagrees with its runtime continuation");
      }
    }

    static Entry runtime(
        long ticket, long taskId, MooRuntime.RuntimeContinuation continuation) {
      return new Entry(
          ticket,
          taskId,
          EntryKind.RUNTIME_TRANSITION,
          Optional.empty(),
          Optional.empty(),
          Long.MIN_VALUE,
          Optional.of(continuation),
          continuation.finalizationControl(),
          Optional.empty(),
          false,
          false, Optional.empty());
    }

    static Entry vm(
        long ticket,
        long taskId,
        BytecodeProgram program,
        VmSnapshot snapshot,
        long taskPlayer,
        Optional<MooRuntime.RuntimeContinuation> continuation,
        Optional<MooRuntime.FinalizationControl> finalizationControl,
        boolean startingBackground,
        Optional<Callable<BuiltinResult>> suspendedHostWork) {
      return new Entry(
          ticket,
          taskId,
          EntryKind.VM_SEGMENT,
          Optional.of(program),
          Optional.of(snapshot),
          taskPlayer,
          continuation,
          finalizationControl,
          Optional.empty(),
          startingBackground,
          false, suspendedHostWork);
    }

    Entry withWake(BuiltinResult completion) {
      return new Entry(
          ticket,
          taskId,
          kind,
          program,
          snapshot,
          taskPlayer,
          continuation,
          finalizationControl,
          Optional.of(completion),
          startingBackground,
          irrevocableAuthorized, suspendedHostWork);
    }

    Entry authorizeIrrevocable() {
      if (irrevocableAuthorized) {
        throw new IllegalStateException("segment is already irrevocable-authorized");
      }
      return new Entry(
          ticket,
          taskId,
          kind,
          program,
          snapshot,
          taskPlayer,
          continuation,
          finalizationControl,
          wakeResult,
          startingBackground,
          true, suspendedHostWork);
    }
  }

  private record Attempt(
      Entry entry,
      WorldTxn transaction,
      Optional<MooRuntime.AttemptContext> context,
      Optional<SegmentResult> result,
      Optional<Throwable> failure) {}

  private record Ingress(
      CompletableFuture<PublishedOutput> future, OptionalLong socketConnection,
      MooRuntime.Operation operation, List<String> output,
      Optional<MooRuntime.LoginTimeoutResult> loginTimeout) {
    Ingress append(List<String> lines) {
      List<String> combined = new ArrayList<>(output);
      combined.addAll(lines);
      return new Ingress(future, socketConnection, operation, List.copyOf(combined), loginTimeout);
    }

    Ingress withLoginTimeout(MooRuntime.LoginTimeoutResult result) {
      return new Ingress(future, socketConnection, operation, output, Optional.of(result));
    }
  }

  private record SegmentResult(
      Optional<List<String>> output,
      Optional<BytecodeProgram> program,
      Optional<VmSnapshot> snapshot,
      long taskPlayer,
      Optional<MooRuntime.RuntimeContinuation> continuation,
      Optional<MooRuntime.FinalizationControl> finalizationControl,
      Optional<Callable<BuiltinResult>> hostWork,
      boolean aborted,
      Optional<VmSnapshot> timeoutSnapshot,
      boolean needsIrrevocable,
      Optional<List<String>> inputOutput,
      Optional<MooRuntime.LoginTimeoutResult> loginTimeout) {
    SegmentResult {
      output = output.map(List::copyOf);
      Objects.requireNonNull(finalizationControl, "finalizationControl");
      Objects.requireNonNull(timeoutSnapshot, "timeoutSnapshot");
      Objects.requireNonNull(loginTimeout, "loginTimeout");
      boolean returned = output.isPresent();
      boolean boundary = program.isPresent() && snapshot.isPresent();
      int modes = (returned ? 1 : 0) + (boundary ? 1 : 0) + (needsIrrevocable ? 1 : 0);
      if (modes != 1 || program.isPresent() != snapshot.isPresent()) {
        throw new IllegalArgumentException(
            "segment result requires output, a VM boundary, or irrevocable rerun");
      }
      if (boundary
          && !continuation.flatMap(MooRuntime.RuntimeContinuation::finalizationControl)
              .equals(finalizationControl)) {
        throw new IllegalArgumentException(
            "segment finalization control disagrees with its runtime continuation");
      }
      if (timeoutSnapshot.isPresent() && !aborted) {
        throw new IllegalArgumentException("timeout snapshot requires an aborted segment");
      }
    }

    static SegmentResult returned(
        List<String> output,
        long taskPlayer,
        boolean aborted,
        Optional<VmSnapshot> timeoutSnapshot,
        Optional<MooRuntime.FinalizationControl> finalizationControl,
        Optional<MooRuntime.LoginTimeoutResult> loginTimeout) {
      return new SegmentResult(
          Optional.of(output),
          Optional.empty(),
          Optional.empty(),
          taskPlayer,
          Optional.empty(),
          finalizationControl,
          Optional.empty(),
          aborted,
          timeoutSnapshot,
          false,
          Optional.empty(),
          loginTimeout);
    }

    static SegmentResult boundary(
        BytecodeProgram program,
        VmSnapshot snapshot,
        long taskPlayer,
        Optional<MooRuntime.RuntimeContinuation> continuation,
        Optional<MooRuntime.FinalizationControl> finalizationControl,
        Optional<Callable<BuiltinResult>> hostWork,
        Optional<List<String>> inputOutput) {
      return new SegmentResult(
          Optional.empty(),
          Optional.of(program),
          Optional.of(snapshot),
          taskPlayer,
          continuation,
          finalizationControl,
          hostWork,
          false,
          Optional.empty(),
          false,
          inputOutput,
          Optional.empty());
    }

    static SegmentResult irrevocable(
        Optional<MooRuntime.FinalizationControl> finalizationControl) {
      return new SegmentResult(
          Optional.empty(),
          Optional.empty(),
          Optional.empty(),
          Long.MIN_VALUE,
          Optional.empty(),
          finalizationControl,
          Optional.empty(),
          false,
          Optional.empty(),
          true,
          Optional.empty(),
          Optional.empty());
    }
  }

  private record PublishedOutput(
      List<String> lines, Optional<MooRuntime.LoginTimeoutResult> loginTimeout) {
    PublishedOutput {
      lines = List.copyOf(lines);
      Objects.requireNonNull(loginTimeout, "loginTimeout");
    }
  }
}
