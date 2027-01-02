package world.mongoose.banteng.builtin.family;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * A map from positive numbers that lists its keys in the order of libstdc++'s
 * {@code std::unordered_map}, which ToastStunt keeps its file and SQLite handles in and which
 * file_handles() and sqlite_handles() show. A new key goes first, or first among the keys of its
 * hash bucket when there are some; growing the table adds every key again, in the order listed.
 */
final class UnorderedMap<V> {
  /** The bucket counts a growing table takes (libstdc++ _Prime_rehash_policy). */
  private static final int[] BUCKET_COUNTS = {
      13, 29, 59, 127, 257, 541, 1_109, 2_357, 5_087, 10_273, 20_753, 42_043, 85_229, 172_933, 351_061};

  private final Map<Long, V> values = new HashMap<>();
  private List<Long> order = new ArrayList<>();
  private int growth;

  @Nullable V get(long key) {
    return values.get(key);
  }

  void put(long key, V value) {
    if (values.put(key, value) != null) {
      return;
    }
    if (values.size() > BUCKET_COUNTS[growth] && growth + 1 < BUCKET_COUNTS.length) {
      growth++;
      List<Long> listed = order;
      order = new ArrayList<>(BUCKET_COUNTS[growth]);
      listed.forEach(this::link);
    }
    link(key);
  }

  private void link(long key) {
    int buckets = BUCKET_COUNTS[growth];
    for (int index = 0; index < order.size(); index++) {
      if (order.get(index) % buckets == key % buckets) {
        order.add(index, key);
        return;
      }
    }
    order.addFirst(key);
  }

  void remove(long key) {
    if (values.remove(key) != null) {
      order.remove((Long) key);
    }
  }

  int size() {
    return values.size();
  }

  /** The keys in the order the table lists them. */
  List<Long> keys() {
    return List.copyOf(order);
  }
}
