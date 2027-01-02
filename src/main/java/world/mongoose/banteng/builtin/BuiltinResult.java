package world.mongoose.banteng.builtin;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import world.mongoose.banteng.world.SuspendedActivation;
import world.mongoose.banteng.world.SuspendedActivation.BuiltinContinuation;
import java.util.concurrent.Callable;
import world.mongoose.banteng.builtin.family.ConnectionBuiltins;
import world.mongoose.banteng.bytecode.BytecodeProgram;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.world.WorldResult;

/** One explicit builtin value, MOO error, dynamic call, or staged effect. */
public sealed interface BuiltinResult {
  /** Completes a builtin with one MOO value. */
  record Value(MooValue value) implements BuiltinResult {
    public Value {
      Objects.requireNonNull(value, "value");
    }
  }

  /** Invokes the system wrapper for a protected builtin before native validation. */
  record ProtectedCall(String verb, ListValue arguments) implements BuiltinResult {}

  /** Invokes the inherited implementation of the current verb. */
  record Pass(ListValue arguments) implements BuiltinResult {
    public Pass {
      Objects.requireNonNull(arguments, "arguments");
    }
  }

  /** Invokes initialize after creating an object or anonymous object. */
  record Initialize(MooValue created, ListValue arguments, Optional<BuiltinContinuation> continuation) implements BuiltinResult {
    public Initialize {
      Objects.requireNonNull(created, "created");
      Objects.requireNonNull(arguments, "arguments");
    }
  }

  /** Requests a non-terminating checkpoint. */
  record Checkpoint() implements BuiltinResult {}

  /** Requests a checkpoint followed by orderly shutdown. */
  record Shutdown(String message) implements BuiltinResult {
    public Shutdown {
      Objects.requireNonNull(message, "message");
    }
  }

  /** Completes a builtin with one value and writes a line to the server log if the task commits. */
  record Logged(String line, MooValue value) implements BuiltinResult {
    public Logged {
      Objects.requireNonNull(line, "line");
      Objects.requireNonNull(value, "value");
    }
  }

  /** Requests a panic checkpoint followed by process abort. */
  record Panic(String message) implements BuiltinResult {
    public Panic {
      Objects.requireNonNull(message, "message");
    }
  }

  /** Suspends the current task for a delay. */
  record Suspend(double seconds) implements BuiltinResult {
    /** No end time. No delay a program gives can equal it, because a negative one is refused. */
    public static final double UNTIL_RESUMED = Double.NEGATIVE_INFINITY;
  }

  /** Raises one MOO error without details. */
  record ErrorResult(ErrorValue error) implements BuiltinResult {
    public ErrorResult {
      Objects.requireNonNull(error, "error");
    }
  }

  /** Host work that something counts from when a thread is given it until it ends. */
  interface CountedWork extends Callable<BuiltinResult> {
    void starting();
  }

  /** Suspends until bounded host work completes. */
  record HostWork(Callable<BuiltinResult> work) implements BuiltinResult {
    public HostWork {
      Objects.requireNonNull(work, "work");
    }
  }

  /** Changes the current task's thread mode and returns zero. */
  record ThreadMode(boolean enabled) implements BuiltinResult {}

  /** Replaces the current task-local value and returns zero. */
  record TaskLocal(MooValue value) implements BuiltinResult {}

  /** Aborts remaining-seconds exhaustion without completing the builtin. */
  record SecondsAbort() implements BuiltinResult {}

  /** Ends the current task while preserving effects it has already performed. */
  record KillAbort() implements BuiltinResult {}

  /** Raises one MOO error with structured details. */
  record RaisedError(MooValue error, ListValue details) implements BuiltinResult {
    public RaisedError {
      Objects.requireNonNull(error, "error");
      Objects.requireNonNull(details, "details");
    }
  }

  /** Evaluates the compiled program in a new frame. */
  record DynamicEval(BytecodeProgram program, BuiltinContinuation continuation) implements BuiltinResult {
    public DynamicEval(BytecodeProgram program) { this(program, new SuspendedActivation.EvalContinuation()); }
    public DynamicEval {
      Objects.requireNonNull(program, "program");
    }
  }

  /** Stages one output line and returns one. */
  record Output(String line) implements BuiltinResult {
    public Output {
      Objects.requireNonNull(line, "line");
    }
  }

  /** Stages one connection-targeted notification and returns one. */
  record Notify(long connectionId, String line, boolean noFlush, boolean noNewline)
      implements BuiltinResult {
    public Notify {
      Objects.requireNonNull(line, "line");
    }
  }

  /** Changes the current programmer and returns zero. */
  record Programmer(long programmer) implements BuiltinResult {}

  /** Moves one object to one destination and position as one atomic effect. */
  record Move(long object, long destination, long position, BuiltinContinuation continuation) implements BuiltinResult {
    public Move(long object, long destination, long position) {
      this(object, destination, position, new SuspendedActivation.MoveContinuation(object, destination, position));
    }
  }

  /** Recycles one ordinary object. */
  record Recycle(long object, BuiltinContinuation continuation) implements BuiltinResult {
    public Recycle(long object) { this(object, new SuspendedActivation.RecycleContinuation(object)); }
  }

  /** Recycles one anonymous object. */
  record RecycleAnonymous(AnonymousObjectValue object) implements BuiltinResult {
    public RecycleAnonymous {
      Objects.requireNonNull(object, "object");
    }
  }

  /** Disconnects one player and returns zero. */
  record BootPlayer(long target) implements BuiltinResult {}

  /** Applies one connection option and returns zero. */
  record SetConnectionOption(long target, ConnectionBuiltins.ConnectionOption option, MooValue value)
      implements BuiltinResult {
    public SetConnectionOption {
      Objects.requireNonNull(option, "option");
      Objects.requireNonNull(value, "value");
    }
  }

  /** Forces one input line and returns zero. */
  record ForceInput(long target, String input, boolean atFront) implements BuiltinResult {
    public ForceInput {
      Objects.requireNonNull(input, "input");
    }
  }

  /** Creates a value completion. */
  static BuiltinResult value(MooValue value) {
    return new Value(value);
  }

  /** Creates an error completion. */
  static BuiltinResult error(ErrorValue error) {
    return new ErrorResult(error);
  }

  /** Creates a bounded host-work suspension. */
  static BuiltinResult hostWork(Callable<BuiltinResult> work) {
    return new HostWork(work);
  }

  /** Creates an error completion with structured raise details. */
  static BuiltinResult raised(MooValue error, StringValue message, MooValue value) {
    return new RaisedError(
        error, new ListValue(List.of(message, value, new ListValue(List.of()))));
  }

  public static BuiltinResult mutationResult(WorldResult<?> result, MooValue success) {
    if (result instanceof WorldResult.Failed<?> failed) {
      return BuiltinResult.error(failed.reason().value());
    }
    return BuiltinResult.value(success);
  }

}
