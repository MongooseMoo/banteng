package world.mongoose.banteng.bytecode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.value.MooValue;

/** Immutable bytecode for the executable language slice. */
public record BytecodeProgram(
    List<Instruction> instructions, List<BytecodeProgram> forkVectors, String source,
    List<String> variableNames, List<String> variableSpellings) {
  /**
   * {@code variableNames} are the lower-case names of the local slots; {@code variableSpellings}
   * are the same names as the program first wrote them, which is how Toast reports them.
   */
  public BytecodeProgram {
    instructions =
        instructions.stream()
            .map(
                instruction ->
                    instruction.sourceLine() == 0
                        ? new Instruction(
                            instruction.opcode(),
                            instruction.operand(),
                            instruction.text(),
                            instruction.handler(),
                            1,
                            instruction.astPath(), instruction.localAux(), instruction.localSlots())
                        : instruction)
            .toList();
    forkVectors = List.copyOf(forkVectors);
    Objects.requireNonNull(source, "source");
    variableNames = List.copyOf(variableNames);
    variableSpellings = List.copyOf(variableSpellings);
    if (variableNames.size() != variableSpellings.size()) {
      throw new IllegalArgumentException("every local slot needs one name and one spelling");
    }
  }

  public BytecodeProgram(List<Instruction> instructions, List<BytecodeProgram> forkVectors,
      String source, List<String> variableNames) {
    this(instructions, forkVectors, source, variableNames, variableNames);
  }

  public BytecodeProgram(List<Instruction> instructions, List<BytecodeProgram> forkVectors, String source) {
    this(instructions, forkVectors, source, LayoutCompiler.PREDEFINED_NAMES);
  }

  /** Creates a manually built program with explicit fork vectors and no source syntax. */
  public BytecodeProgram(List<Instruction> instructions, List<BytecodeProgram> forkVectors) {
    this(instructions, forkVectors, "");
  }

  /** Creates a manually built program with no fork vectors or source syntax. */
  public BytecodeProgram(List<Instruction> instructions) {
    this(instructions, List.of(), "");
  }

  /** The source as databases keep it: one statement part to a line, not indented. */
  public String storedSource() {
    // Only a newline ends a line: strings in the code may hold a carriage return.
    return java.util.Arrays.stream(source.split("\n", -1)).map(String::stripLeading)
        .collect(java.util.stream.Collectors.joining("\n"));
  }

  /** How many finally bodies {@code instruction} lies inside. */
  public int finallyBodiesAround(int instruction) {
    int bodies = 0;
    for (Instruction candidate : instructions) {
      if (candidate.opcode() == Opcode.ENTER_HANDLER) {
        HandlerSpec handler = candidate.handler().orElseThrow();
        if (handler.finallyTarget() >= 0
            && handler.finallyTarget() <= instruction
            && instruction < handler.endTarget()) {
          bodies++;
        }
      }
    }
    return bodies;
  }

  /** Returns the exact one-based source line retained for one instruction. */
  public int sourceLine(int instructionIndex) {
    return instructions.get(instructionIndex).sourceLine();
  }

  /** Returns a stable, line-oriented representation of this program. */
  public String disassemble() {
    StringBuilder text = new StringBuilder();
    for (int index = 0; index < instructions.size(); index++) {
      if (index != 0) {
        text.append('\n');
      }
      Instruction instruction = instructions.get(index);
      text.append(index).append(' ').append(instruction.opcode());
      instruction.operand().ifPresent(operand -> text.append(' ').append(operand));
      if (instruction.opcode() != Opcode.LOAD_LOCAL && instruction.opcode() != Opcode.PUSH_CLEAR) {
        instruction.text().ifPresent(operand -> text.append(' ').append(operand));
      }
      instruction.handler().ifPresent(operand -> text.append(' ').append(operand.disassemble()));
    }
    for (int index = 0; index < forkVectors.size(); index++) {
      if (!text.isEmpty()) {
        text.append('\n');
      }
      text.append("fork ").append(index).append(":\n  ");
      text.append(forkVectors.get(index).disassemble().replace("\n", "\n  "));
    }
    return text.toString();
  }

  /** Opcodes implemented by the first executable source slice. */
  public enum Opcode {
    PUSH_INTEGER,
    PUSH_FLOAT,
    PUSH_STRING,
    PUSH_OBJECT,
    PUSH_ERROR,
    BUILD_LIST,
    LIST_APPEND,
    LIST_EXTEND,
    BUILD_MAP,
    LOAD_LOCAL,
    PUSH_CLEAR,
    STORE_LOCAL,
    DUP,
    DUP_PAIR,
    POP,
    GET_PROPERTY,
    SET_PROPERTY,
    ENTER_INDEX,
    INDEX,
    RANGE,
    FIRST,
    LAST,
    SET_INDEX,
    SET_PARENT_INDEX,
    SET_RANGE,
    PUT_TEMP,
    PUSH_TEMP,
    CALL,
    CALL_VERB,
    NEGATE,
    NOT,
    COMPLEMENT,
    ADD,
    SUBTRACT,
    MULTIPLY,
    DIVIDE,
    REMAINDER,
    POWER,
    BITOR,
    BITAND,
    BITXOR,
    BITSHL,
    BITSHR,
    EQUAL,
    NOT_EQUAL,
    LESS_THAN,
    LESS_THAN_OR_EQUAL,
    GREATER_THAN,
    GREATER_THAN_OR_EQUAL,
    IN,
    FORK,
    JUMP,
    JUMP_IF_FALSE,
    JUMP_IF_TRUE,
    ENTER_HANDLER,
    LEAVE_HANDLER,
    END_FINALLY,
    ITERATE,
    ITERATE_RANGE,
    LEAVE_LOOP,
    SCATTER,
    RETURN
  }

  /** Stable structural path from a parsed program root to one AST node. */
  public record AstPath(List<Integer> components) {
    public AstPath {
      components = List.copyOf(components);
      if (components.isEmpty() || components.stream().anyMatch(component -> component < 0)) {
        throw new IllegalArgumentException("AST path requires nonnegative components");
      }
    }

    /** Returns the path to one structural child of this node. */
    public AstPath child(int... childComponents) {
      List<Integer> nested = new java.util.ArrayList<>(components);
      for (int component : childComponents) {
        if (component < 0) {
          throw new IllegalArgumentException("AST path requires nonnegative components");
        }
        nested.add(component);
      }
      return new AstPath(nested);
    }
  }

  /** A scatter destination and its compiled default entry point, if any. */
  public record ScatterBinding(String name, boolean rest, boolean optional, int defaultTarget) {}

  /** What the interpreter's small loop does for an instruction; OTHER is not done there. */
  public static final class Step {
    public static final int OTHER = 0;
    public static final int PUSH = 1;
    public static final int LOAD = 2;
    public static final int LOAD_LAST = 3;
    public static final int STORE = 4;
    public static final int DUP = 5;
    public static final int POP = 6;
    public static final int NOT = 7;
    public static final int EQUAL = 8;
    public static final int NOT_EQUAL = 9;
    public static final int ADD = 10;
    public static final int SUBTRACT = 11;
    public static final int LESS = 12;
    public static final int LESS_OR_EQUAL = 13;
    public static final int GREATER = 14;
    public static final int GREATER_OR_EQUAL = 15;
    public static final int ENTER_INDEX = 16;
    public static final int INDEX = 17;
    public static final int JUMP = 18;
    public static final int JUMP_IF_FALSE = 19;
    public static final int JUMP_IF_TRUE = 20;
    public static final int ITERATE_RANGE = 21;
    public static final int START_LIST = 22;
    public static final int ADD_TO_LIST = 23;
    public static final int CALL = 24;
    public static final int GET_PROPERTY = 25;

    private Step() {}
  }

  /** Marks a STORE_LOCAL that Toast does as part of another opcode, so it costs no tick. */
  public static final int UNCOUNTED_STORE = 1;

  /** One validated instruction and its explicit operands. */
  public static final class Instruction {
    private static final Set<Opcode> COUNTED_OPCODES = Collections.unmodifiableSet(EnumSet.of(
        Opcode.LIST_EXTEND,
        Opcode.STORE_LOCAL,
        Opcode.GET_PROPERTY,
        Opcode.SET_PROPERTY,
        Opcode.INDEX,
        Opcode.RANGE,
        Opcode.SET_INDEX,
        Opcode.SET_PARENT_INDEX,
        Opcode.CALL,
        Opcode.CALL_VERB,
        Opcode.NEGATE,
        Opcode.NOT,
        Opcode.COMPLEMENT,
        Opcode.ADD,
        Opcode.SUBTRACT,
        Opcode.MULTIPLY,
        Opcode.DIVIDE,
        Opcode.REMAINDER,
        Opcode.POWER,
        Opcode.BITOR,
        Opcode.BITAND,
        Opcode.BITXOR,
        Opcode.BITSHL,
        Opcode.BITSHR,
        Opcode.EQUAL,
        Opcode.NOT_EQUAL,
        Opcode.LESS_THAN,
        Opcode.LESS_THAN_OR_EQUAL,
        Opcode.GREATER_THAN,
        Opcode.GREATER_THAN_OR_EQUAL,
        Opcode.IN,
        Opcode.FORK,
        Opcode.JUMP_IF_FALSE,
        Opcode.JUMP_IF_TRUE,
        Opcode.ENTER_HANDLER,
        Opcode.ITERATE,
        Opcode.ITERATE_RANGE,
        Opcode.SCATTER));

    private final Opcode opcode;
    private final OptionalLong operand;
    private final int intOperand;
    private final Optional<String> text;
    private final Optional<HandlerSpec> handler;
    private final int sourceLine;
    private final Optional<AstPath> astPath;
    private final int localAux;
    private final List<Integer> localSlots;
    private final int ticks;
    private final int step;
    // Both made at first use; threads that race here make equal immutable values.
    private @Nullable List<ScatterBinding> scatterBindings;
    private @Nullable MooValue constant;
    private @Nullable Object link;

    /** What a catalog last left here with {@link #setLink}, or null. */
    public @Nullable Object link() {
      return link;
    }

    /** Remembers an immutable value that saves finding this call's builtin by name again. */
    public void setLink(Object link) {
      this.link = link;
    }

    public Opcode opcode() {
      return opcode;
    }

    public OptionalLong operand() {
      return operand;
    }

    /** The operand when it is a slot or a position, else -1. */
    public int intOperand() {
      return intOperand;
    }

    public Optional<String> text() {
      return text;
    }

    public Optional<HandlerSpec> handler() {
      return handler;
    }

    public int sourceLine() {
      return sourceLine;
    }

    public Optional<AstPath> astPath() {
      return astPath;
    }

    public int localAux() {
      return localAux;
    }

    public List<Integer> localSlots() {
      return localSlots;
    }

    /** How many of the task's ticks this instruction uses. */
    public int ticks() {
      return ticks;
    }

    /**
     * Which of the {@link Step} numbers the interpreter's small loop does this as. A number here
     * takes one read where a switch over the opcode takes three, each waiting for the one before.
     */
    public int step() {
      return step;
    }

    private int findStep() {
      return switch (opcode) {
        case PUSH_INTEGER, PUSH_FLOAT, PUSH_STRING, PUSH_OBJECT, PUSH_ERROR -> Step.PUSH;
        case LOAD_LOCAL -> intOperand < 0 ? Step.OTHER : Step.LOAD;
        case PUSH_CLEAR -> intOperand < 0 ? Step.OTHER : Step.LOAD_LAST;
        case STORE_LOCAL -> intOperand < 0 ? Step.OTHER : Step.STORE;
        case DUP -> Step.DUP;
        case POP -> Step.POP;
        case NOT -> Step.NOT;
        case EQUAL -> Step.EQUAL;
        case NOT_EQUAL -> Step.NOT_EQUAL;
        case ADD -> Step.ADD;
        case SUBTRACT -> Step.SUBTRACT;
        case LESS_THAN -> Step.LESS;
        case LESS_THAN_OR_EQUAL -> Step.LESS_OR_EQUAL;
        case GREATER_THAN -> Step.GREATER;
        case GREATER_THAN_OR_EQUAL -> Step.GREATER_OR_EQUAL;
        case ENTER_INDEX -> Step.ENTER_INDEX;
        case INDEX -> operand.isEmpty() ? Step.INDEX : Step.OTHER;
        case JUMP -> astPath.isEmpty() && intOperand >= 0 ? Step.JUMP : Step.OTHER;
        case JUMP_IF_FALSE -> intOperand < 0 ? Step.OTHER : Step.JUMP_IF_FALSE;
        case JUMP_IF_TRUE -> intOperand < 0 ? Step.OTHER : Step.JUMP_IF_TRUE;
        case LIST_APPEND -> operand.orElse(0) == 1 ? Step.START_LIST : Step.ADD_TO_LIST;
        case CALL -> Step.CALL;
        case GET_PROPERTY -> Step.GET_PROPERTY;
        case ITERATE_RANGE -> localSlots.size() == 1 ? Step.ITERATE_RANGE : Step.OTHER;
        default -> Step.OTHER;
      };
    }

    /** A SCATTER's destinations. */
    public List<ScatterBinding> scatterBindings() {
      List<ScatterBinding> bindings = scatterBindings;
      if (bindings == null) {
        bindings = parseScatterBindings(text.orElseThrow());
        scatterBindings = bindings;
      }
      return bindings;
    }

    /** The value a PUSH_INTEGER, PUSH_FLOAT, PUSH_STRING, PUSH_OBJECT or PUSH_ERROR pushes. */
    public MooValue constant() {
      MooValue value = constant;
      if (value == null) {
        value = switch (opcode) {
          case PUSH_INTEGER -> new MooValue.IntegerValue(operand.orElseThrow());
          case PUSH_FLOAT ->
              new MooValue.FloatValue(Double.longBitsToDouble(operand.orElseThrow()));
          case PUSH_STRING -> MooValue.StringValue.of(text.orElseThrow());
          case PUSH_OBJECT -> new MooValue.ObjectValue(operand.orElseThrow());
          case PUSH_ERROR -> MooValue.ErrorValue.valueOf(text.orElseThrow());
          default -> throw new IllegalStateException(opcode + " pushes no constant");
        };
        constant = value;
      }
      return value;
    }

    private int countTicks() {
      return switch (opcode) {
        case LIST_APPEND, LIST_EXTEND -> Math.toIntExact(operand.orElse(1));
        case LOAD_LOCAL, PUSH_CLEAR -> localAux;
        case INDEX -> operand.isPresent() ? 0 : 1;
        case STORE_LOCAL -> localAux == UNCOUNTED_STORE ? 0 : 1;
        case JUMP -> astPath.isPresent() ? 1 : 0;
        case ENTER_HANDLER -> {
          HandlerSpec specification = handler.orElseThrow();
          yield specification.dynamicErrors() ? 0
              : specification.catchTarget() < 0 || !specification.catchesAny() ? 1 : 0;
        }
        default -> COUNTED_OPCODES.contains(opcode) ? 1 : 0;
      };
    }

    private static List<ScatterBinding> parseScatterBindings(String text) {
      List<ScatterBinding> bindings = new ArrayList<>();
      for (String binding : text.split(",", -1)) {
        switch (binding.charAt(0)) {
          case '@' -> bindings.add(new ScatterBinding(binding.substring(1), true, false, -1));
          case '?' -> bindings.add(new ScatterBinding(binding.substring(1), false, true, -1));
          case '$' -> {
            int separator = binding.indexOf(':');
            int target = Integer.parseInt(binding.substring(separator + 1));
            bindings.add(new ScatterBinding(binding.substring(1, separator), false, true, target));
          }
          default -> bindings.add(new ScatterBinding(binding, false, false, -1));
        }
      }
      return List.copyOf(bindings);
    }

    public Instruction(
        Opcode opcode,
        OptionalLong operand,
        Optional<String> text,
        Optional<HandlerSpec> handler,
        int sourceLine,
        Optional<AstPath> astPath,
        int localAux,
        List<Integer> localSlots) {
      Objects.requireNonNull(astPath, "astPath");
      if (sourceLine < 0) {
        throw new IllegalArgumentException("source line must not be negative");
      }
      boolean numberRequired =
          switch (opcode) {
            case PUSH_INTEGER,
                PUSH_FLOAT,
                PUSH_OBJECT,
                BUILD_LIST,
                BUILD_MAP,
                JUMP,
                JUMP_IF_FALSE,
                JUMP_IF_TRUE,
                FORK,
                ITERATE,
                ITERATE_RANGE,
                LEAVE_LOOP,
                SCATTER ->
                true;
            default -> false;
          };
      boolean local = opcode == Opcode.LOAD_LOCAL || opcode == Opcode.PUSH_CLEAR
          || opcode == Opcode.STORE_LOCAL;
      boolean textRequired =
          switch (opcode) {
            case PUSH_STRING,
                PUSH_ERROR,
                CALL,
                ITERATE,
                ITERATE_RANGE,
                SCATTER ->
                true;
            default -> false;
          };
      boolean handlerRequired = opcode == Opcode.ENTER_HANDLER;
      boolean optionalParent =
          opcode == Opcode.LIST_APPEND
              || opcode == Opcode.LIST_EXTEND
              || opcode == Opcode.LOAD_LOCAL
              || opcode == Opcode.ENTER_HANDLER
              || opcode == Opcode.INDEX;
      if ((!local && !optionalParent && numberRequired != operand.isPresent())
          || (local && text.isEmpty() && (operand.isEmpty() || operand.orElseThrow() < 0))
          || (opcode == Opcode.PUSH_CLEAR && (operand.isEmpty() || operand.orElseThrow() < 0))
          || (opcode == Opcode.STORE_LOCAL && text.isPresent() && operand.isPresent()
              && operand.orElseThrow() != UNCOUNTED_STORE)
          || (opcode == Opcode.INDEX
              && operand.isPresent()
              && operand.orElseThrow() != 1)
          || (opcode == Opcode.ENTER_HANDLER && operand.isPresent()
              && (operand.orElseThrow() < 1 || operand.orElseThrow() > Integer.MAX_VALUE))
          || (!local && textRequired != text.isPresent())
          || handlerRequired != handler.isPresent()) {
        throw new IllegalArgumentException(opcode + " has invalid operands");
      }
      boolean pathAllowed =
          opcode == Opcode.CALL
              || opcode == Opcode.CALL_VERB
              || opcode == Opcode.INDEX
              || opcode == Opcode.SET_INDEX
              || opcode == Opcode.SET_PARENT_INDEX
              || opcode == Opcode.JUMP
              || opcode == Opcode.ENTER_HANDLER
              || opcode == Opcode.ITERATE
              || opcode == Opcode.ITERATE_RANGE;
      if (astPath.isPresent() && !pathAllowed) {
        throw new IllegalArgumentException(opcode + " cannot carry an AST path");
      }
      this.opcode = opcode;
      this.operand = operand;
      intOperand = operand.isPresent() && operand.orElseThrow() >= 0
          && operand.orElseThrow() <= Integer.MAX_VALUE ? (int) operand.orElseThrow() : -1;
      this.text = text;
      this.handler = handler;
      this.sourceLine = sourceLine;
      this.astPath = astPath;
      this.localAux = localAux;
      this.localSlots = List.copyOf(localSlots);
      ticks = countTicks();
      step = findStep();
    }

    @Override
    public String toString() {
      return opcode + "[operand=" + operand + ", text=" + text + ", handler=" + handler
          + ", sourceLine=" + sourceLine + ", localAux=" + localAux + ", localSlots=" + localSlots + "]";
    }

    public Instruction(Opcode opcode, OptionalLong operand, Optional<String> text,
        Optional<HandlerSpec> handler, int sourceLine, Optional<AstPath> astPath) {
      this(opcode, operand, text, handler, sourceLine, astPath, 0, List.of());
    }

    @Override
    public boolean equals(Object other) {
      return this == other
          || (other instanceof Instruction that
              && opcode == that.opcode
              && operand.equals(that.operand)
              && text.equals(that.text)
              && handler.equals(that.handler)
              && localAux == that.localAux
              && localSlots.equals(that.localSlots));
    }

    @Override
    public int hashCode() {
      return Objects.hash(opcode, operand, text, handler, localAux, localSlots);
    }

    /** Creates an instruction with explicit operands before source location is assigned. */
    public Instruction(
        Opcode opcode, OptionalLong operand, Optional<String> text, Optional<HandlerSpec> handler) {
      this(opcode, operand, text, handler, 0, Optional.empty());
    }

    /** Creates an instruction with explicit operands and a retained source line. */
    public Instruction(
        Opcode opcode,
        OptionalLong operand,
        Optional<String> text,
        Optional<HandlerSpec> handler,
        int sourceLine) {
      this(opcode, operand, text, handler, sourceLine, Optional.empty());
    }

    /** Creates an instruction without operands. */
    public Instruction(Opcode opcode) {
      this(opcode, OptionalLong.empty(), Optional.empty(), Optional.empty(), 0);
    }

    /** Creates an instruction with one numeric operand. */
    public Instruction(Opcode opcode, long operand) {
      this(opcode, OptionalLong.of(operand), Optional.empty(), Optional.empty(), 0);
    }

    /** Creates a numeric control instruction with its stable AST path. */
    public Instruction(Opcode opcode, long operand, AstPath astPath) {
      this(
          opcode,
          OptionalLong.of(operand),
          Optional.empty(),
          Optional.empty(),
          0,
          Optional.of(astPath));
    }

    /** Creates an instruction with one text operand. */
    public Instruction(Opcode opcode, String text) {
      this(opcode, OptionalLong.empty(), Optional.of(text), Optional.empty(), 0);
    }

    /** Creates a call instruction with one text operand and its stable AST path. */
    public Instruction(Opcode opcode, String text, AstPath astPath) {
      this(
          opcode,
          OptionalLong.empty(),
          Optional.of(text),
          Optional.empty(),
          0,
          Optional.of(astPath));
    }

    /** Creates an operand-free call instruction with its stable AST path. */
    public Instruction(Opcode opcode, AstPath astPath) {
      this(
          opcode,
          OptionalLong.empty(),
          Optional.empty(),
          Optional.empty(),
          0,
          Optional.of(astPath));
    }

    /** Creates a numeric-and-text control instruction with its stable AST path. */
    public Instruction(Opcode opcode, long operand, String text, AstPath astPath) {
      this(
          opcode,
          OptionalLong.of(operand),
          Optional.of(text),
          Optional.empty(),
          0,
          Optional.of(astPath));
    }

    /** Creates an instruction with numeric and text operands. */
    public Instruction(Opcode opcode, long operand, String text) {
      this(opcode, OptionalLong.of(operand), Optional.of(text), Optional.empty(), 0);
    }

    /** Creates an explicit handler entry instruction. */
    public Instruction(HandlerSpec handler) {
      this(Opcode.ENTER_HANDLER, OptionalLong.empty(), Optional.empty(), Optional.of(handler), 0);
    }

    /** Creates an explicit handler entry instruction with its stable AST path. */
    public Instruction(HandlerSpec handler, AstPath astPath) {
      this(handler, astPath, 0);
    }

    /** Excludes selector values awaiting installation from this handler's operand depth. */
    public Instruction(HandlerSpec handler, AstPath astPath, int pendingSelectors) {
      this(
          Opcode.ENTER_HANDLER,
          pendingSelectors == 0 ? OptionalLong.empty() : OptionalLong.of(pendingSelectors),
          Optional.empty(),
          Optional.of(handler),
          0,
          Optional.of(astPath));
    }
  }

  /** Static targets and error selection for one compiled try statement. */
  public record HandlerSpec(
      int catchTarget,
      Optional<String> catchVariable,
      boolean catchesAny,
      List<String> caughtErrors,
      boolean structuredCatchBinding,
      int finallyTarget,
      int endTarget,
      int catchSlot,
      boolean dynamicErrors,
      int start) {
    /** Whether {@code instruction} lies inside the protected expression or statement. */
    public boolean encloses(int instruction) {
      return start < instruction && instruction < endTarget;
    }

    public HandlerSpec(int catchTarget, Optional<String> catchVariable, boolean catchesAny,
        List<String> caughtErrors, boolean structuredCatchBinding, int finallyTarget, int endTarget,
        int catchSlot) {
      this(catchTarget, catchVariable, catchesAny, caughtErrors, structuredCatchBinding,
          finallyTarget, endTarget, catchSlot, false, 0);
    }
    public HandlerSpec(int catchTarget, Optional<String> catchVariable, boolean catchesAny,
        List<String> caughtErrors, boolean structuredCatchBinding, int finallyTarget, int endTarget) {
      this(catchTarget, catchVariable, catchesAny, caughtErrors, structuredCatchBinding,
          finallyTarget, endTarget, -1);
    }
    public HandlerSpec {
      catchVariable = catchVariable.map(String::toLowerCase);
      caughtErrors = List.copyOf(caughtErrors);
      if (catchTarget < -1 || finallyTarget < -1 || endTarget < 0 || start < 0) {
        throw new IllegalArgumentException("invalid handler target");
      }
      if ((catchTarget == -1)
          != (catchVariable.isEmpty() && caughtErrors.isEmpty() && !catchesAny && !dynamicErrors)) {
        throw new IllegalArgumentException("invalid catch metadata");
      }
      if (catchTarget == -1 && structuredCatchBinding) {
        throw new IllegalArgumentException("catch binding requires a catch target");
      }
    }

    String disassemble() {
      String caught = catchesAny ? "ANY" : String.join(",", caughtErrors);
      return "catch="
          + catchTarget
          + ":"
          + catchVariable.orElse("-")
          + ":"
          + caught
          + ",binding="
          + (catchTarget < 0 ? "NONE" : structuredCatchBinding ? "STRUCTURED" : "ERROR")
          + ",finally="
          + finallyTarget
          + ",end="
          + endTarget;
    }
  }
}
