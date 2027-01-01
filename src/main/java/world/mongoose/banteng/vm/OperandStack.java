package world.mongoose.banteng.vm;

import java.util.Arrays;
import java.util.List;
import java.util.NoSuchElementException;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.NoneValue;

/** The values an activation is working on. */
final class OperandStack {
  private MooValue[] values = new MooValue[8];
  private int size;

  void push(MooValue value) {
    if (size == values.length) {
      values = Arrays.copyOf(values, 2 * size);
    }
    values[size++] = value;
  }

  MooValue pop() {
    MooValue value = top();
    values[--size] = NoneValue.NONE;
    return value;
  }

  MooValue top() {
    if (size == 0) {
      throw new NoSuchElementException("the operand stack is empty");
    }
    return values[size - 1];
  }

  /** The value under the top one. */
  MooValue second() {
    if (size < 2) {
      throw new NoSuchElementException("the operand stack has no second value");
    }
    return values[size - 2];
  }

  /** Puts one value in place of the top two. */
  void replaceTwo(MooValue value) {
    pop();
    values[size - 1] = value;
  }

  void replaceTop(MooValue value) {
    pop();
    push(value);
  }

  int size() {
    return size;
  }

  /** The values from the top down. */
  List<MooValue> topDown() {
    return List.copyOf(Arrays.asList(Arrays.copyOf(values, size)).reversed());
  }

  void restoreTopDown(List<MooValue> saved) {
    saved.reversed().forEach(this::push);
  }
}
