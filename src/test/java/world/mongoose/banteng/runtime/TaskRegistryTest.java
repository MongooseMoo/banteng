package world.mongoose.banteng.runtime;

import world.mongoose.banteng.vm.TaskOrigin;
import world.mongoose.banteng.vm.TaskBudget;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import world.mongoose.banteng.builtin.BuiltinCall;
import world.mongoose.banteng.builtin.BuiltinCatalog;
import world.mongoose.banteng.builtin.BuiltinHosts;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.bytecode.BytecodeProgram;
import world.mongoose.banteng.bytecode.MooCompiler;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.value.MooValue.WaifValue;
import world.mongoose.banteng.vm.MooVm;
import world.mongoose.banteng.vm.VmState;
import world.mongoose.banteng.world.DurableTask;
import world.mongoose.banteng.world.ObjectFlags;
import world.mongoose.banteng.world.SuspendedTask;
import world.mongoose.banteng.world.WorldObject;
import world.mongoose.banteng.world.WorldTxn;
import org.junit.jupiter.api.Test;

final class TaskRegistryTest {
  private static final Map<String, MooValue> LOCALS =
      Map.of("verb", string("alpha"), "this", new ObjectValue(8));

  @Test
  void exposesEveryStoppedTaskAsAGarbageCollectionRoot() {
    TaskRegistry registry = new TaskRegistry();
    WaifValue first = new WaifValue(new ObjectValue(8), new ObjectValue(2));
    WaifValue second = new WaifValue(new ObjectValue(8), new ObjectValue(2));
    registry.fork(forkWork(17, 2, 7, Map.of("held", first)), at(1));
    assertEquals(List.of(first), registry.collectibles());
    registry.fork(forkWork(18, 2, 7, Map.of("held", new ListValue(List.of(second)))), at(1));
    assertEquals(List.of(first, second), registry.collectibles());

    registry.take();
    assertEquals(List.of(second), registry.collectibles());
  }

  @Test
  void aKilledTasksProgramKeepsItsPlaceUntilAnyProgramEnds() {
    TaskRegistry registry = new TaskRegistry();
    for (long taskId = 1; taskId <= 256; taskId++) {
      assertEquals(false, registry.atProcessLimit());
      registry.startExternal(suspendedWork(taskId), Optional.of("sleep"));
    }
    assertEquals(true, registry.atProcessLimit());

    try (WorldTxn world = world().begin()) {
      killResult(registry, 1, world, 1);
      killResult(registry, 2, world, 1);
    }
    assertEquals(true, registry.atProcessLimit());

    registry.finishExternal(3, Optional.of(BuiltinResult.value(new IntegerValue(0))));
    for (long taskId = 301; taskId <= 303; taskId++) {
      assertEquals(false, registry.atProcessLimit());
      registry.startExternal(suspendedWork(taskId), Optional.of("sleep"));
    }
    assertEquals(true, registry.atProcessLimit());

    // The killed tasks' own programs end: their places are already someone else's.
    registry.finishExternal(1, Optional.empty());
    assertEquals(true, registry.atProcessLimit());
  }

  @Test
  void ordersWaitingTasksByScheduledStartThenInsertionRatherThanTaskId() {
    TaskRegistry registry = new TaskRegistry();
    registry.fork(forkWork(30, 2, 7, LOCALS), at(2345));
    registry.fork(forkWork(20, 2, 7, LOCALS), at(1234));
    registry.fork(forkWork(10, 2, 7, LOCALS), at(1234));

    try (WorldTxn transaction = world().begin()) {
      assertEquals(List.of(20L, 10L, 30L), ids(registry, transaction, 2));
    }
    assertEquals(List.of(20L, 10L, 30L), runAll(registry));
  }

  @Test
  void readyTasksOfTwoPlayersTakeTurns() {
    TaskRegistry registry = new TaskRegistry();
    registry.fork(forkWork(11, 2, 7, LOCALS), at(1));
    registry.fork(forkWork(12, 2, 7, LOCALS), at(1));
    registry.fork(forkWork(13, 3, 7, LOCALS), at(1));

    assertEquals(List.of(11L, 13L, 12L), runAll(registry));
  }

  @Test
  void connectionLinesAndTasksOfOnePlayerRunLinesFirst() {
    TaskRegistry registry = connected();
    registry.fork(forkWork(11, 2, 7, LOCALS), at(1));
    List<Long> dropped = new ArrayList<>();
    enqueue(registry, 12, "look", dropped);
    enqueue(registry, 13, "#$#mcp", dropped);

    TaskRegistry.Next.Line line = line(registry);
    assertEquals(12, line.taskId());
    assertEquals("look", line.text());
    assertEquals(false, line.outOfBand());
    registry.finishTurn();
    line = line(registry);
    assertEquals(13, line.taskId());
    assertEquals(true, line.outOfBand());
    registry.finishTurn();
    assertEquals(List.of(11L), runAll(registry));
    assertEquals(List.of(), dropped);
  }

  @Test
  void heldInputRunsOnlyOutOfBandLinesUntilItIsReleased() {
    TaskRegistry registry = connected();
    registry.setHoldInput(2, true);
    List<Long> dropped = new ArrayList<>();
    enqueue(registry, 12, "look", dropped);
    enqueue(registry, 13, "#$#mcp", dropped);

    assertEquals(13, line(registry).taskId());
    registry.finishTurn();
    assertEquals(Optional.empty(), registry.take());
    registry.setHoldInput(2, false);
    assertEquals(12, line(registry).taskId());
    registry.finishTurn();
  }

  @Test
  void flushingAQueueReportsAndDropsItsLines() {
    TaskRegistry registry = connected();
    List<Long> dropped = new ArrayList<>();
    enqueue(registry, 12, "look", dropped);

    assertEquals(
        List.of(">> Flushing the following pending input:", ">>     look", ">> (Done flushing)"),
        registry.flushInput(2).orElseThrow());
    assertEquals(List.of(12L), dropped);
    assertEquals(
        List.of(">> No pending input to flush..."), registry.flushInput(2).orElseThrow());
    assertEquals(Optional.empty(), registry.take());
  }

  @Test
  void aReaderGetsTheNextLineAndAnErrorOnceItsConnectionCloses() {
    TaskRegistry registry = connected();
    registry.startReading(2, suspendedWork(17), Optional.empty());
    assertEquals(Optional.empty(), registry.take());
    assertEquals(false, registry.canRead(2));
    List<Long> dropped = new ArrayList<>();
    enqueue(registry, 12, "answer", dropped);

    assertEquals(
        Optional.of(BuiltinResult.value(string("answer"))), background(registry).wake());
    assertEquals(List.of(12L), dropped);
    registry.finishTurn();

    registry.startReading(2, suspendedWork(18), Optional.empty());
    registry.disconnect(CONNECTION, null);
    assertEquals(
        Optional.of(BuiltinResult.error(ErrorValue.E_INVARG)), background(registry).wake());
    registry.finishTurn();
    assertEquals(ErrorValue.E_INVARG, error(registry.readNow(2)));
  }

  @Test
  void inputPastTheHighWaterMarkStopsTheReaderUntilHalfIsGone() {
    TaskRegistry registry = connected();
    TaskRegistry.TaskQueue queue = registry.connectionQueue(CONNECTION).orElseThrow();
    for (int index = 0; index < 9; index++) {
      enqueue(registry, 100 + index, "x".repeat(8_192), new ArrayList<>());
    }
    Thread reader = Thread.startVirtualThread(() -> registry.awaitInputRoom(queue));
    while (reader.getState() != Thread.State.WAITING) {
      Thread.onSpinWait();
    }
    for (int index = 0; index < 6; index++) {
      assertEquals(Thread.State.WAITING, reader.getState());
      line(registry);
      registry.finishTurn();
    }
    assertDoesNotThrow(() -> assertEquals(true, reader.join(Duration.ofSeconds(3))));
  }

  @Test
  void countsAProgrammersWaitingAndReadyTasksAgainstTheLimit() {
    TaskRegistry registry = new TaskRegistry();
    registry.fork(forkWork(11, 2, 7, LOCALS), at(1));
    registry.fork(forkWork(12, 2, 7, LOCALS), TaskRegistry.Start.NEVER);
    registry.fork(forkWork(13, 3, 7, LOCALS), TaskRegistry.Start.NEVER);

    assertEquals(2, registry.backgroundTaskCount(2));
    assertEquals(11, background(registry).taskId());
    assertEquals(1, registry.backgroundTaskCount(2));
    registry.finishTurn();
  }

  @Test
  void delaysTooLongForTheClockWrapLikeToast() {
    long now = Instant.now().getEpochSecond();
    assertEquals(true, TaskRegistry.Start.after(1e300).seconds() < 0);
    assertEquals(true, TaskRegistry.Start.after(Double.NaN).seconds() < 0);
    assertEquals(true, TaskRegistry.Start.after(9.2e18).seconds() > now);
    assertEquals(Long.MAX_VALUE, TaskRegistry.Start.NEVER.rounded());
    assertEquals(2, new TaskRegistry.Start(1, 500_001).rounded());
    assertEquals(1, new TaskRegistry.Start(1, 500_000).rounded());
  }

  @Test
  void resumeMovesOnlyASuspendedTaskToTheReadyList() {
    TaskRegistry registry = new TaskRegistry();
    registry.suspend(suspendedWork(17), TaskRegistry.Start.NEVER);
    registry.fork(forkWork(18, 2, 7, LOCALS), TaskRegistry.Start.NEVER);

    try (WorldTxn transaction = world().begin()) {
      assertEquals(ErrorValue.E_PERM, error(resumeResult(registry, 17, 5, transaction, 3)));
      assertEquals(ErrorValue.E_INVARG, error(resumeResult(registry, 18, 5, transaction, 1)));
      assertEquals(new IntegerValue(0), value(resumeResult(registry, 17, 5, transaction, 2)));
      assertEquals(new IntegerValue(0), value(resumeResult(registry, 17, 6, transaction, 2)));
    }
    TaskRegistry.Next.Background next = background(registry);
    assertEquals(17, next.taskId());
    assertEquals(Optional.of(BuiltinResult.value(new IntegerValue(6))), next.wake());
    registry.finishTurn();
  }

  @Test
  void hostWorkIsListedAsExternalUntilItEndsOrIsKilled() {
    TaskRegistry registry = new TaskRegistry();
    TaskRegistry.Work work =
        stoppedWork(17, "x = 1;\nreturn all_members(\"a\", {\"A\", \"b\"});");
    registry.startExternal(work, Optional.empty());

    try (WorldTxn transaction = world().begin()) {
      ListValue rows =
          value(registry, List.of(new IntegerValue(1)), transaction, 1);
      ListValue row = assertInstanceOf(ListValue.class, rows.get(1).orElseThrow());
      assertEquals(10, row.size());
      assertEquals(new IntegerValue(17), row.get(1).orElseThrow());
      assertEquals(string("waiting on thread 1"), row.get(2).orElseThrow());
      assertEquals(new ObjectValue(2), row.get(5).orElseThrow());
      assertEquals(new ObjectValue(7), row.get(6).orElseThrow());
      assertEquals(string("alpha"), row.get(7).orElseThrow());
      assertEquals(new IntegerValue(2), row.get(8).orElseThrow());
      assertEquals(new ObjectValue(8), row.get(9).orElseThrow());
      assertEquals(new IntegerValue(work.snapshot().byteSize()), row.get(10).orElseThrow());
      assertEquals(
          new ListValue(List.of(new IntegerValue(1))),
          handles(registry, transaction));
    }
    assertEquals(true, registry.finishExternal(17, Optional.of(BuiltinResult.value(string("ok")))));
    assertEquals(Optional.of(BuiltinResult.value(string("ok"))), background(registry).wake());
    registry.finishTurn();
    assertEquals(0, registry.size());

    registry.startExternal(stoppedWork(18, "all_members(1, {});"), Optional.empty());
    try (WorldTxn transaction = world().begin()) {
      assertEquals(new IntegerValue(0), value(killResult(registry, 18, transaction, 1)));
      assertEquals(0, value(registry, List.of(), transaction, 1).size());
      // The thread runs on, and counts, until its work ends.
      assertEquals(new ListValue(List.of(new IntegerValue(1))), handles(registry, transaction));
      assertEquals(false, registry.finishExternal(18, Optional.empty()));
      assertEquals(new ListValue(List.of()), handles(registry, transaction));
    }
    assertEquals(0, registry.size());
  }

  @Test
  void aReadingTaskIsListedUnderThePlayerItReadsWithVariables() {
    TaskRegistry registry = new TaskRegistry();
    registry.connect(3, 0, ".flush", 0);
    registry.startReading(3, stoppedWork(17, "marker = \"reading\";\nsuspend();"), Optional.empty());

    try (WorldTxn transaction = world().begin()) {
      ListValue rows = value(registry, List.of(new IntegerValue(1)), transaction, 3);
      ListValue row = assertInstanceOf(ListValue.class, rows.get(1).orElseThrow());
      assertEquals(11, row.size());
      assertEquals(new IntegerValue(17), row.get(1).orElseThrow());
      assertEquals(new IntegerValue(-1), row.get(2).orElseThrow());
      assertEquals(new ObjectValue(3), row.get(5).orElseThrow());
      assertEquals(string("alpha"), row.get(7).orElseThrow());
      MapValue variables = assertInstanceOf(MapValue.class, row.get(11).orElseThrow());
      assertEquals(string("reading"), variables.get(string("marker")).orElseThrow());
      assertEquals(0, value(registry, List.of(), transaction, 2).size());
      assertEquals(new ListValue(List.of()), handles(registry, transaction));
      assertEquals(new IntegerValue(0), value(killResult(registry, 17, transaction, 3)));
    }
    assertEquals(0, registry.size());
  }

  @Test
  void savesReadingAndExternalTasksAsInterrupted() {
    TaskRegistry registry = new TaskRegistry();
    registry.connect(3, 0, ".flush", 0);
    registry.startReading(3, suspendedWork(17), Optional.empty());
    registry.startExternal(suspendedWork(18), Optional.of("sleep"));
    registry.suspend(suspendedWork(19), at(77));

    List<DurableTask> saved = registry.durableTasks();
    assertEquals(List.of(19L, 18L, 17L), saved.stream().map(task -> ((SuspendedTask) task).taskId()).toList());
    assertEquals(77, ((SuspendedTask) saved.get(0)).scheduledEpochSecond());
    assertEquals(
        List.of(Optional.empty(), Optional.of("sleep"), Optional.of("interrupted reading task")),
        saved.stream().map(task -> ((SuspendedTask) task).interruptionStatus()).toList());
  }

  @Test
  void returnsCompleteToastRowsWithVisibilityVariablesAndCountModes() {
    TaskRegistry registry = new TaskRegistry();
    registry.fork(forkWork(17, 2, 7,
        Map.of("verb", string("alpha"), "this", new ObjectValue(8), "x", new IntegerValue(9))),
        at(1234));
    registry.fork(forkWork(18, 3, 9,
        Map.of("verb", string("beta"), "this", new ObjectValue(10))), at(2345));

    try (WorldTxn transaction = world().begin()) {
      ListValue programmerRows = value(registry, List.of(), transaction, 2);
      assertEquals(1, programmerRows.size());
      ListValue row = assertInstanceOf(ListValue.class, programmerRows.get(1).orElseThrow());
      assertEquals(10, row.size());
      assertEquals(new IntegerValue(17), row.get(1).orElseThrow());
      assertEquals(new IntegerValue(1234), row.get(2).orElseThrow());
      assertEquals(new IntegerValue(0), row.get(3).orElseThrow());
      assertEquals(new IntegerValue(30_000), row.get(4).orElseThrow());
      assertEquals(new ObjectValue(2), row.get(5).orElseThrow());
      assertEquals(new ObjectValue(7), row.get(6).orElseThrow());
      assertEquals(string("alpha"), row.get(7).orElseThrow());
      assertEquals(new ObjectValue(8), row.get(9).orElseThrow());

      ListValue variableRows =
          value(registry, List.of(new IntegerValue(1)), transaction, 2);
      ListValue variableRow =
          assertInstanceOf(ListValue.class, variableRows.get(1).orElseThrow());
      assertEquals(11, variableRow.size());
      assertInstanceOf(MapValue.class, variableRow.get(11).orElseThrow());

      assertEquals(
          new IntegerValue(2),
          result(registry, List.of(new IntegerValue(0), new IntegerValue(1)), transaction, 1));
      assertEquals(2, value(registry, List.of(), transaction, 1).size());

      assertEquals(ErrorValue.E_PERM, error(killResult(registry, 18, transaction, 2)));
      assertEquals(ErrorValue.E_INVARG, error(killResult(registry, 99, transaction, 1)));
      assertEquals(new IntegerValue(0), value(killResult(registry, 18, transaction, 1)));
      assertEquals(new IntegerValue(0), value(killResult(registry, 17, transaction, 2)));
    }
    assertEquals(0, registry.size());
  }

  @Test
  void taskStackRendersSuspendedSnapshotAndEnforcesOwnerOrWizardAccess() {
    TaskRegistry registry = new TaskRegistry();
    registry.suspend(stoppedWork(17, "x = 9;\nsuspend(100);"), at(1234));

    try (WorldTxn transaction = world().begin()) {
      BuiltinResult owner =
          taskStackResult(
              registry,
              List.of(new IntegerValue(17), new IntegerValue(1), new IntegerValue(1)),
              transaction,
              2,
              99);
      ListValue stack = assertInstanceOf(ListValue.class, value(owner));
      ListValue frame = assertInstanceOf(ListValue.class, stack.get(1).orElseThrow());
      assertEquals(7, frame.size());
      assertEquals(new ObjectValue(8), frame.get(1).orElseThrow());
      assertEquals(string("alpha"), frame.get(2).orElseThrow());
      assertEquals(new ObjectValue(2), frame.get(3).orElseThrow());
      assertEquals(new ObjectValue(7), frame.get(4).orElseThrow());
      assertEquals(new ObjectValue(2), frame.get(5).orElseThrow());
      assertEquals(new IntegerValue(2), frame.get(6).orElseThrow());
      MapValue variables = assertInstanceOf(MapValue.class, frame.get(7).orElseThrow());
      assertEquals(new IntegerValue(9), variables.get(string("x")).orElseThrow());

      assertEquals(
          ErrorValue.E_PERM,
          error(
              taskStackResult(
                  registry, List.of(new IntegerValue(17)), transaction, 3, 99)));
      assertInstanceOf(
          ListValue.class,
          value(
              taskStackResult(
                  registry, List.of(new IntegerValue(17)), transaction, 1, 99)));
    }
    assertEquals(17, background(registry).taskId());
    registry.finishTurn();
    try (WorldTxn transaction = world().begin()) {
      assertEquals(
          ErrorValue.E_INVARG,
          error(taskStackResult(registry, List.of(new IntegerValue(17)), transaction, 2, 99)));
    }
  }

  private static final long CONNECTION = -5;

  /** A registry with one connection, logged in as #2. */
  private static TaskRegistry connected() {
    TaskRegistry registry = new TaskRegistry();
    registry.connect(CONNECTION, 0, ".flush", 0);
    registry.switchPlayer(CONNECTION, 2);
    return registry;
  }

  private static void enqueue(
      TaskRegistry registry, long taskId, String text, List<Long> dropped) {
    registry.enqueueInput(
        registry.connectionQueue(CONNECTION).orElseThrow(),
        new TaskRegistry.Input(taskId, taskId, text, TaskRegistry.inputKind(text, false),
            () -> dropped.add(taskId)),
        false);
  }

  private static TaskRegistry.Next.Line line(TaskRegistry registry) {
    return assertInstanceOf(TaskRegistry.Next.Line.class, registry.take().orElseThrow());
  }

  private static TaskRegistry.Next.Background background(TaskRegistry registry) {
    return assertInstanceOf(TaskRegistry.Next.Background.class, registry.take().orElseThrow());
  }

  private static List<Long> runAll(TaskRegistry registry) {
    List<Long> order = new ArrayList<>();
    for (var next = registry.take(); next.isPresent(); next = registry.take()) {
      order.add(next.orElseThrow().taskId());
      registry.finishTurn();
    }
    return order;
  }

  private static List<Long> ids(TaskRegistry registry, WorldTxn world, long programmer) {
    return value(registry, List.of(), world, programmer).elements().stream()
        .map(ListValue.class::cast)
        .map(row -> ((IntegerValue) row.get(1).orElseThrow()).value())
        .toList();
  }

  private static TaskRegistry.Start at(long second) {
    return new TaskRegistry.Start(second, 0);
  }

  private static TaskRegistry.Work forkWork(
      long taskId, long programmer, long location, Map<String, MooValue> locals) {
    return work(taskId, new MooCompiler().compile("return 1;"), state(programmer, location, locals));
  }

  private static TaskRegistry.Work suspendedWork(long taskId) {
    return stoppedWork(taskId, "suspend();");
  }

  /** A task of #2 that ran until it had to wait. */
  private static TaskRegistry.Work stoppedWork(long taskId, String source) {
    BytecodeProgram program = new MooCompiler().compile(source);
    VmState state = state(2, 7,
        Map.of("player", new ObjectValue(2), "verb", string("alpha"), "this", new ObjectValue(8)));
    BuiltinHosts hosts = BuiltinHosts.builder().build();
    try (WorldTxn transaction = world().begin()) {
      new MooVm().execute(program, state, transaction, new BuiltinCatalog(hosts), hosts, taskId);
    }
    assertEquals(VmState.Outcome.SUSPENDED, state.outcome());
    return work(taskId, program, state);
  }

  private static VmState state(long programmer, long location, Map<String, MooValue> locals) {
    return new VmState(
        new TaskOrigin(locals, programmer, new ObjectValue(location),
            TaskOrigin.calledVerb(locals), TaskOrigin.calledVerb(locals), true),
        new TaskBudget(60_000, 5, 50));
  }

  private static TaskRegistry.Work work(long taskId, BytecodeProgram program, VmState state) {
    return new TaskRegistry.Work(
        taskId, program, state.snapshot(), 2, Optional.empty(), Optional.empty(), true);
  }

  private static BuiltinResult resumeResult(
      TaskRegistry registry, long taskId, long value, WorldTxn world, long programmer) {
    return registry.resumeTask(
        call(List.of(new IntegerValue(taskId), new IntegerValue(value)), world, programmer, 0));
  }

  private static BuiltinResult killResult(
      TaskRegistry registry, long taskId, WorldTxn world, long programmer) {
    return registry.killTask(
        call(List.of(new IntegerValue(taskId)), world, programmer, 0));
  }

  private static MooValue handles(TaskRegistry registry, WorldTxn world) {
    return value(
        registry.threads(call(List.of(), world, 1, 0)));
  }

  private static BuiltinResult taskStackResult(
      TaskRegistry registry,
      List<MooValue> arguments,
      WorldTxn world,
      long programmer,
      long currentTaskId) {
    return registry.taskStack(call(arguments, world, programmer, currentTaskId));
  }

  private static ListValue value(
      TaskRegistry registry, List<MooValue> arguments, WorldTxn world, long programmer) {
    return assertInstanceOf(ListValue.class, result(registry, arguments, world, programmer));
  }

  private static MooValue result(
      TaskRegistry registry, List<MooValue> arguments, WorldTxn world, long programmer) {
    BuiltinResult result = registry.queuedTasks(call(arguments, world, programmer, 0));
    return value(result);
  }

  private static BuiltinCall call(
      List<MooValue> arguments, WorldTxn world, long programmer, long taskId) {
    return new BuiltinCall(
        arguments,
        world,
        programmer,
        new MapValue(Map.of()),
        taskId,
        60_000,
        5,
        new ObjectValue(programmer),
        programmer,
        _lineNumbers -> new ListValue(List.of()),
        false,
        (_connectionId, queuedBytes) -> queuedBytes, BuiltinHosts.builder().build());
  }

  private static MooValue value(BuiltinResult result) {
    return assertInstanceOf(BuiltinResult.Value.class, result).value();
  }

  private static ErrorValue error(BuiltinResult result) {
    if (result instanceof BuiltinResult.ErrorResult error) {
      return error.error();
    }
    return assertInstanceOf(ErrorValue.class,
        assertInstanceOf(BuiltinResult.RaisedError.class, result).error());
  }

  private static StringValue string(String value) {
    return StringValue.of(value);
  }

  private static WorldTxn world() {
    return new WorldTxn(
        List.of(),
        List.of(
            object(1, ObjectFlags.FLAG_WIZARD),
            object(2, ObjectFlags.FLAG_PROGRAMMER),
            object(3, ObjectFlags.FLAG_PROGRAMMER)));
  }

  private static WorldObject object(long id, int flags) {
    return new WorldObject(
        id,
        "Object " + id,
        flags,
        id,
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        List.of());
  }
}
