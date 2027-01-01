package world.mongoose.banteng.world;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.Objects;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.value.MooValue;

/** Owned immutable ordered records, shared by world revisions and their snapshots. */
final class WorldRecords<K, V> extends AbstractMap<K, V> {
  /** Past this many replaced records the base is copied, so that reads seldom need two lookups. */
  private static final int MAX_REPLACEMENTS = 4096;
  /** Past this many new and removed keys it is copied too: each change copies their lists. */
  private static final int MAX_KEY_CHANGES = 128;
  private final Map<K, V> records;
  // Replacements of base records and records new to this revision; ADDED lists the new keys in
  // insertion order, iterated after the base, as a LinkedHashMap orders a newly put key.
  private final SharingMap<K, V> replacements;
  private final List<K> added;
  // Base keys this revision removed; they are skipped by every read and iteration.
  private final Set<K> removed;
  private final long greatestObjectId;
  // Computed on first read: a scan of every record, needed once per collection pass, not per write.
  private volatile @Nullable List<MooValue> collectibleRoots;
  private final GraphVersion collectibleGraph;

  /** The record writes that changed the collectible graph since the previous version, newest last. */
  static final class GraphVersion {
    // A safety bound for worlds whose collector never prunes; the collector cuts the chain behind
    // the oldest revision it caches (forgetHistoryBefore), which is what normally bounds it.
    private static final int MAX_DEPTH = 1 << 16;
    private volatile @Nullable GraphVersion previous;
    private final List<Change> changes;
    private final int depth;

    private GraphVersion(@Nullable GraphVersion previous, List<Change> changes) {
      // A bounded chain keeps old records from being retained without limit.
      if (previous != null && previous.depth < MAX_DEPTH) {
        this.previous = previous;
        this.depth = previous.depth + 1;
      } else {
        this.previous = null;
        this.depth = 0;
      }
      this.changes = changes;
    }
  }

  /** One record's state before and after a write; null marks absence. */
  record Change(Object key, @Nullable Object before, @Nullable Object after) {}

  private WorldRecords(
      Map<K, V> owned, SharingMap<K, V> replacements, List<K> added, Set<K> removed,
      long greatestObjectId, @Nullable List<MooValue> collectibleRoots,
      GraphVersion collectibleGraph) {
    records = Collections.unmodifiableMap(owned);
    this.replacements = replacements;
    this.added = added;
    this.removed = removed;
    this.greatestObjectId = greatestObjectId;
    this.collectibleRoots = collectibleRoots;
    this.collectibleGraph = collectibleGraph;
  }

  static <K, V> WorldRecords<K, V> copyOf(Map<K, V> records) {
    if (records instanceof WorldRecords<K, V> owned) return owned;
    LinkedHashMap<K, V> copy = new LinkedHashMap<>(records);
    long greatest = -1;
    for (K key : copy.keySet()) {
      if (key instanceof Long id) greatest = Math.max(greatest, id);
    }
    return new WorldRecords<>(
        copy, SharingMap.empty(), List.of(), Set.of(), greatest, null, new GraphVersion(null, List.of()));
  }

  static <K, V> WorldRecords<K, V> with(Map<K, V> records, K key, V value) {
    WorldRecords<K, V> original = copyOf(records);
    V before = original.get(key);
    // Replacing a record leaves the keys and their order alone.
    if (before != null && original.replacements.size() < MAX_REPLACEMENTS) {
      return original.revised(
          original.records, original.replacements.with(key, value), original.added, original.removed,
          original.greatestObjectId,
          changesGraph(key, before, value)
              ? List.of(new Change(key, before, value)) : List.of());
    }
    return updated(original, Set.of(key), Map.of(key, value));
  }

  static long greatestObjectId(Map<Long, WorldObject> records) {
    if (records instanceof WorldRecords<Long, WorldObject> owned) return owned.greatestObjectId;
    long greatest = -1;
    for (long id : records.keySet()) greatest = Math.max(greatest, id);
    return greatest;
  }

  /**
   * Returns {@code replacement} as a revision of {@code previous}: the keys whose records differ
   * by identity go through {@link #updated}, so the collectible graph keeps its change chain.
   */
  @SuppressWarnings("ReferenceEquality")
  static <K, V> WorldRecords<K, V> derived(Map<K, V> previous, Map<K, V> replacement) {
    if (replacement instanceof WorldRecords<K, V> owned) return owned;
    Set<K> changed = new LinkedHashSet<>();
    for (Map.Entry<K, V> entry : replacement.entrySet()) {
      if (previous.get(entry.getKey()) != entry.getValue()) changed.add(entry.getKey());
    }
    for (K key : previous.keySet()) {
      if (!replacement.containsKey(key)) changed.add(key);
    }
    Map<K, V> replacements = new HashMap<>();
    for (K key : changed) {
      V value = replacement.get(key);
      if (value != null) replacements.put(key, value);
    }
    return updated(previous, changed, replacements);
  }

  static <K, V> WorldRecords<K, V> updated(
      Map<K, V> records, Set<K> changed, Map<K, V> replacements) {
    WorldRecords<K, V> original = copyOf(records);
    if (changed.isEmpty()) return original;
    if (changed.size() <= MAX_REPLACEMENTS) {
      SharingMap<K, V> overlay = original.replacements;
      List<K> added = new ArrayList<>(original.added);
      Set<K> removed = new HashSet<>(original.removed);
      long greatest = original.greatestObjectId;
      boolean overlaid = true;
      List<Change> edgeChanges = new ArrayList<>();
      for (K key : changed) {
        V value = replacements.get(key);
        V before = original.get(key);
        if (value == null) {
          if (before == null) continue;
          // Recomputing the greatest number needs every key: leave that to a copy.
          if (key instanceof Long id && id == greatest) {
            overlaid = false;
            break;
          }
          overlay = overlay.without(key);
          if (!added.remove(key)) removed.add(key);
        } else {
          if (before == null) {
            // A removed base key put back moves to the end: leave that order to a copy.
            if (removed.contains(key)) {
              overlaid = false;
              break;
            }
            added.add(key);
            if (key instanceof Long id) greatest = Math.max(greatest, id);
          }
          overlay = overlay.with(key, value);
        }
        if (changesGraph(key, before, value)) edgeChanges.add(new Change(key, before, value));
      }
      if (overlaid && overlay.size() <= MAX_REPLACEMENTS
          && added.size() + removed.size() <= MAX_KEY_CHANGES) {
        return original.revised(original.records, overlay, List.copyOf(added),
            Set.copyOf(removed), greatest, edgeChanges);
      }
    }
    Map<K, V> copy = new LinkedHashMap<>(original);
    long greatest = original.greatestObjectId;
    boolean removedGreatest = false;
    List<Change> edgeChanges = new ArrayList<>();
    for (K key : changed) {
      V replacement = replacements.get(key);
      V before = original.get(key);
      if (changesGraph(key, before, replacement)) {
        edgeChanges.add(new Change(key, before, replacement));
      }
      if (replacement == null) {
        copy.remove(key);
        if (key instanceof Long id && id == greatest) removedGreatest = true;
      } else {
        copy.put(key, replacement);
        if (key instanceof Long id) greatest = Math.max(greatest, id);
      }
    }
    if (removedGreatest) {
      greatest = -1;
      for (K key : copy.keySet()) {
        if (key instanceof Long id) greatest = Math.max(greatest, id);
      }
    }
    return original.revised(copy, SharingMap.empty(), List.of(), Set.of(), greatest, edgeChanges);
  }

  private WorldRecords<K, V> revised(Map<K, V> base, SharingMap<K, V> overlay, List<K> addedKeys,
      Set<K> removedKeys, long greatest, List<Change> edgeChanges) {
    if (!edgeChanges.isEmpty()) {
      return new WorldRecords<>(base, overlay, addedKeys, removedKeys, greatest, null,
          new GraphVersion(collectibleGraph, List.copyOf(edgeChanges)));
    }
    return new WorldRecords<>(
        base, overlay, addedKeys, removedKeys, greatest, collectibleRoots, collectibleGraph);
  }

  static List<MooValue> collectibleRoots(Map<Long, WorldObject> objects) {
    WorldRecords<Long, WorldObject> owned = copyOf(objects);
    List<MooValue> roots = owned.collectibleRoots;
    if (roots == null) {
      roots = collectPermanentRoots(owned.entrySet(), owned.greatestObjectId);
      owned.collectibleRoots = roots;
    }
    return roots;
  }

  static Object collectibleGraph(Map<?, ?> records) {
    return copyOf(records).collectibleGraph;
  }

  /** Drops the change history older than {@code version}, so its records can be reclaimed. */
  static void forgetHistoryBefore(Object version) {
    if (version instanceof GraphVersion graph) graph.previous = null;
  }

  /**
   * Returns each record whose collectible edges changed between two versions of one map, with its
   * state at {@code earlier} and at {@code later}, or empty when {@code earlier} is not on
   * {@code later}'s retained chain.
   */
  static Optional<List<Change>> changesSince(Object later, Object earlier) {
    if (!(later instanceof GraphVersion newest) || !(earlier instanceof GraphVersion oldest)) {
      return Optional.empty();
    }
    // Walk newest to oldest: the first after seen is the latest, each before seen replaces the
    // previous one, so the last before kept is the state at EARLIER.
    Map<Object, Change> net = new LinkedHashMap<>();
    for (GraphVersion version = newest; version != oldest; version = version.previous) {
      if (version == null) return Optional.empty();
      for (int index = version.changes.size() - 1; index >= 0; index--) {
        Change change = version.changes.get(index);
        Change kept = net.get(change.key());
        net.put(change.key(), new Change(change.key(), change.before(),
            kept == null ? change.after() : kept.after()));
      }
    }
    return Optional.of(List.copyOf(net.values()));
  }


  /** Whether a write changed a record's collectible edges, or made or freed a collectible body. */
  private static boolean changesGraph(Object key, @Nullable Object before, @Nullable Object after) {
    return (key instanceof MooValue && (before == null) != (after == null))
        || !sameCollectibleEdges(before, after);
  }

  private static boolean sameCollectibleEdges(@Nullable Object before, @Nullable Object after) {
    if (before instanceof WorldObject previousObject && after instanceof WorldObject nextObject
        && (previousObject.lastMove().containsCollectibleReferences()
            || nextObject.lastMove().containsCollectibleReferences())
        && !previousObject.lastMove().equals(nextObject.lastMove())) {
      return false;
    }
    List<WorldProperty> previous = collectibleProperties(before);
    List<WorldProperty> next = collectibleProperties(after);
    if (previous.size() != next.size()) return false;
    for (int index = 0; index < previous.size(); index++) {
      if (!previous.get(index).value().equals(next.get(index).value())) return false;
    }
    return true;
  }

  private static List<WorldProperty> collectibleProperties(@Nullable Object value) {
    return switch (value) {
      case PropertyHolder holder -> holder.collectibleProperties();
      case WorldWaif waif -> waif.collectibleProperties();
      case null, default -> List.of();
    };
  }

  private static List<MooValue> collectPermanentRoots(
      Set<? extends Entry<?, ?>> entries, long greatestObjectId) {
    if (greatestObjectId == -1) return List.of();
    Set<MooValue> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    List<MooValue> roots = new ArrayList<>();
    for (Entry<?, ?> entry : entries) {
      if (entry.getValue() instanceof WorldObject object) {
        for (WorldProperty property : object.collectibleProperties()) {
          if (seen.add(property.value())) roots.add(property.value());
        }
        // An anonymous object recorded in last_move stays reachable from its permanent object.
        MooValue lastMove = object.lastMove();
        if (lastMove.containsCollectibleReferences() && seen.add(lastMove)) roots.add(lastMove);
      }
    }
    return List.copyOf(roots);
  }

  @Override
  public Set<Entry<K, V>> entrySet() {
    if (replacements.size() == 0 && removed.isEmpty()) return records.entrySet();
    return Collections.unmodifiableSet(new AbstractSet<>() {
      @Override
      public Iterator<Entry<K, V>> iterator() {
        Stream<Entry<K, V>> base = records.entrySet().stream()
            .filter(entry -> removed.isEmpty() || !removed.contains(entry.getKey()))
            .map(entry -> {
          V replacement = replacements.get(entry.getKey());
          return replacement == null ? entry : Map.entry(entry.getKey(), replacement);
        });
        Stream<Entry<K, V>> appended = added.stream()
            .map(key -> Map.entry(key, Objects.requireNonNull(replacements.get(key))));
        return Stream.concat(base, appended).iterator();
      }

      @Override
      public int size() {
        return WorldRecords.this.size();
      }
    });
  }

  @Override
  public Set<K> keySet() {
    if (added.isEmpty() && removed.isEmpty()) return records.keySet();
    return Collections.unmodifiableSet(new AbstractSet<>() {
      @Override
      public Iterator<K> iterator() {
        Stream<K> base = records.keySet().stream()
            .filter(key -> removed.isEmpty() || !removed.contains(key));
        return Stream.concat(base, added.stream()).iterator();
      }

      @Override
      public boolean contains(@Nullable Object key) {
        return containsKey(key);
      }

      @Override
      public int size() {
        return WorldRecords.this.size();
      }
    });
  }

  @Override
  public @Nullable V get(@Nullable Object key) {
    V replacement = replacements.get(key);
    if (replacement != null) return replacement;
    return !removed.isEmpty() && removed.contains(key) ? null : records.get(key);
  }

  @Override
  public boolean containsKey(@Nullable Object key) {
    return get(key) != null;
  }

  @Override
  public int size() {
    return records.size() - removed.size() + added.size();
  }
}
