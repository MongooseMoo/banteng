package world.mongoose.banteng.vm;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.value.ValueSemantics;
import world.mongoose.banteng.vm.VmState.ActiveHandler;
import world.mongoose.banteng.vm.VmState.Frame;
import world.mongoose.banteng.vm.VmState.HandlerPhase;
import world.mongoose.banteng.world.WorldResult;
import world.mongoose.banteng.world.WorldTxn;
import world.mongoose.banteng.world.WorldVerb;

/** Error routing and traceback operations shared by every opcode family. */
public final class ErrorOps {
  private ErrorOps() {}

  static void raise(VmState state, ErrorValue error, WorldTxn world) {
    raise(state, error, world, true);
  }

  /**
   * Raises Toast's E_TYPE mismatch: message "Type mismatch (expected a, b or c; got x)" and value
   * {{expected runtime type codes}, received database type code} (execute.cc type_mismatch_string
   * and type_mismatch_value).
   */
  static void typeMismatch(
      VmState state, MooValue.Type actual, WorldTxn world, MooValue.Type... expected) {
    StringBuilder message = new StringBuilder("Type mismatch (expected ");
    List<MooValue> codes = new ArrayList<>(expected.length);
    for (int index = 0; index < expected.length; index++) {
      if (index > 0) {
        message.append(index == expected.length - 1 ? " or " : ", ");
      }
      message.append(expected[index].toastName());
      codes.add(new IntegerValue(expected[index].runtimeCode()));
    }
    message.append("; got ").append(actual.toastName()).append(')');
    raise(state, ErrorValue.E_TYPE,
        new ListValue(List.of(StringValue.of(message.toString()),
            new ListValue(List.of(new ListValue(codes), new IntegerValue(actual.code()))))),
        world);
  }

  /**
   * Raises Toast's E_TYPE for a list or map used where a map key is wanted, listing every key
   * type Toast accepts (execute.cc OP_MAP_INSERT, OP_PUSH_REF, OP_RANGE_REF, EOP_RANGESET).
   */
  static void mapKeyMismatch(VmState state, MooValue.Type actual, WorldTxn world) {
    typeMismatch(state, actual, world,
        MooValue.Type.STRING, MooValue.Type.INTEGER, MooValue.Type.OBJECT, MooValue.Type.ERROR,
        MooValue.Type.FLOAT, MooValue.Type.ANONYMOUS, MooValue.Type.WAIF, MooValue.Type.BOOLEAN);
  }

  /** Toast's map-key rule: lists and maps are not keys; anonymous objects are. */
  static boolean unhashable(MooValue value) {
    return value instanceof ListValue || value instanceof MooValue.MapValue;
  }

  /**
   * Raises Toast's E_PROPNF/E_VERBNF with message "E: obj.name" or "E: obj:name()" and value
   * {obj, name} (execute.cc PUSH_X_NOT_FOUND). A receiver whose object slot reads as #-1, which
   * in Toast's Var union includes integer -1, gets the short "E: name" form.
   */
  static void notFound(
      VmState state, ErrorValue error, MooValue receiver, String name, WorldTxn world,
      boolean advanceInstruction) {
    boolean nothing =
        (receiver instanceof ObjectValue object && object.value() == -1)
            || (receiver instanceof IntegerValue integer && integer.value() == -1);
    String message;
    if (nothing) {
      message = error.description() + ": " + name;
    } else {
      String separator =
          error == ErrorValue.E_PROPNF ? "." : error == ErrorValue.E_VERBNF ? ":" : " ";
      message = error.description() + ": " + receiver.toLiteral() + separator + name
          + (error == ErrorValue.E_VERBNF ? "()" : "");
    }
    raise(state, error,
        new ListValue(List.of(StringValue.of(message),
            new ListValue(List.of(receiver, StringValue.of(name))))),
        world, advanceInstruction);
  }


  static boolean propagateWorldFailure(WorldResult<?> result, VmState state, WorldTxn world) {
    if (result instanceof WorldResult.Failed<?> failed) {
      raise(state, failed.reason().value(), world);
      return false;
    }
    return true;
  }

  static void raise(
      VmState state, ErrorValue error, WorldTxn world, boolean advanceInstruction) {
    raise(
        state,
        error,
        new ListValue(List.of(StringValue.of(error.description()), new IntegerValue(0))),
        world,
        advanceInstruction);
  }

  private static ListValue exceptionTuple(MooValue error, ListValue details) {
    List<MooValue> normalized = new ArrayList<>(4);
    normalized.add(error);
    normalized.add(details.size() > 0 ? details.elements().get(0) : StringValue.of(""));
    normalized.add(details.size() > 1 ? details.elements().get(1) : new IntegerValue(0));
    normalized.add(details.size() > 2 ? details.elements().get(2) : new ListValue(List.of()));
    return new ListValue(normalized);
  }

  static void raise(VmState state, MooValue error, ListValue details, WorldTxn world) {
    raise(state, error, details, world, true);
  }

  static void raise(
      VmState state,
      MooValue error,
      ListValue details,
      WorldTxn world,
      boolean advanceInstruction) {
    Frame origin = state.currentFrame();
    if (!origin.debug) {
      origin.operandStack.push(error);
      if (advanceInstruction) {
        origin.instructionPointer++;
      }
      return;
    }
    // Toast raise_error (execute.cc:536-572): an error no active handler catches unwinds as
    // FIN_UNCAUGHT, passing every except and running every finally.
    boolean caught = state.activeFrames().stream().anyMatch(frame -> catchesHere(frame, error));
    ListValue exception = exceptionTuple(error, completeErrorDetails(state, error, details));
    if (!caught) {
      state.keepUncaughtReport(error, exception);
    }
    unwind(
        state,
        caught ? new VmSnapshot.Raise(exception) : new VmSnapshot.Uncaught(exception),
        world);
  }

  /** Unwinds the stack to the handler of a raised or uncaught error (execute.cc unwind_stack). */
  static void unwind(VmState state, VmSnapshot.FinallyState reason, WorldTxn world) {
    Optional<ListValue> exception = switch (reason) {
      case VmSnapshot.Raise raise -> Optional.of(raise.exception());
      case VmSnapshot.Uncaught uncaught when uncaught.value() instanceof ListValue tuple ->
          Optional.of(tuple);
      default -> Optional.empty();
    };
    MooValue error = exception.map(tuple -> tuple.elements().getFirst()).orElse(ErrorValue.E_NONE);
    boolean catchable = reason instanceof VmSnapshot.Raise;
    state.beginError(error);
    while (true) {
      Frame frame = state.currentFrame();
      while (!frame.handlers.isEmpty()) {
        ActiveHandler handler = frame.handlers.getFirst();
        if (catchable && catchesHere(handler, error)) {
          frame.cutOperands(handler.operandDepth);
          if (handler.specification.structuredCatchBinding()) {
            frame.handlers.pop();
            while (!frame.handlers.isEmpty()
                && frame.handlers.getFirst().specification.structuredCatchBinding()) {
              frame.handlers.pop();
            }
          } else {
            handler.phase = HandlerPhase.CATCH;
          }
          MooValue catchValue = error;
          if (handler.specification.structuredCatchBinding()) {
            catchValue = exception.orElseThrow();
          }
          MooValue boundValue = catchValue;
          if (handler.specification.structuredCatchBinding()
              && handler.specification.catchVariable().isPresent()) {
            state.budget().decrementRemainingTicks();
            if (state.budget().remainingTicks() <= 0) {
              state.abortTickExhaustion();
              return;
            }
          }
          if (handler.specification.catchSlot() >= 0) {
            frame.locals[handler.specification.catchSlot()] = boundValue;
          }
          state.clearPendingError();
          frame.leaveTo(handler.specification.catchTarget());
          return;
        }
        frame.handlers.pop();
        if (handler.specification.finallyTarget() >= 0) {
          frame.runFinally(handler, reason);
          state.clearPendingError();
          return;
        }
      }
      if (!state.unwindChildFrame()) {
        exception.ifPresentOrElse(
            tuple -> state.failUncaught(error, tuple), state::abortSilently);
        return;
      }
      finishAbandonedBuiltin(frame, world);
    }
  }

  /**
   * Finishes the builtins whose verbs an aborted task left running, innermost first
   * (execute.cc abort_task, unwind_stack FIN_ABORT).
   */
  static void finishAbandonedBuiltins(VmState state, WorldTxn world) {
    List<Frame> frames = state.activeFrames();
    for (int index = 0; index + 1 < frames.size(); index++) {
      finishAbandonedBuiltin(frames.get(index), world);
    }
  }

  /**
   * Finishes the builtin that called {@code abandoned}, which raised or was aborted: the builtin
   * gets zero as the verb's answer and the verb's programmer as its own, calls no more verbs, and
   * its own errors are dropped (execute.cc unwind_stack).
   */
  private static void finishAbandonedBuiltin(Frame abandoned, WorldTxn world) {
    if (abandoned.recycleTarget.isPresent()) {
      world.recycleObject(abandoned.recycleTarget.orElseThrow());
    } else if (abandoned.anonymousRecycleTarget.isPresent()) {
      world.removeAnonymousObjects(Set.of(abandoned.anonymousRecycleTarget.orElseThrow()));
    } else if (abandoned.returnMode == VmState.ReturnMode.MOVE_ACCEPT) {
      MoveOps.finishAbandonedAccept(abandoned, world);
    }
  }

  /** The lines of a traceback (Toast execute.cc print_error_backtrace). */
  public static List<String> formatTraceback(
      WorldTxn world, ListValue traceback, String description) {
    List<String> lines = new ArrayList<>();
    for (int index = 0; index < traceback.size(); index++) {
      if (!(traceback.elements().get(index) instanceof ListValue frame) || frame.size() < 6) {
        continue;
      }
      MooValue receiver = frame.elements().get(0);
      String verb =
          frame.elements().get(1) instanceof StringValue name
              ? name.text()
              : "";
      if (isBuiltinTracebackFrame(frame)) {
        lines.add("... called from built-in function " + verb + "()");
        continue;
      }
      MooValue location = frame.elements().get(3);
      long line =
          frame.elements().get(5) instanceof IntegerValue sourceLine ? sourceLine.value() : 0;
      String label;
      if (verb.isEmpty() && location.equals(new ObjectValue(-1))) {
        label = "#-1:Input to EVAL (this == #-1)";
      } else {
        String storedName = verb;
        if (location instanceof ObjectValue definer) {
          WorldVerb stored = world.verb(definer.value(), verb).orElse(null);
          if (stored != null) {
            storedName = stored.names();
          }
        }
        // Toast execute.cc print_error_backtrace: "(this == ...)" only when the receiver is
        // the verb location itself.
        label = location.toLiteral() + ":" + storedName
            + (location.equals(receiver) ? " (this == " + receiver.toLiteral() + ")" : "");
      }
      if (index == 0) {
        lines.add(label + ", line " + line + ":  " + description);
      } else {
        lines.add("... called from " + label + ", line " + line);
      }
      if (index == 0 && verb.isEmpty() && location.equals(new ObjectValue(-1))
          && (traceback.size() == 1 || !isBuiltinTracebackFrame(traceback.elements().get(1)))) {
        lines.add("... called from built-in function eval()");
      }
    }
    lines.add("(End of traceback)");
    return lines;
  }

  private static boolean isBuiltinTracebackFrame(MooValue value) {
    ObjectValue nothing = new ObjectValue(-1);
    return value instanceof ListValue frame && frame.size() >= 6
        && frame.elements().get(1) instanceof StringValue name && !name.text().isEmpty()
        && frame.elements().get(0).equals(nothing)
        && frame.elements().get(2).equals(nothing)
        && frame.elements().get(3).equals(nothing);
  }

  /** The traceback of the running instruction, whether or not something would catch an error. */
  static List<String> currentTraceback(VmState state, WorldTxn world, String description) {
    return formatTraceback(world, traceback(state, null), description);
  }

  private static ListValue completeErrorDetails(
      VmState state, MooValue error, ListValue details) {
    MooValue message =
        details.size() > 0 ? details.elements().get(0)
            : StringValue.of(error instanceof ErrorValue code ? code.description() : error.toLiteral());
    MooValue value = details.size() > 1 ? details.elements().get(1) : new IntegerValue(0);
    ListValue traceback =
        details.size() > 2 && details.elements().get(2) instanceof ListValue existing
                && existing.size() > 0
            ? existing
            : traceback(state, error);
    return new ListValue(List.of(message, value, traceback));
  }

  private static ListValue traceback(VmState state, @Nullable MooValue error) {
    List<MooValue> frames = new ArrayList<>();
    boolean origin = true;
    List<Frame> active = state.activeFrames();
    for (int index = 0; index < active.size(); index++) {
      Frame frame = active.get(index);
      frames.add(tracebackFrame(frame, origin));
      if (error != null && catchesHere(frame, error)) {
        break;
      }
      if (index + 1 < active.size()) frame.builtinStackFrame(active.get(index + 1), true).ifPresent(frames::add);
      origin = false;
    }
    return new ListValue(frames);
  }

  private static ListValue tracebackFrame(Frame frame, boolean origin) {
    boolean evalFrame =
        frame.returnMode == VmState.ReturnMode.EVAL
            || (frame.returnMode == VmState.ReturnMode.ROOT
                && frame.receiver.equals(new ObjectValue(-1)));
    int instructionIndex =
        Math.max(
            0,
            Math.min(
                frame.instructionPointer - (origin ? 0 : 1),
                frame.program.instructions().size() - 1));
    return new ListValue(
        List.of(
            evalFrame ? new ObjectValue(-1) : tracebackReference(frame.receiver),
            // Toast make_stack_list (execute.cc:478) reports the activation's verb as called,
            // ":name" for a waif verb, not the `verb` variable.
            evalFrame ? StringValue.of("") : StringValue.of(frame.calledVerb),
            evalFrame ? new ObjectValue(-1) : new ObjectValue(frame.programmer),
            evalFrame ? new ObjectValue(-1) : tracebackReference(frame.verbLocation),
            new ObjectValue(frame.player),
            new IntegerValue(frame.program.instructions().get(instructionIndex).sourceLine())));
  }

  private static MooValue tracebackReference(MooValue value) {
    return value instanceof AnonymousObjectValue ? new AnonymousObjectValue() : value;
  }

  private static boolean catchesHere(Frame frame, MooValue error) {
    for (ActiveHandler handler : frame.handlers) {
      if (catchesHere(handler, error)) return true;
    }
    return false;
  }

  private static boolean catchesHere(ActiveHandler handler, MooValue error) {
    return handler.phase == HandlerPhase.TRY
        && handler.specification.catchTarget() >= 0
        && catches(handler, error);
  }

  private static boolean catches(ActiveHandler handler, MooValue error) {
    return handler.specification.catchesAny()
        || handler.selector.map(selector ->
            ValueSemantics.STANDARD.memberIndex(error, selector, false) != 0).orElse(false)
        || (error instanceof ErrorValue code && handler.specification.caughtErrors().contains(code.name()));
  }
}
