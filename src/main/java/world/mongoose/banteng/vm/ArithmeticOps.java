package world.mongoose.banteng.vm;

import java.util.Optional;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.builtin.ValueLimits;
import world.mongoose.banteng.bytecode.BytecodeProgram.Opcode;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.BooleanValue;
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
import world.mongoose.banteng.world.WorldTxn;

/** Numeric, bitwise, equality, ordering, and membership operations. */
final class ArithmeticOps {
  private enum Ordering {
    LESS,
    EQUAL,
    GREATER,
    UNORDERED
  }

  private static final double NEGATIVE_NAN = Double.longBitsToDouble(0xfff8000000000000L);

  private ArithmeticOps() {}

  static void logicalNot(Frame frame) {
    MooValue value = frame.operandStack.pop();
    frame.operandStack.push(new IntegerValue(value.isTruthy() ? 0 : 1));
    frame.instructionPointer++;
  }

  static void membership(
      Frame frame, VmState state, WorldTxn world, ValueSemantics valueSemantics) {
    MooValue collection = frame.operandStack.pop();
    MooValue requested = frame.operandStack.pop();
    if (collection instanceof StringValue haystack && requested instanceof StringValue needle) {
      int position = haystack.indexOfIgnoringCase(needle);
      frame.operandStack.push(new IntegerValue(position < 0 ? 0 : position + 1L));
      frame.instructionPointer++;
      return;
    }
    if (!(collection instanceof ListValue || collection instanceof MapValue)) {
      // Toast execute.cc OP_IN.
      ErrorOps.typeMismatch(state, collection.type(), world, MooValue.Type.LIST, MooValue.Type.MAP);
      return;
    }
    frame.operandStack.push(new IntegerValue(valueSemantics.memberIndex(requested, collection, false)));
    frame.instructionPointer++;
  }

  static void unaryNegate(Frame frame, VmState state, WorldTxn world) {
    MooValue operand = frame.operandStack.pop();
    if (operand instanceof IntegerValue integer) {
      frame.operandStack.push(new IntegerValue(-integer.value()));
      frame.instructionPointer++;
      return;
    }
    if (operand instanceof FloatValue floating) {
      frame.operandStack.push(new FloatValue(-floating.value()));
      frame.instructionPointer++;
      return;
    }
    // Toast execute.cc OP_UNARY_MINUS.
    ErrorOps.typeMismatch(state, operand.type(), world, MooValue.Type.INTEGER, MooValue.Type.FLOAT);
  }

  static void bitwiseComplement(Frame frame, VmState state, WorldTxn world) {
    MooValue operand = frame.operandStack.pop();
    if (!(operand instanceof IntegerValue integer)) {
      // Toast execute.cc EOP_COMPLEMENT.
      ErrorOps.typeMismatch(state, operand.type(), world, MooValue.Type.INTEGER);
      return;
    }
    frame.operandStack.push(new IntegerValue(~integer.value()));
    frame.instructionPointer++;
  }

  static void bitwise(
      Opcode operation, Frame frame, VmState state, WorldTxn world) {
    MooValue rightValue = frame.operandStack.pop();
    MooValue leftValue = frame.operandStack.pop();
    if (!(leftValue instanceof IntegerValue left)
        || !(rightValue instanceof IntegerValue right)) {
      // Toast execute.cc EOP_BITAND..EOP_BITSHR: the first non-integer operand is blamed.
      ErrorOps.typeMismatch(state,
          leftValue instanceof IntegerValue ? rightValue.type() : leftValue.type(), world,
          MooValue.Type.INTEGER);
      return;
    }
    if ((operation == Opcode.BITSHL || operation == Opcode.BITSHR)
        && (right.value() < 0 || right.value() > Long.SIZE)) {
      ErrorOps.raise(state, ErrorValue.E_INVARG, world, false);
      return;
    }
    long result = bitwiseResult(operation, left.value(), right.value());
    frame.operandStack.push(new IntegerValue(result));
    frame.instructionPointer++;
  }

  private static long bitwiseResult(Opcode operation, long left, long right) {
    return switch (operation) {
      case BITOR -> left | right;
      case BITAND -> left & right;
      case BITXOR -> left ^ right;
      case BITSHL -> right == Long.SIZE ? 0 : left << right;
      case BITSHR -> right == Long.SIZE ? 0 : left >>> right;
      default -> throw new IllegalArgumentException("unsupported arithmetic opcode: " + operation);
    };
  }

  static void arithmetic(
      Opcode operation,
      Frame frame,
      VmState state,
      WorldTxn world,
      ValueSemantics valueSemantics) {
    MooValue rightValue = frame.operandStack.pop();
    MooValue leftValue = frame.operandStack.pop();
    if (operation == Opcode.ADD
        && leftValue instanceof StringValue left
        && rightValue instanceof StringValue right) {
      Optional<BuiltinResult> error =
          ValueLimits.stringLengthError((long) left.length() + right.length(), world);
      if (error.isPresent()) {
        if (error.orElseThrow() instanceof BuiltinResult.ErrorResult quota) {
          ErrorOps.raise(state, quota.error(), world);
        } else {
          state.abortSecondsExhaustion();
        }
        return;
      }
      frame.operandStack.push(left.concatenate(right));
      frame.instructionPointer++;
      return;
    }
    if (operation == Opcode.ADD
        && leftValue instanceof ListValue left
        && rightValue instanceof ListValue right) {
      frame.operandStack.push(left.concatenate(right));
      frame.instructionPointer++;
      return;
    }
    if (operation == Opcode.ADD && leftValue instanceof ListValue left) {
      frame.operandStack.push(left.append(rightValue));
      frame.instructionPointer++;
      return;
    }
    if (valueSemantics.promoteNumbers() && isMixedIntegerFloat(leftValue, rightValue)) {
      leftValue = promoteInteger(leftValue);
      rightValue = promoteInteger(rightValue);
    }
    if (leftValue instanceof IntegerValue left && rightValue instanceof IntegerValue right) {
      if (dividesByZero(operation, (double) right.value())) {
        ErrorOps.raise(state, ErrorValue.E_DIV, world);
        return;
      }
      if (operation == Opcode.POWER && left.value() == 0 && right.value() < 0) {
        ErrorOps.raise(state, ErrorValue.E_DIV, world);
        return;
      }
      frame.operandStack.push(new IntegerValue(integerResult(operation, left.value(), right.value())));
      frame.instructionPointer++;
      return;
    }
    if (operation == Opcode.POWER
        && leftValue instanceof FloatValue left
        && rightValue instanceof IntegerValue right) {
      pushFloatPower(frame, state, world, left.value(), (double) right.value());
      return;
    }
    if (leftValue instanceof FloatValue left && rightValue instanceof FloatValue right) {
      if (dividesByZero(operation, right.value())) {
        ErrorOps.raise(state, ErrorValue.E_DIV, world);
        return;
      }
      if (operation == Opcode.POWER) {
        pushFloatPower(frame, state, world, left.value(), right.value());
      } else if (operation == Opcode.REMAINDER) {
        frame.operandStack.push(new FloatValue(mooRemainder(left.value(), right.value())));
        frame.instructionPointer++;
      } else {
        pushFiniteFloat(frame, state, world, floatResult(operation, left.value(), right.value()));
      }
      return;
    }
    if (operation == Opcode.ADD) {
      addTypeMismatch(state, leftValue.type(), rightValue.type(), world);
    } else if (operation == Opcode.POWER) {
      // Toast EOP_EXP pushes do_power's plain error (execute.cc EOP_EXP).
      ErrorOps.raise(state, ErrorValue.E_TYPE, world);
    } else {
      // Toast execute.cc OP_MULT..OP_MOD: the first non-number operand is blamed, else the
      // right one (an integer/float mix).
      ErrorOps.typeMismatch(state,
          isNumber(leftValue) ? rightValue.type() : leftValue.type(), world,
          MooValue.Type.INTEGER, MooValue.Type.FLOAT);
    }
  }

  /**
   * Toast's OP_ADD mismatch selection, which treats the left operand as the wanted type
   * (execute.cc OP_ADD, the PUSH_TYPE_MISMATCH chain after the operation fails).
   */
  private static void addTypeMismatch(
      VmState state, MooValue.Type left, MooValue.Type right, WorldTxn world) {
    boolean leftNumber = left == MooValue.Type.INTEGER || left == MooValue.Type.FLOAT;
    boolean rightNumber = right == MooValue.Type.INTEGER || right == MooValue.Type.FLOAT;
    if (left == MooValue.Type.STRING) {
      ErrorOps.typeMismatch(state, right, world, MooValue.Type.STRING);
    } else if (right == MooValue.Type.STRING && !leftNumber) {
      ErrorOps.typeMismatch(state, left, world, MooValue.Type.STRING);
    } else if (leftNumber) {
      ErrorOps.typeMismatch(state, right, world, left);
    } else if (rightNumber) {
      ErrorOps.typeMismatch(state, left, world, right);
    } else {
      ErrorOps.typeMismatch(
          state, left, world, MooValue.Type.INTEGER, MooValue.Type.FLOAT, MooValue.Type.STRING);
    }
  }

  private static boolean dividesByZero(Opcode operation, double right) {
    return (operation == Opcode.DIVIDE || operation == Opcode.REMAINDER)
        && right == 0.0;
  }

  private static long integerResult(Opcode operation, long left, long right) {
    return switch (operation) {
      case ADD -> left + right;
      case SUBTRACT -> left - right;
      case MULTIPLY -> left * right;
      case DIVIDE -> left / right;
      case REMAINDER -> Math.floorMod(left, right);
      case POWER -> integerPower(left, right);
      default -> throw new IllegalArgumentException("unsupported arithmetic opcode: " + operation);
    };
  }

  private static double floatResult(Opcode operation, double left, double right) {
    return switch (operation) {
      case ADD -> left + right;
      case SUBTRACT -> left - right;
      case MULTIPLY -> left * right;
      case DIVIDE -> left / right;
      default -> throw new IllegalArgumentException("unsupported arithmetic opcode: " + operation);
    };
  }

  /**
   * Toast numbers.cc do_modulus: fmod(fmod(n, d) + d, d), which unlike the other operations may be
   * a NaN. Java's double % is C fmod but leaves the sign of a NaN open: C keeps that of a NaN
   * operand, and x86-64 makes a new one negative.
   */
  private static double mooRemainder(double left, double right) {
    double result = ((left % right) + right) % right;
    if (!Double.isNaN(result)) {
      return result;
    }
    return Double.isNaN(left) ? left : Double.isNaN(right) ? right : NEGATIVE_NAN;
  }

  private static void pushFiniteFloat(
      Frame frame, VmState state, WorldTxn world, double result) {
    if (!Double.isFinite(result)) {
      ErrorOps.raise(state, ErrorValue.E_FLOAT, world);
      return;
    }
    frame.operandStack.push(new FloatValue(result));
    frame.instructionPointer++;
  }

  private static void pushFloatPower(
      Frame frame, VmState state, WorldTxn world, double base, double exponent) {
    if (base == 0.0 && exponent < 0.0) {
      ErrorOps.raise(state, ErrorValue.E_DIV, world);
      return;
    }
    double result = Math.pow(base, exponent);
    if (result == 0.0 && base != 0.0 && Double.isFinite(base) && Double.isFinite(exponent)) {
      ErrorOps.raise(state, ErrorValue.E_FLOAT, world);
      return;
    }
    pushFiniteFloat(frame, state, world, result);
  }

  private static long integerPower(long base, long exponent) {
    if (exponent < 0) {
      if (base == 1 || base == -1) {
        return (exponent & 1) == 0 ? 1 : base;
      }
      return 0;
    }
    long result = 1;
    long factor = base;
    long remaining = exponent;
    while (remaining != 0) {
      if ((remaining & 1) != 0) {
        result *= factor;
      }
      factor *= factor;
      remaining >>>= 1;
    }
    return result;
  }

  static void equality(
      Opcode operation, Frame frame, ValueSemantics valueSemantics) {
    MooValue right = frame.operandStack.pop();
    MooValue left = frame.operandStack.pop();
    boolean equal = valueSemantics.equal(left, right, false);
    if (operation == Opcode.NOT_EQUAL) {
      equal = !equal;
    }
    frame.operandStack.push(new IntegerValue(equal ? 1 : 0));
    frame.instructionPointer++;
  }

  static void comparison(
      Opcode operation,
      Frame frame,
      VmState state,
      WorldTxn world,
      ValueSemantics valueSemantics) {
    MooValue rightValue = frame.operandStack.pop();
    MooValue leftValue = frame.operandStack.pop();
    if (valueSemantics.promoteNumbers() && isMixedIntegerFloat(leftValue, rightValue)) {
      leftValue = promoteInteger(leftValue);
      rightValue = promoteInteger(rightValue);
    }
    Optional<Ordering> optionalComparison = compare(leftValue, rightValue, valueSemantics);
    if (optionalComparison.isEmpty()) {
      if (isNumber(leftValue) && isNumber(rightValue)) {
        // Toast compare_numbers refuses an integer/float mix with a plain E_TYPE.
        ErrorOps.raise(state, ErrorValue.E_TYPE, world);
      } else {
        // Toast execute.cc OP_LT..OP_GE: the right operand is blamed against the left's type.
        ErrorOps.typeMismatch(state, rightValue.type(), world, leftValue.type());
      }
      return;
    }
    Ordering comparison = optionalComparison.orElseThrow();
    boolean result = comparisonResult(operation, comparison);
    frame.operandStack.push(new IntegerValue(result ? 1 : 0));
    frame.instructionPointer++;
  }

  private static Optional<Ordering> compare(
      MooValue leftValue, MooValue rightValue, ValueSemantics semantics) {
    // Toast execute.cc OP_LT..OP_GE: mismatched types, lists and maps raise E_TYPE; any
    // other same-type pair it does not order (BOOL, WAIF, ANON) compares as equal.
    if (leftValue.type() != rightValue.type()
        || leftValue instanceof ListValue
        || leftValue instanceof MapValue) {
      return Optional.empty();
    }
    if (!(leftValue instanceof IntegerValue || leftValue instanceof ObjectValue
        || leftValue instanceof FloatValue || leftValue instanceof ErrorValue
        || leftValue instanceof StringValue)) {
      return Optional.of(Ordering.EQUAL);
    }
    if (leftValue instanceof FloatValue left
        && (Double.isNaN(left.value()) || Double.isNaN(((FloatValue) rightValue).value()))) {
      return Optional.of(Ordering.UNORDERED);
    }
    return Optional.of(ordering(semantics.compare(leftValue, rightValue, false)));
  }

  private static Ordering ordering(int comparison) {
    if (comparison < 0) {
      return Ordering.LESS;
    }
    return comparison > 0 ? Ordering.GREATER : Ordering.EQUAL;
  }

  private static boolean comparisonResult(Opcode operation, Ordering comparison) {
    return switch (operation) {
      case LESS_THAN -> comparison == Ordering.LESS;
      case LESS_THAN_OR_EQUAL ->
          comparison == Ordering.LESS || comparison == Ordering.EQUAL;
      case GREATER_THAN -> comparison == Ordering.GREATER;
      case GREATER_THAN_OR_EQUAL ->
          comparison == Ordering.GREATER || comparison == Ordering.EQUAL;
      default -> throw new IllegalArgumentException("unsupported arithmetic opcode: " + operation);
    };
  }

  private static boolean isNumber(MooValue value) {
    return value instanceof IntegerValue || value instanceof FloatValue;
  }

  private static boolean isMixedIntegerFloat(MooValue left, MooValue right) {
    return (left instanceof IntegerValue && right instanceof FloatValue)
        || (left instanceof FloatValue && right instanceof IntegerValue);
  }

  private static MooValue promoteInteger(MooValue value) {
    return value instanceof IntegerValue integer ? new FloatValue((double) integer.value()) : value;
  }

}
