package world.mongoose.banteng.vm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.builtin.BuiltinCall;
import world.mongoose.banteng.builtin.BuiltinHosts;
import world.mongoose.banteng.builtin.BuiltinCatalog;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.builtin.BuiltinSpec;
import world.mongoose.banteng.builtin.CheckpointRequest;
import world.mongoose.banteng.builtin.family.ConnectionBuiltins;
import world.mongoose.banteng.bytecode.BytecodeProgram;
import world.mongoose.banteng.bytecode.BytecodeProgram.Instruction;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.FloatValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.value.MooValue.WaifValue;
import world.mongoose.banteng.value.ValueSemantics;
import world.mongoose.banteng.vm.VmState.Frame;
import world.mongoose.banteng.world.WorldObject;
import world.mongoose.banteng.world.WorldAnonymousObject;
import world.mongoose.banteng.world.WorldProperty;
import world.mongoose.banteng.world.WorldTxn;
import world.mongoose.banteng.world.WorldTxn.ResolvedVerb;
import world.mongoose.banteng.world.WorldVerb;

/** Iterative executor for the authorized explicit bytecode state. */
public final class MooVm {
  /** Existing differences in verb locals and activation continuation. */
  public enum VerbCallKind {
    NORMAL, PROTECTED, HOOK_ACCEPT, HOOK_EXIT, HOOK_ENTER,
    HOOK_RECYCLE, HOOK_ANONYMOUS_RECYCLE, HOOK_INITIALIZE, ROOT
  }

  /** Explicit command fields supplied only by command dispatch. */
  public record CommandArguments(
      long dobj, String dobjstr, String prepstr, long iobj, String iobjstr) {}

  /** Immutable inputs to a root verb; execution limits remain on its task state. */
  public record RootVerbCall(
      MooValue receiver, long player, long caller, String verb, ListValue arguments,
      String argstr, Optional<CommandArguments> command) {
    public RootVerbCall(long receiver, long player, long caller, String verb,
        ListValue arguments, String argstr) {
      this(new ObjectValue(receiver), player, caller, verb, arguments, argstr, Optional.empty());
    }
  }

  /** Builds every stored verb's locals and enters it through the single frame push. */
  public static boolean callVerb(
      VmState state, MooValue receiver, ResolvedVerb resolution, ListValue arguments,
      String name, VerbCallKind kind, Optional<MooValue> lifecycleTarget,
      Optional<BuiltinResult.Move> move, Optional<RootVerbCall> root, WorldTxn world) {
    Frame caller = kind == VerbCallKind.ROOT ? null : state.currentFrame();
    VmState.ReturnMode mode = switch (kind) {
      case ROOT -> VmState.ReturnMode.ROOT;
      case HOOK_ACCEPT -> VmState.ReturnMode.MOVE_ACCEPT;
      case HOOK_EXIT -> VmState.ReturnMode.MOVE_EXIT;
      case HOOK_ENTER -> VmState.ReturnMode.MOVE_ENTER;
      default -> VmState.ReturnMode.VERB;
    };
    WorldVerb verb = resolution.verb();
    BytecodeProgram program = verb.program();
    Map<String, MooValue> named = caller == null
        ? rootLocals(root.orElseThrow(), receiver, name, arguments) : Map.of();
    MooValue[] slots = caller == null
        ? Frame.namedSlots(program, named)
        : verbSlots(program, caller, receiver, StringValue.of(verbVariable(name)), arguments, world);
    long player = slots[PLAYER_SLOT] instanceof ObjectValue object ? object.value() : -1;
    return state.pushFrame(program, named, slots, new VmState.FrameOrigin(
        mode, verb.owner(), receiver, resolution.location(), name, verb.names(),
        kind == VerbCallKind.HOOK_INITIALIZE ? lifecycleTarget : Optional.empty(),
        kind == VerbCallKind.HOOK_RECYCLE
            ? OptionalLong.of(((ObjectValue) lifecycleTarget.orElseThrow()).value()) : OptionalLong.empty(),
        move.isPresent() ? OptionalLong.of(move.orElseThrow().object()) : OptionalLong.empty(),
        move.isPresent() ? OptionalLong.of(move.orElseThrow().destination()) : OptionalLong.empty(),
        move.isPresent() ? OptionalLong.of(move.orElseThrow().position()) : OptionalLong.empty(),
        kind == VerbCallKind.HOOK_ANONYMOUS_RECYCLE
            ? Optional.of((AnonymousObjectValue) receiver) : Optional.empty(), verb.perms().debug(), player));
  }

  /**
   * {@link #callVerb} for a plain call in a verb, short enough for HotSpot to inline.
   * {@code verb} is what the called verb's {@code verb} variable holds.
   */
  private static boolean callFromVerb(
      VmState state, MooValue receiver, ResolvedVerb resolution, ListValue arguments,
      String name, StringValue verb, WorldTxn world) {
    WorldVerb called = resolution.verb();
    MooValue[] slots = verbSlots(
        called.program(), state.currentFrame(), receiver, verb, arguments, world);
    return state.pushFrame(called.program(), Map.of(), slots, new VmState.FrameOrigin(
        VmState.ReturnMode.VERB, called.owner(), receiver, resolution.location(), name,
        called.names(), Optional.empty(), OptionalLong.empty(), OptionalLong.empty(),
        OptionalLong.empty(), OptionalLong.empty(), Optional.empty(), called.perms().debug(),
        ((ObjectValue) slots[PLAYER_SLOT]).value()));
  }

  /** A verb's {@code verb} variable lacks the name's leading colon (Toast execute.cc call_verb2). */
  private static String verbVariable(String name) {
    return name.startsWith(":") ? name.substring(1) : name;
  }

  // Toast's SLOT_ numbers (program.h), which open every program's variable table.
  private static final int PLAYER_SLOT = 5;
  private static final int THIS_SLOT = 6;
  private static final int CALLER_SLOT = 7;
  private static final int VERB_SLOT = 8;
  private static final int ARGS_SLOT = 9;
  private static final int ARGSTR_SLOT = 10;
  private static final int DOBJ_SLOT = 11;
  private static final int DOBJSTR_SLOT = 12;
  private static final int PREPSTR_SLOT = 13;
  private static final int IOBJ_SLOT = 14;
  private static final int IOBJSTR_SLOT = 15;
  private static final StringValue EMPTY_STRING = StringValue.of("");
  private static final ObjectValue NOTHING = new ObjectValue(-1);

  /**
   * The variables of a verb called from another: its own this, verb and args, and the caller's
   * command variables and player. None of the caller's other variables carry over, pass() included
   * (Toast execute.cc call_verb2).
   */
  private static MooValue[] verbSlots(
      BytecodeProgram program, Frame caller, MooValue receiver, MooValue verb, ListValue arguments,
      WorldTxn world) {
    MooValue[] slots = Frame.constantSlots(program);
    slots[PLAYER_SLOT] = world.isWizard(caller.programmer)
        && caller.locals[PLAYER_SLOT] instanceof ObjectValue changed
            ? changed : new ObjectValue(caller.player);
    slots[THIS_SLOT] = receiver;
    slots[CALLER_SLOT] = caller.receiver;
    slots[VERB_SLOT] = verb;
    slots[ARGS_SLOT] = arguments;
    slots[ARGSTR_SLOT] = caller.localOrDefault(ARGSTR_SLOT, EMPTY_STRING);
    slots[DOBJ_SLOT] = caller.localOrDefault(DOBJ_SLOT, NOTHING);
    slots[DOBJSTR_SLOT] = caller.localOrDefault(DOBJSTR_SLOT, EMPTY_STRING);
    slots[PREPSTR_SLOT] = caller.localOrDefault(PREPSTR_SLOT, EMPTY_STRING);
    slots[IOBJ_SLOT] = caller.localOrDefault(IOBJ_SLOT, NOTHING);
    slots[IOBJSTR_SLOT] = caller.localOrDefault(IOBJSTR_SLOT, EMPTY_STRING);
    return slots;
  }

  /** The variables of a task's first verb, by name, as the task keeps them. */
  private static Map<String, MooValue> rootLocals(
      RootVerbCall context, MooValue receiver, String name, ListValue arguments) {
    Map<String, MooValue> locals = new LinkedHashMap<>();
    CommandArguments command =
        context.command().orElse(new CommandArguments(-1, "", "", -1, ""));
    locals.put("player", new ObjectValue(context.player()));
    locals.put("caller", new ObjectValue(context.caller()));
    locals.put("argstr", StringValue.of(context.argstr()));
    locals.put("dobj", new ObjectValue(command.dobj()));
    locals.put("iobj", new ObjectValue(command.iobj()));
    locals.put("dobjstr", StringValue.of(command.dobjstr()));
    locals.put("prepstr", StringValue.of(command.prepstr()));
    locals.put("iobjstr", StringValue.of(command.iobjstr()));
    locals.put("this", receiver);
    locals.put("verb", StringValue.of(name));
    locals.put("args", arguments);
    return locals;
  }

  private final ValueSemantics valueSemantics;

  /** Creates a VM with stock value semantics. */
  public MooVm() {
    this(ValueSemantics.STANDARD);
  }

  /** Creates a VM with the selected value semantics. */
  public MooVm(ValueSemantics valueSemantics) {
    this.valueSemantics = Objects.requireNonNull(valueSemantics, "valueSemantics");
  }

  /** Executes with the one concrete world transaction, builtin catalog, and scheduler task ID. */
  public void execute(
      BytecodeProgram program,
      VmState state,
      WorldTxn world,
      BuiltinCatalog builtins,
      BuiltinHosts hosts,
      long taskId) {
    state.budget().beginSegment();
    state.ensureRoot(program);
    while (state.outcome() == VmState.Outcome.RUNNING) {
      Frame frame = state.currentFrame();
      FastOps.run(frame, state, world, builtins, valueSemantics);
      if (frame.instructionPointer >= frame.program.instructions().size()) {
        LoopOps.routeReturn(state, new IntegerValue(0), world);
        continue;
      }
      executeInstruction(
          frame.program.instructions().get(frame.instructionPointer),
          state,
          world,
          builtins,
          hosts,
          taskId);
    }
    switch (state.outcome()) {
      case ABORTED, SECONDS_EXHAUSTED, KILLED -> {
        ErrorOps.finishAbandonedBuiltins(state, world);
        if (state.outcome() == VmState.Outcome.KILLED) {
          state.sendUncaughtReport();
        }
      }
      default -> {
        // The task goes on or ended by itself.
      }
    }
  }

  private void executeInstruction(
      Instruction instruction,
      VmState state,
      WorldTxn world,
      BuiltinCatalog builtins,
      BuiltinHosts hosts,
      long taskId) {
    Frame frame = state.currentFrame();
    BytecodeProgram.Opcode opcode = instruction.opcode();
    if ((opcode == BytecodeProgram.Opcode.CALL || (state.budget().remainingTicks() & 1023) == 0)
        && state.budget().secondsExhausted()) {
      state.abortSecondsExhaustion();
      return;
    }
    for (int tick = instruction.ticks(); tick > 0; tick--) {
      state.budget().decrementRemainingTicks();
      if (state.budget().remainingTicks() <= 0) {
        state.abortTickExhaustion();
        return;
      }
    }
    switch (opcode) {
      case PUSH_INTEGER, PUSH_FLOAT, PUSH_STRING, PUSH_OBJECT, PUSH_ERROR -> {
        frame.operandStack.push(instruction.constant());
        frame.instructionPointer++;
      }
      case BUILD_LIST -> ListOps.buildList(frame, Math.toIntExact(instruction.operand().orElseThrow()));
      case LIST_APPEND -> ListOps.appendList(frame, state, world, instruction.operand().orElse(0) == 1);
      case LIST_EXTEND -> ListOps.extendList(frame, state, world, instruction.operand().orElse(0) == 1);
      case BUILD_MAP -> ListOps.buildMap(frame, state, world, Math.toIntExact(instruction.operand().orElseThrow()));
      case LOAD_LOCAL, PUSH_CLEAR -> PropertyOps.loadLocal(frame,
          Math.toIntExact(instruction.operand().orElseThrow()), opcode == BytecodeProgram.Opcode.PUSH_CLEAR, state, world);
      case STORE_LOCAL -> {
        frame.locals[Math.toIntExact(instruction.operand().orElseThrow())] = frame.operandStack.pop();
        frame.instructionPointer++;
      }
      case DUP -> {
        frame.operandStack.push(frame.operandStack.top());
        frame.instructionPointer++;
      }
      case DUP_PAIR -> {
        MooValue first = frame.operandStack.pop();
        MooValue second = frame.operandStack.top();
        frame.operandStack.push(first);
        frame.operandStack.push(second);
        frame.operandStack.push(first);
        frame.instructionPointer++;
      }
      case POP -> {
        frame.operandStack.pop();
        frame.instructionPointer++;
      }
      case GET_PROPERTY -> PropertyOps.getProperty(frame, state, world, builtins);
      case SET_PROPERTY -> PropertyOps.setProperty(frame, state, world, builtins);
      case ENTER_INDEX -> {
        frame.indexCollections.push(new VmState.IndexContext(
            frame.operandStack.top(), Optional.empty(), frame.operandStack.size()));
        frame.instructionPointer++;
      }
      case INDEX -> IndexOps.index(frame, state, world, Math.toIntExact(instruction.operand().orElse(0)));
      case RANGE -> IndexOps.range(frame, state, world);
      case FIRST -> IndexOps.boundaryIndex(frame, state, world, false);
      case LAST -> IndexOps.boundaryIndex(frame, state, world, true);
      case SET_INDEX, SET_PARENT_INDEX -> IndexOps.setIndex(frame, state, world,
          instruction.opcode() == BytecodeProgram.Opcode.SET_PARENT_INDEX);
      case SET_RANGE -> IndexOps.setRange(frame, state, world);
      case PUT_TEMP -> {
        frame.temporary = Optional.of(frame.operandStack.top());
        frame.instructionPointer++;
      }
      case PUSH_TEMP -> {
        frame.operandStack.push(frame.temporary.orElseThrow());
        frame.temporary = Optional.empty();
        frame.instructionPointer++;
      }
      case CALL -> invokeBuiltin(instruction, frame, state, world, builtins, hosts, taskId);
      case CALL_VERB -> {
        MooValue argumentsValue = frame.operandStack.pop();
        MooValue nameValue = frame.operandStack.pop();
        MooValue receiverValue = frame.operandStack.pop();
        if (!(argumentsValue instanceof ListValue arguments)
            || !(nameValue instanceof StringValue name)) {
          ErrorOps.raise(state, ErrorValue.E_TYPE, world);
          return;
        }
        String verbName = name.text();
        ResolvedVerb resolution;
        String lookupName;
        if (receiverValue instanceof ObjectValue receiver) {
          lookupName = verbName;
          long target = receiver.value();
          if (world.object(target).isEmpty()) {
            // Toast execute.cc OP_CALL_VERB: an invalid object receiver dispatches through a valid
            // $obj_proto; otherwise call_verb2 has no valid receiver and gives E_INVIND.
            MooValue prototypeValue = world.readObjectProperty(0, "obj_proto").orElse(null);
            if (!(prototypeValue instanceof ObjectValue prototype)
                || world.object(prototype.value()).isEmpty()) {
              ErrorOps.raise(state, ErrorValue.E_INVIND, world);
              return;
            }
            target = prototype.value();
          }
          resolution = world.resolveVerb(target, lookupName, true).orElse(null);
        } else if (receiverValue instanceof AnonymousObjectValue anonymous) {
          if (world.anonymousObject(anonymous).isEmpty()) {
            // Toast execute.cc call_verb2: an invalid anonymous receiver gives E_INVIND.
            ErrorOps.raise(state, ErrorValue.E_INVIND, world);
            return;
          }
          lookupName = verbName;
          resolution = world.resolveVerb(anonymous, lookupName, true).orElse(null);
        } else if (receiverValue instanceof WaifValue waif) {
          // Toast execute.cc OP_CALL_VERB: a waif call always prepends one WAIF_VERB_PREFIX.
          lookupName = ":" + verbName;
          long waifClass = waif.classObject().value();
          resolution = world.resolveVerb(waifClass, lookupName, true).orElse(null);
          if (resolution == null && world.object(waifClass).isEmpty()) {
            ErrorOps.raise(state, ErrorValue.E_INVIND, world);
            return;
          }
        } else {
          Optional<String> prototypeProperty = primitivePrototypeProperty(receiverValue);
          MooValue prototypeValue =
              prototypeProperty
                  .flatMap(property -> world.readObjectProperty(0, property))
                  .orElse(null);
          if (!(prototypeValue instanceof ObjectValue prototype)) {
            ErrorOps.raise(state, ErrorValue.E_TYPE, world);
            return;
          }
          lookupName = verbName;
          resolution = world.resolveVerb(prototype.value(), lookupName, true).orElse(null);
          if (resolution == null && world.object(prototype.value()).isEmpty()) {
            ErrorOps.raise(state, ErrorValue.E_TYPE, world);
            return;
          }
        }
        if (resolution == null) {
          ErrorOps.notFound(state, ErrorValue.E_VERBNF, receiverValue, lookupName, world, true);
          return;
        }
        frame.instructionPointer++;
        boolean named = receiverValue instanceof WaifValue || !verbName.startsWith(":");
        if (!callFromVerb(state, receiverValue, resolution, arguments, lookupName,
            named ? name : StringValue.of(verbName.substring(1)), world)) {
          ErrorOps.raise(state, ErrorValue.E_MAXREC, world, false);
        }
      }
      case NEGATE -> ArithmeticOps.unaryNegate(frame, state, world);
      case NOT -> ArithmeticOps.logicalNot(frame);
      case COMPLEMENT -> ArithmeticOps.bitwiseComplement(frame, state, world);
      case ADD, SUBTRACT, MULTIPLY, DIVIDE, REMAINDER, POWER ->
          ArithmeticOps.arithmetic(instruction.opcode(), frame, state, world, valueSemantics);
      case BITOR, BITAND, BITXOR, BITSHL, BITSHR ->
          ArithmeticOps.bitwise(instruction.opcode(), frame, state, world);
      case EQUAL, NOT_EQUAL -> ArithmeticOps.equality(instruction.opcode(), frame, valueSemantics);
      case LESS_THAN, LESS_THAN_OR_EQUAL, GREATER_THAN, GREATER_THAN_OR_EQUAL ->
          ArithmeticOps.comparison(instruction.opcode(), frame, state, world, valueSemantics);
      case IN -> ArithmeticOps.membership(frame, state, world, valueSemantics);
      case FORK -> LoopOps.fork(instruction, frame, state, world);
      case JUMP -> {
        // Only a break or a continue has a path of its own.
        if (instruction.astPath().isPresent()) {
          LoopOps.exit(frame,
              new VmSnapshot.Exit(frame.operandStack.size(), LoopOps.target(instruction)));
        } else {
          frame.instructionPointer = LoopOps.target(instruction);
        }
      }
      case JUMP_IF_FALSE -> LoopOps.conditionalJump(instruction, frame, false);
      case JUMP_IF_TRUE -> LoopOps.conditionalJump(instruction, frame, true);
      case ENTER_HANDLER -> {
        var specification = instruction.handler().orElseThrow();
        Optional<MooValue.ListValue> selector = specification.dynamicErrors()
            ? Optional.of((MooValue.ListValue) frame.operandStack.pop()) : Optional.empty();
        var handler = new VmState.ActiveHandler(specification,
            frame.operandStack.size() - Math.toIntExact(instruction.operand().orElse(0)));
        handler.selector = selector;
        frame.handlers.push(handler);
        frame.instructionPointer++;
      }
      case LEAVE_HANDLER -> LoopOps.leaveHandler(frame);
      case END_FINALLY -> LoopOps.endFinally(state, world);
      case ITERATE -> LoopOps.iterate(instruction, frame, state, world);
      case ITERATE_RANGE -> LoopOps.iterateRange(instruction, frame, state, world);
      case LEAVE_LOOP -> {
        frame.endLoop(Math.toIntExact(instruction.operand().orElseThrow()));
        frame.instructionPointer++;
      }
      case SCATTER -> LoopOps.scatter(instruction, frame, state, world);
      case RETURN -> {
        MooValue value = frame.operandStack.pop();
        frame.instructionPointer++;
        LoopOps.routeReturn(state, value, world);
      }
    }
  }

  private static void invokeBuiltin(
      Instruction instruction,
      Frame frame,
      VmState state,
      WorldTxn world,
      BuiltinCatalog builtins,
      BuiltinHosts hosts,
      long taskId) {
    MooValue argumentValue = frame.operandStack.pop();
    if (!(argumentValue instanceof ListValue arguments)) {
      ErrorOps.raise(state, ErrorValue.E_TYPE, world);
      return;
    }
    BuiltinSpec spec = builtins.spec(instruction);
    if (spec == null) {
      ErrorOps.raise(state, ErrorValue.E_VERBNF, world);
      return;
    }
    frame.instructionPointer++;
    if (spec.irrevocable()) {
      state.yieldBuiltin(
          new VmSnapshot.PendingBuiltin(
              spec.name(),
              arguments.elements(),
              state.programmer(),
              state.taskLocal(),
              state.budget().remainingTicks(),
              state.budget().remainingSeconds(),
              frame.receiver,
              state.callerProgrammer(),
              state.callers()));
      return;
    }
    BuiltinResult result =
        builtins.invoke(spec, builtinCall(state, world, hosts, taskId, arguments.elements(),
            frame.receiver, null));
    if (result instanceof BuiltinResult.Value value) {
      frame.operandStack.push(value.value());
    } else {
      applyBuiltinResult(result, frame, state, world);
    }
  }

  private static Optional<String> primitivePrototypeProperty(MooValue value) {
    if (value instanceof IntegerValue) {
      return Optional.of("int_proto");
    }
    if (value instanceof FloatValue) {
      return Optional.of("float_proto");
    }
    if (value instanceof StringValue) {
      return Optional.of("str_proto");
    }
    if (value instanceof ErrorValue) {
      return Optional.of("err_proto");
    }
    if (value instanceof ListValue) {
      return Optional.of("list_proto");
    }
    if (value instanceof MapValue) {
      return Optional.of("map_proto");
    }
    return Optional.empty();
  }

  /** Authorizes and applies the exact builtin request for its scheduler task ID. */
  public void authorizePendingBuiltin(
      VmState state, WorldTxn world, BuiltinCatalog builtins, BuiltinHosts hosts, long taskId) {
    VmSnapshot.PendingBuiltin request = state.authorizePendingBuiltin();
    BuiltinSpec spec = builtins.spec(request.name()).orElseThrow();
    BuiltinResult result =
        builtins.invoke(spec, builtinCall(state, world, hosts, taskId, request.arguments(),
            request.receiver(), request));
    applyBuiltinResult(result, state.currentFrame(), state, world);
  }

  private static BuiltinCall builtinCall(
      VmState state, WorldTxn world, BuiltinHosts hosts, long taskId, List<MooValue> arguments,
      MooValue receiver, VmSnapshot.@Nullable PendingBuiltin pending) {
    return new BuiltinCall(
        arguments, world,
        pending == null ? state.programmer() : pending.programmer(),
        pending == null ? state.taskLocal() : pending.taskLocal(), taskId,
        pending == null ? state.budget().remainingTicks() : pending.remainingTicks(),
        pending == null ? state.secondsLeft : pending::remainingSeconds, receiver,
        pending == null ? state.callerProgrammer() : pending.callerProgrammer(), state.callersSource,
        state.threadMode(), state.stagedOutputLength, hosts);
  }

  static void applyBuiltinResult(
      BuiltinResult result, Frame frame, VmState state, WorldTxn world) {
    switch (result) {
      case BuiltinResult.SecondsAbort _ -> state.abortSecondsExhaustion();
      case BuiltinResult.KillAbort() -> state.abortKilled();
      case BuiltinResult.ErrorResult error ->
          ErrorOps.raise(state, error.error(), world, false);
      case BuiltinResult.RaisedError raised ->
          ErrorOps.raise(state, raised.error(), raised.details(), world, false);
      case BuiltinResult.Value value -> frame.operandStack.push(value.value());
      case BuiltinResult.Pass call -> applyPass(call, frame, state, world);
      case BuiltinResult.ProtectedCall call -> applyProtectedCall(call, state, world);
      case BuiltinResult.TaskLocal local -> {
        state.setTaskLocal(local.value());
        frame.operandStack.push(new IntegerValue(0));
      }
      case BuiltinResult.Initialize initialize ->
          applyInitialize(initialize, frame, state, world);
      case BuiltinResult.Checkpoint _ -> {
        state.effects().stageCheckpointRequest(new CheckpointRequest());
        frame.operandStack.push(new IntegerValue(0));
      }
      case BuiltinResult.Shutdown shutdown -> {
        state.effects().stageCheckpointRequest(CheckpointRequest.shutdown(shutdown.message()));
        frame.operandStack.push(new IntegerValue(0));
      }
      case BuiltinResult.Logged logged -> {
        state.effects().stageLogLine(logged.line());
        frame.operandStack.push(logged.value());
      }
      case BuiltinResult.Panic panic -> {
        state.effects().stageCheckpointRequest(CheckpointRequest.panic(panic.message()));
        frame.operandStack.push(new IntegerValue(0));
      }
      case BuiltinResult.Suspend suspend ->
          state.suspend(OptionalDouble.of(suspend.seconds()), Optional.empty());
      case BuiltinResult.HostWork hostWork ->
          state.suspend(OptionalDouble.empty(), Optional.of(hostWork.work()));
      case BuiltinResult.ThreadMode threadMode -> {
        state.setThreadMode(threadMode.enabled());
        frame.operandStack.push(new IntegerValue(0));
      }
      case BuiltinResult.DynamicEval dynamicEval ->
          applyDynamicEval(dynamicEval.program(), state, world);
      case BuiltinResult.Output output -> {
        state.effects().stageOutput(output.line());
        frame.operandStack.push(new IntegerValue(1));
      }
      case BuiltinResult.Notify notify -> {
        state.effects().stageNotificationRequest(
            new ConnectionBuiltins.NotificationRequest(
                notify.connectionId(), notify.line(), notify.noFlush(), notify.noNewline()));
        frame.operandStack.push(new IntegerValue(1));
      }
      case BuiltinResult.Programmer programmer -> {
        state.setProgrammer(programmer.programmer());
        frame.operandStack.push(new IntegerValue(0));
      }
      case BuiltinResult.Move move -> MoveOps.start(move, state, world);
      case BuiltinResult.Recycle recycle ->
          applyRecycle(recycle.object(), state, world);
      case BuiltinResult.RecycleAnonymous recycle ->
          applyAnonymousRecycle(recycle.object(), frame, state, world);
      case BuiltinResult.BootPlayer bootPlayer -> {
        state.effects().stageBootPlayerTarget(bootPlayer.target());
        frame.operandStack.push(new IntegerValue(0));
      }
      case BuiltinResult.SetConnectionOption request -> {
        state.effects().stageConnectionOptionRequest(
            new ConnectionBuiltins.ConnectionOptionRequest(request.target(), request.option(), request.value()));
        frame.operandStack.push(new IntegerValue(0));
      }
      case BuiltinResult.ForceInput request -> {
        state.effects().stageForcedInputRequest(new ConnectionBuiltins.ForcedInputRequest(request.target(), request.input(), request.atFront()));
        frame.operandStack.push(new IntegerValue(0));
      }
    }
    if (state.currentFrame() != frame && state.isActive(frame)) {
      state.currentFrame().builtinContinuation = switch (result) {
        case BuiltinResult.Initialize initialized -> initialized.continuation();
        case BuiltinResult.DynamicEval evaluated -> Optional.of(evaluated.continuation());
        case BuiltinResult.Move moved -> Optional.of(moved.continuation());
        case BuiltinResult.Recycle recycled -> Optional.of(recycled.continuation());
        default -> state.currentFrame().builtinContinuation;
      };
    }
  }

  private static void applyPass(
      BuiltinResult.Pass call, Frame frame, VmState state, WorldTxn world) {
    // Toast execute.cc bf_pass goes by the activation, whatever the verb did to its variables.
    String verbName = frame.calledVerb;
    MooValue receiver = frame.receiver;
    List<Long> directParents;
    if (frame.verbLocation instanceof ObjectValue currentLocation) {
      WorldObject location = world.object(currentLocation.value()).orElse(null);
      if (location == null) {
        ErrorOps.raise(state, ErrorValue.E_INVIND, world, false);
        return;
      }
      directParents = location.parents();
    } else if (frame.verbLocation instanceof AnonymousObjectValue currentLocation) {
      WorldAnonymousObject location = world.anonymousObject(currentLocation).orElse(null);
      if (location == null) {
        ErrorOps.raise(state, ErrorValue.E_INVIND, world, false);
        return;
      }
      directParents = location.parents();
    } else {
      ErrorOps.raise(state, ErrorValue.E_INVIND, world, false);
      return;
    }
    if (directParents.isEmpty()) {
      ErrorOps.raise(state, ErrorValue.E_INVIND, world, false);
      return;
    }
    ResolvedVerb target = null;
    for (long directParent : directParents) {
      target = world.resolveVerb(directParent, verbName, true).orElse(null);
      if (target != null) break;
    }
    if (target == null) {
      ObjectValue missing = receivingObject(receiver, world);
      ErrorOps.raise(state, ErrorValue.E_VERBNF, new ListValue(List.of(
          StringValue.of(ErrorValue.E_VERBNF.description() + ": " + missing.toLiteral() + ":"
              + verbName + "()"),
          new ListValue(List.of(missing, StringValue.of(verbName))))), world, false);
      return;
    }
    StringValue verbValue = frame.locals[VERB_SLOT] instanceof StringValue held
        && held.text().equals(verbVariable(verbName)) ? held : StringValue.of(verbVariable(verbName));
    if (!callFromVerb(
        state, receiver, target, call.arguments(), verbName, verbValue, world)) {
      ErrorOps.raise(state, ErrorValue.E_MAXREC, world, false);
    }
  }

  /** The object a call to {@code receiver} was looked up on, as Toast's activation keeps it. */
  private static ObjectValue receivingObject(MooValue receiver, WorldTxn world) {
    if (receiver instanceof ObjectValue object && world.object(object.value()).isPresent()) {
      return object;
    }
    if (receiver instanceof WaifValue waif) {
      return waif.classObject();
    }
    Optional<String> prototype = receiver instanceof ObjectValue
        ? Optional.of("obj_proto") : primitivePrototypeProperty(receiver);
    return prototype.flatMap(property -> world.readObjectProperty(0, property))
            .orElse(NOTHING) instanceof ObjectValue object ? object : NOTHING;
  }

  private static void applyProtectedCall(
      BuiltinResult.ProtectedCall call, VmState state, WorldTxn world) {
    ResolvedVerb wrapper = world.resolveVerb(0, call.verb(), true).orElseThrow();
    if (!callVerb(state, new ObjectValue(0), wrapper, call.arguments(), call.verb(),
        VerbCallKind.PROTECTED, Optional.empty(), Optional.empty(), Optional.empty(), world)) {
      ErrorOps.raise(state, ErrorValue.E_MAXREC, world, false);
    }
  }

  private static void applyDynamicEval(
      BytecodeProgram program, VmState state, WorldTxn world) {
    Frame caller = state.currentFrame();
    Map<String, MooValue> locals = new LinkedHashMap<>();
    locals.put("player", new ObjectValue(caller.player));
    locals.put("caller", caller.receiver);
    for (String field : List.of("this", "dobj", "iobj")) {
      locals.put(field, new ObjectValue(-1));
    }
    for (String field : List.of("dobjstr", "iobjstr", "argstr", "prepstr", "verb")) {
      locals.put(field, StringValue.of(""));
    }
    locals.put("args", new ListValue(List.of()));
    if (!state.pushFrame(program, locals, new VmState.FrameOrigin(
        VmState.ReturnMode.EVAL, caller.programmer, new ObjectValue(-1), new ObjectValue(-1),
        "", "Input to EVAL", Optional.empty(), OptionalLong.empty(), OptionalLong.empty(),
        OptionalLong.empty(), OptionalLong.empty(), Optional.empty(), true, caller.player))) {
      ErrorOps.raise(state, ErrorValue.E_MAXREC, world, false);
    }
  }

  private static void applyRecycle(
      long recycleTarget, VmState state, WorldTxn world) {
    if (!callRecycleHook(recycleTarget, recycleTarget, "recycle", new ListValue(List.of()), state, world)) {
      continueRecycle(recycleTarget, state, world);
    }
  }

  static void continueRecycle(long target, VmState state, WorldTxn world) {
    while (true) {
      WorldObject object = world.object(target).orElse(null);
      if (object == null) {
        ErrorOps.raise(state, ErrorValue.E_INVARG, world, false);
        return;
      }
      long moving;
      if (!object.contents().isEmpty()) moving = object.contents().getFirst();
      else if (object.location() != -1) moving = target;
      else break;
      long oldLocation = world.object(moving).orElseThrow().location();
      if (!ErrorOps.propagateWorldFailure(world.move(moving, -1, 0), state, world)) return;
      if (callRecycleHook(target, oldLocation, "exitfunc",
          new ListValue(List.of(new ObjectValue(moving))), state, world)) {
        return;
      }
    }
    if (ErrorOps.propagateWorldFailure(world.recycleObject(target), state, world)) {
      state.currentFrame().operandStack.push(new IntegerValue(0));
    }
  }

  private static boolean callRecycleHook(
      long recycleTarget, long receiver, String name, ListValue arguments,
      VmState state, WorldTxn world) {
    ResolvedVerb hook = world.resolveVerb(receiver, name, true).orElse(null);
    if (hook == null) return false;
    if (!callVerb(state, new ObjectValue(receiver), hook, arguments, name,
        VerbCallKind.HOOK_RECYCLE, Optional.of(new ObjectValue(recycleTarget)),
        Optional.empty(), Optional.empty(), world)) {
      continueRecycle(recycleTarget, state, world);
    }
    return true;
  }

  private static void applyAnonymousRecycle(
      AnonymousObjectValue recycleTarget, Frame frame, VmState state, WorldTxn world) {
    WorldAnonymousObject recycleBody = world.anonymousObject(recycleTarget).orElse(null);
    if (recycleBody == null) {
      ErrorOps.raise(state, ErrorValue.E_INVARG, world);
      return;
    }
    ResolvedVerb hook = world.resolveVerb(recycleTarget, "recycle", true).orElse(null);
    if (hook == null) {
      if (!ErrorOps.propagateWorldFailure(world.removeAnonymousObjects(Set.of(recycleTarget)), state, world)) {
        return;
      }
      frame.operandStack.push(new IntegerValue(0));
      return;
    }
    List<AnonymousObjectValue> collectionDeferrals = new ArrayList<>();
    for (WorldProperty property : recycleBody.properties()) {
      if (property.defined()) {
        collectAnonymousReferences(property.value(), collectionDeferrals);
      }
    }
    state.effects().deferAnonymousCollection(collectionDeferrals);
    world.markAnonymousRecycled(recycleTarget);
    if (!callVerb(state, recycleTarget, hook, new ListValue(List.of()), "recycle",
        VerbCallKind.HOOK_ANONYMOUS_RECYCLE, Optional.empty(), Optional.empty(), Optional.empty(), world)) {
      // bf_recycle destroys the object all the same.
      world.removeAnonymousObjects(Set.of(recycleTarget));
      frame.operandStack.push(new IntegerValue(0));
    }
  }

  private static void applyInitialize(
      BuiltinResult.Initialize request, Frame frame, VmState state, WorldTxn world) {
    MooValue created = request.created();
    if (!(created instanceof ObjectValue) && !(created instanceof AnonymousObjectValue)) {
      ErrorOps.raise(state, ErrorValue.E_INVARG, world);
      return;
    }
    ResolvedVerb initialize = world.resolveVerb(created, "initialize", true).orElse(null);
    if (initialize == null) {
      frame.operandStack.push(created);
      return;
    }
    if (!callVerb(state, created, initialize, request.arguments(), "initialize",
        VerbCallKind.HOOK_INITIALIZE, Optional.of(created), Optional.empty(), Optional.empty(), world)) {
      ErrorOps.raise(state, ErrorValue.E_MAXREC, world, false);
    }
  }
  /** Resumes a suspended builtin by routing its MOO error through this activation's handlers. */
  public void resumeWithError(VmState state, BuiltinResult completion, WorldTxn world) {
    state.resumeError();
    switch (completion) {
      case BuiltinResult.RaisedError raised ->
          ErrorOps.raise(state, raised.error(), raised.details(), world, false);
      case BuiltinResult.ErrorResult error ->
          ErrorOps.raise(state, error.error(), world, false);
      default -> throw new IllegalArgumentException("completion is not a MOO error");
    }
  }

  /** Raises an error in place of a fork the server will not queue. */
  public void refuseFork(VmState state, ErrorValue error, WorldTxn world) {
    state.refuseFork();
    ErrorOps.raise(state, error, world, false);
  }

  private static void collectAnonymousReferences(
      MooValue value, List<AnonymousObjectValue> references) {
    if (value instanceof AnonymousObjectValue anonymous) {
      if (!references.contains(anonymous)) {
        references.add(anonymous);
      }
      return;
    }
    if (value instanceof ListValue list) {
      for (MooValue element : list.elements()) {
        collectAnonymousReferences(element, references);
      }
      return;
    }
    if (value instanceof MapValue map) {
      for (Map.Entry<MooValue, MooValue> entry : map.entries().entrySet()) {
        collectAnonymousReferences(entry.getKey(), references);
        collectAnonymousReferences(entry.getValue(), references);
      }
    }
  }

}
