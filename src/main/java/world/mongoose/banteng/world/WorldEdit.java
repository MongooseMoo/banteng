package world.mongoose.banteng.world;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;

/** The record replacements of one structural change, read through to the revision it began from. */
final class WorldEdit {
  private final Overlay<Long, WorldObject> objects;
  private final Overlay<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects;

  /** Begins an edit which adds every record it reads to the given read sets. */
  WorldEdit(World world, Set<Long> objectReads, Set<AnonymousObjectValue> anonymousReads) {
    objects = new Overlay<>(world.objects(), objectReads);
    anonymousObjects = new Overlay<>(world.anonymousObjects(), anonymousReads);
  }

  Overlay<Long, WorldObject> objects() {
    return objects;
  }

  Overlay<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects() {
    return anonymousObjects;
  }

  void put(WorldObject object) {
    objects.put(object.id(), object);
  }

  /** Replaced, added and removed records over one immutable base. */
  static final class Overlay<K, V> {
    private final Map<K, V> base;
    private final Set<K> reads;
    private final Set<K> changed = new LinkedHashSet<>();
    private final Map<K, V> replacements = new HashMap<>();

    private Overlay(Map<K, V> base, Set<K> reads) {
      this.base = base;
      this.reads = reads;
    }

    /** Returns the current record and makes it a read dependency of the transaction. */
    @Nullable V get(K key) {
      reads.add(key);
      return peek(key);
    }

    /** Returns the current record without making it a read dependency. */
    @Nullable V peek(K key) {
      return changed.contains(key) ? replacements.get(key) : base.get(key);
    }

    void put(K key, V value) {
      changed.add(key);
      replacements.put(key, value);
    }

    void remove(K key) {
      changed.add(key);
      replacements.remove(key);
    }

    /** The records before this edit. */
    Map<K, V> base() {
      return base;
    }

    /** The keys this edit replaced, added or removed, in first-change order. */
    Set<K> changed() {
      return changed;
    }

    /** The edited records as a revision of the base. */
    Map<K, V> applied() {
      return WorldRecords.updated(base, changed, replacements);
    }
  }
}
