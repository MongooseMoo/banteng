package world.mongoose.banteng.world;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * An immutable hash map whose changed copies share what did not change: a tree of 32-way nodes
 * taken five bits of the key's hash at a time, of which a change copies one path.
 */
final class SharingMap<K, V> {
  private static final int BITS = 5;
  private static final int WIDTH = 1 << BITS;
  private static final SharingMap<?, ?> EMPTY = new SharingMap<>(new Object[WIDTH], 0);

  /** Each place holds nothing, an {@link Entry}, or a deeper node. */
  private final @Nullable Object[] root;
  private final int size;

  /** One key, and any others whose whole hash is the same. */
  private record Entry(int hash, Object key, Object value, @Nullable Entry next) {}

  private SharingMap(@Nullable Object[] root, int size) {
    this.root = root;
    this.size = size;
  }

  @SuppressWarnings("unchecked") // it holds nothing of either type
  static <K, V> SharingMap<K, V> empty() {
    return (SharingMap<K, V>) EMPTY;
  }

  int size() {
    return size;
  }

  @SuppressWarnings("unchecked") // only with() stores values
  @Nullable V get(@Nullable Object key) {
    if (size == 0 || key == null) return null;
    int hash = hash(key);
    @Nullable Object[] node = root;
    for (int shift = 0; ; shift += BITS) {
      Object place = node[(hash >>> shift) & (WIDTH - 1)];
      if (place instanceof Entry entry) {
        Entry found = find(entry, hash, key);
        return found == null ? null : (V) found.value();
      }
      if (place == null) return null;
      node = (@Nullable Object[]) place;
    }
  }

  SharingMap<K, V> with(K key, V value) {
    int hash = hash(key);
    boolean present = get(key) != null;
    return new SharingMap<>(
        put(root, 0, new Entry(hash, key, Objects.requireNonNull(value), null)),
        present ? size : size + 1);
  }

  SharingMap<K, V> without(K key) {
    return get(key) == null ? this : new SharingMap<>(remove(root, 0, hash(key), key), size - 1);
  }

  private static @Nullable Object[] put(@Nullable Object[] node, int shift, Entry added) {
    @Nullable Object[] copy = node.clone();
    int at = (added.hash() >>> shift) & (WIDTH - 1);
    Object place = copy[at];
    if (place == null) {
      copy[at] = added;
    } else if (place instanceof Entry entry) {
      if (entry.hash() == added.hash()) {
        copy[at] = new Entry(
            added.hash(), added.key(), added.value(), chainWithout(entry, added.key()));
      } else {
        @Nullable Object[] deeper = new Object[WIDTH];
        deeper[(entry.hash() >>> (shift + BITS)) & (WIDTH - 1)] = entry;
        copy[at] = put(deeper, shift + BITS, added);
      }
    } else {
      copy[at] = put((@Nullable Object[]) place, shift + BITS, added);
    }
    return copy;
  }

  private static @Nullable Object[] remove(
      @Nullable Object[] node, int shift, int hash, Object key) {
    @Nullable Object[] copy = node.clone();
    int at = (hash >>> shift) & (WIDTH - 1);
    Object place = Objects.requireNonNull(copy[at]);
    copy[at] = place instanceof Entry entry
        ? chainWithout(entry, key) : remove((@Nullable Object[]) place, shift + BITS, hash, key);
    return copy;
  }

  private static @Nullable Entry find(Entry first, int hash, Object key) {
    for (Entry entry = first; entry != null; entry = entry.next()) {
      if (entry.hash() == hash && entry.key().equals(key)) return entry;
    }
    return null;
  }

  private static @Nullable Entry chainWithout(@Nullable Entry entry, Object key) {
    if (entry == null) return null;
    if (entry.key().equals(key)) return entry.next();
    return new Entry(entry.hash(), entry.key(), entry.value(), chainWithout(entry.next(), key));
  }

  private static int hash(Object key) {
    int hash = key.hashCode();
    return hash ^ (hash >>> 16);
  }
}
