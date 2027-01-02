package world.mongoose.banteng.vm;

import java.util.List;
import java.util.Optional;
import world.mongoose.banteng.bytecode.BytecodeProgram.Instruction;
import world.mongoose.banteng.bytecode.BytecodeProgram.Opcode;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.NoneValue;
import world.mongoose.banteng.value.ValueSemantics;
import world.mongoose.banteng.vm.VmState.Frame;
import world.mongoose.banteng.vm.VmState.IndexContext;
import world.mongoose.banteng.vm.VmState.RangeCursor;

/**
 * Runs the commonest instructions in their commonest cases without leaving one small loop.
 *
 * <p>A case here only looks at its operands until it is sure to finish the instruction. Anything
 * else, every error and limit included, is left untouched for {@link MooVm}, which does every
 * instruction whole.
 */
final class FastOps {
  private FastOps() {}

  /** Runs instructions of {@code frame} up to the first one that needs the whole interpreter. */
  static void run(Frame frame, TaskBudget budget, ValueSemantics semantics) {
    List<Instruction> code = frame.program.instructions();
    OperandStack stack = frame.operandStack;
    MooValue[] locals = frame.locals;
    int next = frame.instructionPointer;
    while (next < code.size()) {
      Instruction instruction = code.get(next);
      int ticks = instruction.ticks();
      if (!budget.canSpend(ticks)) {
        break;
      }
      int after = next + 1;
      Opcode opcode = instruction.opcode();
      switch (opcode) {
        case PUSH_INTEGER, PUSH_FLOAT, PUSH_STRING, PUSH_OBJECT, PUSH_ERROR ->
            stack.push(instruction.constant());
        case LOAD_LOCAL, PUSH_CLEAR -> {
          int slot = instruction.intOperand();
          if (slot < 0 || locals[slot] == NoneValue.NONE) {
            after = -1;
          } else {
            stack.push(locals[slot]);
            if (opcode == Opcode.PUSH_CLEAR) locals[slot] = NoneValue.NONE;
          }
        }
        case STORE_LOCAL -> {
          int slot = instruction.intOperand();
          if (slot < 0) {
            after = -1;
          } else {
            locals[slot] = stack.pop();
          }
        }
        case DUP -> stack.push(stack.top());
        case POP -> stack.pop();
        case NOT -> stack.replaceTop(new IntegerValue(stack.top().isTruthy() ? 0 : 1));
        case EQUAL, NOT_EQUAL -> {
          boolean equal = semantics.equal(stack.second(), stack.top(), false);
          stack.replaceTwo(new IntegerValue(equal == (opcode == Opcode.EQUAL) ? 1 : 0));
        }
        case ADD, SUBTRACT, LESS_THAN, LESS_THAN_OR_EQUAL, GREATER_THAN, GREATER_THAN_OR_EQUAL -> {
          if (stack.second() instanceof IntegerValue left
              && stack.top() instanceof IntegerValue right) {
            stack.replaceTwo(new IntegerValue(result(opcode, left.value(), right.value())));
          } else {
            after = -1;
          }
        }
        case ENTER_INDEX -> frame.indexCollections.push(
            new IndexContext(stack.top(), Optional.empty(), stack.size()));
        case INDEX -> {
          if (instruction.operand().isEmpty() && stack.second() instanceof ListValue list
              && stack.top() instanceof IntegerValue index
              && index.value() >= 1 && index.value() <= list.size()) {
            frame.indexCollections.pop();
            stack.replaceTwo(list.elements().get((int) index.value() - 1));
          } else {
            after = -1;
          }
        }
        case JUMP -> after = instruction.astPath().isEmpty() ? instruction.intOperand() : -1;
        case JUMP_IF_FALSE -> {
          if (!stack.pop().isTruthy()) after = instruction.intOperand();
        }
        case JUMP_IF_TRUE -> {
          if (stack.pop().isTruthy()) after = instruction.intOperand();
        }
        case ITERATE_RANGE -> {
          if (!(frame.loopAt(next) instanceof RangeCursor range && range.advance(locals, instruction))) {
            after = -1;
          }
        }
        default -> after = -1;
      }
      if (after < 0) {
        break;
      }
      budget.spend(ticks);
      next = after;
    }
    frame.instructionPointer = next;
  }

  private static long result(Opcode opcode, long left, long right) {
    return switch (opcode) {
      case ADD -> left + right;
      case SUBTRACT -> left - right;
      case LESS_THAN -> left < right ? 1 : 0;
      case LESS_THAN_OR_EQUAL -> left <= right ? 1 : 0;
      case GREATER_THAN -> left > right ? 1 : 0;
      case GREATER_THAN_OR_EQUAL -> left >= right ? 1 : 0;
      default -> throw new IllegalArgumentException("not done here: " + opcode);
    };
  }
}
