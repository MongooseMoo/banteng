package world.mongoose.banteng.world;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.WaifValue;

/** An immutable public view of one committed or transaction-local world revision. */
public record WorldSnapshot(
    long revision,
    List<Long> players,
    Map<Long, WorldObject> objects,
    long lastUsedObjectId,
    Map<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects,
    Map<WaifValue, WorldWaif> waifs,
    List<MooValue> pendingFinalization) {
  /** Takes immutable, insertion-preserving copies of the ordered world records. */
  public WorldSnapshot {
    objects = WorldRecords.copyOf(objects);
    if (lastUsedObjectId < greatestObjectId(objects)) {
      throw new IllegalArgumentException("last used object ID precedes a live object");
    }
    players = List.copyOf(players);
    anonymousObjects = WorldRecords.copyOf(anonymousObjects);
    waifs = WorldRecords.copyOf(waifs);
    pendingFinalization = List.copyOf(pendingFinalization);
  }

  /** Creates a snapshot without anonymous objects for legacy permanent-object callers. */
  public WorldSnapshot(long revision, List<Long> players, Map<Long, WorldObject> objects) {
    this(revision, players, objects, greatestObjectId(objects), Map.of(), Map.of(), List.of());
  }

  /** Creates a snapshot without WAIF bodies for existing anonymous-object callers. */
  public WorldSnapshot(
      long revision,
      List<Long> players,
      Map<Long, WorldObject> objects,
      Map<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects) {
    this(
        revision,
        players,
        objects,
        greatestObjectId(objects),
        anonymousObjects,
        Map.of(),
        List.of());
  }

  /** Creates a snapshot without pending-finalization roots. */
  public WorldSnapshot(
      long revision,
      List<Long> players,
      Map<Long, WorldObject> objects,
      Map<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects,
      Map<WaifValue, WorldWaif> waifs) {
    this(
        revision,
        players,
        objects,
        greatestObjectId(objects),
        anonymousObjects,
        waifs,
        List.of());
  }

  /** Creates a snapshot whose last-used boundary is derived from its live objects. */
  public WorldSnapshot(
      long revision,
      List<Long> players,
      Map<Long, WorldObject> objects,
      Map<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects,
      Map<WaifValue, WorldWaif> waifs,
      List<MooValue> pendingFinalization) {
    this(
        revision,
        players,
        objects,
        greatestObjectId(objects),
        anonymousObjects,
        waifs,
        pendingFinalization);
  }

  private static long greatestObjectId(Map<Long, WorldObject> objects) {
    return WorldRecords.greatestObjectId(objects);
  }

  /** Returns the permanent property roots in their first occurrence order. */
  public List<MooValue> permanentCollectibleRoots() {
    return WorldRecords.collectibleRoots(objects);
  }

  /** Identities of the immutable property edges that can affect reachability. */
  public record CollectibleGraph(Object permanent, Object anonymous, Object waifs) {}

  public CollectibleGraph collectibleGraph() {
    return new CollectibleGraph(
        WorldRecords.collectibleGraph(objects), WorldRecords.collectibleGraph(anonymousObjects),
        WorldRecords.collectibleGraph(waifs));
  }

  /**
   * One record whose collectible references differ from an earlier graph: {@code holder} is the
   * anonymous object or WAIF holding them, or empty for a permanent object; {@code added} are the
   * anonymous objects and WAIFs it now references and did not before, {@code removed} those it
   * referenced and no longer does. An anonymous object or WAIF that was made or freed between the
   * two graphs has an edit even if it referenced nothing.
   */
  public record CollectibleEdit(
      Optional<MooValue> holder, List<MooValue> added, List<MooValue> removed) {}

  /**
   * Returns the record edits between {@code earlier} and this snapshot's graph, or empty when
   * {@code earlier} is not an ancestor still retained in this snapshot's change history.
   */
  public Optional<List<CollectibleEdit>> collectibleEditsSince(CollectibleGraph earlier) {
    CollectibleGraph current = collectibleGraph();
    Optional<List<WorldRecords.Change>> permanent =
        WorldRecords.changesSince(current.permanent(), earlier.permanent());
    Optional<List<WorldRecords.Change>> anonymous =
        WorldRecords.changesSince(current.anonymous(), earlier.anonymous());
    Optional<List<WorldRecords.Change>> waif =
        WorldRecords.changesSince(current.waifs(), earlier.waifs());
    if (permanent.isEmpty() || anonymous.isEmpty() || waif.isEmpty()) return Optional.empty();
    List<CollectibleEdit> edits = new ArrayList<>();
    for (WorldRecords.Change change : permanent.orElseThrow()) {
      edits.add(edit(Optional.empty(), change));
    }
    for (WorldRecords.Change change : anonymous.orElseThrow()) {
      edits.add(edit(Optional.of((MooValue) change.key()), change));
    }
    for (WorldRecords.Change change : waif.orElseThrow()) {
      edits.add(edit(Optional.of((MooValue) change.key()), change));
    }
    return Optional.of(edits);
  }

  /**
   * Drops the change history older than {@code graph}: edits before it can no longer be asked
   * for, and the records they retained can be reclaimed.
   */
  public static void forgetCollectibleHistoryBefore(CollectibleGraph graph) {
    WorldRecords.forgetHistoryBefore(graph.permanent());
    WorldRecords.forgetHistoryBefore(graph.anonymous());
    WorldRecords.forgetHistoryBefore(graph.waifs());
  }

  private static CollectibleEdit edit(Optional<MooValue> holder, WorldRecords.Change change) {
    Set<MooValue> before = references(change.before());
    Set<MooValue> after = references(change.after());
    List<MooValue> added = new ArrayList<>();
    for (MooValue value : after) {
      if (!before.contains(value)) added.add(value);
    }
    List<MooValue> removed = new ArrayList<>();
    for (MooValue value : before) {
      if (!after.contains(value)) removed.add(value);
    }
    return new CollectibleEdit(holder, added, removed);
  }

  /**
   * The anonymous objects and WAIFs a permanent object, anonymous object or WAIF body references
   * through its collectible slots (and a permanent object's last_move), through lists and maps.
   */
  public static Set<MooValue> references(@Nullable Object record) {
    Set<MooValue> references = new LinkedHashSet<>();
    List<WorldProperty> properties = switch (record) {
      case PropertyHolder holder -> holder.collectibleProperties();
      case WorldWaif waif -> waif.collectibleProperties();
      case null, default -> List.of();
    };
    for (WorldProperty property : properties) collect(property.value(), references);
    if (record instanceof WorldObject object) collect(object.lastMove(), references);
    return references;
  }

  /** Adds the anonymous objects and WAIFs in {@code value}, through lists and maps. */
  public static void collect(MooValue value, Set<MooValue> references) {
    if (!value.containsCollectibleReferences()) return;
    switch (value) {
      case MooValue.ListValue list -> {
        for (MooValue element : list.elements()) collect(element, references);
      }
      case MooValue.MapValue map -> {
        for (Map.Entry<MooValue, MooValue> entry : map.entries().entrySet()) {
          collect(entry.getKey(), references);
          collect(entry.getValue(), references);
        }
      }
      default -> references.add(value);
    }
  }
}
