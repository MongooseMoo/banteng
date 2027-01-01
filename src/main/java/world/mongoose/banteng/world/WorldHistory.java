package world.mongoose.banteng.world;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.WaifValue;

/** Owns committed revisions; all record access remains on {@link WorldTxn}. */
final class WorldHistory {
  @GuardedBy("this") private final NavigableMap<Long, World> revisions = new TreeMap<>();
  @GuardedBy("this") private final Map<Long, Integer> activeTransactions = new HashMap<>();
  @GuardedBy("this") private final VerbCache verbCache = new VerbCache();
  // Revision of the last commit that changed callable-verb resolution; every revision from it
  // on resolves verbs as the current one does, so the shared cache serves transactions based there.
  @GuardedBy("this") private long verbLookupRevision;
  @GuardedBy("this") private World current;

  WorldHistory(List<Long> players, List<WorldObject> objects) {
    this(players, objects, Map.of(), Map.of(), List.of());
  }

  WorldHistory(
      List<Long> players,
      List<WorldObject> objects,
      Map<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects) {
    this(players, objects, anonymousObjects, Map.of(), List.of());
  }

  WorldHistory(
      List<Long> players,
      List<WorldObject> objects,
      Map<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects,
      Map<WaifValue, WorldWaif> waifs) {
    this(players, objects, anonymousObjects, waifs, List.of());
  }

  WorldHistory(
      List<Long> players,
      List<WorldObject> objects,
      Map<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects,
      Map<WaifValue, WorldWaif> waifs,
      List<MooValue> pendingFinalization) {
    this(
        players,
        objects,
        anonymousObjects,
        waifs,
        pendingFinalization,
        greatestObjectId(objects));
  }

  WorldHistory(
      List<Long> players,
      List<WorldObject> objects,
      Map<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects,
      Map<WaifValue, WorldWaif> waifs,
      List<MooValue> pendingFinalization,
      long lastUsedObjectId) {
    Objects.requireNonNull(players, "players");
    Objects.requireNonNull(objects, "objects");
    Objects.requireNonNull(anonymousObjects, "anonymousObjects");
    Objects.requireNonNull(waifs, "waifs");
    Objects.requireNonNull(pendingFinalization, "pendingFinalization");
    Map<Long, WorldObject> objectsById = new LinkedHashMap<>();
    for (WorldObject object : objects) {
      Objects.requireNonNull(object, "object");
      if (objectsById.putIfAbsent(object.id(), object) != null) {
        throw new IllegalArgumentException("duplicate object #" + object.id());
      }
    }
    current =
        new World(
            new WorldRevision(0),
            players,
            objectsById,
            lastUsedObjectId,
            anonymousObjects,
            waifs,
            pendingFinalization);
    validateTopology(current);
    revisions.put(0L, current);
  }

  synchronized World retainCurrent() {
    long revision = current.revision().value();
    activeTransactions.merge(revision, 1, Math::addExact);
    emitRetention();
    return current;
  }

  synchronized World current() {
    return current;
  }

  synchronized WorldSnapshot snapshot() {
    return current.snapshot();
  }

  @SuppressWarnings("ReferenceEquality")
  synchronized VerbCache.Resolution findCallableVerb(
      WorldTxn transaction, Object receiver, String verbName) {
    // WAIF edits never matter here: a WAIF has no verbs or parents of its own.
    if (transaction.baseWorld().revision().value() < verbLookupRevision
        || transaction.callableVerbLookupChanged()) {
      return transaction.findCallableVerbUncached(receiver, verbName);
    }
    return transaction.findCallableVerbCached(receiver, verbName, verbCache);
  }

  synchronized WorldTxn.VerbCacheStats verbCacheStats() {
    return verbCache.stats();
  }

  synchronized WorldTxn.ValidationResult validate(WorldTxn transaction) {
    World base = transaction.baseWorld();
    Set<Long> conflictingRecords = conflictingRecords(transaction, base, current);
    Set<AnonymousObjectValue> conflictingAnonymousRecords =
        conflictingAnonymousRecords(transaction, base, current);
    Set<WorldTxn.ScanPredicate> conflictingPredicates =
        conflictingPredicates(transaction, base, current);
    return new WorldTxn.ValidationResult(
        current.revision().value(),
        conflictingRecords,
        conflictingAnonymousRecords,
        conflictingWaifs(transaction, base, current),
        conflictingPredicates);
  }

  synchronized WorldTxn.CommitResult publish(WorldTxn transaction) {
    WorldTxn.ValidationResult validation = validate(transaction);
    if (!validation.isValid()) {
      return WorldTxn.CommitResult.conflict(
          validation.revision(),
          validation.conflictingRecords(),
          validation.conflictingAnonymousRecords(),
          validation.conflictingWaifs(),
          validation.conflictingPredicates());
    }

    World working = transaction.workingWorld();
    Map<Long, WorldObject> objects =
        WorldRecords.updated(current.objects(), transaction.recordWrites(), working.objects());
    Map<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects =
        WorldRecords.updated(current.anonymousObjects(), transaction.anonymousWrites(),
            working.anonymousObjects());
    Map<WaifValue, WorldWaif> waifs =
        WorldRecords.updated(current.waifs(), transaction.waifWrites(), working.waifs());
    List<Long> players =
        transaction.playersWritten() ? transaction.workingWorld().players() : current.players();
    List<MooValue> pendingFinalization =
        transaction.pendingFinalizationWritten()
            ? transaction.workingWorld().pendingFinalization()
            : current.pendingFinalization();
    World replacement =
        new World(
            new WorldRevision(Math.incrementExact(current.revision().value())),
            players,
            objects,
            // A transaction which moved the boundary read it, so CURRENT still has its base's.
            working.lastUsedObjectId() == transaction.baseWorld().lastUsedObjectId()
                ? current.lastUsedObjectId()
                : working.lastUsedObjectId(),
            anonymousObjects,
            waifs,
            pendingFinalization);
    if (changesTopology(transaction, current)) {
      validateTopology(replacement);
    }
    if (affectsCallableVerbLookup(transaction, current)) {
      verbCache.invalidate();
      verbLookupRevision = replacement.revision().value();
    } else {
      verbCache.forget(removedAnonymousObjects(transaction, current));
      verbCache.renumber(transaction.renumberedObjects());
      if (!transaction.renumberedObjects().isEmpty()) {
        verbLookupRevision = replacement.revision().value();
      }
    }
    current = replacement;
    revisions.put(replacement.revision().value(), replacement);
    emitRetention();
    return WorldTxn.CommitResult.committed(
        replacement.revision().value(), transaction.stagedEffects());
  }

  synchronized void release(World revision) {
    long value = revision.revision().value();
    Integer count = activeTransactions.get(value);
    if (count == null) {
      throw new IllegalStateException("world revision is not retained: " + value);
    }
    if (count == 1) {
      activeTransactions.remove(value);
    } else {
      activeTransactions.put(value, count - 1);
    }
    reclaimVersions();
    emitRetention();
  }

  synchronized int retainedRevisionCount() {
    return revisions.size();
  }

  synchronized List<Long> retainedRevisions() {
    return List.copyOf(revisions.navigableKeySet());
  }

  private synchronized void reclaimVersions() {
    long currentRevision = current.revision().value();
    Set<Long> retainedByTransactions = Set.copyOf(activeTransactions.keySet());
    revisions.keySet().removeIf(
        revision -> revision != currentRevision && !retainedByTransactions.contains(revision));
  }

  private synchronized void emitRetention() {
    VersionRetentionEvent event = new VersionRetentionEvent();
    event.currentRevision = current.revision().value();
    event.oldestRetainedRevision = revisions.firstKey();
    event.retainedRevisionCount = revisions.size();
    event.activeSnapshotCount =
        activeTransactions.values().stream().mapToLong(Integer::longValue).sum();
    event.commit();
  }

  @SuppressWarnings("ReferenceEquality") // an untouched record is the same instance
  private static Set<Long> conflictingRecords(
      WorldTxn transaction, World base, World current) {
    Set<Long> checked = new LinkedHashSet<>(transaction.recordReads());
    checked.addAll(transaction.recordWrites());
    Set<Long> conflicts = new LinkedHashSet<>();
    for (long objectId : checked) {
      if (!Objects.equals(base.objects().get(objectId), current.objects().get(objectId))) {
        conflicts.add(objectId);
      }
    }
    // A record committed since may name an object number this transaction recycled.
    if (!transaction.recycledObjects().isEmpty() && base != current) {
      for (Map.Entry<Long, WorldObject> entry : current.objects().entrySet()) {
        if (base.objects().get(entry.getKey()) != entry.getValue()
            && namesRecycledOwner(transaction, entry.getValue())) {
          conflicts.add(entry.getKey());
        }
      }
    }
    return conflicts;
  }

  private static boolean namesRecycledOwner(WorldTxn transaction, PropertyHolder holder) {
    for (long recycled : transaction.recycledObjects()) {
      if (WorldTxn.ownsAny(recycled, holder)) {
        return true;
      }
    }
    return false;
  }

  @SuppressWarnings("ReferenceEquality") // an untouched record is the same instance
  private static Set<AnonymousObjectValue> conflictingAnonymousRecords(
      WorldTxn transaction, World base, World current) {
    Set<AnonymousObjectValue> checked = new LinkedHashSet<>(transaction.anonymousReads());
    checked.addAll(transaction.anonymousWrites());
    Set<AnonymousObjectValue> conflicts = new LinkedHashSet<>();
    for (AnonymousObjectValue identity : checked) {
      if (!Objects.equals(
          base.anonymousObjects().get(identity), current.anonymousObjects().get(identity))) {
        conflicts.add(identity);
      }
    }
    // An anonymous object committed since may be owned by an object number this transaction
    // recycled, or have been laid out from ancestors whose properties it changed.
    if (base != current
        && !(transaction.recycledObjects().isEmpty() && transaction.layoutRoots().isEmpty())) {
      Set<Long> affected = new HashSet<>();
      WorldEdit.Overlay<Long, WorldObject> objects =
          new WorldEdit(base, new HashSet<>(), new HashSet<>()).objects();
      for (long root : transaction.layoutRoots()) {
        if (base.objects().containsKey(root)) {
          affected.addAll(PropertyLayoutEngine.descendantsOf(root, objects));
        }
      }
      for (Map.Entry<AnonymousObjectValue, WorldAnonymousObject> entry :
          current.anonymousObjects().entrySet()) {
        WorldAnonymousObject object = entry.getValue();
        if (base.anonymousObjects().get(entry.getKey()) != object
            && (PropertyLayoutEngine.usesAffectedAncestor(object.parents(), affected)
                || namesRecycledOwner(transaction, object))) {
          conflicts.add(entry.getKey());
        }
      }
    }
    return conflicts;
  }

  private static Set<WaifValue> conflictingWaifs(
      WorldTxn transaction, World base, World current) {
    Set<WaifValue> checked = new LinkedHashSet<>(transaction.waifReads());
    checked.addAll(transaction.waifWrites());
    Set<WaifValue> conflicts = new LinkedHashSet<>();
    for (WaifValue identity : checked) {
      if (!Objects.equals(base.waifs().get(identity), current.waifs().get(identity))) {
        conflicts.add(identity);
      }
    }
    return conflicts;
  }

  private static Set<WorldTxn.ScanPredicate> conflictingPredicates(
      WorldTxn transaction, World base, World current) {
    Set<WorldTxn.ScanPredicate> conflicts = new LinkedHashSet<>();
    Set<WorldTxn.ScanPredicate> checked = new LinkedHashSet<>(transaction.scanPredicates());
    if (transaction.playersWritten()) {
      checked.add(WorldTxn.ScanPredicate.PLAYERS);
    }
    if (transaction.pendingFinalizationWritten()) {
      checked.add(WorldTxn.ScanPredicate.PENDING_FINALIZATION);
    }
    for (WorldTxn.ScanPredicate predicate : checked) {
      boolean unchanged =
          switch (predicate) {
            case OBJECT_IDS ->
                base.lastUsedObjectId() == current.lastUsedObjectId()
                    && base.objects().keySet().equals(current.objects().keySet());
            case PLAYERS -> base.players().equals(current.players());
            case PENDING_FINALIZATION ->
                base.pendingFinalization().equals(current.pendingFinalization());
          };
      if (!unchanged) {
        conflicts.add(predicate);
      }
    }
    return conflicts;
  }

  private static void validateTopology(World world) {
    Map<Long, WorldObject> objects = world.objects();
    for (long player : world.players()) {
      if (!objects.containsKey(player)) {
        throw new IllegalStateException("player index names missing object #" + player);
      }
    }
    Map<Long, VisitState> inheritanceState = new HashMap<>();
    for (Map.Entry<Long, WorldObject> entry : objects.entrySet()) {
      long objectId = entry.getKey();
      WorldObject object = entry.getValue();
      if (object.id() != objectId) {
        throw new IllegalStateException("object key does not match record #" + objectId);
      }
      if (object.location() != -1) {
        WorldObject location = objects.get(object.location());
        if (location == null || !location.contents().contains(objectId)) {
          throw new IllegalStateException("location relation is not reciprocal for #" + objectId);
        }
      }
      for (long parentId : object.parents()) {
        if (parentId == -1) {
          continue;
        }
        WorldObject parent = objects.get(parentId);
        if (parent == null || !parent.children().contains(objectId)) {
          throw new IllegalStateException("parent relation is not reciprocal for #" + objectId);
        }
      }
      for (long contentId : object.contents()) {
        if (contentId == -1) {
          continue;
        }
        WorldObject content = objects.get(contentId);
        if (content == null || content.location() != objectId) {
          throw new IllegalStateException("contents relation is not reciprocal for #" + objectId);
        }
      }
      for (long childId : object.children()) {
        if (childId == -1) {
          continue;
        }
        WorldObject child = objects.get(childId);
        if (child == null || !child.parents().contains(objectId)) {
          throw new IllegalStateException("children relation is not reciprocal for #" + objectId);
        }
      }
      validateAcyclic(objectId, objects, inheritanceState);
    }
    for (WorldAnonymousObject object : world.anonymousObjects().values()) {
      requireUnique(object.parents(), "anonymous parents", -1);
      for (long parentId : object.parents()) {
        if (!objects.containsKey(parentId)) {
          throw new IllegalStateException(
              "anonymous object names missing parent #" + parentId);
        }
      }
    }
  }

  private static boolean changesTopology(WorldTxn transaction, World current) {
    if (transaction.playersWritten()) {
      return true;
    }
    World working = transaction.workingWorld();
    for (long objectId : transaction.recordWrites()) {
      WorldObject before = current.objects().get(objectId);
      WorldObject after = working.objects().get(objectId);
      if (before == null
          || after == null
          || before.id() != after.id()
          || before.location() != after.location()
          || !before.parents().equals(after.parents())
          || !before.contents().equals(after.contents())
          || !before.children().equals(after.children())) {
        return true;
      }
    }
    for (AnonymousObjectValue identity : transaction.anonymousWrites()) {
      WorldAnonymousObject before = current.anonymousObjects().get(identity);
      WorldAnonymousObject after = working.anonymousObjects().get(identity);
      if (before == null || after == null || !before.parents().equals(after.parents())) {
        return true;
      }
    }
    return false;
  }

  /**
   * Compares each written record with its published successor; a renumbered object is compared
   * with its record at the new number, and old numbers in parent lists are read as the new ones.
   */
  private static boolean affectsCallableVerbLookup(WorldTxn transaction, World current) {
    World working = transaction.workingWorld();
    Map<Long, Long> renumbered = transaction.renumberedObjects();
    for (long objectId : transaction.recordWrites()) {
      WorldObject before = current.objects().get(objectId);
      WorldObject after = working.objects().get(renumbered.getOrDefault(objectId, objectId));
      if (before != null && after == null) {
        return true;
      }
      if (before == null || after == null) {
        continue;
      }
      if (!renumberedIds(before.parents(), renumbered).equals(after.parents())
          || callableVerbFieldsChanged(before.verbs(), after.verbs())) {
        return true;
      }
    }
    for (AnonymousObjectValue identity : transaction.anonymousWrites()) {
      WorldAnonymousObject before = current.anonymousObjects().get(identity);
      WorldAnonymousObject after = working.anonymousObjects().get(identity);
      // A removed anonymous object only drops its own entries (removedAnonymousObjects).
      if (before == null || after == null) {
        continue;
      }
      if (!renumberedIds(before.parents(), renumbered).equals(after.parents())
          || callableVerbFieldsChanged(before.verbs(), after.verbs())) {
        return true;
      }
    }
    return false;
  }

  private static Set<AnonymousObjectValue> removedAnonymousObjects(
      WorldTxn transaction, World current) {
    Set<AnonymousObjectValue> removed = new HashSet<>();
    for (AnonymousObjectValue identity : transaction.anonymousWrites()) {
      if (current.anonymousObjects().containsKey(identity)
          && !transaction.workingWorld().anonymousObjects().containsKey(identity)) {
        removed.add(identity);
      }
    }
    return removed;
  }

  private static List<Long> renumberedIds(List<Long> ids, Map<Long, Long> renumbered) {
    if (renumbered.isEmpty()) {
      return ids;
    }
    return ids.stream().map(id -> renumbered.getOrDefault(id, id)).toList();
  }

  private static boolean callableVerbFieldsChanged(
      List<WorldVerb> before, List<WorldVerb> after) {
    if (before.size() != after.size()) {
      return true;
    }
    for (int index = 0; index < before.size(); index++) {
      WorldVerb oldVerb = before.get(index);
      WorldVerb newVerb = after.get(index);
      if (!oldVerb.names().equals(newVerb.names())
          || !oldVerb.perms().equals(newVerb.perms())
          || oldVerb.dobj() != newVerb.dobj()
          || oldVerb.iobj() != newVerb.iobj()
          || oldVerb.preposition() != newVerb.preposition()) {
        return true;
      }
    }
    return false;
  }

  private static void validateAcyclic(
      long objectId, Map<Long, WorldObject> objects, Map<Long, VisitState> state) {
    VisitState existing = state.get(objectId);
    if (existing == VisitState.COMPLETE) {
      return;
    }
    if (existing == VisitState.VISITING) {
      throw new IllegalStateException("inheritance cycle at #" + objectId);
    }
    state.put(objectId, VisitState.VISITING);
    WorldObject object = objects.get(objectId);
    if (object == null) {
      throw new IllegalStateException("inheritance names missing object #" + objectId);
    }
    for (long parentId : object.parents()) {
      if (parentId != -1) {
        validateAcyclic(parentId, objects, state);
      }
    }
    state.put(objectId, VisitState.COMPLETE);
  }

  private enum VisitState {
    VISITING,
    COMPLETE
  }

  private static void requireUnique(List<Long> values, String relation, long objectId) {
    if (new HashSet<>(values).size() != values.size()) {
      throw new IllegalStateException(relation + " contains duplicates for #" + objectId);
    }
  }

  private static long greatestObjectId(List<WorldObject> objects) {
    long greatest = -1;
    for (WorldObject object : objects) {
      greatest = Math.max(greatest, object.id());
    }
    return greatest;
  }
}
