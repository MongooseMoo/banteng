package world.mongoose.banteng.runtime;

import java.util.AbstractSet;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Deque;
import java.util.ArrayDeque;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;
import jdk.jfr.FlightRecorder;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.builtin.family.ConnectionBuiltins;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.WaifValue;
import world.mongoose.banteng.world.WorldAnonymousObject;
import world.mongoose.banteng.world.WorldObject;
import world.mongoose.banteng.world.WorldProperty;
import world.mongoose.banteng.world.WorldSnapshot;
import world.mongoose.banteng.world.WorldWaif;
import world.mongoose.banteng.vm.MooVm.RootVerbCall;
import world.mongoose.banteng.world.WorldTxn.ResolvedVerb;
import world.mongoose.banteng.vm.VmSnapshot;
import world.mongoose.banteng.runtime.MooRuntime.AttemptContext;
import world.mongoose.banteng.runtime.MooRuntime.RuntimeContinuation;

final class FinalizationCollector {
  private final MooRuntime runtime;
  private static final int COMMITTED_REACHABILITY_ENTRIES = 4;
  private static final int MAX_LAYER_ENTRIES = 4096;
  // Newest first: reachability of recent committed revisions, which later snapshots extend.
  private volatile List<PermanentReachability> committedReachability = List.of();

  /**
   * Anonymous objects and WAIFs reachable from permanent objects at {@code graph}, with how many
   * permanent or reachable records reference each one ({@code referrers}; absent means none).
   */
  private record PermanentReachability(
      WorldSnapshot.CollectibleGraph graph,
      Set<AnonymousObjectValue> anonymous,
      Set<WaifValue> waifs,
      Map<MooValue, Integer> referrers) {
    boolean contains(MooValue value) {
      return switch (value) {
        case AnonymousObjectValue identity -> anonymous.contains(identity);
        case WaifValue identity -> waifs.contains(identity);
        default -> false;
      };
    }

    /** The reachable nodes, where marking can stop: everything they reach is reachable. */
    Set<MooValue> nodes() {
      return new AbstractSet<>() {
        @Override
        public boolean contains(Object value) {
          return value instanceof MooValue moo && PermanentReachability.this.contains(moo);
        }

        @Override
        public Iterator<MooValue> iterator() {
          return Stream.<MooValue>concat(anonymous.stream(), waifs.stream()).iterator();
        }

        @Override
        public int size() {
          return anonymous.size() + waifs.size();
        }
      };
    }
  }

  FinalizationCollector(MooRuntime runtime) {
    this.runtime = runtime;
  }

  void finalizePendingObjects(AttemptContext context) {
    List<MooValue> pending = context.world.pendingFinalization();
    if (pending.isEmpty()) {
      return;
    }
    WorldSnapshot snapshot = context.world.snapshot();
    Set<AnonymousObjectValue> finalizing = new LinkedHashSet<>();
    Set<MooValue> traversed = identitySet();
    Set<WaifValue> visitedWaifs = new LinkedHashSet<>();
    List<WaifValue> finalizingWaifs = new ArrayList<>();
    List<MooValue> remaining = new ArrayList<>();
    for (MooValue value : pending) {
      if (value instanceof AnonymousObjectValue anonymous) {
        FinalizationCollector.markFinalizingAnonymous(anonymous, snapshot, finalizing, visitedWaifs, traversed);
      } else if (value instanceof WaifValue waif) {
        finalizingWaifs.add(waif);
      } else {
        remaining.add(value);
      }
    }
    Optional<Unreachable> unreachable = context.unreachable;
    context.unreachable = Optional.empty();
    Set<AnonymousObjectValue> withoutHook = new LinkedHashSet<>();
    for (AnonymousObjectValue anonymous : finalizing) {
      // A recycle() that never finished has called the verb already.
      boolean recycled =
          context.world.anonymousObject(anonymous).map(WorldAnonymousObject::recycled).orElse(false);
      ResolvedVerb recycle = recycled ? null
          : context.world.resolveVerb(anonymous, "recycle", true).orElse(null);
      if (recycle == null) {
        withoutHook.add(anonymous);
        continue;
      }
      remaining.add(anonymous);
      RootVerbCall locals = new RootVerbCall(anonymous, -1, -1, "recycle",
          new ListValue(List.of()), "", Optional.empty());
      context.spawnedSteps
          .add(
              runtime.startStored(context,
                  recycle,
                  locals,
                  RuntimeContinuation.anonymousFinalization(anonymous)));
    }
    context.world.removeAnonymousObjects(withoutHook);
    finalizeWaifs(context, finalizingWaifs, unreachable, remaining);
    context.world.replacePendingFinalization(remaining);
  }

  /**
   * Starts the {@code :recycle} of each WAIF that has one and has not run it, and frees the
   * others. Freeing a WAIF drops what it holds (Toast free_waif), so a WAIF only it held follows
   * at once when the scan that queued it says which bodies are unreachable, else at the next scan.
   */
  private void finalizeWaifs(AttemptContext context, List<WaifValue> waifs,
      Optional<Unreachable> unreachable, List<MooValue> remaining) {
    Map<MooValue, Integer> holders = null;
    Deque<WaifValue> ready = new ArrayDeque<>(waifs);
    while (!ready.isEmpty()) {
      WaifValue waif = ready.removeFirst();
      WorldWaif body = context.world.waif(waif).orElse(null);
      if (body == null) continue;
      ResolvedVerb recycle = body.finalized() ? null
          : context.world.resolveVerb(waif.classObject().value(), ":recycle", true).orElse(null);
      if (recycle == null) {
        Set<MooValue> held = WorldSnapshot.references(body);
        if (!held.isEmpty() && unreachable.isPresent()) {
          if (holders == null) holders = holders(context.world.snapshot(), unreachable.orElseThrow());
          for (MooValue value : held) {
            Integer left = holders.computeIfPresent(value, (key, count) -> count - 1);
            if (left != null && left == 0 && value instanceof WaifValue inner) ready.add(inner);
          }
        }
        context.world.removeWaifs(Set.of(waif));
        continue;
      }
      remaining.add(waif);
      RootVerbCall locals = new RootVerbCall(waif, -1, -1, ":recycle",
          new ListValue(List.of()), "", Optional.empty());
      context.spawnedSteps
          .add(
              runtime.startStored(context,
                  recycle,
                  locals,
                  RuntimeContinuation.backgroundWaifFinalization(waif)));
    }
  }

  /** Frees the queued WAIFs that have run their {@code :recycle}, and what only they held. */
  void freeFinalizedWaifs(AttemptContext context) {
    List<WaifValue> finalized = new ArrayList<>();
    List<MooValue> remaining = new ArrayList<>();
    for (MooValue value : context.world.pendingFinalization()) {
      if (value instanceof WaifValue waif
          && context.world.waif(waif).map(WorldWaif::finalized).orElse(true)) {
        finalized.add(waif);
      } else {
        remaining.add(value);
      }
    }
    if (finalized.isEmpty()) return;
    Optional<Unreachable> unreachable = context.unreachable;
    context.unreachable = Optional.empty();
    finalizeWaifs(context, finalized, unreachable, remaining);
    context.world.replacePendingFinalization(remaining);
  }

  /** How many unreachable bodies hold each unreachable WAIF that is held by one. */
  private static Map<MooValue, Integer> holders(WorldSnapshot snapshot, Unreachable unreachable) {
    Map<MooValue, Integer> holders = new HashMap<>();
    Stream.<MooValue>concat(unreachable.waifs().stream(), unreachable.anonymous().stream())
        .flatMap(holder -> WorldSnapshot.references(body(snapshot, holder)).stream())
        .filter(value -> value instanceof WaifValue waif && unreachable.waifs().contains(waif))
        .forEach(value -> holders.merge(value, 1, Integer::sum));
    return holders;
  }

  /** The bodies one scan found unreachable, each of them queued or held by a queued one. */
  record Unreachable(Set<AnonymousObjectValue> anonymous, Set<WaifValue> waifs) {}

  void finishAnonymousFinalization(AttemptContext context, AnonymousObjectValue anonymous) {
    context.world.removeAnonymousObjects(Set.of(anonymous));
    List<MooValue> remaining = new ArrayList<>();
    for (MooValue value : context.world.pendingFinalization()) {
      if (value != anonymous) {
        remaining.add(value);
      }
    }
    context.world.replacePendingFinalization(remaining);
  }

  void collectAfterAnonymousFinalization(AttemptContext context,
      AnonymousObjectValue target,
      List<VmSnapshot> otherTaskRoots,
      boolean startNextFinalizationWave) {
    Objects.requireNonNull(target, "target");
    List<MooValue> transientRoots =
        context.world.anonymousObject(target).orElseThrow().collectibleProperties().stream()
            .filter(WorldProperty::defined)
            .map(WorldProperty::value)
            .toList();
    finishAnonymousFinalization(context, target);
    queueUnreachableAnonymousObjects(context, otherTaskRoots, transientRoots);
    finalizePendingObjects(context);
    if (startNextFinalizationWave) {
      queueUnreachableAnonymousObjects(context, otherTaskRoots);
      finalizePendingObjects(context);
    }
  }

  /**
   * Ends a WAIF's {@code :recycle}: frees the WAIF unless the verb stored it somewhere, and queues
   * what only it held (Toast server.cc recycle_waifs).
   */
  void finishWaifFinalization(AttemptContext context, WaifValue root) {
    context.world.markWaifFinalized(root);
    List<MooValue> remaining = new ArrayList<>();
    for (MooValue value : context.world.pendingFinalization()) {
      if (value != root) {
        remaining.add(value);
      }
    }
    context.world.replacePendingFinalization(remaining);
    WorldWaif body = context.world.waif(root).orElse(null);
    if (body == null) return;
    if (!body.collectibleProperties().isEmpty()) {
      queueUnreachableAnonymousObjects(context, context.otherTaskRoots);
      return;
    }
    WorldSnapshot snapshot = context.world.snapshot();
    PermanentReachability permanent = permanentReachability(context.world.baseSnapshot(), snapshot);
    if (!permanent.contains(root)
        && !heldByTasks(snapshot, permanent, context.otherTaskRoots, List.of()).waifs().contains(root)) {
      context.foundUnreachable = true;
      context.world.removeWaifs(Set.of(root));
    }
  }

  void queueUnreachableAnonymousObjects(AttemptContext context,
      List<VmSnapshot> otherTaskRoots, VmSnapshot... taskRoots) {
    queueUnreachableAnonymousObjects(context, otherTaskRoots, List.of(), taskRoots);
  }

  void queueUnreachableAnonymousObjects(AttemptContext context,
      List<VmSnapshot> otherTaskRoots,
      List<MooValue> transientRoots,
      VmSnapshot... taskRoots) {
    context.unreachable = Optional.empty();
    WorldSnapshot snapshot = context.world.snapshot();
    if (snapshot.anonymousObjects().isEmpty() && snapshot.waifs().isEmpty()) return;
    @Nullable FinalizationScanEvent scan = null;
    if (FlightRecorder.isInitialized()) {
      scan = new FinalizationScanEvent();
      scan.taskId = context.taskId;
      scan.begin();
    }
    PermanentReachability permanent =
        permanentReachability(context.world.baseSnapshot(), snapshot);
    Set<AnonymousObjectValue> unclaimed = new LinkedHashSet<>();
    for (AnonymousObjectValue identity : snapshot.anonymousObjects().keySet()) {
      if (!permanent.anonymous().contains(identity)) unclaimed.add(identity);
    }
    Set<WaifValue> unclaimedWaifs = new LinkedHashSet<>();
    for (WaifValue identity : snapshot.waifs().keySet()) {
      if (!permanent.waifs().contains(identity)) unclaimedWaifs.add(identity);
    }
    // Other roots can only reduce the set of bodies eligible for finalization.
    if (unclaimed.isEmpty() && unclaimedWaifs.isEmpty()) return;

    Held held = heldByTasks(snapshot, permanent,
        Stream.concat(otherTaskRoots.stream(), Arrays.stream(taskRoots)).toList(), transientRoots);
    Set<AnonymousObjectValue> reachable = held.anonymous();
    Set<WaifValue> visitedWaifs = held.waifs();
    context.foundUnreachable |= !reachable.containsAll(unclaimed)
        || !visitedWaifs.containsAll(unclaimedWaifs);

    List<MooValue> pending = new ArrayList<>(snapshot.pendingFinalization());
    unclaimed.removeIf(reachable::contains);
    Set<AnonymousObjectValue> unreachableAnonymous = Set.copyOf(unclaimed);
    Set<AnonymousObjectValue> referenced = new LinkedHashSet<>();
    Set<WaifValue> referenceWaifs = new LinkedHashSet<>();
    Set<MooValue> referenceTraversal = identitySet();
    for (AnonymousObjectValue identity : unclaimed) {
      WorldAnonymousObject body = Objects.requireNonNull(snapshot.anonymousObjects().get(identity));
      for (WorldProperty property : body.collectibleProperties()) {
        collectAnonymousReferences(
            property.value(), snapshot, referenced, referenceWaifs, referenceTraversal);
      }
    }
    Set<AnonymousObjectValue> roots = new LinkedHashSet<>(unclaimed);
    roots.removeAll(referenced);
    Set<MooValue> componentTraversal = identitySet();
    while (!unclaimed.isEmpty()) {
      AnonymousObjectValue root = roots.isEmpty()
          ? unclaimed.iterator().next() : roots.iterator().next();
      pending.add(root);
      Set<AnonymousObjectValue> component = new LinkedHashSet<>();
      markReachableAnonymous(root, snapshot, component, new LinkedHashSet<>(), componentTraversal);
      unclaimed.removeAll(component);
      roots.removeAll(component);
    }

    unclaimedWaifs.removeIf(visitedWaifs::contains);
    context.unreachable = Optional.of(new Unreachable(unreachableAnonymous, Set.copyOf(unclaimedWaifs)));
    Set<WaifValue> referencedWaifs = new LinkedHashSet<>();
    Set<WaifValue> traversedWaifs = new LinkedHashSet<>();
    Set<AnonymousObjectValue> traversedAnonymous = new LinkedHashSet<>();
    Set<MooValue> waifReferenceTraversal = identitySet();
    for (WaifValue identity : unclaimedWaifs) {
      WorldWaif body = Objects.requireNonNull(snapshot.waifs().get(identity));
      for (WorldProperty property : body.collectibleProperties()) {
        collectWaifReferences(property.value(), snapshot, referencedWaifs,
            traversedWaifs, traversedAnonymous, waifReferenceTraversal);
      }
    }
    Set<WaifValue> waifRoots = new LinkedHashSet<>(unclaimedWaifs);
    waifRoots.removeAll(referencedWaifs);
    Set<MooValue> waifComponentTraversal = identitySet();
    while (!unclaimedWaifs.isEmpty()) {
      WaifValue root = waifRoots.isEmpty()
          ? unclaimedWaifs.iterator().next() : waifRoots.iterator().next();
      pending.add(root);
      Set<WaifValue> component = new LinkedHashSet<>();
      markReachableAnonymous(root, snapshot, new LinkedHashSet<>(), component, waifComponentTraversal);
      unclaimedWaifs.removeAll(component);
      waifRoots.removeAll(component);
    }
    context.world.replacePendingFinalization(pending);
    if (scan != null) {
      scan.traversedValues = permanent.nodes().size() + held.traversed();
      scan.reachableAnonymous = permanent.anonymous().size() + reachable.size();
      scan.reachableWaifs = permanent.waifs().size() + visitedWaifs.size();
      scan.worldAnonymous = snapshot.anonymousObjects().size();
      scan.worldWaifs = snapshot.waifs().size();
      scan.commit();
    }
  }

  /** The anonymous objects and WAIFs {@link #heldByTasks} found, and how many values it read. */
  private record Held(Set<AnonymousObjectValue> anonymous, Set<WaifValue> waifs, int traversed) {}

  /** What the tasks, the transient roots and the values already queued hold beyond {@code permanent}. */
  private static Held heldByTasks(WorldSnapshot snapshot, PermanentReachability permanent,
      List<VmSnapshot> tasks, List<MooValue> transientRoots) {
    Set<AnonymousObjectValue> reachable = new LinkedHashSet<>();
    Set<MooValue> traversed = identitySet();
    Set<WaifValue> visitedWaifs = new LinkedHashSet<>();
    Consumer<MooValue> mark = value ->
        markReachableAnonymous(value, snapshot, reachable, visitedWaifs, traversed, permanent.nodes());
    for (MooValue value : transientRoots) {
      mark.accept(value);
    }
    for (VmSnapshot task : tasks) {
      for (MooValue value : task.initialLocals().values()) {
        mark.accept(value);
      }
      for (VmSnapshot.Frame frame : task.frames()) {
        frame.temporary().ifPresent(mark);
        for (MooValue value : frame.operandStack()) {
          mark.accept(value);
        }
        for (VmSnapshot.IndexState index : frame.indexCollections()) {
          mark.accept(index.collection());
          index
              .key()
              .ifPresent(mark);
        }
        for (MooValue value : frame.locals().values()) {
          mark.accept(value);
        }
        for (VmSnapshot.HandlerState handler : frame.handlers()) {
          handler.selector().ifPresent(mark);
        }
        for (VmSnapshot.FinallyState state : frame.finallyStates()) {
          switch (state) {
            case VmSnapshot.Raise raised ->
                mark.accept(raised.exception());
            case VmSnapshot.Uncaught uncaught ->
                mark.accept(uncaught.value());
            case VmSnapshot.Return returned ->
                mark.accept(returned.value());
            case VmSnapshot.FallThrough ignored -> {
              // No retained MOO value.
            }
            case VmSnapshot.Exit ignored -> {
              // No retained MOO value.
            }
          }
        }
        for (VmSnapshot.LoopState loop : frame.loops().values()) {
          switch (loop) {
            case VmSnapshot.CollectionLoop collection -> {
              mark.accept(collection.base());
              collection
                  .next()
                  .ifPresent(
                      value ->
                          mark.accept(value));
            }
            case VmSnapshot.RangeLoop range -> {
              mark.accept(range.next());
              mark.accept(range.end());
            }
          }
        }
        mark.accept(frame.receiver());
      }
      for (ConnectionBuiltins.ConnectionOptionRequest request : task.connectionOptionRequests()) {
        mark.accept(request.value());
      }
      for (AnonymousObjectValue anonymous : task.anonymousCollectionDeferrals()) {
        mark.accept(anonymous);
      }
      task
          .returnValue()
          .ifPresent(mark);
      task
          .forkRequest()
          .ifPresent(
              fork -> {
                for (MooValue value : fork.locals().values()) {
                  mark.accept(value);
                }
              });
      task
          .pendingBuiltin()
          .ifPresent(
              pending -> {
                for (MooValue value : pending.arguments()) {
                  mark.accept(value);
                }
                mark.accept(pending.taskLocal());
                mark.accept(pending.receiver());
                mark.accept(pending.callers());
              });
      mark.accept(task.taskLocal());
    }
    for (MooValue value : snapshot.pendingFinalization()) {
      mark.accept(value);
    }
    return new Held(reachable, visitedWaifs, traversed.size());
  }

  /**
   * Reachability from permanent objects in {@code snapshot}. It extends the committed base's
   * reachability over the transaction's own edits, and the base's from a cached earlier revision,
   * tracing every permanent root only when no cached revision can be extended.
   */
  private PermanentReachability permanentReachability(WorldSnapshot base, WorldSnapshot snapshot) {
    PermanentReachability committed = committedReachability(base);
    if (committed.graph().equals(snapshot.collectibleGraph())) return committed;
    return extended(committed, snapshot).orElseGet(() -> traced(snapshot));
  }

  private PermanentReachability committedReachability(WorldSnapshot base) {
    WorldSnapshot.CollectibleGraph graph = base.collectibleGraph();
    List<PermanentReachability> cached = committedReachability;
    for (PermanentReachability entry : cached) {
      if (entry.graph().equals(graph)) return entry;
    }
    PermanentReachability found = null;
    for (PermanentReachability entry : cached) {
      found = extended(entry, base).orElse(null);
      if (found != null) break;
    }
    if (found == null) found = traced(base);
    List<PermanentReachability> next = new ArrayList<>();
    next.add(found);
    for (PermanentReachability entry : cached) {
      if (next.size() < COMMITTED_REACHABILITY_ENTRIES) next.add(entry);
    }
    committedReachability = List.copyOf(next);
    // Nothing older than the oldest cached revision is extended from again.
    WorldSnapshot.forgetCollectibleHistoryBefore(next.getLast().graph());
    return found;
  }

  private static PermanentReachability traced(WorldSnapshot snapshot) {
    Set<AnonymousObjectValue> anonymous = new LinkedHashSet<>();
    Set<WaifValue> waifs = new LinkedHashSet<>();
    Set<MooValue> traversed = identitySet();
    for (MooValue root : snapshot.permanentCollectibleRoots()) {
      markReachableAnonymous(root, snapshot, anonymous, waifs, traversed);
    }
    Map<MooValue, Integer> referrers = new HashMap<>();
    for (WorldObject object : snapshot.objects().values()) {
      if (object.collectibleProperties().isEmpty()
          && !object.lastMove().containsCollectibleReferences()) {
        continue;
      }
      for (MooValue value : WorldSnapshot.references(object)) {
        referrers.merge(value, 1, Integer::sum);
      }
    }
    for (AnonymousObjectValue identity : anonymous) {
      for (MooValue value : WorldSnapshot.references(snapshot.anonymousObjects().get(identity))) {
        referrers.merge(value, 1, Integer::sum);
      }
    }
    for (WaifValue identity : waifs) {
      for (MooValue value : WorldSnapshot.references(snapshot.waifs().get(identity))) {
        referrers.merge(value, 1, Integer::sum);
      }
    }
    return new PermanentReachability(snapshot.collectibleGraph(), anonymous, waifs, referrers);
  }

  /** The body {@code node} has in {@code snapshot}, or null when it has none. */
  private static @Nullable Object body(WorldSnapshot snapshot, MooValue node) {
    return switch (node) {
      case AnonymousObjectValue identity -> snapshot.anonymousObjects().get(identity);
      case WaifValue identity -> snapshot.waifs().get(identity);
      default -> null;
    };
  }

  /**
   * Extends {@code earlier} to {@code snapshot} over the record edits between them. References a
   * permanent or reachable record gained mark what they reach. References it lost make their
   * targets candidates: only the part of the reachable graph the candidates reach can have become
   * unreachable. In that region a node stays reachable when a permanent or reachable record
   * outside the region references it (more referrers than in-region referrers) or a reachable
   * node of the region does; the rest is unreachable. This is trial deletion over the affected
   * region, as ToastStunt's cycle collector does over its candidate roots (garbage.cc). Empty only
   * when the edit history between the two graphs is not retained.
   */
  private static Optional<PermanentReachability> extended(
      PermanentReachability earlier, WorldSnapshot snapshot) {
    Optional<List<WorldSnapshot.CollectibleEdit>> edits =
        snapshot.collectibleEditsSince(earlier.graph());
    if (edits.isEmpty()) return Optional.empty();
    Extension extension = new Extension(earlier, snapshot);
    List<MooValue> candidates = new ArrayList<>();
    for (WorldSnapshot.CollectibleEdit edit : edits.orElseThrow()) {
      // Membership is judged in the earlier graph: a holder first reached during this extension
      // is counted from its current body when marked, so its own edit must not count it again.
      if (edit.holder().filter(holder -> !earlier.contains(holder)).isPresent()) continue;
      for (MooValue value : edit.removed()) {
        extension.adjust(value, -1);
        candidates.add(value);
      }
      for (MooValue value : edit.added()) {
        extension.adjust(value, 1);
      }
    }
    for (WorldSnapshot.CollectibleEdit edit : edits.orElseThrow()) {
      if (edit.holder().filter(holder -> !earlier.contains(holder)).isPresent()) continue;
      for (MooValue value : edit.added()) extension.mark(value);
    }
    extension.collect(candidates);
    return Optional.of(extension.result());
  }

  /** The working state of one extension; see {@link #extended}. */
  private static final class Extension {
    private final PermanentReachability earlier;
    private final WorldSnapshot snapshot;
    private final Set<AnonymousObjectValue> addedAnonymous = new LinkedHashSet<>();
    private final Set<WaifValue> addedWaifs = new LinkedHashSet<>();
    private final Set<MooValue> removedNodes = new HashSet<>();
    private final Map<MooValue, Integer> referrers = new HashMap<>();

    private Extension(PermanentReachability earlier, WorldSnapshot snapshot) {
      this.earlier = earlier;
      this.snapshot = snapshot;
    }

    private boolean reachable(MooValue node) {
      if (removedNodes.contains(node)) return false;
      return addedAnonymous.contains(node) || addedWaifs.contains(node) || earlier.contains(node);
    }

    private int referrers(MooValue node) {
      Integer count = referrers.get(node);
      return count != null ? count : earlier.referrers().getOrDefault(node, 0);
    }

    private void adjust(MooValue node, int delta) {
      referrers.put(node, referrers(node) + delta);
    }

    /** Marks {@code node} and what it reaches, counting each newly reachable body's references. */
    private void mark(MooValue node) {
      Deque<MooValue> pending = new ArrayDeque<>();
      pending.add(node);
      while (!pending.isEmpty()) {
        MooValue next = pending.removeFirst();
        if (reachable(next)) continue;
        if (!removedNodes.remove(next) || !earlier.contains(next)) {
          switch (next) {
            case AnonymousObjectValue identity -> addedAnonymous.add(identity);
            case WaifValue identity -> addedWaifs.add(identity);
            default -> throw new IllegalArgumentException("not a collectible node: " + next);
          }
        }
        for (MooValue value : WorldSnapshot.references(body(snapshot, next))) {
          adjust(value, 1);
          pending.add(value);
        }
      }
    }

    /** Removes the candidates' region that no permanent or reachable referrer outside it holds. */
    private void collect(List<MooValue> candidates) {
      Map<MooValue, Set<MooValue>> region = new LinkedHashMap<>();
      Deque<MooValue> pending = new ArrayDeque<>();
      for (MooValue candidate : candidates) {
        if (reachable(candidate)) pending.add(candidate);
      }
      while (!pending.isEmpty()) {
        MooValue node = pending.removeFirst();
        if (region.containsKey(node)) continue;
        Set<MooValue> references = WorldSnapshot.references(body(snapshot, node));
        region.put(node, references);
        for (MooValue value : references) {
          if (reachable(value)) pending.add(value);
        }
      }
      if (region.isEmpty()) return;
      Map<MooValue, Integer> inside = new HashMap<>();
      for (Set<MooValue> references : region.values()) {
        for (MooValue value : references) {
          if (region.containsKey(value)) inside.merge(value, 1, Integer::sum);
        }
      }
      Set<MooValue> live = new HashSet<>();
      Deque<MooValue> seeds = new ArrayDeque<>();
      for (MooValue node : region.keySet()) {
        if (referrers(node) > inside.getOrDefault(node, 0)) seeds.add(node);
      }
      while (!seeds.isEmpty()) {
        MooValue node = seeds.removeFirst();
        if (!live.add(node)) continue;
        for (MooValue value : Objects.requireNonNull(region.get(node))) {
          if (region.containsKey(value)) seeds.add(value);
        }
      }
      for (Map.Entry<MooValue, Set<MooValue>> entry : region.entrySet()) {
        if (live.contains(entry.getKey())) continue;
        removedNodes.add(entry.getKey());
        addedAnonymous.remove(entry.getKey());
        addedWaifs.remove(entry.getKey());
        for (MooValue value : entry.getValue()) adjust(value, -1);
      }
    }

    private PermanentReachability result() {
      Set<AnonymousObjectValue> removedAnonymous = new HashSet<>();
      Set<WaifValue> removedWaifs = new HashSet<>();
      for (MooValue node : removedNodes) {
        if (node instanceof AnonymousObjectValue identity && earlier.anonymous().contains(identity)) {
          removedAnonymous.add(identity);
        } else if (node instanceof WaifValue identity && earlier.waifs().contains(identity)) {
          removedWaifs.add(identity);
        }
      }
      return new PermanentReachability(snapshot.collectibleGraph(),
          LayeredSet.of(earlier.anonymous(), addedAnonymous, removedAnonymous),
          LayeredSet.of(earlier.waifs(), addedWaifs, removedWaifs),
          LayeredMap.of(earlier.referrers(), referrers));
    }
  }

  /** A read-only base set with a small disjoint addition and a small removal from the base. */
  private static final class LayeredSet<T> extends AbstractSet<T> {
    private final Set<T> base;
    private final Set<T> added;
    private final Set<T> removed;

    private LayeredSet(Set<T> base, Set<T> added, Set<T> removed) {
      this.base = base;
      this.added = added;
      this.removed = removed;
    }

    static <T> Set<T> of(Set<T> existing, Set<T> added, Set<T> removed) {
      if (added.isEmpty() && removed.isEmpty()) return existing;
      Set<T> base = existing;
      Set<T> plus = new LinkedHashSet<>();
      Set<T> minus = new HashSet<>();
      if (existing instanceof LayeredSet<T> layers) {
        base = layers.base;
        plus.addAll(layers.added);
        minus.addAll(layers.removed);
      }
      for (T value : removed) {
        if (!plus.remove(value)) minus.add(value);
      }
      for (T value : added) {
        if (!minus.remove(value)) plus.add(value);
      }
      if (plus.size() + minus.size() <= MAX_LAYER_ENTRIES) {
        return new LayeredSet<>(base, plus, minus);
      }
      Set<T> flat = new LinkedHashSet<>(base);
      flat.removeAll(minus);
      flat.addAll(plus);
      return flat;
    }

    @Override
    public boolean contains(Object value) {
      return added.contains(value) || (base.contains(value) && !removed.contains(value));
    }

    @Override
    public Iterator<T> iterator() {
      return Stream.concat(base.stream().filter(value -> !removed.contains(value)), added.stream())
          .iterator();
    }

    @Override
    public int size() {
      return base.size() - removed.size() + added.size();
    }
  }

  /** A read-only base map whose small overlay replaces counts; a zero count means absent. */
  private static final class LayeredMap extends AbstractMap<MooValue, Integer> {
    private final Map<MooValue, Integer> base;
    private final Map<MooValue, Integer> overlay;

    private LayeredMap(Map<MooValue, Integer> base, Map<MooValue, Integer> overlay) {
      this.base = base;
      this.overlay = overlay;
    }

    static Map<MooValue, Integer> of(
        Map<MooValue, Integer> existing, Map<MooValue, Integer> changes) {
      if (changes.isEmpty()) return existing;
      Map<MooValue, Integer> base = existing;
      Map<MooValue, Integer> overlay = new HashMap<>();
      if (existing instanceof LayeredMap layers) {
        base = layers.base;
        overlay.putAll(layers.overlay);
      }
      overlay.putAll(changes);
      if (overlay.size() <= MAX_LAYER_ENTRIES) return new LayeredMap(base, overlay);
      Map<MooValue, Integer> flat = new HashMap<>(base);
      for (Map.Entry<MooValue, Integer> entry : overlay.entrySet()) {
        if (entry.getValue() == 0) {
          flat.remove(entry.getKey());
        } else {
          flat.put(entry.getKey(), entry.getValue());
        }
      }
      return flat;
    }

    @Override
    public Integer getOrDefault(@Nullable Object key, Integer fallback) {
      Integer count = overlay.get(key);
      if (count == null) count = base.get(key);
      return count == null || count == 0 ? fallback : count;
    }

    @Override
    public @Nullable Integer get(@Nullable Object key) {
      int count = getOrDefault(key, 0);
      return count == 0 ? null : count;
    }

    @Override
    public Set<Map.Entry<MooValue, Integer>> entrySet() {
      Map<MooValue, Integer> flat = new HashMap<>(base);
      flat.putAll(overlay);
      flat.values().removeIf(count -> count == 0);
      return Collections.unmodifiableMap(flat).entrySet();
    }
  }

  static void collectWaifReferences(
      MooValue value,
      WorldSnapshot world,
      Set<WaifValue> references,
      Set<WaifValue> visitedWaifs,
      Set<AnonymousObjectValue> visitedAnonymous,
      Set<MooValue> traversed) {
    if (!visit(value, traversed)) return;
    if (value instanceof WaifValue waif) {
      references.add(waif);
      if (!visitedWaifs.add(waif)) {
        return;
      }
      WorldWaif body = world.waifs().get(waif);
      if (body != null) {
        for (WorldProperty property : body.collectibleProperties()) {
          collectWaifReferences(
              property.value(), world, references, visitedWaifs, visitedAnonymous, traversed);
        }
      }
      return;
    }
    if (value instanceof AnonymousObjectValue anonymous) {
      if (!visitedAnonymous.add(anonymous)) {
        return;
      }
      WorldAnonymousObject body = world.anonymousObjects().get(anonymous);
      if (body != null) {
        for (WorldProperty property : body.collectibleProperties()) {
          collectWaifReferences(
              property.value(), world, references, visitedWaifs, visitedAnonymous, traversed);
        }
      }
      return;
    }
    if (value instanceof ListValue list) {
      for (MooValue element : list.elements()) {
        collectWaifReferences(element, world, references, visitedWaifs, visitedAnonymous, traversed);
      }
      return;
    }
    if (value instanceof MapValue map) {
      for (Map.Entry<MooValue, MooValue> entry : map.entries().entrySet()) {
        collectWaifReferences(
            entry.getKey(), world, references, visitedWaifs, visitedAnonymous, traversed);
        collectWaifReferences(
            entry.getValue(), world, references, visitedWaifs, visitedAnonymous, traversed);
      }
    }
  }

  static void collectAnonymousReferences(
      MooValue value,
      WorldSnapshot world,
      Set<AnonymousObjectValue> references,
      Set<WaifValue> visitedWaifs,
      Set<MooValue> traversed) {
    if (!visit(value, traversed)) return;
    if (value instanceof AnonymousObjectValue anonymous) {
      references.add(anonymous);
      return;
    }
    if (value instanceof WaifValue waif) {
      if (!visitedWaifs.add(waif)) {
        return;
      }
      WorldWaif body = world.waifs().get(waif);
      if (body != null) {
        for (WorldProperty property : body.collectibleProperties()) {
          collectAnonymousReferences(property.value(), world, references, visitedWaifs, traversed);
        }
      }
      return;
    }
    if (value instanceof ListValue list) {
      for (MooValue element : list.elements()) {
        collectAnonymousReferences(element, world, references, visitedWaifs, traversed);
      }
      return;
    }
    if (value instanceof MapValue map) {
      for (Map.Entry<MooValue, MooValue> entry : map.entries().entrySet()) {
        collectAnonymousReferences(entry.getKey(), world, references, visitedWaifs, traversed);
        collectAnonymousReferences(entry.getValue(), world, references, visitedWaifs, traversed);
      }
    }
  }

  static void markReachableAnonymous(
      MooValue value,
      WorldSnapshot world,
      Set<AnonymousObjectValue> reachable,
      Set<WaifValue> visitedWaifs,
      Set<MooValue> traversed) {
    markReachableAnonymous(value, world, reachable, visitedWaifs, traversed, Set.of());
  }

  private static void markReachableAnonymous(
      MooValue value,
      WorldSnapshot world,
      Set<AnonymousObjectValue> reachable,
      Set<WaifValue> visitedWaifs,
      Set<MooValue> traversed,
      Set<MooValue> permanentlyTraversed) {
    if (!value.containsCollectibleReferences()
        || permanentlyTraversed.contains(value) || !traversed.add(value)) return;
    if (value instanceof AnonymousObjectValue anonymous) {
      if (!reachable.add(anonymous)) {
        return;
      }
      WorldAnonymousObject body = world.anonymousObjects().get(anonymous);
      if (body != null) {
        for (WorldProperty property : body.collectibleProperties()) {
          markReachableAnonymous(property.value(), world, reachable, visitedWaifs, traversed, permanentlyTraversed);
        }
      }
      return;
    }
    if (value instanceof WaifValue waif) {
      if (!visitedWaifs.add(waif)) {
        return;
      }
      WorldWaif body = world.waifs().get(waif);
      if (body != null) {
        for (WorldProperty property : body.collectibleProperties()) {
          markReachableAnonymous(property.value(), world, reachable, visitedWaifs, traversed, permanentlyTraversed);
        }
      }
      return;
    }
    if (value instanceof ListValue list) {
      for (MooValue element : list.elements()) {
        markReachableAnonymous(element, world, reachable, visitedWaifs, traversed, permanentlyTraversed);
      }
      return;
    }
    if (value instanceof MapValue map) {
      for (Map.Entry<MooValue, MooValue> entry : map.entries().entrySet()) {
        markReachableAnonymous(entry.getKey(), world, reachable, visitedWaifs, traversed, permanentlyTraversed);
        markReachableAnonymous(entry.getValue(), world, reachable, visitedWaifs, traversed, permanentlyTraversed);
      }
    }
  }

  static void markFinalizingAnonymous(
      MooValue value,
      WorldSnapshot world,
      Set<AnonymousObjectValue> finalizing,
      Set<WaifValue> visitedWaifs,
      Set<MooValue> traversed) {
    if (!visit(value, traversed)) return;
    if (value instanceof AnonymousObjectValue anonymous) {
      if (!finalizing.add(anonymous)) {
        return;
      }
      WorldAnonymousObject body = world.anonymousObjects().get(anonymous);
      if (body != null) {
        for (WorldProperty property : body.collectibleProperties()) {
          if (!property.defined()) {
            markFinalizingAnonymous(property.value(), world, finalizing, visitedWaifs, traversed);
          }
        }
      }
      return;
    }
    if (value instanceof WaifValue waif) {
      if (!visitedWaifs.add(waif)) {
        return;
      }
      WorldWaif body = world.waifs().get(waif);
      if (body != null) {
        for (WorldProperty property : body.collectibleProperties()) {
          markFinalizingAnonymous(property.value(), world, finalizing, visitedWaifs, traversed);
        }
      }
      return;
    }
    if (value instanceof ListValue list) {
      for (MooValue element : list.elements()) {
        markFinalizingAnonymous(element, world, finalizing, visitedWaifs, traversed);
      }
      return;
    }
    if (value instanceof MapValue map) {
      for (Map.Entry<MooValue, MooValue> entry : map.entries().entrySet()) {
        markFinalizingAnonymous(entry.getKey(), world, finalizing, visitedWaifs, traversed);
        markFinalizingAnonymous(entry.getValue(), world, finalizing, visitedWaifs, traversed);
      }
    }
  }
  private static Set<MooValue> identitySet() {
    return Collections.newSetFromMap(new IdentityHashMap<>());
  }

  private static boolean visit(MooValue value, Set<MooValue> traversed) {
    return value.containsCollectibleReferences() && traversed.add(value);
  }

}
