package world.mongoose.banteng.vm;

import java.util.AbstractCollection;
import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;

/** A stack most activations never use, so an empty one holds no room; it iterates from the top. */
final class FrameStack<T> extends AbstractCollection<T> {
  private static final Object[] NO_ROOM = {};

  private Object[] values = NO_ROOM;
  private int size;

  void push(T value) {
    makeRoom();
    values[size++] = value;
  }

  T pop() {
    T value = getFirst();
    Arrays.fill(values, size - 1, size, null);
    size--;
    return value;
  }

  /** The top value. */
  T getFirst() {
    if (size == 0) {
      throw new NoSuchElementException("the stack is empty");
    }
    return at(size - 1);
  }

  /** Puts a value under all the others. */
  @Override
  public boolean add(T value) {
    makeRoom();
    System.arraycopy(values, 0, values, 1, size);
    values[0] = value;
    size++;
    return true;
  }

  @Override
  public void clear() {
    values = NO_ROOM;
    size = 0;
  }

  @Override
  public int size() {
    return size;
  }

  @Override
  public Iterator<T> iterator() {
    return new Iterator<>() {
      private int left = size;

      @Override
      public boolean hasNext() {
        return left > 0;
      }

      @Override
      public T next() {
        if (left == 0) {
          throw new NoSuchElementException();
        }
        return at(--left);
      }
    };
  }

  private void makeRoom() {
    if (size == values.length) {
      values = Arrays.copyOf(values, Math.max(2, 2 * size));
    }
  }

  @SuppressWarnings("unchecked") // only a T is ever put in
  private T at(int index) {
    return (T) values[index];
  }
}
