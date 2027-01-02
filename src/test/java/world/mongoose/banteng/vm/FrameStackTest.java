package world.mongoose.banteng.vm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayDeque;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Random;
import org.junit.jupiter.api.Test;

final class FrameStackTest {
  @Test
  void itHoldsWhatADequeHolds() {
    Random random = new Random(7);
    FrameStack<Integer> stack = new FrameStack<>();
    ArrayDeque<Integer> deque = new ArrayDeque<>();
    for (int step = 0; step < 5000; step++) {
      switch (random.nextInt(step % 500 < 250 ? 5 : 9)) {
        case 0, 1, 2 -> {
          stack.push(step);
          deque.push(step);
        }
        case 3 -> {
          stack.addAll(List.of(step, -step));
          deque.addAll(List.of(step, -step));
        }
        case 4 -> {
          if (random.nextInt(50) == 0) {
            stack.clear();
            deque.clear();
          }
        }
        default -> {
          if (!deque.isEmpty()) {
            assertEquals(deque.getFirst(), stack.getFirst());
            assertEquals(deque.pop(), stack.pop());
          }
        }
      }
      assertEquals(deque.size(), stack.size());
      assertEquals(List.copyOf(deque), List.copyOf(stack));
    }
  }

  @Test
  void anEmptyOneHasNothingToTake() {
    FrameStack<Integer> stack = new FrameStack<>();
    assertThrows(NoSuchElementException.class, stack::pop);
    assertThrows(NoSuchElementException.class, stack::getFirst);
    assertThrows(NoSuchElementException.class, () -> stack.iterator().next());
  }
}
