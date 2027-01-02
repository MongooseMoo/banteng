package world.mongoose.banteng.value;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * The elements of a MOO list. None ever changes.
 *
 * <p>Lists built up by appending share one array: each is a beginning of it, and the first append
 * to the longest one takes the next free place instead of copying everything.
 */
public final class ListElements extends AbstractList<MooValue> implements RandomAccess {
  /** Shorter lists are copied to exactly their size. */
  private static final int SHARED_SIZE = 8;

  private final MooValue[] values;
  private final int size;
  /** How much of {@link #values} its lists have taken, or null if it is not for sharing. */
  private final @Nullable AtomicInteger taken;

  private ListElements(MooValue[] values, int size, @Nullable AtomicInteger taken) {
    this.values = values;
    this.size = size;
    this.taken = taken;
  }

  /** Returns {@code elements} if they can never change, else a copy. */
  public static ListElements copyOf(List<? extends MooValue> elements) {
    if (elements instanceof ListElements unchanging) {
      return unchanging;
    }
    MooValue[] values = elements.toArray(new MooValue[0]);
    for (MooValue value : values) {
      Objects.requireNonNull(value, "list element");
    }
    return new ListElements(values, values.length, null);
  }

  ListElements append(MooValue value) {
    Objects.requireNonNull(value, "value");
    ListElements room = room(1);
    room.values[size] = value;
    return room;
  }

  ListElements appendAll(ListElements added) {
    if (added.size == 0) {
      return this;
    }
    if (size == 0) {
      return added;
    }
    ListElements room = room(added.size);
    System.arraycopy(added.values, 0, room.values, size, added.size);
    return room;
  }

  /** These elements and {@code count} places after them, for the caller alone to fill. */
  private ListElements room(int count) {
    int whole = Math.addExact(size, count);
    if (taken != null && whole <= values.length && taken.compareAndSet(size, whole)) {
      return new ListElements(values, whole, taken);
    }
    if (whole <= SHARED_SIZE) {
      return new ListElements(copy(whole), whole, null);
    }
    // One append may be the last. A second is likely to have more after it.
    int capacity = taken == null ? whole : whole + (whole >> 1);
    return new ListElements(copy(capacity), whole, new AtomicInteger(whole));
  }

  private MooValue[] copy(int length) {
    MooValue[] copy = new MooValue[length];
    System.arraycopy(values, 0, copy, 0, size);
    return copy;
  }

  ListElements with(int index, MooValue value) {
    MooValue[] replaced = copy(size);
    replaced[index] = Objects.requireNonNull(value, "value");
    return new ListElements(replaced, size, null);
  }

  @Override
  public MooValue get(int index) {
    return values[Objects.checkIndex(index, size)];
  }

  @Override
  public int size() {
    return size;
  }

  @Override
  public Object[] toArray() {
    return Arrays.copyOf(values, size, Object[].class);
  }

  @Override
  public boolean equals(@Nullable Object other) {
    if (!(other instanceof ListElements list)) {
      return super.equals(other);
    }
    return this == list || Arrays.equals(values, 0, size, list.values, 0, list.size);
  }

  @Override
  public int hashCode() {
    return super.hashCode();
  }
}
