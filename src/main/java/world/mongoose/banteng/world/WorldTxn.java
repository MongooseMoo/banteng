package world.mongoose.banteng.world;

import org.jspecify.annotations.Nullable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Predicate;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.bytecode.BytecodeProgram;
import world.mongoose.banteng.bytecode.MooCompiler;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.value.MooValue.WaifValue;

/** The concrete transaction path for all runtime-visible world reads and writes. */
public final class WorldTxn implements AutoCloseable {
  private final WorldHistory history;
  private final boolean transaction;
  private final World base;
  private final Set<Long> recordReads = new LinkedHashSet<>();
  private final Set<Long> recordWrites = new LinkedHashSet<>();
  private final Set<AnonymousObjectValue> anonymousReads = new LinkedHashSet<>();
  private final Set<AnonymousObjectValue> anonymousWrites = new LinkedHashSet<>();
  private final Set<WaifValue> waifReads = new LinkedHashSet<>();
  private final Set<WaifValue> waifWrites = new LinkedHashSet<>();
  private final Map<WaifValue, Optional<WorldWaif>> pendingWaifEdits = new LinkedHashMap<>();
  private final Set<ScanPredicate> scanPredicates = new LinkedHashSet<>();
  private final Map<Long, Long> renumberedObjects = new LinkedHashMap<>();
  private final List<MooValue> stagedEffects = new ArrayList<>();
  private World working;
  private boolean playersWritten;
  // Set by any write that can change callable-verb resolution: parents, verb lists, or the
  // set of objects. Property values and locations leave it clear, so the shared cache still applies.
  private boolean callableVerbLookupChanged;
  private boolean pendingFinalizationWritten;
  private boolean completed;
  // WAIF propdef lists by class, valid while working.objects() is this map instance.
  private @Nullable Map<Long, WorldObject> waifPropdefsObjects;
  private final Map<Long, List<WorldProperty>> waifPropdefsByClass = new HashMap<>();

  /** Creates the committed world owner from immutable snapshots of the supplied records. */
  public WorldTxn(List<Long> players, List<WorldObject> objects) {
    this(players, objects, Map.of(), Map.of(), List.of(), greatestObjectId(objects));
  }

  /** Creates the committed world owner with an explicit durable object-number boundary. */
  public WorldTxn(
      List<Long> players,
      List<WorldObject> objects,
      Map<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects,
      Map<WaifValue, WorldWaif> waifs,
      List<MooValue> pendingFinalization,
      long lastUsedObjectId) {
    history =
        new WorldHistory(
            players,
            objects,
            anonymousObjects,
            waifs,
            pendingFinalization,
            lastUsedObjectId);
    transaction = false;
    base = history.current();
    working = base;
  }

  private WorldTxn(WorldHistory history, World base) {
    this.history = history;
    transaction = true;
    this.base = base;
    working = base;
  }

  /** Begins one fixed-snapshot transaction against the current committed revision. */
  public WorldTxn begin() {
    ensureRoot();
    return new WorldTxn(history, history.retainCurrent());
  }

  /** Returns an immutable committed snapshot on the root or local snapshot on a transaction. */
  public WorldSnapshot snapshot() {
    return transaction ? workingWorld().snapshot() : history.snapshot();
  }

  /** Returns the committed revision this transaction started from. */
  public WorldSnapshot baseSnapshot() {
    return transaction ? base.snapshot() : history.snapshot();
  }

  /** Retains one committed revision until a checkpoint writer closes the returned lease. */
  public RetainedSnapshot retainSnapshot() {
    ensureRoot();
    return new RetainedSnapshot(history, history.retainCurrent());
  }

  /** Returns this transaction's ordered values pending finalization. */
  public List<MooValue> pendingFinalization() {
    ensureActiveTransaction();
    scanPredicates.add(ScanPredicate.PENDING_FINALIZATION);
    return working.pendingFinalization();
  }

  /** Replaces the ordered pending-finalization roots in this transaction. */
  public void replacePendingFinalization(List<MooValue> values) {
    ensureActiveTransaction();
    List<MooValue> replacement = List.copyOf(values);
    working =
        new World(
            base.revision(),
            working.players(),
            working.objects(),
            working.lastUsedObjectId(),
            working.anonymousObjects(),
            working.waifs(),
            replacement);
    pendingFinalizationWritten = !base.pendingFinalization().equals(replacement);
  }

  /** Stages one immutable effect value for publication with this transaction. */
  void stageEffect(MooValue effect) {
    ensureActiveTransaction();
    stagedEffects.add(Objects.requireNonNull(effect, "effect"));
  }

  /** Validates this transaction's exact read, write, and predicate footprint without publishing. */
  public ValidationResult validate() {
    ensureActiveTransaction();
    return history.validate(this);
  }

  /** Atomically validates and publishes this transaction or returns an explicit conflict. */
  public CommitResult commit() {
    ensureActiveTransaction();
    CommitResult result = history.publish(this);
    completed = true;
    history.release(base);
    return result;
  }

  /** Abandons an unpublished transaction and releases its retained revision. */
  @Override
  public void close() {
    if (transaction && !completed) {
      completed = true;
      history.release(base);
    }
  }

  /** Returns the players in persisted order. */
  public List<Long> players() {
    ensureActiveTransaction();
    scanPredicates.add(ScanPredicate.PLAYERS);
    return working.players();
  }

  /** Returns the number of live objects. */
  public int objectCount() {
    ensureActiveTransaction();
    scanPredicates.add(ScanPredicate.OBJECT_IDS);
    return working.objects().size();
  }

  /** Returns Toast's durable last-used object number, including recycled slots. */
  public long maximumObjectId() {
    ensureActiveTransaction();
    scanPredicates.add(ScanPredicate.OBJECT_IDS);
    return working.lastUsedObjectId();
  }

  /** Looks up an object by its signed object number. */
  public Optional<WorldObject> object(long objectId) {
    ensureActiveTransaction();
    recordReads.add(objectId);
    return Optional.ofNullable(working.objects().get(objectId));
  }

  /** Returns one anonymous object body by reference identity. */
  public Optional<WorldAnonymousObject> anonymousObject(AnonymousObjectValue identity) {
    ensureActiveTransaction();
    AnonymousObjectValue requested = Objects.requireNonNull(identity, "identity");
    anonymousReads.add(requested);
    return Optional.ofNullable(working.anonymousObjects().get(requested));
  }

  /** Removes the present anonymous bodies in one world update. */
  public WorldResult<Boolean> removeAnonymousObjects(Set<AnonymousObjectValue> identities) {
    ensureActiveTransaction();
    Set<AnonymousObjectValue> removed = new LinkedHashSet<>(identities);
    removed.retainAll(working.anonymousObjects().keySet());
    if (removed.isEmpty()) {
      return WorldResult.failed(ErrorValue.E_INVARG);
    }
    // Through WorldRecords, so the collectible graph keeps its change chain.
    Map<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects =
        WorldRecords.updated(working.anonymousObjects(), removed, Map.of());
    World next =
        new World(
            base.revision(),
            working.players(),
            working.objects(),
            working.lastUsedObjectId(),
            anonymousObjects,
            working.waifs(),
            working.pendingFinalization());
    // Removal leaves other lookups intact: parents are permanent, identities are never reused.
    anonymousWrites.addAll(removed);
    working = next;
    return WorldResult.ok(true);
  }

  /** Returns one WAIF body by reference identity. */
  public Optional<WorldWaif> waif(WaifValue identity) {
    ensureActiveTransaction();
    waifReads.add(Objects.requireNonNull(identity, "identity"));
    Optional<WorldWaif> edited = pendingWaifEdits.get(identity);
    return edited != null ? edited : Optional.ofNullable(working.waifs().get(identity));
  }

  /** Removes the present bodies of one WAIF component in one world update. */
  public void removeWaifs(Set<WaifValue> identities) {
    ensureActiveTransaction();
    for (WaifValue identity : identities) {
      if (waif(identity).isPresent()) {
        pendingWaifEdits.put(identity, Optional.empty());
        waifWrites.add(identity);
      }
    }
  }

  /** Records that a WAIF's {@code :recycle} has run, so that it is not called again. */
  public void markWaifFinalized(WaifValue identity) {
    waif(identity).ifPresent(body -> replaceWaif(identity, new WorldWaif(body.properties(), true)));
  }

  /** Looks up a zero-based verb slot on an object. */
  public Optional<WorldVerb> verb(long objectId, int verbIndex) {
    Optional<WorldObject> object = object(objectId);
    if (object.isEmpty() || verbIndex < 0 || verbIndex >= object.get().verbs().size()) {
      return Optional.empty();
    }
    return Optional.of(object.get().verbs().get(verbIndex));
  }

  /** Finds a named verb locally and then through the parent chain. */
  public Optional<WorldVerb> verb(long objectId, String verbName) {
    return verb(objectId, verbName, true);
  }

  /** Finds a named verb, optionally requiring its executable permission. */
  public Optional<WorldVerb> verb(long objectId, String verbName, boolean requireExecutable) {
    return verbFor(objectId, verbName, requireExecutable);
  }

  /** One verb and its defining location from the current transaction. */
  public record ResolvedVerb(WorldVerb verb, MooValue location) {}

  /** Resolves a permanent receiver without separately repeating the location lookup. */
  public Optional<ResolvedVerb> resolveVerb(long receiver, String name, boolean requireExecutable) {
    return resolveVerbFor(receiver, name, requireExecutable);
  }

  /** Resolves a permanent or anonymous receiver using the existing lookup read dependencies. */
  public Optional<ResolvedVerb> resolveVerb(
      MooValue receiver, String name, boolean requireExecutable) {
    if (receiver instanceof ObjectValue object) {
      return resolveVerbFor(object.value(), name, requireExecutable);
    }
    if (receiver instanceof AnonymousObjectValue anonymous) {
      return resolveVerbFor(anonymous, name, requireExecutable);
    }
    return Optional.empty();
  }

  private Optional<ResolvedVerb> resolveVerbFor(
      Object receiver, String name, boolean requireExecutable) {
    Objects.requireNonNull(name, "name");
    if (requireExecutable) {
      VerbCache.Resolution resolution = history.findCallableVerb(this, receiver, name);
      return resolvedCallableVerb(resolution).map(verb -> new ResolvedVerb(verb,
          resolution.location() instanceof Long object
              ? new ObjectValue(object) : (AnonymousObjectValue) Objects.requireNonNull(resolution.location())));
    }
    return locatedVerb(receiver, name, verb -> true).map(WorldTxn::resolved);
  }

  /**
   * Toast db_verbs.cc db_find_command_verb: the first verb, in lookup order, whose name matches
   * and whose argument specifiers {@code accepts} the command.
   */
  public Optional<ResolvedVerb> resolveCommandVerb(
      long receiver, String name, Predicate<WorldVerb> accepts) {
    return locatedVerb(receiver, name, accepts).map(WorldTxn::resolved);
  }

  private static ResolvedVerb resolved(LocatedVerb located) {
    return new ResolvedVerb(located.verb(), located.location() instanceof Long object
        ? new ObjectValue(object) : (AnonymousObjectValue) located.location());
  }

  /** Returns the defining object selected by ordered verb lookup. */
  public OptionalLong verbLocation(
      long objectId, String verbName, boolean requireExecutable) {
    Object location = verbLocationFor(objectId, verbName, requireExecutable).orElse(null);
    return location instanceof Long objectLocation
        ? OptionalLong.of(objectLocation)
        : OptionalLong.empty();
  }

  /** Returns this object followed by its depth-first, first-visit ordered ancestors. */
  public List<Long> ancestry(long objectId) {
    if (object(objectId).isEmpty()) {
      return List.of();
    }
    List<Long> result = new ArrayList<>();
    collectAncestry(objectId, new LinkedHashSet<>(), result);
    return List.copyOf(result);
  }

  private void collectAncestry(long objectId, Set<Long> visited, List<Long> result) {
    if (!visited.add(objectId)) {
      return;
    }
    WorldObject object = object(objectId).orElseThrow();
    result.add(objectId);
    for (long parentId : object.parents()) {
      collectAncestry(parentId, visited, result);
    }
  }

  /** Finds a named verb on an anonymous body and then through its permanent parent chain. */
  public Optional<WorldVerb> verb(
      AnonymousObjectValue identity, String verbName, boolean requireExecutable) {
    return verbFor(Objects.requireNonNull(identity, "identity"), verbName, requireExecutable);
  }

  /** Returns the anonymous body or permanent ancestor defining the selected verb. */
  public Optional<MooValue> verbLocation(
      AnonymousObjectValue identity, String verbName, boolean requireExecutable) {
    Object location =
        verbLocationFor(
                Objects.requireNonNull(identity, "identity"), verbName, requireExecutable)
            .orElse(null);
    return location instanceof Long objectLocation
        ? Optional.of(new ObjectValue(objectLocation))
        : Optional.ofNullable((MooValue) location);
  }

  private Optional<WorldVerb> verbFor(
      Object receiver, String verbName, boolean requireExecutable) {
    Objects.requireNonNull(verbName, "verbName");
    if (requireExecutable) {
      return resolvedCallableVerb(history.findCallableVerb(this, receiver, verbName));
    }
    return locatedVerb(receiver, verbName, verb -> true).map(LocatedVerb::verb);
  }

  private Optional<Object> verbLocationFor(
      Object receiver, String verbName, boolean requireExecutable) {
    Objects.requireNonNull(verbName, "verbName");
    if (requireExecutable) {
      VerbCache.Resolution resolution = history.findCallableVerb(this, receiver, verbName);
      replayVerbReads(resolution);
      return Optional.ofNullable(resolution.location());
    }
    return locatedVerb(receiver, verbName, verb -> true).map(LocatedVerb::location);
  }

  private Optional<LocatedVerb> locatedVerb(
      Object receiver, String verbName, Predicate<WorldVerb> accepts) {
    String requestedName = verbName.toLowerCase(Locale.ROOT);
    Deque<Object> pending = new ArrayDeque<>();
    Set<Object> visited = new LinkedHashSet<>();
    pending.add(receiver);
    while (!pending.isEmpty()) {
      Object identity = pending.removeFirst();
      if (!visited.add(identity)) {
        continue;
      }
      PropertyHolder holder = propertyHolder(identity).orElse(null);
      if (holder == null) {
        continue;
      }
      for (WorldVerb verb : holder.verbs()) {
        if (matchesVerbName(verb, requestedName) && accepts.test(verb)) {
          return Optional.of(new LocatedVerb(identity, verb));
        }
      }
      prependParents(pending, holder.parents());
    }
    return Optional.empty();
  }

  private record LocatedVerb(Object location, WorldVerb verb) {}

  /** Finds a descriptor in the object's own verbs, in definition order. */
  @SuppressWarnings("ReferenceEquality") // the descriptor's own names value matches by identity
  public static int definedVerbIndex(List<WorldVerb> verbs, StringValue descriptor) {
    String requestedName = descriptor.text().toLowerCase(Locale.ROOT);
    for (int index = 0; index < verbs.size(); index++) {
      WorldVerb verb = verbs.get(index);
      if (verb.namesValue() == descriptor || matchesVerbName(verb, requestedName)) {
        return index;
      }
    }
    return -1;
  }

  /**
   * Toast utils.cc verbcasecmp, in place over the verb's names: every '*' in a name is an
   * abbreviation point (the name matches once the word ends after one), and a '*' ending a
   * name accepts any suffix.
   */
  private static boolean matchesVerbName(WorldVerb verb, String word) {
    StringValue names = verb.namesValue();
    int length = names.length();
    int words = word.length();
    int v = 0;
    while (v < length) {
      int w = 0;
      boolean starSeen = false;
      boolean starAtEnd = false;
      while (true) {
        while (v < length && names.byteAt(v) == '*') {
          v++;
          starSeen = true;
          starAtEnd = v >= length || names.byteAt(v) == ' ';
        }
        if (v >= length
            || names.byteAt(v) == ' '
            || w >= words
            || lowerLatin1(names.byteAt(v)) != word.charAt(w)) {
          break;
        }
        w++;
        v++;
      }
      boolean nameEnded = v >= length || names.byteAt(v) == ' ';
      if (w >= words ? starSeen || nameEnded : starAtEnd) {
        return true;
      }
      while (v < length && names.byteAt(v) != ' ') v++;
      while (v < length && names.byteAt(v) == ' ') v++;
    }
    return false;
  }

  /** The Locale.ROOT lowercase of one Latin-1 character, as String.toLowerCase gives it. */
  private static char lowerLatin1(int code) {
    return Character.toLowerCase((char) code);
  }

  /** Returns one immutable snapshot of the shared callable-verb cache counters. */
  public VerbCacheStats verbCacheStats() {
    return history.verbCacheStats();
  }

  VerbCache.Resolution findCallableVerbCached(
      Object receiver, String verbName, VerbCache cache) {
    String requestedName = verbName.toLowerCase(Locale.ROOT);
    Deque<Object> pending = new ArrayDeque<>();
    // Toast db_verbs.cc db_find_callable_verb expands each ancestor once (its `seen` set).
    Set<Object> visited = new HashSet<>();
    pending.addFirst(receiver);
    while (!pending.isEmpty()) {
      Object candidate = pending.removeFirst();
      if (!visited.add(candidate)) {
        continue;
      }
      Optional<List<WorldVerb>> candidateVerbs = receiverVerbs(candidate);
      if (candidateVerbs.isEmpty()) {
        continue;
      }
      List<WorldVerb> verbs = candidateVerbs.orElseThrow();
      if (verbs.isEmpty()) {
        prependParents(pending, receiverParents(candidate));
        continue;
      }
      VerbCache.Resolution resolution =
          cache.resolve(
              candidate,
              requestedName,
              () -> findCallableVerbFrom(candidate, requestedName));
      replayVerbReads(resolution);
      if (resolution.found()) {
        return resolution;
      }
    }
    return VerbCache.Resolution.missing(List.of(), List.of());
  }

  VerbCache.Resolution findCallableVerbUncached(Object receiver, String verbName) {
    return findCallableVerbFrom(receiver, verbName.toLowerCase(Locale.ROOT));
  }

  private VerbCache.Resolution findCallableVerbFrom(Object receiver, String requestedName) {
    List<Long> permanent = new ArrayList<>();
    List<AnonymousObjectValue> anonymous = new ArrayList<>();
    Deque<Object> pending = new ArrayDeque<>();
    Set<Object> visited = new HashSet<>();
    pending.addFirst(receiver);
    while (!pending.isEmpty()) {
      Object candidate = pending.removeFirst();
      if (!visited.add(candidate)) {
        continue;
      }
      if (candidate instanceof Long objectId) {
        permanent.add(objectId);
      } else if (candidate instanceof AnonymousObjectValue identity) {
        anonymous.add(identity);
      } else {
        throw new IllegalArgumentException("unsupported verb receiver");
      }
      PropertyHolder holder = propertyHolder(candidate).orElse(null);
      if (holder == null) {
        continue;
      }
      for (int index = 0; index < holder.verbs().size(); index++) {
        WorldVerb verb = holder.verbs().get(index);
        if (matchesVerbName(verb, requestedName) && verb.perms().executable()) {
          return new VerbCache.Resolution(candidate, index, permanent, anonymous);
        }
      }
      prependParents(pending, holder.parents());
    }
    return VerbCache.Resolution.missing(permanent, anonymous);
  }

  private Optional<List<WorldVerb>> receiverVerbs(Object receiver) {
    return propertyHolder(receiver).map(PropertyHolder::verbs);
  }

  private List<Long> receiverParents(Object receiver) {
    return propertyHolder(receiver).map(PropertyHolder::parents).orElse(List.of());
  }

  private static void prependParents(Deque<Object> pending, List<Long> parents) {
    for (int index = parents.size() - 1; index >= 0; index--) {
      pending.addFirst(parents.get(index));
    }
  }

  private Optional<WorldVerb> resolvedCallableVerb(VerbCache.Resolution resolution) {
    replayVerbReads(resolution);
    if (resolution.location() instanceof Long objectId) {
      return verb(objectId, resolution.verbIndex());
    }
    if (resolution.location() instanceof AnonymousObjectValue identity) {
      WorldAnonymousObject object = anonymousObject(identity).orElse(null);
      if (object == null
          || resolution.verbIndex() < 0
          || resolution.verbIndex() >= object.verbs().size()) {
        return Optional.empty();
      }
      return Optional.of(object.verbs().get(resolution.verbIndex()));
    }
    return Optional.empty();
  }

  private void replayVerbReads(VerbCache.Resolution resolution) {
    recordReads.addAll(resolution.permanentReads());
    anonymousReads.addAll(resolution.anonymousReads());
  }

  /** Looks up a local or inherited property name. */
  public Optional<WorldProperty> property(long objectId, String propertyName) {
    return propertyFor(objectId, propertyName);
  }

  /** Looks up a local or inherited property on an anonymous object. */
  public Optional<WorldProperty> property(
      AnonymousObjectValue identity, String propertyName) {
    return propertyFor(Objects.requireNonNull(identity, "identity"), propertyName);
  }

  private Optional<WorldProperty> propertyFor(Object identity, String propertyName) {
    Objects.requireNonNull(propertyName, "propertyName");
    return propertyFor(identity, propertyName, new HashSet<>());
  }

  /** Depth-first over parents, expanding each ancestor once as Toast's lookups do. */
  private Optional<WorldProperty> propertyFor(
      Object identity, String propertyName, Set<Object> visited) {
    if (!visited.add(identity)) {
      return Optional.empty();
    }
    PropertyHolder holder = propertyHolder(identity).orElse(null);
    if (holder == null) {
      return Optional.empty();
    }
    Optional<WorldProperty> local = localProperty(holder, propertyName);
    if (local.isPresent()) {
      return local;
    }
    for (long parentId : holder.parents()) {
      Optional<WorldProperty> inherited = propertyFor(parentId, propertyName, visited);
      if (inherited.isPresent()) {
        return inherited;
      }
    }
    return Optional.empty();
  }

  /** Reads an ordinary or built-in object property. */
  public Optional<MooValue> readObjectProperty(long objectId, String propertyName) {
    return readPropertyFor(objectId, propertyName);
  }

  /** Reads an ordinary or built-in property on an anonymous object. */
  public Optional<MooValue> readObjectProperty(
      AnonymousObjectValue identity, String propertyName) {
    return readPropertyFor(Objects.requireNonNull(identity, "identity"), propertyName);
  }

  private Optional<MooValue> readPropertyFor(Object identity, String propertyName) {
    Objects.requireNonNull(propertyName, "propertyName");
    PropertyHolder holder = propertyHolder(identity).orElse(null);
    if (holder == null) {
      return Optional.empty();
    }
    String normalized = propertyName.toLowerCase(Locale.ROOT);
    if (normalized.equals("name")) {
      return Optional.of(StringValue.of(holder.name()));
    }
    if (holder instanceof WorldObject object) {
      Optional<MooValue> intrinsic =
          switch (normalized) {
            case "location" -> Optional.of(new ObjectValue(object.location()));
            case "last_move" -> Optional.of(object.lastMove());
            case "contents" ->
                Optional.of(
                    new ListValue(
                        object.contents().stream()
                            .map(contentId -> (MooValue) new ObjectValue(contentId))
                            .toList()));
            case "owner" -> Optional.of(new ObjectValue(object.owner()));
            case "programmer" ->
                Optional.of(
                    new IntegerValue(ObjectFlags.isProgrammer(object.flags()) ? 1 : 0));
            case "wizard" ->
                Optional.of(new IntegerValue(ObjectFlags.isWizard(object.flags()) ? 1 : 0));
            case "r" ->
                Optional.of(new IntegerValue(ObjectFlags.isReadable(object.flags()) ? 1 : 0));
            case "w" ->
                Optional.of(new IntegerValue(ObjectFlags.isWritable(object.flags()) ? 1 : 0));
            case "f" ->
                Optional.of(new IntegerValue(ObjectFlags.isFertile(object.flags()) ? 1 : 0));
            case "a" ->
                Optional.of(
                    new IntegerValue(
                        (object.flags() & ObjectFlags.FLAG_ANONYMOUS) == 0 ? 0 : 1));
            default -> Optional.empty();
          };
      if (intrinsic.isPresent()) {
        return intrinsic;
      }
    }
    WorldProperty local = localProperty(holder, propertyName).orElse(null);
    if (local != null && !local.clear()) {
      return Optional.of(local.value());
    }
    for (long parentId : holder.parents()) {
      Optional<MooValue> inherited = readPropertyFor(parentId, propertyName);
      if (inherited.isPresent()) {
        return inherited;
      }
    }
    return Optional.empty();
  }

  /** Writes an existing built-in or ordinary object property. */
  public WorldResult<MooValue> writeObjectProperty(
      long objectId, String propertyName, MooValue value) {
    return writePropertyFor(objectId, propertyName, value);
  }

  /** Authorizes and writes one permanent-object property for a MOO programmer. */
  public WorldResult<MooValue> writeObjectProperty(
      long objectId, String propertyName, MooValue value, long programmer) {
    return writePropertyForProgrammer(objectId, propertyName, value, programmer);
  }

  /** Writes an ordinary or built-in property on an anonymous object. */
  public WorldResult<MooValue> writeObjectProperty(
      AnonymousObjectValue identity, String propertyName, MooValue value) {
    return writePropertyFor(
        Objects.requireNonNull(identity, "identity"), propertyName, value);
  }

  private WorldResult<MooValue> writePropertyFor(
      Object identity, String propertyName, MooValue value) {
    Objects.requireNonNull(propertyName, "propertyName");
    Objects.requireNonNull(value, "value");
    PropertyHolder holder = propertyHolder(identity).orElse(null);
    if (holder == null) {
      return WorldResult.failed(ErrorValue.E_PROPNF);
    }
    String normalizedName = propertyName.toLowerCase(Locale.ROOT);
    if (normalizedName.equals("name")) {
      if (!(value instanceof StringValue name)) {
        return WorldResult.failed(ErrorValue.E_TYPE);
      }
      replacePropertyHolder(
          identity,
          copyPropertyHolder(
              holder, name.text(), holder.owner(), holder.verbs(), holder.properties()));
      return WorldResult.ok(value);
    }
    if (normalizedName.equals("owner")) {
      if (!(value instanceof ObjectValue owner)) {
        return WorldResult.failed(ErrorValue.E_TYPE);
      }
      replacePropertyHolder(
          identity,
          copyPropertyHolder(
              holder, holder.name(), owner.value(), holder.verbs(), holder.properties()));
      return WorldResult.ok(value);
    }
    if (holder instanceof WorldObject object) {
      if (normalizedName.equals("location") || normalizedName.equals("last_move")
          || normalizedName.equals("contents")) {
        return WorldResult.failed(ErrorValue.E_PERM);
      }
      int flag =
          switch (normalizedName) {
            case "programmer" -> ObjectFlags.FLAG_PROGRAMMER;
            case "wizard" -> ObjectFlags.FLAG_WIZARD;
            case "r" -> ObjectFlags.FLAG_READ;
            case "w" -> ObjectFlags.FLAG_WRITE;
            case "f" -> ObjectFlags.FLAG_FERTILE;
            case "a" -> ObjectFlags.FLAG_ANONYMOUS;
            default -> 0;
          };
      if (flag != 0) {
        if (!(value instanceof IntegerValue enabled)) {
          return WorldResult.failed(ErrorValue.E_TYPE);
        }
        replaceFlags(object, flag, enabled.isTruthy());
        return WorldResult.ok(value);
      }
    }
    List<WorldProperty> properties = new ArrayList<>(holder.properties());
    for (int index = 0; index < properties.size(); index++) {
      WorldProperty property = properties.get(index);
      if (property.name().equalsIgnoreCase(propertyName)) {
        properties.set(
            index,
            new WorldProperty(
                property.name(),
                value,
                property.owner(),
                property.perms(),
                false,
                property.defined()));
        replacePropertyHolder(
            identity,
            copyPropertyHolder(
                holder, holder.name(), holder.owner(), holder.verbs(), properties));
        return WorldResult.ok(value);
      }
    }
    WorldProperty inherited = propertyFor(identity, propertyName).orElse(null);
    if (inherited == null) {
      return WorldResult.failed(ErrorValue.E_PROPNF);
    }
    properties.add(
        new WorldProperty(
            inherited.name(),
            value,
            inherited.owner(),
            inherited.perms(),
            false,
            false));
    replacePropertyHolder(
        identity,
        copyPropertyHolder(holder, holder.name(), holder.owner(), holder.verbs(), properties));
    return WorldResult.ok(value);
  }

  /** Authorizes and writes one anonymous-object property for a MOO programmer. */
  public WorldResult<MooValue> writeObjectProperty(
      AnonymousObjectValue identity, String propertyName, MooValue value, long programmer) {
    return writePropertyForProgrammer(
        Objects.requireNonNull(identity, "identity"), propertyName, value, programmer);
  }

  private WorldResult<MooValue> writePropertyForProgrammer(
      Object identity, String propertyName, MooValue value, long programmer) {
    Objects.requireNonNull(propertyName, "propertyName");
    PropertyHolder holder = propertyHolder(identity).orElse(null);
    if (holder == null) {
      return WorldResult.failed(
          identity instanceof AnonymousObjectValue ? ErrorValue.E_INVIND : ErrorValue.E_PROPNF);
    }
    boolean wizard = isWizard(programmer);
    boolean anonymous = holder instanceof WorldAnonymousObject;
    if (anonymous && propertyName.equalsIgnoreCase("owner")) {
      if (!(value instanceof ObjectValue)) {
        return WorldResult.failed(ErrorValue.E_TYPE);
      }
      if (!wizard) {
        return WorldResult.failed(ErrorValue.E_PERM);
      }
    }
    if (propertyName.equalsIgnoreCase("programmer")
        || propertyName.equalsIgnoreCase("wizard")) {
      if (anonymous) {
        return WorldResult.failed(wizard ? ErrorValue.E_INVARG : ErrorValue.E_PERM);
      }
      if (!wizard) {
        return WorldResult.failed(ErrorValue.E_PERM);
      }
    }
    WorldProperty property = propertyFor(identity, propertyName).orElse(null);
    if (property != null
        && !Access.canWrite(this, programmer, property.owner(), property.perms())) {
      return WorldResult.failed(ErrorValue.E_PERM);
    }
    return writePropertyFor(identity, propertyName, value);
  }

  /** Allocates the next object number and returns the new object. */
  public WorldObject createObject(long parentId, long ownerId) {
    return createObject(parentId == -1 ? List.of() : List.of(parentId), ownerId);
  }

  /** Allocates the next object number with ordered direct parents. */
  public WorldObject createObject(List<Long> parentIds, long ownerId) {
    List<Long> parents = validatedParents(-1, parentIds);
    scanPredicates.add(ScanPredicate.OBJECT_IDS);
    long objectId = Math.incrementExact(working.lastUsedObjectId());
    long effectiveOwner = ownerId == -1 ? objectId : ownerId;
    List<WorldProperty> properties =
        PropertyLayoutEngine.inheritedProperties(parents, effectiveOwner, working.objects());
    WorldObject created =
        new WorldObject(
            objectId,
            "",
            0,
            effectiveOwner,
            -1,
            parents,
            List.of(),
            List.of(),
            List.of(),
            properties);
    Map<Long, WorldObject> objects = new LinkedHashMap<>(working.objects());
    objects.put(objectId, created);
    for (long parentId : parents) {
      WorldObject parent = Objects.requireNonNull(objects.get(parentId));
      List<Long> children = new ArrayList<>(parent.children());
      if (!children.contains(objectId)) {
        children.add(objectId);
      }
      objects.put(
          parentId,
          new WorldObject(
              parent.id(),
              parent.name(),
              parent.flags(),
              parent.owner(),
              parent.location(),
              parent.lastMove(),
              parent.parents(),
              parent.contents(),
              children,
              parent.verbs(),
              parent.properties()));
    }
    replaceWorld(working.players(), objects, objectId);
    return created;
  }

  /** Recreates one recycled permanent object at its existing durable object number. */
  public WorldObject recreateObject(long objectId, List<Long> parentIds, long ownerId) {
    if (objectId <= 0
        || objectId > working.lastUsedObjectId()
        || working.objects().containsKey(objectId)) {
      throw new IllegalArgumentException("object number is not recycled #" + objectId);
    }
    List<Long> parents = validatedParents(-1, parentIds);
    scanPredicates.add(ScanPredicate.OBJECT_IDS);
    List<WorldProperty> properties =
        PropertyLayoutEngine.inheritedProperties(parents, ownerId, working.objects());
    WorldObject created =
        new WorldObject(
            objectId,
            "",
            0,
            ownerId,
            -1,
            parents,
            List.of(),
            List.of(),
            List.of(),
            properties);
    Map<Long, WorldObject> objects = new LinkedHashMap<>(working.objects());
    objects.put(objectId, created);
    for (long parentId : parents) {
      WorldObject parent = Objects.requireNonNull(objects.get(parentId));
      List<Long> children = new ArrayList<>(parent.children());
      if (!children.contains(objectId)) {
        children.add(objectId);
      }
      objects.put(
          parentId,
          new WorldObject(
              parent.id(),
              parent.name(),
              parent.flags(),
              parent.owner(),
              parent.location(),
              parent.lastMove(),
              parent.parents(),
              parent.contents(),
              children,
              parent.verbs(),
              parent.properties()));
    }
    replaceWorld(working.players(), objects);
    return created;
  }

  /** Resets the durable allocation boundary to the greatest currently-live permanent object. */
  public long resetLastUsedObjectId() {
    long maximum = working.objects().keySet().stream().mapToLong(Long::longValue).max().orElse(-1);
    replaceWorld(working.players(), working.objects(), maximum);
    return maximum;
  }

  /**
   * Toast db_objects.cc db_renumber_object: moves a live permanent object to the lowest free
   * object number below it, rewrites the references Toast rewrites, and returns the resulting
   * number (the old number when no lower slot is free).
   */
  public long renumberObject(long oldId) {
    WorldObject target =
        object(oldId).orElseThrow(() -> new IllegalArgumentException("missing object #" + oldId));
    scanPredicates.add(ScanPredicate.OBJECT_IDS);
    long newId = -1;
    for (long candidate = 0; candidate < oldId; candidate++) {
      if (!working.objects().containsKey(candidate)) {
        newId = candidate;
        break;
      }
    }
    if (newId < 0) {
      return oldId;
    }
    Map<Long, WorldObject> objects = new LinkedHashMap<>(working.objects());
    objects.remove(oldId);
    objects.put(
        newId,
        new WorldObject(
            newId,
            target.name(),
            target.flags(),
            target.owner(),
            target.location(),
            target.lastMove(),
            target.parents(),
            target.contents(),
            target.children(),
            target.verbs(),
            target.properties()));
    for (long parentId : target.parents()) {
      WorldObject parent = objects.get(parentId);
      if (parent != null) {
        objects.put(parentId, copyChildren(parent, renumbered(parent.children(), oldId, newId)));
      }
    }
    for (long childId : target.children()) {
      WorldObject child = objects.get(childId);
      if (child != null) {
        objects.put(childId, copyParents(child, renumbered(child.parents(), oldId, newId)));
      }
    }
    if (target.location() != -1) {
      WorldObject location = objects.get(target.location());
      if (location != null) {
        objects.put(
            location.id(), copyContents(location, renumbered(location.contents(), oldId, newId)));
      }
    }
    for (long contentId : target.contents()) {
      WorldObject content = objects.get(contentId);
      if (content != null) {
        objects.put(
            contentId,
            copyObject(content, content.flags(), content.owner(), newId, content.properties()));
      }
    }
    List<Long> players = new ArrayList<>(working.players());
    if ((target.flags() & ObjectFlags.FLAG_USER) != 0) {
      int index = players.indexOf(oldId);
      if (index >= 0) {
        players.set(index, newId);
      }
    }
    for (WorldObject object : List.copyOf(objects.values())) {
      recordReads.add(object.id());
      long owner = renumberedOwner(object.owner(), oldId, newId);
      List<WorldVerb> verbs = renumberedVerbOwners(object.verbs(), oldId, newId);
      List<WorldProperty> properties =
          renumberedPropertyOwners(object.properties(), oldId, newId);
      if (owner != object.owner()
          || !verbs.equals(object.verbs())
          || !properties.equals(object.properties())) {
        objects.put(
            object.id(),
            new WorldObject(
                object.id(),
                object.name(),
                object.flags(),
                owner,
                object.location(),
                object.lastMove(),
                object.parents(),
                object.contents(),
                object.children(),
                verbs,
                properties));
      }
    }
    replaceWorld(players, objects);
    for (Map.Entry<AnonymousObjectValue, WorldAnonymousObject> entry :
        List.copyOf(working.anonymousObjects().entrySet())) {
      anonymousReads.add(entry.getKey());
      WorldAnonymousObject anonymous = entry.getValue();
      List<Long> parents = renumbered(anonymous.parents(), oldId, newId);
      long owner = renumberedOwner(anonymous.owner(), oldId, newId);
      List<WorldProperty> properties =
          renumberedPropertyOwners(anonymous.properties(), oldId, newId);
      if (!parents.equals(anonymous.parents())
          || owner != anonymous.owner()
          || !properties.equals(anonymous.properties())) {
        replaceAnonymousObject(
            entry.getKey(),
            new WorldAnonymousObject(
                anonymous.name(), anonymous.flags(), owner, parents, anonymous.verbs(), properties));
      }
    }
    boolean composed = false;
    for (Map.Entry<Long, Long> renumbered : renumberedObjects.entrySet()) {
      if (renumbered.getValue() == oldId) {
        renumbered.setValue(newId);
        composed = true;
      }
    }
    if (!composed) {
      renumberedObjects.put(oldId, newId);
    }
    return newId;
  }

  private static List<Long> renumbered(List<Long> ids, long oldId, long newId) {
    List<Long> result = new ArrayList<>(ids.size());
    for (long id : ids) {
      result.add(id == oldId ? newId : id);
    }
    return result;
  }

  /** Toast: an owner equal to the new number becomes #-1; one equal to the old number moves. */
  private static long renumberedOwner(long owner, long oldId, long newId) {
    if (owner == newId) {
      return -1;
    }
    return owner == oldId ? newId : owner;
  }

  private static List<WorldVerb> renumberedVerbOwners(
      List<WorldVerb> verbs, long oldId, long newId) {
    List<WorldVerb> result = new ArrayList<>(verbs.size());
    boolean changed = false;
    for (WorldVerb verb : verbs) {
      long owner = renumberedOwner(verb.owner(), oldId, newId);
      if (owner == verb.owner()) {
        result.add(verb);
      } else {
        changed = true;
        result.add(
            new WorldVerb(
                verb.namesValue(),
                owner,
                verb.perms(),
                verb.dobj(),
                verb.preposition(),
                verb.iobj(),
                verb.programSource(),
                verb.program()));
      }
    }
    return changed ? result : verbs;
  }

  private static List<WorldProperty> renumberedPropertyOwners(
      List<WorldProperty> properties, long oldId, long newId) {
    List<WorldProperty> result = new ArrayList<>(properties.size());
    boolean changed = false;
    for (WorldProperty property : properties) {
      long owner = renumberedOwner(property.owner(), oldId, newId);
      if (owner == property.owner()) {
        result.add(property);
      } else {
        changed = true;
        result.add(
            new WorldProperty(
                property.name(),
                property.value(),
                owner,
                property.perms(),
                property.clear(),
                property.defined()));
      }
    }
    return changed ? result : properties;
  }

  /** Allocates an anonymous object without changing the permanent object-number topology. */
  public AnonymousObjectValue createAnonymousObject(long parentId, long ownerId) {
    return createAnonymousObject(parentId == -1 ? List.of() : List.of(parentId), ownerId);
  }

  /** Allocates an anonymous object with ordered permanent parents. */
  public AnonymousObjectValue createAnonymousObject(List<Long> parentIds, long ownerId) {
    List<Long> parents = validatedParents(-1, parentIds);
    List<WorldProperty> properties =
        PropertyLayoutEngine.inheritedProperties(parents, ownerId, working.objects());
    AnonymousObjectValue identity = new AnonymousObjectValue();
    replaceAnonymousObject(
        identity,
        new WorldAnonymousObject("", 0, ownerId, parents, List.of(), properties));
    return identity;
  }

  /** Allocates a WAIF whose ordered slots derive from its class's colon-prefixed properties. */
  public WaifValue createWaif(long classId, long ownerId) {
    if (object(classId).isEmpty()) {
      throw new IllegalArgumentException("missing WAIF class #" + classId);
    }
    WaifValue identity =
        new WaifValue(new ObjectValue(classId), new ObjectValue(ownerId));
    replaceWaif(identity, new WorldWaif(WaifPropdefs.clearSlots(waifPropdefs(classId))));
    return identity;
  }

  /** Reports whether a property name is a WAIF property name (Toast WAIF_PROP_PREFIX). */
  private static boolean isWaifPropertyName(String name) {
    return WaifPropdefs.isWaifPropertyName(name);
  }

  /** The class's current WAIF propdefs (Toast waif.cc gen_waif_propdefs). */
  @SuppressWarnings("ReferenceEquality") // the memo is valid for one objects map instance
  private List<WorldProperty> waifPropdefs(long classId) {
    Map<Long, WorldObject> objects = working.objects();
    if (waifPropdefsObjects != objects) {
      waifPropdefsByClass.clear();
      waifPropdefsObjects = objects;
    }
    return waifPropdefsByClass.computeIfAbsent(
        classId, id -> List.copyOf(WaifPropdefs.of(id, objects::get)));
  }

  /**
   * Toast waif.cc update_waif_propdefs, run where Toast runs it: WAIF property reads and writes
   * (including .class and .owner), value_bytes and checkpoint writes. Property and hierarchy
   * changes do not touch WAIFs; each catches up here. A WAIF whose class object is gone is
   * invalidated (waif.cc invalidate_waif): its class becomes #-1 and its slots are dropped, so a
   * class recreated later does not revive it.
   */
  public void syncWaif(WaifValue identity) {
    Objects.requireNonNull(identity, "identity");
    WorldWaif body = waif(identity).orElse(null);
    if (body == null) {
      return;
    }
    long classId = identity.classObject().value();
    if (object(classId).isEmpty()) {
      if (classId != -1) {
        identity.invalidateClass();
      }
      if (!body.properties().isEmpty()) {
        replaceWaif(identity, body.withProperties(List.of()));
      }
      return;
    }
    List<WorldProperty> definitions = waifPropdefs(classId);
    if (WaifPropdefs.sameNames(body.properties(), definitions)) {
      return;
    }
    List<WorldProperty> slots = WaifPropdefs.reconcile(body.properties(), definitions);
    if (!WaifPropdefs.sameSlots(slots, body.properties())) {
      replaceWaif(identity, body.withProperties(slots));
    }
  }

  /** Reads a WAIF override or falls back to the corresponding class property value. */
  public Optional<MooValue> readWaifProperty(WaifValue identity, String propertyName) {
    Objects.requireNonNull(propertyName, "propertyName");
    syncWaif(identity);
    WorldWaif body = waif(identity).orElse(null);
    if (body == null) {
      return Optional.empty();
    }
    String classPropertyName = ":" + propertyName;
    for (WorldProperty property : body.properties()) {
      if (property.name().equalsIgnoreCase(classPropertyName)) {
        if (!property.clear()) {
          return Optional.of(property.value());
        }
        return readObjectProperty(identity.classObject().value(), classPropertyName);
      }
    }
    return Optional.empty();
  }

  /** Returns the class property definition that governs one WAIF property. */
  public Optional<WorldProperty> waifProperty(WaifValue identity, String propertyName) {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(propertyName, "propertyName");
    return property(identity.classObject().value(), ":" + propertyName);
  }

  /** Writes one existing WAIF property override. */
  public WorldResult<MooValue> writeWaifProperty(
      WaifValue identity, String propertyName, MooValue value) {
    Objects.requireNonNull(propertyName, "propertyName");
    Objects.requireNonNull(value, "value");
    WorldWaif body = waif(identity).orElse(null);
    if (body == null) {
      return WorldResult.failed(ErrorValue.E_PROPNF);
    }
    String classPropertyName = ":" + propertyName;
    List<WorldProperty> properties = new ArrayList<>(body.properties());
    for (int index = 0; index < properties.size(); index++) {
      WorldProperty property = properties.get(index);
      if (property.name().equalsIgnoreCase(classPropertyName)) {
        properties.set(
            index,
            new WorldProperty(
                property.name(),
                value,
                property.owner(),
                property.perms(),
                false,
                property.defined()));
        replaceWaif(identity, body.withProperties(properties));
        return WorldResult.ok(value);
      }
    }
    return WorldResult.failed(ErrorValue.E_PROPNF);
  }

  /** Authorizes and writes one WAIF property for a MOO programmer. */
  public WorldResult<MooValue> writeWaifProperty(
      WaifValue identity, String propertyName, MooValue value, long programmer) {
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(propertyName, "propertyName");
    // Toast waif.cc waif_put_prop: update, the built-in names, then the class's validity.
    syncWaif(identity);
    if (propertyName.equalsIgnoreCase("class")
        || propertyName.equalsIgnoreCase("owner")
        || propertyName.equalsIgnoreCase("wizard")
        || propertyName.equalsIgnoreCase("programmer")) {
      return WorldResult.failed(ErrorValue.E_PERM);
    }
    if (waif(identity).isEmpty() || object(identity.classObject().value()).isEmpty()) {
      return WorldResult.failed(ErrorValue.E_INVIND);
    }
    WorldProperty property = waifProperty(identity, propertyName).orElse(null);
    if (property != null
        && !Access.canWrite(this, programmer, property.owner(), property.perms())) {
      return WorldResult.failed(ErrorValue.E_PERM);
    }
    if (property != null && valueRefersToWaif(value, identity)) {
      return WorldResult.failed(ErrorValue.E_RECMOVE);
    }
    return writeWaifProperty(identity, propertyName, value);
  }

  /** Returns whether a value graph contains the requested WAIF by reference identity. */
  public boolean valueRefersToWaif(MooValue value, WaifValue requested) {
    Objects.requireNonNull(value, "value");
    Objects.requireNonNull(requested, "requested");
    Deque<MooValue> pending = new ArrayDeque<>();
    Set<MooValue> expanded = Collections.newSetFromMap(new IdentityHashMap<>());
    pending.push(value);
    while (!pending.isEmpty()) {
      MooValue current = pending.pop();
      if (current instanceof WaifValue waif) {
        if (waif == requested) {
          return true;
        }
        if (!expanded.add(waif)) {
          continue;
        }
        WorldWaif body = waif(waif).orElse(null);
        if (body != null) {
          for (WorldProperty property : body.properties()) {
            pending.push(property.value());
          }
        }
      } else if (current instanceof ListValue list) {
        if (expanded.add(list)) {
          for (MooValue element : list.elements()) {
            pending.push(element);
          }
        }
      } else if (current instanceof MapValue map && expanded.add(map)) {
        for (Map.Entry<MooValue, MooValue> entry : map.entries().entrySet()) {
          pending.push(entry.getKey());
          pending.push(entry.getValue());
        }
      }
    }
    return false;
  }

  /** Removes one object from the current immutable world snapshot. */
  public WorldResult<Boolean> recycleObject(long objectId) {
    WorldObject target = object(objectId).orElse(null);
    if (target == null) {
      return WorldResult.failed(ErrorValue.E_INVARG);
    }
    Map<Long, WorldObject> oldObjects = working.objects();
    Set<Long> affectedObjects = PropertyLayoutEngine.descendantsOf(Set.of(objectId), oldObjects);
    Map<Long, WorldObject> objects = new LinkedHashMap<>(oldObjects);

    if (target.location() != -1) {
      recordReads.add(target.location());
      WorldObject location = objects.get(target.location());
      if (location != null) {
        List<Long> contents = new ArrayList<>(location.contents());
        contents.remove(objectId);
        objects.put(
            location.id(),
            new WorldObject(
                location.id(),
                location.name(),
                location.flags(),
                location.owner(),
                location.location(),
                location.lastMove(),
                location.parents(),
                contents,
                location.children(),
                location.verbs(),
                location.properties()));
      }
    }

    for (long contentId : target.contents()) {
      recordReads.add(contentId);
      WorldObject content = objects.get(contentId);
      if (content != null && content.id() != objectId) {
        objects.put(
            content.id(),
            new WorldObject(
                content.id(),
                content.name(),
                content.flags(),
                content.owner(),
                -1,
                content.lastMove(),
                content.parents(),
                content.contents(),
                content.children(),
                content.verbs(),
                content.properties()));
      }
    }

    for (long childId : target.children()) {
      recordReads.add(childId);
      WorldObject child = objects.get(childId);
      if (child != null && child.id() != objectId) {
        List<Long> replacementParents = new ArrayList<>();
        for (long parentId : child.parents()) {
          if (parentId == objectId) {
            for (long inheritedParent : target.parents()) {
              if (!replacementParents.contains(inheritedParent)) {
                replacementParents.add(inheritedParent);
              }
            }
          } else if (!replacementParents.contains(parentId)) {
            replacementParents.add(parentId);
          }
        }
        objects.put(
            child.id(),
            new WorldObject(
                child.id(),
                child.name(),
                child.flags(),
                child.owner(),
                child.location(),
                child.lastMove(),
                replacementParents,
                child.contents(),
                child.children(),
                child.verbs(),
                child.properties()));
      }
    }

    for (long parentId : target.parents()) {
      recordReads.add(parentId);
      WorldObject parent = objects.get(parentId);
      if (parent != null) {
        List<Long> children = new ArrayList<>();
        for (long childId : parent.children()) {
          if (childId == objectId) {
            for (long child : target.children()) {
              if (!children.contains(child)) {
                children.add(child);
              }
            }
          } else {
            if (!children.contains(childId)) {
              children.add(childId);
            }
          }
        }
        objects.put(
            parent.id(),
            new WorldObject(
                parent.id(),
                parent.name(),
                parent.flags(),
                parent.owner(),
                parent.location(),
                parent.lastMove(),
                parent.parents(),
                parent.contents(),
                children,
                parent.verbs(),
                parent.properties()));
      }
    }

    objects.remove(objectId);
    try {
      objects =
          PropertyLayoutEngine.rebuildPropertyLayouts(
              oldObjects, objects, new LinkedHashSet<>(target.children()));
    } catch (IllegalArgumentException error) {
      return WorldResult.failed(ErrorValue.E_INVARG);
    }
    Map<AnonymousObjectValue, WorldAnonymousObject> anonymousReplacements =
        new LinkedHashMap<>();
    for (Map.Entry<AnonymousObjectValue, WorldAnonymousObject> entry :
        working.anonymousObjects().entrySet()) {
      WorldAnonymousObject anonymous = entry.getValue();
      boolean directChild = anonymous.parents().contains(objectId);
      if (!directChild
          && !PropertyLayoutEngine.usesAffectedAncestor(
              anonymous.parents(), oldObjects, affectedObjects)) {
        continue;
      }
      List<Long> parents = new ArrayList<>();
      for (long parentId : anonymous.parents()) {
        if (parentId == objectId) {
          for (long inheritedParent : target.parents()) {
            if (!parents.contains(inheritedParent)) {
              parents.add(inheritedParent);
            }
          }
        } else if (!parents.contains(parentId)) {
          parents.add(parentId);
        }
      }
      try {
        anonymousReplacements.put(
            entry.getKey(),
            new WorldAnonymousObject(
                anonymous.name(),
                anonymous.flags(),
                anonymous.owner(),
                parents,
                anonymous.verbs(),
                PropertyLayoutEngine.rebuiltAnonymousProperties(
                    anonymous,
                    anonymous.parents(),
                    oldObjects,
                    anonymous,
                    parents,
                    objects)));
      } catch (IllegalArgumentException error) {
        return WorldResult.failed(ErrorValue.E_INVARG);
      }
    }
    List<Long> players = new ArrayList<>(working.players());
    players.remove(objectId);
    replaceWorld(players, objects);
    for (Map.Entry<AnonymousObjectValue, WorldAnonymousObject> entry :
        anonymousReplacements.entrySet()) {
      replaceAnonymousObject(entry.getKey(), entry.getValue());
    }
    return WorldResult.ok(true);
  }

  /** Changes one object's ordered parents while updating every reciprocal topology record. */
  public WorldResult<Boolean> changeParents(long objectId, List<Long> newParentIds) {
    return changeParentsFor(objectId, newParentIds);
  }

  private WorldResult<Boolean> changeParentsFor(Object identity, List<Long> newParentIds) {
    PropertyHolder holder = propertyHolder(identity).orElse(null);
    if (holder == null) {
      return WorldResult.failed(ErrorValue.E_INVARG);
    }
    if (holder instanceof WorldAnonymousObject anonymous) {
      final List<Long> newParents;
      try {
        newParents = validatedParents(-1, newParentIds);
      } catch (IllegalArgumentException error) {
        return WorldResult.failed(ErrorValue.E_INVARG);
      }
      final List<WorldProperty> properties;
      try {
        properties =
            PropertyLayoutEngine.rebuiltAnonymousProperties(
                anonymous,
                anonymous.parents(),
                working.objects(),
                anonymous,
                newParents,
                working.objects());
      } catch (IllegalArgumentException error) {
        return WorldResult.failed(ErrorValue.E_INVARG);
      }
      replaceAnonymousObject(
          (AnonymousObjectValue) identity,
          new WorldAnonymousObject(
              anonymous.name(),
              anonymous.flags(),
              anonymous.owner(),
              newParents,
              anonymous.verbs(),
              properties));
      return WorldResult.ok(true);
    }
    WorldObject target = (WorldObject) holder;
    long objectId = (Long) identity;
    final List<Long> newParents;
    try {
      newParents = validatedParents(objectId, newParentIds);
    } catch (IllegalArgumentException error) {
      return WorldResult.failed(ErrorValue.E_INVARG);
    }

    Map<Long, WorldObject> oldObjects = working.objects();
    Map<Long, WorldObject> objects = new LinkedHashMap<>(oldObjects);
    for (long oldParentId : target.parents()) {
      WorldObject oldParent = Objects.requireNonNull(objects.get(oldParentId));
      List<Long> oldChildren = new ArrayList<>();
      for (long child : oldParent.children()) {
        if (child != objectId) {
          oldChildren.add(child);
        }
      }
      objects.put(
          oldParent.id(),
          new WorldObject(
              oldParent.id(),
              oldParent.name(),
              oldParent.flags(),
              oldParent.owner(),
              oldParent.location(),
              oldParent.lastMove(),
              oldParent.parents(),
              oldParent.contents(),
              oldChildren,
              oldParent.verbs(),
              oldParent.properties()));
    }

    for (long newParentId : newParents) {
      WorldObject currentNewParent = Objects.requireNonNull(objects.get(newParentId));
      List<Long> newChildren = new ArrayList<>();
      for (long child : currentNewParent.children()) {
        if (child != objectId) {
          newChildren.add(child);
        }
      }
      newChildren.add(objectId);
      objects.put(
          currentNewParent.id(),
          new WorldObject(
              currentNewParent.id(),
              currentNewParent.name(),
              currentNewParent.flags(),
              currentNewParent.owner(),
              currentNewParent.location(),
              currentNewParent.lastMove(),
              currentNewParent.parents(),
              currentNewParent.contents(),
              newChildren,
              currentNewParent.verbs(),
              currentNewParent.properties()));
    }

    objects.put(
        objectId,
        new WorldObject(
            target.id(),
            target.name(),
            target.flags(),
            target.owner(),
            target.location(),
            target.lastMove(),
            newParents,
            target.contents(),
            target.children(),
            target.verbs(),
            target.properties()));
    try {
      objects = PropertyLayoutEngine.rebuildPropertyLayouts(oldObjects, objects, Set.of(objectId));
    } catch (IllegalArgumentException error) {
      return WorldResult.failed(ErrorValue.E_INVARG);
    }
    Set<Long> affectedObjects = PropertyLayoutEngine.descendantsOf(Set.of(objectId), objects);
    replaceWorld(working.players(), objects);
    refreshAnonymousPropertyLayouts(oldObjects, objects, affectedObjects);
    return WorldResult.ok(true);
  }

  /** Changes one anonymous object's ordered permanent parents atomically. */
  public WorldResult<Boolean> changeParents(
      AnonymousObjectValue identity, List<Long> newParentIds) {
    return changeParentsFor(Objects.requireNonNull(identity, "identity"), newParentIds);
  }

  /** Adds or removes the player flag and keeps the player index in the same transaction. */
  public WorldResult<Boolean> setPlayerFlag(long objectId, boolean enabled) {
    WorldObject object = object(objectId).orElse(null);
    if (object == null) {
      return WorldResult.failed(ErrorValue.E_INVARG);
    }
    replaceFlags(object, ObjectFlags.FLAG_USER, enabled);
    List<Long> players = new ArrayList<>(working.players());
    if (enabled && !players.contains(objectId)) {
      players.add(objectId);
    } else if (!enabled) {
      players.remove(objectId);
    }
    replaceWorld(players, working.objects());
    return WorldResult.ok(true);
  }

  /** Moves an object while updating both reciprocal topology records. */
  public WorldResult<Boolean> move(long objectId, long destinationId) {
    return move(objectId, destinationId, 0);
  }

  /** Moves an object to a one-based contents position; zero appends. */
  public WorldResult<Boolean> move(long objectId, long destinationId, long position) {
    WorldObject object = object(objectId).orElse(null);
    WorldObject destination = object(destinationId).orElse(null);
    if (object == null || (destinationId != -1 && destination == null) || position < 0) {
      return WorldResult.failed(ErrorValue.E_INVARG);
    }
    if (object.location() != -1) {
      WorldObject previous = object(object.location()).orElseThrow();
      List<Long> previousContents = new ArrayList<>(previous.contents());
      previousContents.remove(objectId);
      replaceObject(copyContents(previous, previousContents));
    }
    if (destinationId != -1) {
      WorldObject currentDestination = object(destinationId).orElseThrow();
      List<Long> destinationContents = new ArrayList<>(currentDestination.contents());
      int insertionIndex =
          position <= 0 || position > destinationContents.size()
              ? destinationContents.size()
              : (int) position - 1;
      destinationContents.add(insertionIndex, objectId);
      replaceObject(copyContents(currentDestination, destinationContents));
    }
    Map<MooValue, MooValue> lastMove =
        object.lastMove() instanceof MapValue map
            ? new LinkedHashMap<>(map.entries())
            : new LinkedHashMap<>();
    lastMove.put(
        StringValue.of("time"),
        new IntegerValue(System.currentTimeMillis() / 1_000L));
    lastMove.put(
        StringValue.of("source"),
        new ObjectValue(object.location()));
    replaceObject(
        copyObject(
            object,
            object.flags(),
            object.owner(),
            destinationId,
            new MapValue(lastMove),
            object.properties()));
    return WorldResult.ok(true);
  }

  /**
   * Adds one local property (Toast db_properties.cc db_add_propdef), rejecting a name already
   * defined on the object, an ancestor, or a descendant. A +c slot on the object itself belongs to
   * the object's owner, as every +c slot does (insert_prop2).
   */
  public WorldResult<Boolean> addProperty(
      long objectId, String name, MooValue value, long owner, PropertyPerms permissions) {
    return addPropertyFor(objectId, name, value, owner, permissions);
  }

  private WorldResult<Boolean> addPropertyFor(
      long objectId, String name, MooValue value, long owner, PropertyPerms permissions) {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(value, "value");
    Objects.requireNonNull(permissions, "permissions");
    WorldObject object = object(objectId).orElse(null);
    if (object == null || WorldProperty.isReservedName(name) || propertyFor(objectId, name).isPresent()) {
      return WorldResult.failed(ErrorValue.E_INVARG);
    }
    Map<Long, WorldObject> oldObjects = working.objects();
    for (long descendantId : PropertyLayoutEngine.descendantsOf(Set.of(objectId), oldObjects)) {
      if (localProperty(Objects.requireNonNull(oldObjects.get(descendantId)), name).isPresent()) {
        return WorldResult.failed(ErrorValue.E_INVARG);
      }
    }
    List<WorldProperty> properties = new ArrayList<>(object.properties());
    int propertyIndex = 0;
    while (propertyIndex < properties.size() && properties.get(propertyIndex).defined()) {
      propertyIndex++;
    }
    long slotOwner = permissions.chownable() ? object.owner() : owner;
    properties.add(
        propertyIndex, new WorldProperty(name, value, slotOwner, permissions, false, true));
    replaceObject(
        copyObject(object, object.flags(), object.owner(), object.location(), properties));
    Map<Long, WorldObject> newObjects =
        PropertyLayoutEngine.rebuildPropertyLayouts(
            oldObjects, working.objects(), Set.of(objectId));
    Set<Long> affectedObjects =
        PropertyLayoutEngine.descendantsOf(Set.of(objectId), newObjects);
    replaceWorld(working.players(), newObjects);
    refreshAnonymousPropertyLayouts(oldObjects, newObjects, affectedObjects);
    return WorldResult.ok(true);
  }

  /** Deletes one property definition local to the exact object. */
  public WorldResult<Boolean> deleteProperty(long objectId, String name) {
    Objects.requireNonNull(name, "name");
    WorldObject object = object(objectId).orElse(null);
    if (object == null) {
      return WorldResult.failed(ErrorValue.E_INVARG);
    }
    Map<Long, WorldObject> oldObjects = working.objects();
    List<WorldProperty> properties = new ArrayList<>(object.properties());
    int propertyIndex = -1;
    for (int index = 0; index < properties.size(); index++) {
      WorldProperty property = properties.get(index);
      if (property.defined() && property.name().equalsIgnoreCase(name)) {
        propertyIndex = index;
        break;
      }
    }
    if (propertyIndex < 0) {
      return WorldResult.failed(ErrorValue.E_PROPNF);
    }
    properties.remove(propertyIndex);
    replaceObject(
        copyObject(object, object.flags(), object.owner(), object.location(), properties));
    Map<Long, WorldObject> newObjects =
        PropertyLayoutEngine.rebuildPropertyLayouts(
            oldObjects, working.objects(), Set.of(objectId));
    Set<Long> affectedObjects =
        PropertyLayoutEngine.descendantsOf(Set.of(objectId), newObjects);
    replaceWorld(working.players(), newObjects);
    refreshAnonymousPropertyLayouts(oldObjects, newObjects, affectedObjects);
    return WorldResult.ok(true);
  }

  /** Clears one inherited property value slot without deleting its definition. */
  public WorldResult<Boolean> clearProperty(long objectId, String name) {
    Objects.requireNonNull(name, "name");
    WorldObject object = object(objectId).orElse(null);
    if (object == null) {
      return WorldResult.failed(ErrorValue.E_INVARG);
    }
    List<WorldProperty> properties = new ArrayList<>(object.properties());
    for (int index = 0; index < properties.size(); index++) {
      WorldProperty property = properties.get(index);
      if (property.name().equalsIgnoreCase(name) && !property.defined()) {
        properties.set(
            index,
            new WorldProperty(
                property.name(),
                property.value(),
                property.owner(),
                property.perms(),
                true,
                false));
        replaceObject(
            copyObject(object, object.flags(), object.owner(), object.location(), properties));
        return WorldResult.ok(true);
      }
    }
    return WorldResult.failed(ErrorValue.E_PROPNF);
  }

  /**
   * Sets the owner and permissions of the object's own slot for a local or inherited property,
   * first renaming the definition when a new name is given (Toast's set_property_info).
   *
   * <p>Only a definition local to the object can be renamed, and the new name must not reach an
   * existing, built-in, or descendant property unless it changes only the case. Descendant and
   * anonymous slots keep their values; WAIF values are kept only when both names are WAIF (":")
   * names.
   */
  public WorldResult<Boolean> setPropertyInfo(
      long objectId, String name, long owner, PropertyPerms permissions, Optional<String> newName) {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(permissions, "permissions");
    if (object(objectId).isEmpty()) {
      return WorldResult.failed(ErrorValue.E_INVARG);
    }
    String slotName = name;
    if (newName.isPresent()) {
      String renamed = newName.orElseThrow();
      if (!renamePropertyDefinition(objectId, name, renamed)) {
        return WorldResult.failed(ErrorValue.E_INVARG);
      }
      slotName = renamed;
    }
    WorldObject object = object(objectId).orElseThrow();
    List<WorldProperty> properties = new ArrayList<>(object.properties());
    for (int index = 0; index < properties.size(); index++) {
      WorldProperty property = properties.get(index);
      if (property.name().equalsIgnoreCase(slotName)) {
        properties.set(
            index,
            new WorldProperty(
                property.name(),
                property.value(),
                owner,
                permissions,
                property.clear(),
                property.defined()));
        replaceObject(
            copyObject(object, object.flags(), object.owner(), object.location(), properties));
        return WorldResult.ok(true);
      }
    }
    return WorldResult.failed(ErrorValue.E_PROPNF);
  }

  private boolean renamePropertyDefinition(long objectId, String oldName, String newName) {
    WorldObject object = object(objectId).orElseThrow();
    boolean local =
        object.properties().stream()
            .anyMatch(property -> property.defined() && property.name().equalsIgnoreCase(oldName));
    if (!local) {
      return false;
    }
    Set<Long> affected = PropertyLayoutEngine.descendantsOf(Set.of(objectId), working.objects());
    if (!oldName.equalsIgnoreCase(newName)) {
      if (WorldProperty.isReservedName(newName) || propertyFor(objectId, newName).isPresent()) {
        return false;
      }
      for (long descendantId : affected) {
        if (localProperty(object(descendantId).orElseThrow(), newName).isPresent()) {
          return false;
        }
      }
    }
    Map<Long, WorldObject> objectsBefore = working.objects();
    Map<Long, WorldObject> objects = new LinkedHashMap<>(working.objects());
    for (long affectedId : affected) {
      WorldObject affectedObject = Objects.requireNonNull(objects.get(affectedId));
      objects.put(
          affectedId,
          copyObject(
              affectedObject,
              affectedObject.flags(),
              affectedObject.owner(),
              affectedObject.location(),
              renamedSlots(affectedObject.properties(), oldName, newName)));
    }
    replaceWorld(working.players(), objects);
    for (Map.Entry<AnonymousObjectValue, WorldAnonymousObject> entry :
        List.copyOf(working.anonymousObjects().entrySet())) {
      WorldAnonymousObject anonymous = entry.getValue();
      if (PropertyLayoutEngine.usesAffectedAncestor(anonymous.parents(), objects, affected)) {
        replaceAnonymousObject(
            entry.getKey(),
            new WorldAnonymousObject(
                anonymous.name(),
                anonymous.flags(),
                anonymous.owner(),
                anonymous.parents(),
                anonymous.verbs(),
                renamedSlots(anonymous.properties(), oldName, newName)));
      }
    }
    // Toast waif.cc waif_rename_propdef: a rename between two WAIF (":") names renames the
    // propdef in the class's cached list in place, so a WAIF holding that list (one up to date
    // with its class) keeps the value; any other WAIF, and any other rename, catches up at its
    // next access (syncWaif), where the renamed propdef is a new one and its value is lost.
    if (isWaifPropertyName(oldName) && isWaifPropertyName(newName)) {
      Map<WaifValue, WorldWaif> renamed = new LinkedHashMap<>();
      for (Map.Entry<WaifValue, WorldWaif> entry : workingWorld().waifs().entrySet()) {
        long classId = entry.getKey().classObject().value();
        if (affected.contains(classId)
            && WaifPropdefs.sameNames(
                entry.getValue().properties(),
                WaifPropdefs.of(classId, objectsBefore::get))) {
          renamed.put(
              entry.getKey(),
              entry.getValue().withProperties(
                  renamedSlots(entry.getValue().properties(), oldName, newName)));
        }
      }
      replaceWaifs(renamed);
    }
    return true;
  }

  private static List<WorldProperty> renamedSlots(
      List<WorldProperty> properties, String oldName, String newName) {
    List<WorldProperty> renamed = new ArrayList<>(properties.size());
    for (WorldProperty property : properties) {
      renamed.add(
          property.name().equalsIgnoreCase(oldName)
              ? new WorldProperty(
                  newName,
                  property.value(),
                  property.owner(),
                  property.perms(),
                  property.clear(),
                  property.defined())
              : property);
    }
    return renamed;
  }

  /** Adds one local verb using the existing immutable verb record. */
  public int addVerb(long objectId, String names, long owner, VerbPerms permissions, ArgSpec dobj, int preposition, ArgSpec iobj) {
    return addVerbFor(objectId, names, owner, permissions, dobj, preposition, iobj);
  }

  private int addVerbFor(
      Object identity, String names, long owner, VerbPerms permissions, ArgSpec dobj, int preposition, ArgSpec iobj) {
    Objects.requireNonNull(names, "names");
    PropertyHolder holder = propertyHolder(identity).orElse(null);
    if (holder == null) {
      return 0;
    }
    List<WorldVerb> verbs = new ArrayList<>(holder.verbs());
    verbs.add(new WorldVerb(names, owner, permissions, dobj, preposition, iobj, ""));
    replacePropertyHolder(
        identity,
        copyPropertyHolder(holder, holder.name(), holder.owner(), verbs, holder.properties()));
    return verbs.size();
  }

  /** Deletes one resolved zero-based local verb from the immutable object record. */
  public WorldResult<Boolean> deleteVerb(long objectId, int verbIndex) {
    WorldObject object = object(objectId).orElse(null);
    if (object == null || verbIndex < 0 || verbIndex >= object.verbs().size()) {
      return WorldResult.failed(ErrorValue.E_VERBNF);
    }
    List<WorldVerb> verbs = new ArrayList<>(object.verbs());
    verbs.remove(verbIndex);
    replacePropertyHolder(
        objectId,
        copyPropertyHolder(object, object.name(), object.owner(), verbs, object.properties()));
    return WorldResult.ok(true);
  }

  /** Replaces the source of one resolved zero-based local verb. */
  public WorldResult<Boolean> setVerbCode(
      long objectId, int verbIndex, String programSource) {
    return setVerbCode(objectId, verbIndex, programSource, new MooCompiler().compile(programSource));
  }

  /** Installs already validated source and its compiled program. */
  public WorldResult<Boolean> setVerbCode(
      long objectId, int verbIndex, String source, BytecodeProgram program) {
    return setVerbCodeFor(objectId, verbIndex, source, program);
  }

  private WorldResult<Boolean> setVerbCodeFor(
      Object identity, int verbIndex, String programSource,
      BytecodeProgram program) {
    Objects.requireNonNull(programSource, "programSource");
    PropertyHolder holder = propertyHolder(identity).orElse(null);
    if (holder == null || verbIndex < 0 || verbIndex >= holder.verbs().size()) {
      return WorldResult.failed(ErrorValue.E_VERBNF);
    }
    List<WorldVerb> verbs = new ArrayList<>(holder.verbs());
    WorldVerb verb = verbs.get(verbIndex);
    verbs.set(
        verbIndex,
        new WorldVerb(
            verb.namesValue(),
            verb.owner(),
            verb.perms(),
            verb.dobj(),
            verb.preposition(),
            verb.iobj(),
            programSource, program));
    replacePropertyHolder(
        identity,
        copyPropertyHolder(holder, holder.name(), holder.owner(), verbs, holder.properties()));
    return WorldResult.ok(true);
  }

  /** Replaces the information fields of one resolved zero-based local verb. */
  public WorldResult<Boolean> setVerbInfo(
      long objectId, int verbIndex, String names, long owner, VerbPerms permissions) {
    Objects.requireNonNull(names, "names");
    WorldObject object = object(objectId).orElse(null);
    if (object == null || verbIndex < 0 || verbIndex >= object.verbs().size()) {
      return WorldResult.failed(ErrorValue.E_VERBNF);
    }
    List<WorldVerb> verbs = new ArrayList<>(object.verbs());
    WorldVerb verb = verbs.get(verbIndex);
    verbs.set(
        verbIndex,
        new WorldVerb(
            names,
            owner,
            permissions,
            verb.dobj(),
            verb.preposition(),
            verb.iobj(),
            verb.programSource(), verb.program()));
    replaceObject(
        new WorldObject(
            object.id(),
            object.name(),
            object.flags(),
            object.owner(),
            object.location(),
            object.lastMove(),
            object.parents(),
            object.contents(),
            object.children(),
            verbs,
            object.properties()));
    return WorldResult.ok(true);
  }

  /** Replaces the argument fields of one resolved zero-based local verb. */
  public WorldResult<Boolean> setVerbArgs(
      long objectId, int verbIndex, ArgSpec direct, int preposition, ArgSpec indirect) {
    WorldObject object = object(objectId).orElse(null);
    if (object == null || verbIndex < 0 || verbIndex >= object.verbs().size()) {
      return WorldResult.failed(ErrorValue.E_VERBNF);
    }
    List<WorldVerb> verbs = new ArrayList<>(object.verbs());
    WorldVerb verb = verbs.get(verbIndex);
    verbs.set(
        verbIndex,
        new WorldVerb(
            verb.namesValue(),
            verb.owner(),
            verb.perms(),
            direct,
            preposition,
            indirect,
            verb.programSource(), verb.program()));
    replaceObject(
        new WorldObject(
            object.id(),
            object.name(),
            object.flags(),
            object.owner(),
            object.location(),
            object.lastMove(),
            object.parents(),
            object.contents(),
            object.children(),
            verbs,
            object.properties()));
    return WorldResult.ok(true);
  }

  private static Optional<WorldProperty> localProperty(
      PropertyHolder object, String propertyName) {
    return Optional.ofNullable(((WorldProperties) object.properties()).findByName(propertyName));
  }

  private Optional<PropertyHolder> propertyHolder(Object identity) {
    if (identity instanceof Long objectId) {
      return object(objectId).map(PropertyHolder.class::cast);
    }
    if (identity instanceof AnonymousObjectValue anonymous) {
      return anonymousObject(anonymous).map(PropertyHolder.class::cast);
    }
    throw new IllegalArgumentException("unsupported property holder identity");
  }

  public boolean isWizard(long programmer) {
    WorldObject object = object(programmer).orElse(null);
    return object != null && ObjectFlags.isWizard(object.flags());
  }

  private List<Long> validatedParents(long objectId, List<Long> requestedParents) {
    for (long parentId : requestedParents) {
      object(parentId);
      if (parentId >= 0) {
        ancestry(parentId);
      }
    }
    if (objectId >= 0) {
      object(objectId);
    }
    return PropertyLayoutEngine.validateNewParents(
        objectId, requestedParents, working.objects());
  }

  private void refreshAnonymousPropertyLayouts(
      Map<Long, WorldObject> oldObjects,
      Map<Long, WorldObject> newObjects,
      Set<Long> affectedObjects) {
    for (Map.Entry<AnonymousObjectValue, WorldAnonymousObject> entry :
        List.copyOf(working.anonymousObjects().entrySet())) {
      WorldAnonymousObject object = entry.getValue();
      if (!PropertyLayoutEngine.usesAffectedAncestor(
              object.parents(), oldObjects, affectedObjects)
          && !PropertyLayoutEngine.usesAffectedAncestor(
              object.parents(), newObjects, affectedObjects)) {
        continue;
      }
      List<WorldProperty> properties =
          PropertyLayoutEngine.rebuiltAnonymousProperties(
              object,
              object.parents(),
              oldObjects,
              object,
              object.parents(),
              newObjects);
      replaceAnonymousObject(
          entry.getKey(),
          new WorldAnonymousObject(
              object.name(),
              object.flags(),
              object.owner(),
              object.parents(),
              object.verbs(),
              properties));
    }
  }

  private void replaceFlags(WorldObject object, int flag, boolean enabled) {
    int flags = enabled ? object.flags() | flag : object.flags() & ~flag;
    replaceObject(
        copyObject(object, flags, object.owner(), object.location(), object.properties()));
  }

  private void replaceObject(WorldObject replacement) {
    ensureActiveTransaction();
    if (!sameCallableVerbShape(working.objects().get(replacement.id()), replacement)) {
      callableVerbLookupChanged = true;
    }
    Map<Long, WorldObject> objects = WorldRecords.with(working.objects(), replacement.id(), replacement);
    World next = new World(base.revision(), working.players(), objects,
        working.lastUsedObjectId(), working.anonymousObjects(), working.waifs(),
        working.pendingFinalization());
    if (Objects.equals(base.objects().get(replacement.id()), replacement)) {
      recordWrites.remove(replacement.id());
    } else {
      recordWrites.add(replacement.id());
    }
    working = next;
  }

  private void replacePropertyHolder(Object identity, PropertyHolder replacement) {
    if (identity instanceof Long && replacement instanceof WorldObject object) {
      replaceObject(object);
      return;
    }
    if (identity instanceof AnonymousObjectValue anonymous
        && replacement instanceof WorldAnonymousObject object) {
      replaceAnonymousObject(anonymous, object);
      return;
    }
    throw new IllegalArgumentException("property holder identity does not match record kind");
  }

  private static PropertyHolder copyPropertyHolder(
      PropertyHolder holder,
      String name,
      long owner,
      List<WorldVerb> verbs,
      List<WorldProperty> properties) {
    return switch (holder) {
      case WorldObject object ->
          new WorldObject(
              object.id(),
              name,
              object.flags(),
              owner,
              object.location(),
              object.lastMove(),
              object.parents(),
              object.contents(),
              object.children(),
              verbs,
              properties);
      default ->
          new WorldAnonymousObject(
              name, holder.flags(), owner, holder.parents(), verbs, properties);
    };
  }

  private void replaceAnonymousObject(
      AnonymousObjectValue identity, WorldAnonymousObject replacement) {
    ensureActiveTransaction();
    if (!sameCallableVerbShape(working.anonymousObjects().get(identity), replacement)) {
      callableVerbLookupChanged = true;
    }
    Map<AnonymousObjectValue, WorldAnonymousObject> anonymousObjects =
        WorldRecords.with(working.anonymousObjects(), identity, replacement);
    World next =
        new World(
            base.revision(),
            working.players(),
            working.objects(),
            working.lastUsedObjectId(),
            anonymousObjects,
            working.waifs(),
            working.pendingFinalization());
    if (Objects.equals(base.anonymousObjects().get(identity), replacement)) {
      anonymousWrites.remove(identity);
    } else {
      anonymousWrites.add(identity);
    }
    working = next;
  }

  private void replaceWaif(WaifValue identity, WorldWaif replacement) {
    replaceWaifs(Map.of(identity, replacement));
  }

  private void replaceWaifs(Map<WaifValue, WorldWaif> replacements) {
    ensureActiveTransaction();
    for (Map.Entry<WaifValue, WorldWaif> replacement : replacements.entrySet()) {
      pendingWaifEdits.put(replacement.getKey(), Optional.of(replacement.getValue()));
      if (Objects.equals(base.waifs().get(replacement.getKey()), replacement.getValue())) {
        waifWrites.remove(replacement.getKey());
      } else {
        waifWrites.add(replacement.getKey());
      }
    }
  }

  private void replaceWorld(List<Long> players, Map<Long, WorldObject> objects) {
    replaceWorld(players, objects, working.lastUsedObjectId());
  }

  private void replaceWorld(
      List<Long> players, Map<Long, WorldObject> objects, long lastUsedObjectId) {
    ensureActiveTransaction();
    World replacement =
        new World(
            base.revision(),
            players,
            WorldRecords.derived(working.objects(), objects),
            lastUsedObjectId,
            working.anonymousObjects(),
            working.waifs(),
            working.pendingFinalization());
    Set<Long> candidates = new LinkedHashSet<>(working.objects().keySet());
    candidates.addAll(replacement.objects().keySet());
    for (long objectId : candidates) {
      if (!Objects.equals(working.objects().get(objectId), replacement.objects().get(objectId))) {
        if (Objects.equals(base.objects().get(objectId), replacement.objects().get(objectId))) {
          recordWrites.remove(objectId);
        } else {
          recordWrites.add(objectId);
        }
      }
    }
    playersWritten = !base.players().equals(replacement.players());
    callableVerbLookupChanged = true;
    working = replacement;
  }

  World baseWorld() {
    return base;
  }

  World workingWorld() {
    if (!pendingWaifEdits.isEmpty()) {
      Map<WaifValue, WorldWaif> replacements = new LinkedHashMap<>();
      for (Map.Entry<WaifValue, Optional<WorldWaif>> edit : pendingWaifEdits.entrySet()) {
        if (edit.getValue().isPresent()) {
          replacements.put(edit.getKey(), edit.getValue().orElseThrow());
        }
      }
      Map<WaifValue, WorldWaif> waifs =
          WorldRecords.updated(working.waifs(), pendingWaifEdits.keySet(), replacements);
      working = new World(base.revision(), working.players(), working.objects(),
          working.lastUsedObjectId(), working.anonymousObjects(), waifs,
          working.pendingFinalization());
      pendingWaifEdits.clear();
    }
    return working;
  }

  boolean hasPendingWaifEdits() {
    return !pendingWaifEdits.isEmpty();
  }

  boolean callableVerbLookupChanged() {
    return callableVerbLookupChanged;
  }

  // The same verb list means unchanged; a rebuilt list is treated as changed, conservatively.
  @SuppressWarnings("ReferenceEquality")
  private static boolean sameCallableVerbShape(
      @Nullable PropertyHolder previous, PropertyHolder replacement) {
    return previous != null
        && previous.verbs() == replacement.verbs()
        && previous.parents().equals(replacement.parents());
  }

  Set<Long> recordReads() {
    return Collections.unmodifiableSet(recordReads);
  }

  /** Old-to-new object numbers moved by renumberObject in this transaction. */
  Map<Long, Long> renumberedObjects() {
    return Collections.unmodifiableMap(renumberedObjects);
  }

  Set<Long> recordWrites() {
    return Collections.unmodifiableSet(recordWrites);
  }

  Set<AnonymousObjectValue> anonymousWrites() {
    return Collections.unmodifiableSet(anonymousWrites);
  }

  Set<AnonymousObjectValue> anonymousReads() {
    return Collections.unmodifiableSet(anonymousReads);
  }

  Set<WaifValue> waifReads() {
    return Collections.unmodifiableSet(waifReads);
  }

  Set<WaifValue> waifWrites() {
    return Collections.unmodifiableSet(waifWrites);
  }

  boolean pendingFinalizationWritten() {
    return pendingFinalizationWritten;
  }

  private static long greatestObjectId(List<WorldObject> objects) {
    long greatest = -1;
    for (WorldObject object : objects) {
      greatest = Math.max(greatest, object.id());
    }
    return greatest;
  }

  Set<ScanPredicate> scanPredicates() {
    return Collections.unmodifiableSet(scanPredicates);
  }

  boolean playersWritten() {
    return playersWritten;
  }

  List<MooValue> stagedEffects() {
    return List.copyOf(stagedEffects);
  }

  int retainedRevisionCount() {
    ensureRoot();
    return history.retainedRevisionCount();
  }

  List<Long> retainedRevisions() {
    ensureRoot();
    return history.retainedRevisions();
  }

  /** One close-once lease over an immutable committed world revision. */
  public static final class RetainedSnapshot implements AutoCloseable {
    private final WorldHistory history;
    private final World revision;
    private boolean closed;

    private RetainedSnapshot(WorldHistory history, World revision) {
      this.history = history;
      this.revision = revision;
    }

    /** Returns the immutable snapshot held by this lease. */
    public WorldSnapshot snapshot() {
      if (closed) {
        throw new IllegalStateException("retained snapshot is closed");
      }
      return revision.snapshot();
    }

    @Override
    public void close() {
      if (!closed) {
        closed = true;
        history.release(revision);
      }
    }
  }

  private void ensureRoot() {
    if (transaction) {
      throw new IllegalStateException("operation requires committed world owner");
    }
  }

  private void ensureActiveTransaction() {
    if (!transaction) {
      throw new IllegalStateException("begin a transaction before reading or writing world state");
    }
    if (completed) {
      throw new IllegalStateException("transaction is already complete");
    }
  }

  private static WorldObject copyChildren(WorldObject object, List<Long> children) {
    return new WorldObject(
        object.id(),
        object.name(),
        object.flags(),
        object.owner(),
        object.location(),
        object.lastMove(),
        object.parents(),
        object.contents(),
        children,
        object.verbs(),
        object.properties());
  }

  private static WorldObject copyParents(WorldObject object, List<Long> parents) {
    return new WorldObject(
        object.id(),
        object.name(),
        object.flags(),
        object.owner(),
        object.location(),
        object.lastMove(),
        parents,
        object.contents(),
        object.children(),
        object.verbs(),
        object.properties());
  }

  private static WorldObject copyContents(WorldObject object, List<Long> contents) {
    return new WorldObject(
        object.id(),
        object.name(),
        object.flags(),
        object.owner(),
        object.location(),
        object.lastMove(),
        object.parents(),
        contents,
        object.children(),
        object.verbs(),
        object.properties());
  }

  private static WorldObject copyObject(
      WorldObject object, int flags, long owner, long location, List<WorldProperty> properties) {
    return copyObject(object, flags, owner, location, object.lastMove(), properties);
  }

  private static WorldObject copyObject(
      WorldObject object,
      int flags,
      long owner,
      long location,
      MooValue lastMove,
      List<WorldProperty> properties) {
    return new WorldObject(
        object.id(),
        object.name(),
        flags,
        owner,
        location,
        lastMove,
        object.parents(),
        object.contents(),
        object.children(),
        object.verbs(),
        properties);
  }

  /** Closed scan predicates recorded for validation against a fixed snapshot. */
  public enum ScanPredicate {
    OBJECT_IDS,
    PLAYERS,
    PENDING_FINALIZATION
  }

  /** Toast's positive, negative, miss, generation, and bucket-depth cache statistics. */
  public record VerbCacheStats(
      long hits, long negativeHits, long misses, long generation, List<Integer> histogram) {
    public VerbCacheStats {
      histogram = List.copyOf(histogram);
      if (histogram.size() != 17) {
        throw new IllegalArgumentException("verb cache histogram must contain 17 depths");
      }
    }
  }

  /** The immutable result of non-publishing validation against the current committed revision. */
  public record ValidationResult(
      long revision,
      Set<Long> conflictingRecords,
      Set<AnonymousObjectValue> conflictingAnonymousRecords,
      Set<WaifValue> conflictingWaifs,
      Set<ScanPredicate> conflictingPredicates) {
    public ValidationResult {
      conflictingRecords = Collections.unmodifiableSet(new LinkedHashSet<>(conflictingRecords));
      conflictingAnonymousRecords =
          Collections.unmodifiableSet(new LinkedHashSet<>(conflictingAnonymousRecords));
      conflictingWaifs = Collections.unmodifiableSet(new LinkedHashSet<>(conflictingWaifs));
      conflictingPredicates =
          Collections.unmodifiableSet(new LinkedHashSet<>(conflictingPredicates));
    }

    /** Returns whether the transaction's exact footprint remains current. */
    public boolean isValid() {
      return conflictingRecords.isEmpty()
          && conflictingAnonymousRecords.isEmpty()
          && conflictingWaifs.isEmpty()
          && conflictingPredicates.isEmpty();
    }
  }

  /** The explicit result of one atomic validation and publication attempt. */
  public record CommitResult(
      Status status,
      long revision,
      Set<Long> conflictingRecords,
      Set<AnonymousObjectValue> conflictingAnonymousRecords,
      Set<WaifValue> conflictingWaifs,
      Set<ScanPredicate> conflictingPredicates,
      List<MooValue> effects) {
    /** Takes immutable copies of conflict evidence and published effects. */
    public CommitResult {
      Objects.requireNonNull(status, "status");
      conflictingRecords = Collections.unmodifiableSet(new LinkedHashSet<>(conflictingRecords));
      conflictingAnonymousRecords =
          Collections.unmodifiableSet(new LinkedHashSet<>(conflictingAnonymousRecords));
      conflictingWaifs = Collections.unmodifiableSet(new LinkedHashSet<>(conflictingWaifs));
      conflictingPredicates =
          Collections.unmodifiableSet(new LinkedHashSet<>(conflictingPredicates));
      effects = List.copyOf(effects);
    }

    static CommitResult committed(long revision, List<MooValue> effects) {
      return new CommitResult(
          Status.COMMITTED, revision, Set.of(), Set.of(), Set.of(), Set.of(), effects);
    }

    static CommitResult conflict(
        long revision,
        Set<Long> conflictingRecords,
        Set<AnonymousObjectValue> conflictingAnonymousRecords,
        Set<WaifValue> conflictingWaifs,
        Set<ScanPredicate> conflictingPredicates) {
      return new CommitResult(
          Status.CONFLICT,
          revision,
          conflictingRecords,
          conflictingAnonymousRecords,
          conflictingWaifs,
          conflictingPredicates,
          List.of());
    }

    /** Returns whether this transaction published its records and effects. */
    public boolean isCommitted() {
      return status == Status.COMMITTED;
    }
  }

  /** Terminal publication outcomes. */
  public enum Status {
    COMMITTED,
    CONFLICT
  }
}
