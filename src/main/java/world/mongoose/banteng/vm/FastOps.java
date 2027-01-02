package world.mongoose.banteng.vm;

import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.bytecode.BytecodeProgram.Instruction;
import world.mongoose.banteng.bytecode.BytecodeProgram.Step;
import world.mongoose.banteng.builtin.BuiltinCatalog;
import world.mongoose.banteng.builtin.ValueLimits;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.NoneValue;
import world.mongoose.banteng.value.ValueSemantics;
import world.mongoose.banteng.vm.VmState.Frame;
import world.mongoose.banteng.vm.VmState.IndexContext;
import world.mongoose.banteng.vm.VmState.LoopCursor;
import world.mongoose.banteng.vm.VmState.RangeCursor;
import world.mongoose.banteng.world.WorldTxn;

/**
 * Runs the commonest instructions in their commonest cases without leaving one small loop.
 *
 * <p>A case here only looks at its operands until it is sure to finish the instruction. Anything
 * else, every error and limit included, is left untouched for {@link MooVm}, which does every
 * instruction whole.
 */
final class FastOps {
  private FastOps() {}

  private static final IntegerValue FALSE = new IntegerValue(0);
  private static final IntegerValue TRUE = new IntegerValue(1);

  /**
   * Runs instructions of {@code frame} up to the first one that needs the whole interpreter.
   *
   * <p>The two values on top of the stack and the ticks left are held in local variables meanwhile.
   * Every value written to the stack costs a type check and the collector's bookkeeping, far more
   * than the instruction itself.
   */
  static void run(
      Frame frame, VmState state, WorldTxn world, BuiltinCatalog builtins,
      ValueSemantics semantics) {
    TaskBudget budget = state.budget();
    List<Instruction> code = frame.program.instructions();
    OperandStack stack = frame.operandStack;
    MooValue[] locals = frame.locals;
    int next = frame.instructionPointer;
    long ticksLeft = budget.remainingTicks();
    // The value on top of the stack, and the one under it, when they are not in the stack itself.
    @Nullable MooValue held = null;
    @Nullable MooValue under = null;
    // The loop met last, which the next pass of it meets again.
    int loopAt = -1;
    @Nullable LoopCursor loop = null;
    while (next < code.size()) {
      Instruction instruction = code.get(next);
      int ticks = instruction.ticks();
      if (!TaskBudget.canSpend(ticksLeft, ticks)) {
        break;
      }
      int after = next + 1;
      int step = instruction.step();
      switch (step) {
        case Step.PUSH -> {
          if (under != null) stack.push(under);
          under = held;
          held = instruction.constant();
        }
        case Step.LOAD, Step.LOAD_LAST -> {
          int slot = instruction.intOperand();
          MooValue value = locals[slot];
          if (value == NoneValue.NONE) {
            after = -1;
          } else {
            if (under != null) stack.push(under);
            under = held;
            held = value;
            if (step == Step.LOAD_LAST) locals[slot] = NoneValue.NONE;
          }
        }
        case Step.STORE -> {
          locals[instruction.intOperand()] = held != null ? held : stack.pop();
          held = under;
          under = null;
        }
        case Step.DUP -> {
          if (held == null) held = stack.pop();
          if (under != null) stack.push(under);
          under = held;
        }
        case Step.POP -> {
          if (held == null) stack.pop();
          held = under;
          under = null;
        }
        case Step.NOT -> held = (held != null ? held : stack.pop()).isTruthy() ? FALSE : TRUE;
        case Step.EQUAL, Step.NOT_EQUAL -> {
          MooValue right = held != null ? held : stack.pop();
          boolean equal = semantics.equal(under != null ? under : stack.pop(), right, false);
          held = equal == (step == Step.EQUAL) ? TRUE : FALSE;
          under = null;
        }
        case Step.ADD, Step.SUBTRACT, Step.LESS, Step.LESS_OR_EQUAL, Step.GREATER,
            Step.GREATER_OR_EQUAL -> {
          if (held == null) held = stack.pop();
          if (under == null) under = stack.pop();
          if (held instanceof IntegerValue right && under instanceof IntegerValue left) {
            held = result(step, left.value(), right.value());
            under = null;
          } else {
            after = -1;
          }
        }
        case Step.START_LIST ->
            held = ListOps.EMPTY_LIST.append(held != null ? held : stack.pop());
        case Step.ADD_TO_LIST -> {
          if (held == null) held = stack.pop();
          if (under == null) under = stack.pop();
          if (under instanceof ListValue list && ValueLimits.surelyFits(list, held)) {
            held = list.append(held);
            under = null;
          } else {
            after = -1;
          }
        }
        case Step.ENTER_INDEX -> {
          if (held == null) held = stack.pop();
          frame.indexCollections.push(new IndexContext(
              held, Optional.empty(), stack.size() + (under == null ? 1 : 2)));
        }
        case Step.INDEX -> {
          if (held == null) held = stack.pop();
          if (under == null) under = stack.pop();
          if (under instanceof ListValue list && held instanceof IntegerValue index
              && index.value() >= 1 && index.value() <= list.size()) {
            frame.indexCollections.pop();
            under = null;
            held = list.elements().get((int) index.value() - 1);
          } else {
            after = -1;
          }
        }
        case Step.CALL -> {
          if (held == null) held = stack.pop();
          MooValue value = held instanceof ListValue arguments
              ? builtins.valueOfArguments(instruction, arguments.elements()) : null;
          if (value == null) {
            after = -1;
          } else {
            held = value;
          }
        }
        case Step.GET_PROPERTY -> {
          if (held == null) held = stack.pop();
          if (under == null) under = stack.pop();
          MooValue value = PropertyOps.plainValue(under, held, state, world);
          if (value == null) {
            after = -1;
          } else {
            held = value;
            under = null;
          }
        }
        case Step.JUMP -> after = instruction.intOperand();
        case Step.JUMP_IF_FALSE -> {
          if (!(held != null ? held : stack.pop()).isTruthy()) after = instruction.intOperand();
          held = under;
          under = null;
        }
        case Step.JUMP_IF_TRUE -> {
          if ((held != null ? held : stack.pop()).isTruthy()) after = instruction.intOperand();
          held = under;
          under = null;
        }
        case Step.ITERATE_RANGE -> {
          if (next != loopAt) {
            loop = frame.loopAt(next);
            loopAt = next;
          }
          if (loop instanceof RangeCursor range && !range.isDone()) {
            locals[instruction.localSlots().getFirst()] = range.take();
          } else {
            after = -1;
          }
        }
        default -> after = -1;
      }
      if (after < 0) {
        break;
      }
      ticksLeft -= ticks;
      next = after;
    }
    if (under != null) stack.push(under);
    if (held != null) stack.push(held);
    budget.setRemainingTicks(ticksLeft);
    frame.instructionPointer = next;
  }

  private static IntegerValue result(int step, long left, long right) {
    return switch (step) {
      case Step.ADD -> new IntegerValue(left + right);
      case Step.SUBTRACT -> new IntegerValue(left - right);
      case Step.LESS -> left < right ? TRUE : FALSE;
      case Step.LESS_OR_EQUAL -> left <= right ? TRUE : FALSE;
      case Step.GREATER -> left > right ? TRUE : FALSE;
      case Step.GREATER_OR_EQUAL -> left >= right ? TRUE : FALSE;
      default -> throw new IllegalArgumentException("not done here: " + step);
    };
  }
}
