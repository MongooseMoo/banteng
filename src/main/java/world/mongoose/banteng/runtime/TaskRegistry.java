package world.mongoose.banteng.runtime;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.builtin.BuiltinCall;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.builtin.family.ConnectionBuiltins;
import world.mongoose.banteng.builtin.family.HostBuiltins;
import world.mongoose.banteng.bytecode.BytecodeProgram;
import world.mongoose.banteng.persistence.DurableTaskCodec;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.vm.VmSnapshot;
import world.mongoose.banteng.vm.VmState;
import world.mongoose.banteng.world.DurableTask;
import world.mongoose.banteng.world.WorldTxn;

/**
 * Every task that is not running, and the order in which they run: ToastStunt's task queues
 * (tasks.cc).
 *
 * <p>A forked or suspended task waits on one list ordered by start time. When it is due it joins
 * the ready list of its programmer's queue. A queue also holds the input lines of one connection
 * and the task reading them. Queues take turns, one task at a time, the least used first.
 */
public final class TaskRegistry {
  private static final long BACKGROUND_TICKS = 30_000;
  private static final long MAX_BACKGROUND_THREADS = 20;
  /** Toast options.h EXEC_MAX_PROCESSES: the size of exec.cc's process table. */
  private static final int MAX_PROCESSES = 256;
  private static final long NO_USAGE = -1;
  private static final long NOTHING = -1;
  private static final String OUT_OF_BAND_PREFIX = "#$#";
  private static final String QUOTE_PREFIX = "#$\"";

  /** Toast's tasks.cc INPUT_HIWAT and INPUT_LOWAT. */
  private static final long INPUT_HIGH_WATER = ConnectionBuiltins.MAX_QUEUED_INPUT;
  private static final long INPUT_LOW_WATER = INPUT_HIGH_WATER / 2;

  /** Tasks waiting for their start time, earliest first and first come first served within one. */
  @GuardedBy("this") private final TreeMap<WaitKey, Task> waiting = new TreeMap<>();
  /** Every task here, in whichever place it waits. */
  @GuardedBy("this") private final Map<Long, Task> tasks = new LinkedHashMap<>();
  /** What {@link #collectibles} last answered, until a task is added, removed or given a value. */
  @GuardedBy("this") private @Nullable List<MooValue> collectibles;
  /** Tasks waiting for host work, in the order they began to. */
  @GuardedBy("this") private final Map<Long, Task> external = new LinkedHashMap<>();
  @GuardedBy("this") private final ArrayList<TaskQueue> active = new ArrayList<>();
  @GuardedBy("this") private final ArrayList<TaskQueue> idle = new ArrayList<>();
  @GuardedBy("this") private final Map<Long, TaskQueue> byPlayer = new HashMap<>();
  @GuardedBy("this") private final Map<Long, TaskQueue> byConnection = new HashMap<>();
  @GuardedBy("this") private @Nullable TaskQueue running;
  @GuardedBy("this") private long runningSince;
  @GuardedBy("this") private long nextHostHandle = 1;

  /**
   * The background thread each task's work runs on. Killing the task does not end the thread, which
   * keeps its number and counts against the limit until it does (background.cc).
   */
  @GuardedBy("this") private final LinkedHashMap<Long, Long> threads = new LinkedHashMap<>();

  /** The tasks with a place in exec.cc's process table, killed ones included. */
  @GuardedBy("this") private final Set<Long> processes = new HashSet<>();
  @GuardedBy("this") private long nextSequence;
  @GuardedBy("this") private boolean held;

  /** A start time as Toast's struct timeval, whose seconds wrap (tasks.cc double_to_start_tv). */
  record Start(long seconds, int micros) implements Comparable<Start> {
    static final Start READY_NOW = new Start(0, 0);
    static final Start NEVER = new Start(Long.MAX_VALUE, 0);

    static Start now() {
      Instant now = Instant.now();
      return new Start(now.getEpochSecond(), now.getNano() / 1_000);
    }

    /** A delay too long for a 64-bit count of seconds becomes the smallest count, as C casts it. */
    static Start after(double delaySeconds) {
      Start now = now();
      double whole = Math.floor(delaySeconds);
      if (!(whole >= -0x1p63 && whole < 0x1p63)) {
        return new Start(now.seconds + Long.MIN_VALUE, 0);
      }
      int micros = now.micros + (int) (1_000_000.0 * (delaySeconds - whole));
      long carry = micros >= 1_000_000 ? 1 : 0;
      return new Start(now.seconds + (long) whole + carry, micros - (int) carry * 1_000_000);
    }

    /** Toast's ROUND, used wherever a start time is shown or saved. */
    long rounded() {
      return seconds + (micros > 500_000 ? 1 : 0);
    }

    @Override
    public int compareTo(Start other) {
      int order = Long.compare(seconds, other.seconds);
      return order != 0 ? order : Integer.compare(micros, other.micros);
    }
  }

  private record WaitKey(Start start, long sequence) implements Comparable<WaitKey> {
    @Override
    public int compareTo(WaitKey other) {
      int order = start.compareTo(other.start);
      return order != 0 ? order : Long.compare(sequence, other.sequence);
    }
  }

  /** What is needed to run a stopped task again. */
  record Work(
      long taskId,
      BytecodeProgram program,
      VmSnapshot snapshot,
      long taskPlayer,
      Optional<MooRuntime.RuntimeContinuation> continuation,
      Optional<MooRuntime.FinalizationControl> finalizationControl,
      boolean startingBackground) {
    Work {
      Objects.requireNonNull(continuation, "continuation");
      Objects.requireNonNull(finalizationControl, "finalizationControl");
      if (!continuation.flatMap(MooRuntime.RuntimeContinuation::finalizationControl)
          .equals(finalizationControl)) {
        throw new IllegalArgumentException(
            "suspended finalization control disagrees with its runtime continuation");
      }
    }
  }

  private enum Place { WAITING, READY, READING, EXTERNAL }

  /** One task that is not running. */
  static final class Task {
    private final Work work;
    private final boolean forked;
    private final long programmer;
    private Place place = Place.WAITING;
    private WaitKey key = new WaitKey(Start.READY_NOW, 0);
    private Optional<BuiltinResult> wake;
    /** The task's state, with the value it will wake with once it has one that may hold objects. */
    private VmSnapshot roots;
    private @Nullable Set<MooValue> collectibles;
    private Optional<DurableTask> saved;
    private @Nullable TaskQueue queue;
    private @Nullable HttpRead http;
    private String status = "";

    private Task(Work work, boolean forked, Optional<BuiltinResult> wake, Optional<DurableTask> saved) {
      this.work = work;
      this.forked = forked;
      this.wake = wake;
      this.saved = saved;
      programmer = forked
          ? work.snapshot().initialProgrammer()
          : work.snapshot().frames().getFirst().programmer();
      roots = work.snapshot();
      wake.ifPresent(this::wakeWith);
    }

    private void wakeWith(BuiltinResult result) {
      wake = Optional.of(result);
      roots = work.snapshot();
      if (result instanceof BuiltinResult.Value woken
          && (woken.value() instanceof ListValue || woken.value() instanceof MapValue
              || woken.value() instanceof MooValue.AnonymousObjectValue
              || woken.value() instanceof MooValue.WaifValue)) {
        VmState state = VmState.restore(roots);
        state.resume(woken.value());
        roots = state.snapshot();
      }
      collectibles = null;
    }

    private Set<MooValue> collectibles() {
      Set<MooValue> known = collectibles;
      if (known == null) {
        known = roots.collectibles();
        collectibles = known;
      }
      return known;
    }

    Work work() {
      return work;
    }
  }

  enum InputKind { IN_BAND, OUT_OF_BAND, QUOTED, BINARY }

  /** One line waiting on a queue. {@code dropped} runs if no task of its own will run it. */
  static final class Input {
    private final long taskId;
    private final long ticket;
    private final String text;
    private final InputKind kind;
    private final Runnable dropped;

    Input(long taskId, long ticket, String text, InputKind kind, Runnable dropped) {
      this.taskId = taskId;
      this.ticket = ticket;
      this.text = Objects.requireNonNull(text, "text");
      this.kind = Objects.requireNonNull(kind, "kind");
      this.dropped = Objects.requireNonNull(dropped, "dropped");
    }

    long taskId() {
      return taskId;
    }

    long ticket() {
      return ticket;
    }
  }

  /** Toast decides what a line is when it is queued (tasks.cc enqueue_input_task). */
  static InputKind inputKind(String line, boolean binary) {
    return binary ? InputKind.BINARY
        : line.startsWith(QUOTE_PREFIX) ? InputKind.QUOTED
        : line.startsWith(OUT_OF_BAND_PREFIX) ? InputKind.OUT_OF_BAND : InputKind.IN_BAND;
  }

  /** One player's or connection's queue: Toast's tqueue. */
  static final class TaskQueue {
    private long player;
    private long handler;
    private boolean connected;
    private long connectionId;
    private MooRuntime.@Nullable ConnectionState closed;
    private final ArrayDeque<Input> input = new ArrayDeque<>();
    private final LinkedHashMap<Long, Task> ready = new LinkedHashMap<>();
    private @Nullable Task reading;
    private long inputLength;
    private boolean inputSuspended;
    private long usage = NO_USAGE;
    private long background;
    private long lastInputTaskId;
    private boolean holdInput;
    private boolean disableOutOfBand;
    private String flushCommand = ".flush";

    private TaskQueue(long player) {
      this.player = player;
      connectionId = player;
    }

    private boolean outOfInput() {
      return !connected && input.isEmpty();
    }

    private String usedText(Input line) {
      return line.kind == InputKind.QUOTED && !disableOutOfBand
          ? line.text.substring(QUOTE_PREFIX.length()) : line.text;
    }

    private boolean isOutOfBand(Input line) {
      return line.kind == InputKind.OUT_OF_BAND && !disableOutOfBand;
    }

    long player() {
      return player;
    }

    long handler() {
      return handler;
    }

    long connectionId() {
      return connectionId;
    }

    /** What the connection was like when it closed, for the lines it left. */
    MooRuntime.@Nullable ConnectionState closedConnection() {
      return closed;
    }
  }

  /** The next thing to run. */
  sealed interface Next {
    long taskId();

    record Line(TaskQueue queue, Input input, String text, boolean outOfBand) implements Next {
      @Override
      public long taskId() {
        return input.taskId;
      }
    }

    record Background(Task task, Optional<BuiltinResult> wake) implements Next {
      @Override
      public long taskId() {
        return task.work.taskId();
      }
    }
  }

  // ---- Choosing what runs (tasks.cc run_ready_tasks) ----

  /** Keeps waiting tasks waiting until {@link #release}, while a restored server starts. */
  synchronized void hold() {
    held = true;
  }

  synchronized void release() {
    held = false;
  }

  @GuardedBy("this")
  private void admitDue() {
    if (held || waiting.isEmpty()) {
      return;
    }
    Start now = Start.now();
    while (!waiting.isEmpty() && waiting.firstKey().start().compareTo(now) <= 0) {
      makeReady(waiting.pollFirstEntry().getValue());
    }
  }

  @GuardedBy("this")
  private void makeReady(Task task) {
    TaskQueue queue = queueFor(task.programmer);
    ensureUsage(queue);
    task.place = Place.READY;
    task.queue = queue;
    queue.ready.put(task.work.taskId(), task);
  }

  /** Takes the next task to run off its queue. {@link #finishTurn} must follow its run. */
  synchronized Optional<Next> take() {
    admitDue();
    while (!active.isEmpty()) {
      TaskQueue queue = active.getFirst();
      if (queue.reading != null && queue.outOfInput()) {
        HttpRead http = queue.reading.http;
        return start(queue, stopReading(queue,
            http == null ? BuiltinResult.error(ErrorValue.E_INVARG) : http.disconnected()));
      }
      Input line = dequeue(queue, queue.holdInput && queue.reading == null
          ? InputFilter.OUT_OF_BAND : InputFilter.ANY);
      if (line != null) {
        if (queue.isOutOfBand(line)) {
          return start(queue, new Next.Line(queue, line, line.text, true));
        }
        String text = queue.usedText(line);
        Task reader = queue.reading;
        if (reader == null) {
          queue.lastInputTaskId = line.taskId;
          return start(queue, new Next.Line(queue, line, text, false));
        }
        line.dropped.run();
        if (reader.http == null) {
          return start(queue, stopReading(queue, BuiltinResult.value(StringValue.of(text))));
        }
        Optional<MooValue> parsed = reader.http.feed(StringValue.of(text));
        if (parsed.isPresent()) {
          return start(queue, stopReading(queue, BuiltinResult.value(parsed.orElseThrow())));
        }
        // The parser took the line and wants more; that was this queue's turn.
        active.remove(queue);
        activate(queue);
        admitDue();
        continue;
      }
      if (!queue.ready.isEmpty()) {
        Task task = queue.ready.pollFirstEntry().getValue();
        queue.background--;
        tasks.remove(task.work.taskId());
        collectibles = null;
        return start(queue, new Next.Background(task, task.wake));
      }
      active.removeFirst();
      queue.usage = NO_USAGE;
      idle.addFirst(queue);
    }
    freeUnused();
    return Optional.empty();
  }

  @GuardedBy("this")
  private Optional<Next> start(TaskQueue queue, Next next) {
    running = queue;
    runningSince = Instant.now().getEpochSecond();
    return Optional.of(next);
  }

  /** Counts the time the last taken task used against its queue and sends the queue to the back. */
  synchronized void finishTurn() {
    TaskQueue queue = running;
    running = null;
    if (queue == null) {
      return;
    }
    active.remove(queue);
    queue.usage += Math.max(0, Instant.now().getEpochSecond() - runningSince);
    activate(queue);
    freeUnused();
  }

  @GuardedBy("this")
  private void freeUnused() {
    Iterator<TaskQueue> queues = idle.iterator();
    while (queues.hasNext()) {
      TaskQueue queue = queues.next();
      if (!queue.connected && queue.input.isEmpty() && queue.background == 0
          && queue.reading == null) {
        queues.remove();
        byPlayer.remove(queue.player, queue);
        byConnection.remove(queue.connectionId, queue);
      }
    }
  }

  /**
   * Guesses what will run soon, for running it early on a spare thread. {@link #take} decides.
   * Lines for a login or a reader are left out: only the task whose turn it is may handle those.
   */
  synchronized List<Next> peek(int limit) {
    List<Iterator<Next>> queues = new ArrayList<>();
    for (TaskQueue queue : active) {
      List<Next> coming = new ArrayList<>();
      if (queue.reading == null && queue.player >= 0) {
        for (Input line : queue.input) {
          if (coming.size() == limit) {
            break;
          }
          boolean outOfBand = queue.isOutOfBand(line);
          if (!queue.holdInput || outOfBand) {
            coming.add(new Next.Line(
                queue, line, outOfBand ? line.text : queue.usedText(line), outOfBand));
          }
        }
      }
      for (Task task : queue.ready.values()) {
        if (coming.size() == limit) {
          break;
        }
        coming.add(new Next.Background(task, task.wake));
      }
      queues.add(coming.iterator());
    }
    List<Next> result = new ArrayList<>();
    boolean more = true;
    while (more && result.size() < limit) {
      more = false;
      for (Iterator<Next> coming : queues) {
        if (coming.hasNext() && result.size() < limit) {
          result.add(coming.next());
          more = true;
        }
      }
    }
    return result;
  }

  /** When the next waiting task is due, if one ever is. */
  synchronized Optional<Start> nextStart() {
    return held || waiting.isEmpty() || waiting.firstKey().start().equals(Start.NEVER)
        ? Optional.empty() : Optional.of(waiting.firstKey().start());
  }

  // ---- Queues ----

  @GuardedBy("this")
  private TaskQueue queueFor(long player) {
    return byPlayer.computeIfAbsent(player, created -> {
      TaskQueue queue = new TaskQueue(created);
      idle.addFirst(queue);
      return queue;
    });
  }

  @GuardedBy("this")
  private void activate(TaskQueue queue) {
    int index = 0;
    while (index < active.size() && active.get(index).usage <= queue.usage) {
      index++;
    }
    active.add(index, queue);
  }

  @GuardedBy("this")
  private void ensureUsage(TaskQueue queue) {
    if (queue.usage == NO_USAGE) {
      queue.usage = active.isEmpty() ? 0 : active.getFirst().usage;
      idle.remove(queue);
      activate(queue);
    }
  }

  /** Gives a new connection its queue (tasks.cc new_task_queue). */
  synchronized void connect(long connectionId, long handler, String flushCommand, long taskId) {
    TaskQueue queue = queueFor(connectionId);
    queue.connected = true;
    queue.connectionId = connectionId;
    queue.handler = handler;
    queue.flushCommand = flushCommand;
    queue.lastInputTaskId = taskId;
    byConnection.put(connectionId, queue);
    ensureUsage(queue);
  }

  /** Keeps what a connection was like, for the hook that runs before its queue closes. */
  synchronized void startDisconnect(long connectionId, MooRuntime.ConnectionState state) {
    TaskQueue queue = byConnection.get(connectionId);
    if (queue != null) {
      queue.closed = state;
    }
  }

  /** Closes a connection. Its lines stay, and so does its reader, to be told (free_task_queue). */
  synchronized void disconnect(long connectionId, MooRuntime.@Nullable ConnectionState state) {
    TaskQueue queue = byConnection.get(connectionId);
    if (queue == null || !queue.connected) {
      return;
    }
    queue.connected = false;
    if (state != null) {
      queue.closed = state;
    }
    if (queue.reading != null) {
      ensureUsage(queue);
    }
    notifyAll();
  }

  /** Keeps what a line changed on a connection that has closed. */
  synchronized void updateClosed(TaskQueue queue, MooRuntime.ConnectionState state) {
    if (!queue.connected) {
      queue.closed = state;
    }
  }

  /** Moves a connection's queue to another player (tasks.cc do_login_task, bf_switch_player). */
  synchronized void switchPlayer(long connectionId, long player) {
    TaskQueue queue = byConnection.get(connectionId);
    if (queue == null || queue.player == player) {
      return;
    }
    TaskQueue previous = byPlayer.get(player);
    byPlayer.remove(queue.player, queue);
    long oldPlayer = queue.player;
    queue.player = player;
    byPlayer.put(player, queue);
    if (queue.background > 0) {
      moveBackground(queue, queueFor(oldPlayer));
    }
    if (previous != null) {
      drop(previous);
      moveBackground(previous, queue);
      previous.player = NOTHING;
    }
  }

  @GuardedBy("this")
  private void moveBackground(TaskQueue from, TaskQueue to) {
    to.background = from.background;
    from.background = 0;
    if (!from.ready.isEmpty()) {
      ensureUsage(to);
    }
    from.ready.forEach((taskId, task) -> {
      task.queue = to;
      to.ready.put(taskId, task);
    });
    from.ready.clear();
  }

  // ---- Input ----

  private enum InputFilter { ANY, OUT_OF_BAND, IN_BAND }

  @GuardedBy("this")
  private @Nullable Input dequeue(TaskQueue queue, InputFilter wanted) {
    if (queue.disableOutOfBand) {
      if (wanted == InputFilter.OUT_OF_BAND) {
        return null;
      }
      wanted = InputFilter.ANY;
    }
    Iterator<Input> lines = queue.input.iterator();
    while (lines.hasNext()) {
      Input line = lines.next();
      if (wanted == InputFilter.ANY
          || (wanted == InputFilter.OUT_OF_BAND) == (line.kind == InputKind.OUT_OF_BAND)) {
        lines.remove();
        queue.inputLength -= line.text.length();
        if (queue.inputSuspended && queue.inputLength < INPUT_LOW_WATER) {
          queue.inputSuspended = false;
          notifyAll();
        }
        return line;
      }
    }
    return null;
  }

  /** The queue of an open connection. */
  synchronized Optional<TaskQueue> connectionQueue(long connectionId) {
    TaskQueue queue = byConnection.get(connectionId);
    return queue != null && queue.connected ? Optional.of(queue) : Optional.empty();
  }

  /** What became of a line from a connection. */
  sealed interface Submitted {
    record Unconnected() implements Submitted {}

    /** The line was the flush command; this is what the player is told. */
    record Flushed(List<String> report) implements Submitted {}

    /** A line that is not runnable waits for hold-input to end or a read(). */
    record Queued(TaskQueue queue, boolean runnable) implements Submitted {}
  }

  /** Queues a connection's line, or obeys it if it is the flush command (tasks.cc new_input_task). */
  synchronized Submitted submit(long connectionId, String line, Supplier<Input> input) {
    TaskQueue queue = connectionQueue(connectionId).orElse(null);
    if (queue == null) {
      return new Submitted.Unconnected();
    }
    if (isFlushCommand(queue, line)) {
      return new Submitted.Flushed(flushInput(queue));
    }
    return new Submitted.Queued(queue, enqueueInput(queue, input.get(), false));
  }

  /**
   * Queues a line (tasks.cc enqueue_input_task). Returns false if it must wait for hold-input to
   * end or a read().
   */
  synchronized boolean enqueueInput(TaskQueue queue, Input line, boolean atFront) {
    if (atFront) {
      queue.input.addFirst(line);
    } else {
      queue.input.addLast(line);
    }
    queue.inputLength += line.text.length();
    boolean runnable = !queue.holdInput || queue.reading != null || queue.isOutOfBand(line);
    if (runnable) {
      ensureUsage(queue);
    }
    if (queue.connected && queue.inputLength > INPUT_HIGH_WATER) {
      queue.inputSuspended = true;
    }
    return runnable;
  }

  /** force_input(): a player without a queue gets one. */
  synchronized void forceInput(long player, Input line, boolean atFront) {
    enqueueInput(queueFor(player), line, atFront);
  }

  /** Waits while a connection has too much input queued (server.cc server_suspend_input). */
  synchronized void awaitInputRoom(TaskQueue queue) {
    boolean interrupted = false;
    while (queue.connected && queue.inputSuspended && !interrupted) {
      try {
        wait();
      } catch (InterruptedException stopped) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  synchronized boolean isFlushCommand(TaskQueue queue, String line) {
    return !queue.flushCommand.isEmpty() && queue.flushCommand.equalsIgnoreCase(line);
  }

  /** Discards a queue's lines and returns what Toast's flush_input tells the player. */
  synchronized List<String> flushInput(TaskQueue queue) {
    if (queue.input.isEmpty()) {
      return List.of(">> No pending input to flush...");
    }
    List<String> report = new ArrayList<>();
    report.add(">> Flushing the following pending input:");
    queue.input.forEach(line -> report.add(">>     " + queue.usedText(line)));
    report.add(">> (Done flushing)");
    drop(queue);
    return report;
  }

  synchronized Optional<List<String>> flushInput(long player) {
    return Optional.ofNullable(byPlayer.get(player)).map(this::flushInput);
  }

  @GuardedBy("this")
  private void drop(TaskQueue queue) {
    for (Input line = dequeue(queue, InputFilter.ANY); line != null;
        line = dequeue(queue, InputFilter.ANY)) {
      line.dropped.run();
    }
  }

  /** read(player, 1) (tasks.cc read_input_now). */
  synchronized BuiltinResult readNow(long player) {
    TaskQueue queue = byPlayer.get(player);
    if (queue == null || queue.outOfInput()) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    Input line = dequeue(queue, InputFilter.IN_BAND);
    if (line == null) {
      return BuiltinResult.value(new IntegerValue(0));
    }
    line.dropped.run();
    return BuiltinResult.value(StringValue.of(queue.usedText(line)));
  }

  /** Whether a task may stop to read this player's input (tasks.cc make_reading_task). */
  synchronized boolean canRead(long player) {
    TaskQueue queue = byPlayer.get(player);
    return queue != null && queue.reading == null && !queue.outOfInput();
  }

  synchronized void startReading(long player, Work work, Optional<HttpRead> http) {
    Task task = new Task(work, false, Optional.empty(), Optional.empty());
    TaskQueue queue = queueFor(player);
    if (queue.reading != null) {
      throw new IllegalStateException("queue #" + player + " already has a reading task");
    }
    task.place = Place.READING;
    task.queue = queue;
    task.http = http.orElse(null);
    queue.reading = task;
    tasks.put(work.taskId(), task);
    collectibles = null;
    if (!queue.input.isEmpty() || !queue.connected) {
      ensureUsage(queue);
    }
  }

  @GuardedBy("this")
  private Next stopReading(TaskQueue queue, BuiltinResult value) {
    Task reader = Objects.requireNonNull(queue.reading);
    queue.reading = null;
    tasks.remove(reader.work.taskId());
    collectibles = null;
    return new Next.Background(reader, Optional.of(value));
  }

  /** The player whose latest line started this task, for read() without arguments. */
  synchronized OptionalLong lastInputPlayer(long taskId) {
    TaskQueue queue = queueOfInputTask(taskId);
    return queue == null ? OptionalLong.empty() : OptionalLong.of(queue.player);
  }

  @GuardedBy("this")
  private @Nullable TaskQueue queueOfInputTask(long taskId) {
    for (Collection<TaskQueue> queues : List.of(active, idle)) {
      for (TaskQueue queue : queues) {
        if (queue.lastInputTaskId == taskId) {
          return queue;
        }
      }
    }
    return null;
  }

  synchronized void clearLastInputTask(long taskId) {
    TaskQueue queue = queueOfInputTask(taskId);
    if (queue != null) {
      queue.lastInputTaskId = 0;
    }
  }

  // ---- Connection options kept by the queue ----

  synchronized void setHoldInput(long player, boolean holdInput) {
    TaskQueue queue = queueFor(player);
    queue.holdInput = holdInput;
    if (!holdInput && !queue.input.isEmpty()) {
      ensureUsage(queue);
    }
  }

  synchronized void setDisableOutOfBand(long player, boolean disable) {
    TaskQueue queue = queueFor(player);
    queue.disableOutOfBand = disable;
    if (!disable && queue.input.stream().anyMatch(queue::isOutOfBand)) {
      ensureUsage(queue);
    }
  }

  synchronized void setFlushCommand(long player, String command) {
    queueFor(player).flushCommand = command;
  }

  synchronized boolean holdInput(long player) {
    TaskQueue queue = byPlayer.get(player);
    return queue != null && queue.holdInput;
  }

  synchronized boolean disableOutOfBand(long player) {
    TaskQueue queue = byPlayer.get(player);
    return queue != null && queue.disableOutOfBand;
  }

  synchronized String flushCommand(long player) {
    TaskQueue queue = byPlayer.get(player);
    return queue == null ? "" : queue.flushCommand;
  }

  // ---- Forked, suspended and external tasks ----

  /** Whether this programmer may queue no more tasks (tasks.cc check_user_task_limit). */
  synchronized boolean atTaskLimit(WorldTxn world, long programmer) {
    long limit =
        world.readObjectProperty(programmer, "queued_task_limit").orElse(null)
            instanceof IntegerValue own ? own.value() : -1;
    if (limit < 0
        && world.readObjectProperty(0, "server_options").orElse(null) instanceof ObjectValue options
        && world.readObjectProperty(options.value(), "queued_task_limit").orElse(null)
            instanceof IntegerValue shared) {
      limit = shared.value();
    }
    return limit >= 0 && backgroundTaskCount(programmer) >= limit;
  }

  synchronized long backgroundTaskCount(long player) {
    TaskQueue queue = byPlayer.get(player);
    return queue == null ? 0 : queue.background;
  }

  /** A new background task and when it starts. */
  record Forked(Work work, Start start) {}

  /** Forks a task unless its programmer may queue no more. */
  synchronized boolean forkWithinLimit(WorldTxn world, long programmer, Supplier<Forked> task) {
    if (atTaskLimit(world, programmer)) {
      return false;
    }
    Forked forked = task.get();
    fork(forked.work(), forked.start());
    return true;
  }

  synchronized void fork(Work work, Start start) {
    enqueueWaiting(new Task(work, true, Optional.empty(), Optional.empty()), start);
  }

  synchronized void suspend(Work work, Start start) {
    enqueueWaiting(new Task(work, false,
        Optional.of(BuiltinResult.value(new IntegerValue(0))), Optional.empty()), start);
  }

  synchronized void restore(
      Work work, Start start, Optional<BuiltinResult> wake, DurableTask saved) {
    enqueueWaiting(new Task(work, wake.isEmpty(), wake, Optional.of(saved)), start);
  }

  @GuardedBy("this")
  private void enqueueWaiting(Task task, Start start) {
    if (tasks.putIfAbsent(task.work.taskId(), task) != null) {
      throw new IllegalStateException("duplicate live task " + task.work.taskId());
    }
    collectibles = null;
    queueFor(task.programmer).background++;
    task.place = Place.WAITING;
    task.key = new WaitKey(start, nextSequence++);
    waiting.put(task.key, task);
  }

  /**
   * Parks a task on host work. Without a {@code status} it is on the background thread pool and
   * is listed as "waiting on thread N"; exec() gives its command (exec.cc).
   */
  synchronized void startExternal(
      Work work, Optional<String> status) {
    Task task = new Task(work, false, Optional.empty(), Optional.empty());
    if (tasks.putIfAbsent(work.taskId(), task) != null) {
      throw new IllegalStateException("duplicate host work " + work.taskId());
    }
    collectibles = null;
    task.place = Place.EXTERNAL;
    if (status.isPresent()) {
      processes.add(work.taskId());
    }
    task.status = status.orElseGet(() -> {
      long handle = nextHostHandle++;
      threads.put(work.taskId(), handle);
      return "waiting on thread " + handle;
    });
    external.put(work.taskId(), task);
  }

  @GuardedBy("this")
  private void removeExternal(Task task) {
    external.remove(task.work.taskId());
    tasks.remove(task.work.taskId());
    collectibles = null;
  }

  /** Whether no more threads may start (background.cc can_create_thread). */
  synchronized boolean atThreadLimit(WorldTxn world) {
    long limit = HostBuiltins.serverIntegerOption(
        world, "max_background_threads", MAX_BACKGROUND_THREADS);
    return limit >= 0 && threads.size() >= limit;
  }

  /** Whether no more programs may start (exec.cc exec_waiter_suspender). */
  synchronized boolean atProcessLimit() {
    return processes.size() >= MAX_PROCESSES;
  }

  /** Ends a task's host work, unless the task was killed (tasks.cc resume_task). */
  synchronized boolean finishExternal(long taskId, Optional<BuiltinResult> value) {
    if (processes.remove(taskId)) {
      // Any program's end also frees the places of killed tasks (exec.cc deal_with_child_exit).
      processes.retainAll(external.keySet());
    }
    if (threads.remove(taskId) != null && threads.isEmpty()) {
      nextHostHandle = 1;
    }
    Task task = external.get(taskId);
    if (task == null) {
      return false;
    }
    removeExternal(task);
    value.ifPresent(wake -> {
      ensureUsage(queueFor(task.programmer));
      enqueueWaiting(new Task(task.work, false, Optional.of(wake), Optional.empty()),
          Start.READY_NOW);
    });
    return true;
  }

  // ---- Builtins ----

  private static long owner(Task task) {
    return task.place == Place.READING
        ? Objects.requireNonNull(task.queue).player : task.programmer;
  }

  /**
   * The task kill_task(), resume() and task_stack() are given. Toast keeps its number in an int
   * (tasks.cc bf_kill_task, do_resume and bf_task_stack), so only the low 32 bits count.
   */
  static long taskNumber(BuiltinCall call) {
    return (int) ((IntegerValue) call.arguments().getFirst()).value();
  }

  BuiltinResult killTask(BuiltinCall call) {
    long taskId = taskNumber(call);
    if (taskId == call.taskId()) {
      return new BuiltinResult.KillAbort();
    }
    boolean wizard = call.world().isWizard(call.programmer());
    synchronized (this) {
      Task task = tasks.get(taskId);
      if (task == null) {
        return BuiltinResult.error(ErrorValue.E_INVARG);
      }
      if (!wizard && owner(task) != call.programmer()) {
        return BuiltinResult.error(ErrorValue.E_PERM);
      }
      switch (task.place) {
        case WAITING -> {
          waiting.remove(task.key);
          queueFor(task.programmer).background--;
        }
        case READY -> {
          TaskQueue queue = Objects.requireNonNull(task.queue);
          queue.ready.remove(taskId);
          queue.background--;
        }
        case READING -> Objects.requireNonNull(task.queue).reading = null;
        // The thread or child process runs on, and its result is dropped (background.cc, exec.cc).
        case EXTERNAL -> removeExternal(task);
      }
      tasks.remove(taskId);
      collectibles = null;
    }
    return BuiltinResult.value(new IntegerValue(0));
  }

  /** resume() (tasks.cc do_resume): a waiting task is ready at once; a ready one gets the value. */
  synchronized BuiltinResult resumeTask(BuiltinCall call) {
    Task task = tasks.get(taskNumber(call));
    if (task == null || task.forked
        || (task.place != Place.WAITING && task.place != Place.READY)) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    if (!call.world().isWizard(call.programmer()) && task.programmer != call.programmer()) {
      return BuiltinResult.error(ErrorValue.E_PERM);
    }
    MooValue value =
        call.arguments().size() == 2 ? call.arguments().get(1) : new IntegerValue(0);
    collectibles = null;
    task.wakeWith(value instanceof ErrorValue error
        ? BuiltinResult.error(error) : BuiltinResult.value(value));
    task.saved = Optional.empty();
    if (task.place == Place.WAITING) {
      waiting.remove(task.key);
      task.key = new WaitKey(Start.now(), task.key.sequence());
      makeReady(task);
    }
    return BuiltinResult.value(new IntegerValue(0));
  }

  @GuardedBy("this")
  private List<Task> inListingOrder() {
    List<Task> listed = new ArrayList<>();
    for (TaskQueue queue : idle) {
      if (queue.reading != null) {
        listed.add(queue.reading);
      }
    }
    for (TaskQueue queue : active) {
      if (queue.reading != null) {
        listed.add(queue.reading);
      }
      listed.addAll(queue.ready.values());
    }
    listed.addAll(waiting.values());
    listed.addAll(externalTasks());
    return listed;
  }

  /** Tasks on background threads, the newest first, and then those in exec(). */
  @GuardedBy("this")
  private List<Task> externalTasks() {
    List<Task> listed = new ArrayList<>();
    for (long taskId : threads.sequencedKeySet().reversed()) {
      Task task = external.get(taskId);
      if (task != null) {
        listed.add(task);
      }
    }
    external.forEach((taskId, task) -> {
      if (!threads.containsKey(taskId)) {
        listed.add(task);
      }
    });
    return listed;
  }

  synchronized BuiltinResult queuedTasks(BuiltinCall call) {
    boolean includeVariables =
        call.arguments().size() == 1 && call.arguments().getFirst().isTruthy();
    boolean returnCount =
        call.arguments().size() == 2 && call.arguments().get(1).isTruthy();
    boolean wizard = call.world().isWizard(call.programmer());
    List<Task> visible = inListingOrder().stream()
        .filter(task -> wizard || owner(task) == call.programmer()).toList();
    return BuiltinResult.value(returnCount
        ? new IntegerValue(visible.size())
        : new ListValue(visible.stream()
            .map(task -> row(task, includeVariables, call.world(), call.programmer()))
            .toList()));
  }

  private static ListValue row(
      Task task, boolean includeVariables, WorldTxn world, long viewer) {
    VmSnapshot snapshot = task.work.snapshot();
    MooValue start = switch (task.place) {
      case WAITING, READY -> new IntegerValue(task.key.start().rounded());
      case READING -> new IntegerValue(-1);
      case EXTERNAL -> StringValue.of(task.status);
    };
    MooValue location;
    String verb;
    long line;
    MooValue receiver;
    long bytes;
    Map<String, MooValue> variables;
    if (task.forked) {
      variables = snapshot.initialLocals();
      location = snapshot.initialVerbLocation();
      verb = snapshot.initialFullVerbName();
      // Toast lists a fork from a database at line 1: its program is new (program.cc new_program).
      line = task.saved.isPresent() || task.work.program().instructions().isEmpty() ? 1
          : task.work.program().sourceLine(0);
      receiver = variables.getOrDefault("this", location);
      bytes = 0;
    } else {
      VmSnapshot.Frame frame = snapshot.frames().getFirst();
      variables = frame.locals();
      location = frame.verbLocation();
      verb = frame.fullVerbName();
      line = frame.program().sourceLine(Math.subtractExact(frame.instructionPointer(), 1));
      receiver = frame.receiver();
      bytes = snapshot.byteSize();
    }
    List<MooValue> fields = new ArrayList<>(11);
    fields.add(new IntegerValue(task.work.taskId()));
    fields.add(start);
    fields.add(new IntegerValue(0));
    fields.add(new IntegerValue(BACKGROUND_TICKS));
    fields.add(new ObjectValue(owner(task)));
    fields.add(anonymizeTaskReference(location, world, viewer));
    fields.add(StringValue.of(verb));
    fields.add(new IntegerValue(line));
    fields.add(anonymizeTaskReference(receiver, world, viewer));
    fields.add(new IntegerValue(bytes));
    if (includeVariables && task.place != Place.EXTERNAL) {
      Map<MooValue, MooValue> shown = new LinkedHashMap<>();
      variables.forEach((name, value) -> shown.put(StringValue.of(name), value));
      fields.add(new MapValue(shown));
    }
    return new ListValue(fields);
  }

  BuiltinResult taskStack(BuiltinCall call) {
    Task task;
    boolean allowed;
    synchronized (this) {
      task = tasks.get(taskNumber(call));
      allowed = task != null && owner(task) == call.programmer();
    }
    if (task == null || task.forked) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    if (!allowed && !call.world().isWizard(call.programmer())) {
      return BuiltinResult.error(ErrorValue.E_PERM);
    }
    boolean includeLines = call.arguments().size() >= 2 && call.arguments().get(1).isTruthy();
    boolean includeVariables = call.arguments().size() >= 3 && call.arguments().get(2).isTruthy();
    return BuiltinResult.value(projectStackFrames(task.work.snapshot().frames(),
        includeLines, includeVariables, call.world(), call.programmer()));
  }

  synchronized BuiltinResult threads(BuiltinCall call) {
    return BuiltinResult.value(new ListValue(
        threads.sequencedValues().reversed().stream().map(IntegerValue::new).toList()));
  }

  /** queue_info() (tasks.cc bf_queue_info). */
  synchronized BuiltinResult queueInfo(BuiltinCall call) {
    if (call.arguments().isEmpty()) {
      List<MooValue> players = new ArrayList<>();
      active.forEach(queue -> players.add(new ObjectValue(queue.player)));
      idle.forEach(queue -> players.add(new ObjectValue(queue.player)));
      Collections.reverse(players);
      return BuiltinResult.value(new ListValue(players));
    }
    long player = ((ObjectValue) call.arguments().getFirst()).value();
    if (!call.world().isWizard(call.programmer())) {
      return BuiltinResult.value(new IntegerValue(backgroundTaskCount(player)));
    }
    TaskQueue queue = byPlayer.get(player);
    if (queue == null) {
      return BuiltinResult.value(new IntegerValue(0));
    }
    Map<MooValue, MooValue> info = new LinkedHashMap<>();
    info.put(StringValue.of("player"), new ObjectValue(queue.player));
    info.put(StringValue.of("handler"), new ObjectValue(queue.handler));
    info.put(StringValue.of("connected"), MooValue.BooleanValue.of(queue.connected));
    info.put(StringValue.of("total_input_length"), new IntegerValue(queue.inputLength));
    info.put(StringValue.of("last_input_task_id"), new IntegerValue(queue.lastInputTaskId));
    info.put(StringValue.of("input_suspended"), MooValue.BooleanValue.of(queue.inputSuspended));
    info.put(StringValue.of("usage"), new IntegerValue(queue.usage));
    info.put(StringValue.of("num_bg_tasks"), new IntegerValue(queue.background));
    info.put(StringValue.of("hold_input"), MooValue.BooleanValue.of(queue.holdInput));
    info.put(StringValue.of("disable_oob"), MooValue.BooleanValue.of(queue.disableOutOfBand));
    info.put(StringValue.of("reading"), MooValue.BooleanValue.of(queue.reading != null));
    info.put(StringValue.of("parsing"),
        MooValue.BooleanValue.of(queue.reading != null && queue.reading.http != null));
    info.put(StringValue.of("reading_task_id"),
        new IntegerValue(queue.reading == null ? 0 : queue.reading.work.taskId()));
    return BuiltinResult.value(new MapValue(info));
  }

  // ---- The rest of the server ----

  synchronized int size() {
    return tasks.size();
  }

  /** The anonymous objects and WAIFs the stopped tasks refer to. */
  synchronized List<MooValue> collectibles() {
    List<MooValue> known = collectibles;
    if (known == null) {
      List<MooValue> found = new ArrayList<>();
      tasks.values().forEach(task -> found.addAll(task.collectibles()));
      known = Collections.unmodifiableList(found);
      collectibles = known;
    }
    return known;
  }

  /** Every task as the database keeps it (tasks.cc write_task_queue). */
  synchronized List<DurableTask> durableTasks() {
    List<Task> queued = new ArrayList<>(waiting.values());
    active.forEach(queue -> queued.addAll(queue.ready.values()));
    List<DurableTask> durable = new ArrayList<>();
    for (Task task : queued) {
      durable.add(task.saved.orElseGet(() -> save(task)));
    }
    for (Task task : externalTasks()) {
      durable.add(DurableTaskCodec.interrupted(
          task.work.taskId(), task.work.snapshot(), task.status));
    }
    for (Task task : inListingOrder()) {
      if (task.place == Place.READING) {
        durable.add(DurableTaskCodec.interrupted(
            task.work.taskId(), task.work.snapshot(), "interrupted reading task"));
      }
    }
    return durable;
  }

  private static DurableTask save(Task task) {
    long start = task.key.start().rounded();
    if (task.forked) {
      return DurableTaskCodec.exportQueuedTask(
          task.work.taskId(), start, task.work.program(), task.work.snapshot());
    }
    MooValue value = switch (task.wake.orElseThrow()) {
      case BuiltinResult.Value returned -> returned.value();
      case BuiltinResult.ErrorResult error -> error.error();
      case BuiltinResult.RaisedError raised -> raised.error();
      default -> throw new IllegalStateException("invalid durable wake result: " + task.wake);
    };
    return DurableTaskCodec.durableSuspension(
        task.work.taskId(), start, task.work.snapshot(), value);
  }

  static ListValue projectStackFrames(List<VmSnapshot.Frame> frames, boolean includeLines,
      boolean includeVariables, WorldTxn world, long programmer) {
    List<MooValue> rows = new ArrayList<>();
    for (int index = 0; index < frames.size(); index++) {
      VmSnapshot.Frame frame = frames.get(index);
      rows.add(projectStackFrame(stackFrame(frame, includeLines, includeVariables), world, programmer));
      if (index + 1 < frames.size()) {
        frame.builtinStackFrame(frames.get(index + 1), includeLines, includeVariables)
            .ifPresent(rows::add);
      }
    }
    return new ListValue(rows);
  }

  private static ListValue projectStackFrame(
      ListValue frame, WorldTxn world, long programmer) {
    List<MooValue> fields = new ArrayList<>(frame.elements());
    fields.set(0, anonymizeTaskReference(fields.get(0), world, programmer));
    fields.set(3, anonymizeTaskReference(fields.get(3), world, programmer));
    return new ListValue(fields);
  }

  private static MooValue anonymizeTaskReference(
      MooValue value, WorldTxn world, long programmer) {
    if (!(value instanceof world.mongoose.banteng.value.MooValue.AnonymousObjectValue anonymous)) {
      return value;
    }
    var body = world.anonymousObject(anonymous).orElse(null);
    if (body == null) {
      return value;
    }
    boolean wizard = world.isWizard(programmer);
    return wizard || body.owner() == programmer
        ? value
        : new world.mongoose.banteng.value.MooValue.AnonymousObjectValue();
  }

  private static ListValue stackFrame(
      VmSnapshot.Frame frame, boolean includeLines, boolean includeVariables) {
    List<MooValue> fields = new ArrayList<>(5 + (includeLines ? 1 : 0) + (includeVariables ? 1 : 0));
    fields.add(frame.receiver());
    fields.add(StringValue.of(frame.calledVerb()));
    fields.add(new ObjectValue(frame.programmer()));
    fields.add(frame.verbLocation());
    fields.add(new ObjectValue(frame.player()));
    if (includeLines) {
      int instructionCount = frame.program().instructions().size();
      int instruction =
          instructionCount == 0
              ? -1
              : Math.max(0, Math.min(frame.instructionPointer() - 1, instructionCount - 1));
      fields.add(
          new IntegerValue(
              instruction < 0 ? 0 : frame.program().sourceLine(instruction)));
    }
    if (includeVariables) {
      Map<MooValue, MooValue> variables = new LinkedHashMap<>();
      frame.locals().forEach((name, value) -> variables.put(StringValue.of(name), value));
      fields.add(new MapValue(variables));
    }
    return new ListValue(fields);
  }
}
