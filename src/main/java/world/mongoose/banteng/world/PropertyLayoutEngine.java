package world.mongoose.banteng.world;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.world.WorldEdit.Overlay;

/**
 * Pure inheritance-graph and property-layout algorithms shared by world record kinds.
 *
 * <p>As in Toast's db_properties.cc, an object holds one value slot for every property its
 * ancestors define: its own definitions, then each ancestor's in depth-first first-visit order.
 * A slot belongs to its definition by position, so two ancestors may define one name; the first
 * such slot is the one the name means, and the others keep their values until it goes away.
 */
final class PropertyLayoutEngine {
  /** The definer key of an anonymous object's own definitions. */
  private static final long ANONYMOUS = Long.MIN_VALUE;

  private PropertyLayoutEngine() {}

  /** Toast db_objects.cc db_change_parents: the checks made before a parent list is accepted. */
  static List<Long> validateNewParents(
      long objectId, List<Long> requestedParents, Overlay<Long, WorldObject> objects) {
    Objects.requireNonNull(requestedParents, "requestedParents");
    List<Long> parents = List.copyOf(requestedParents);
    if (new HashSet<>(parents).size() != parents.size()) {
      throw new IllegalArgumentException("duplicate inheritance parent");
    }
    for (long parentId : parents) {
      if (parentId < 0 || objects.get(parentId) == null) {
        throw new IllegalArgumentException("missing parent #" + parentId);
      }
    }
    List<Long> ancestry = ancestryFromParents(parents, objects);
    if (ancestry.contains(objectId)) {
      throw new IllegalArgumentException("recursive inheritance below #" + objectId);
    }
    requireDistinctDefinitions(parents, ancestry, objects);
    return parents;
  }

  /** Toast dbpriv_check_properties_for_chparent: no two new ancestors may define one name. */
  private static void requireDistinctDefinitions(
      List<Long> parents, List<Long> ancestry, Overlay<Long, WorldObject> objects) {
    if (parents.size() == 1) {
      // The parent's own slots are exactly its and its ancestors' definitions.
      if (slots(record(parents.getFirst(), objects)).repeatsName()) {
        throw new IllegalArgumentException(
            "conflicting inherited properties below #" + parents.getFirst());
      }
      return;
    }
    Set<String> names = new HashSet<>();
    for (long ancestorId : ancestry) {
      WorldProperties properties = slots(record(ancestorId, objects));
      for (int index = 0; index < properties.definitionCount(); index++) {
        String name = properties.get(index).name();
        if (!names.add(WorldProperties.folded(name))) {
          throw new IllegalArgumentException("conflicting inherited property " + name);
        }
      }
    }
  }

  /** Toast dbpriv_check_properties_for_chparent: whether a holder defines a name of its new ancestors. */
  private static boolean definesInheritedName(
      PropertyHolder holder, List<Long> parents, Overlay<Long, WorldObject> objects) {
    WorldProperties properties = slots(holder);
    for (int index = 0; index < properties.definitionCount(); index++) {
      String name = properties.get(index).name();
      for (long parentId : parents) {
        if (slots(record(parentId, objects)).findByName(name) != null) {
          return true;
        }
      }
    }
    return false;
  }

  static List<Long> ancestryFromParents(List<Long> parents, Overlay<Long, WorldObject> objects) {
    Set<Long> visited = new LinkedHashSet<>();
    for (long parentId : parents) {
      collectAncestry(parentId, objects, visited);
    }
    return List.copyOf(visited);
  }

  private static void collectAncestry(
      long objectId, Overlay<Long, WorldObject> objects, Set<Long> visited) {
    if (!visited.add(objectId)) {
      return;
    }
    for (long parentId : record(objectId, objects).parents()) {
      collectAncestry(parentId, objects, visited);
    }
  }

  static Set<Long> descendantsOf(long root, Overlay<Long, WorldObject> objects) {
    Set<Long> descendants = new LinkedHashSet<>();
    List<Long> pending = new ArrayList<>(List.of(root));
    for (int index = 0; index < pending.size(); index++) {
      long objectId = pending.get(index);
      if (descendants.add(objectId)) {
        pending.addAll(record(objectId, objects).children());
      }
    }
    return descendants;
  }

  /** Whether a holder with these parents inherits from a set closed under permanent descent. */
  static boolean usesAffectedAncestor(List<Long> parents, Set<Long> affectedObjects) {
    for (long parent : parents) {
      if (affectedObjects.contains(parent)) {
        return true;
      }
    }
    return false;
  }

  /** The anonymous objects which inherit from an affected permanent object. */
  static List<AnonymousObjectValue> anonymousBelow(Set<Long> affectedObjects, WorldEdit edit) {
    List<AnonymousObjectValue> below = new ArrayList<>();
    for (AnonymousObjectValue identity : edit.anonymousObjects().base().keySet()) {
      WorldAnonymousObject object = edit.anonymousObjects().peek(identity);
      if (object != null && usesAffectedAncestor(object.parents(), affectedObjects)) {
        below.add(identity);
      }
    }
    return below;
  }

  /** The clear slots of a new object with these parents. */
  static List<WorldProperty> inheritedProperties(
      List<Long> parents, long owner, Overlay<Long, WorldObject> objects) {
    List<WorldProperty> properties = new ArrayList<>();
    Map<Long, Map<Long, Integer>> parentOffsets = new HashMap<>();
    for (long ancestorId : ancestryFromParents(parents, objects)) {
      int count = slots(record(ancestorId, objects)).definitionCount();
      for (int index = 0; index < count; index++) {
        properties.add(
            clearSlot(
                directParentProperty(parents, ancestorId, index, objects, parentOffsets), owner));
      }
    }
    return properties;
  }

  /**
   * Adds the definition a root object just gained to everything below it (Toast
   * insert_prop_recursively): one clear slot at the definition's place in each object's layout.
   */
  static void insertInherited(
      long rootId,
      int definition,
      WorldProperty property,
      Set<Long> affected,
      WorldEdit edit) {
    replaceInherited(
        rootId,
        affected,
        edit,
        (properties, offset, owner) ->
            properties.add(
                Math.min(offset + definition, properties.size()), clearSlot(property, owner)));
  }

  /** Removes the slots of a definition the root just lost (Toast remove_prop_recursively). */
  static void removeInherited(long rootId, int definition, Set<Long> affected, WorldEdit edit) {
    replaceInherited(
        rootId,
        affected,
        edit,
        (properties, offset, owner) -> {
          if (offset + definition < properties.size()) {
            properties.remove(offset + definition);
          }
        });
  }

  /** Renames the slots of one of the root's definitions, and no other slot of the same name. */
  static void renameInherited(
      long rootId, int definition, String name, Set<Long> affected, WorldEdit edit) {
    replaceInherited(
        rootId,
        affected,
        edit,
        (properties, offset, owner) -> {
          if (offset + definition < properties.size()) {
            properties.set(
                offset + definition, renamed(properties.get(offset + definition), name));
          }
        });
  }

  static WorldProperty renamed(WorldProperty property, String name) {
    return new WorldProperty(
        name,
        property.value(),
        property.owner(),
        property.perms(),
        property.clear(),
        property.defined());
  }

  /** One change to an object's slots, given where the root's definitions start in them. */
  private interface SlotChange {
    void apply(List<WorldProperty> properties, int offset, long owner);
  }

  private static void replaceInherited(
      long rootId, Set<Long> affected, WorldEdit edit, SlotChange change) {
    for (long objectId : affected) {
      if (objectId != rootId) {
        WorldObject object = record(objectId, edit.objects());
        edit.put(withProperties(object, changed(object, rootId, edit.objects(), change)));
      }
    }
    for (AnonymousObjectValue identity : anonymousBelow(affected, edit)) {
      WorldAnonymousObject object = Objects.requireNonNull(edit.anonymousObjects().get(identity));
      edit.anonymousObjects()
          .put(
              identity,
              withProperties(
                  object, object.parents(), changed(object, rootId, edit.objects(), change)));
    }
  }

  private static List<WorldProperty> changed(
      PropertyHolder holder, long rootId, Overlay<Long, WorldObject> objects, SlotChange change) {
    int offset = slots(holder).definitionCount();
    for (long ancestorId : ancestryFromParents(holder.parents(), objects)) {
      if (ancestorId == rootId) {
        List<WorldProperty> properties = new ArrayList<>(holder.properties());
        change.apply(properties, offset, holder.owner());
        return properties;
      }
      offset += slots(record(ancestorId, objects)).definitionCount();
    }
    throw new IllegalArgumentException("object does not inherit from #" + rootId);
  }

  /**
   * Changes an object's parents and lays out again the slots of everything below it (Toast
   * db_change_parents). Returns false, leaving the edit as it was, when the new parents are not
   * acceptable. CANDIDATES holds every anonymous object below the object.
   */
  static boolean changeParents(
      long objectId,
      List<Long> requestedParents,
      List<AnonymousObjectValue> candidates,
      WorldEdit edit) {
    Overlay<Long, WorldObject> objects = edit.objects();
    final List<Long> parents;
    try {
      parents = validateNewParents(objectId, requestedParents, objects);
    } catch (IllegalArgumentException refused) {
      return false;
    }
    Set<Long> affected = descendantsOf(objectId, objects);
    for (long affectedId : affected) {
      if (definesInheritedName(record(affectedId, objects), parents, objects)) {
        return false;
      }
    }
    List<AnonymousObjectValue> anonymous = new ArrayList<>();
    for (AnonymousObjectValue identity : candidates) {
      WorldAnonymousObject object = edit.anonymousObjects().get(identity);
      if (object == null || !usesAffectedAncestor(object.parents(), affected)) {
        continue;
      }
      anonymous.add(identity);
      // Toast checks only the anonymous children of the object itself.
      if (object.parents().contains(objectId)
          && definesInheritedName(object, parents, objects)) {
        return false;
      }
    }

    // The old ancestry cannot be recovered once the graph changes (Toast dbpriv_snapshot_ancestry).
    Map<Long, Map<Long, Integer>> oldOffsets = new HashMap<>();
    for (long affectedId : affected) {
      oldOffsets.put(
          affectedId, oldPropertySlots(affectedId, record(affectedId, objects), objects));
    }
    Map<AnonymousObjectValue, Map<Long, Integer>> oldAnonymousOffsets = new HashMap<>();
    for (AnonymousObjectValue identity : anonymous) {
      WorldAnonymousObject object = Objects.requireNonNull(edit.anonymousObjects().get(identity));
      oldAnonymousOffsets.put(identity, oldPropertySlots(ANONYMOUS, object, objects));
    }

    relinkParents(objectId, parents, objects);
    Map<Long, Map<Long, Integer>> parentOffsets = new HashMap<>();
    rebuildPropertyLayouts(affected, oldOffsets, parentOffsets, objects);
    for (AnonymousObjectValue identity : anonymous) {
      WorldAnonymousObject object = Objects.requireNonNull(edit.anonymousObjects().get(identity));
      List<WorldProperty> properties =
          rebuiltProperties(
              object,
              Objects.requireNonNull(oldAnonymousOffsets.get(identity)),
              object.parents(),
              parentOffsets,
              objects);
      edit.anonymousObjects().put(identity, withProperties(object, object.parents(), properties));
    }
    return true;
  }

  /** Changes an anonymous object's parents, which nothing else inherits through. */
  static boolean changeParents(
      AnonymousObjectValue identity, List<Long> requestedParents, WorldEdit edit) {
    WorldAnonymousObject object = Objects.requireNonNull(edit.anonymousObjects().get(identity));
    final List<Long> parents;
    try {
      parents = validateNewParents(-1, requestedParents, edit.objects());
    } catch (IllegalArgumentException refused) {
      return false;
    }
    if (definesInheritedName(object, parents, edit.objects())) {
      return false;
    }
    edit.anonymousObjects()
        .put(
            identity,
            withProperties(
                object, parents, rebuiltAnonymousProperties(object, parents, edit.objects())));
    return true;
  }

  /** Moves an object between its parents' child lists, as Toast's setremove and setadd do. */
  static void relinkParents(
      long objectId, List<Long> parents, Overlay<Long, WorldObject> objects) {
    WorldObject object = record(objectId, objects);
    for (long parentId : object.parents()) {
      WorldObject parent = record(parentId, objects);
      List<Long> children = new ArrayList<>(parent.children());
      children.remove(objectId);
      objects.put(parentId, withRelations(parent, parent.parents(), children));
    }
    for (long parentId : parents) {
      WorldObject parent = record(parentId, objects);
      List<Long> children = new ArrayList<>(parent.children());
      children.add(objectId);
      objects.put(parentId, withRelations(parent, parent.parents(), children));
    }
    objects.put(objectId, withRelations(object, parents, object.children()));
  }

  /** Lays out every affected object once, parents first (Toast dbpriv_fix_properties_after_chparent). */
  static void rebuildPropertyLayouts(
      Set<Long> affected,
      Map<Long, Map<Long, Integer>> oldOffsets,
      Map<Long, Map<Long, Integer>> parentOffsets,
      Overlay<Long, WorldObject> objects) {
    Set<Long> complete = new HashSet<>();
    for (long objectId : affected) {
      rebuildPropertyLayout(objectId, oldOffsets, parentOffsets, objects, complete);
    }
  }

  private static void rebuildPropertyLayout(
      long objectId,
      Map<Long, Map<Long, Integer>> oldOffsets,
      Map<Long, Map<Long, Integer>> parentOffsets,
      Overlay<Long, WorldObject> objects,
      Set<Long> complete) {
    Map<Long, Integer> old = oldOffsets.get(objectId);
    if (old == null || !complete.add(objectId)) {
      return;
    }
    WorldObject object = record(objectId, objects);
    for (long parentId : object.parents()) {
      rebuildPropertyLayout(parentId, oldOffsets, parentOffsets, objects, complete);
    }
    objects.put(
        objectId,
        withProperties(
            object,
            rebuiltProperties(object, old, object.parents(), parentOffsets, objects)));
  }

  static List<WorldProperty> rebuiltAnonymousProperties(
      WorldAnonymousObject object, List<Long> parents, Overlay<Long, WorldObject> objects) {
    return rebuiltProperties(
        object,
        oldPropertySlots(ANONYMOUS, object, objects),
        parents,
        new HashMap<>(),
        objects);
  }

  /**
   * Toast relayout_properties: a definition inherited before and after keeps its slot, and a newly
   * inherited one gets a clear slot with the permissions of the parent it arrives through.
   */
  private static List<WorldProperty> rebuiltProperties(
      PropertyHolder holder,
      Map<Long, Integer> oldOffsets,
      List<Long> parents,
      Map<Long, Map<Long, Integer>> parentOffsets,
      Overlay<Long, WorldObject> objects) {
    WorldProperties old = slots(holder);
    List<WorldProperty> properties =
        new ArrayList<>(old.subList(0, old.definitionCount()));
    for (long ancestorId : ancestryFromParents(parents, objects)) {
      int count = slots(record(ancestorId, objects)).definitionCount();
      Integer offset = oldOffsets.get(ancestorId);
      for (int index = 0; index < count; index++) {
        if (offset != null && offset + index < old.size()) {
          properties.add(old.get(offset + index));
        } else {
          properties.add(
              clearSlot(
                  directParentProperty(parents, ancestorId, index, objects, parentOffsets),
                  holder.owner()));
        }
      }
    }
    return properties;
  }

  /** Where each definer's slots start in an object's slots, for definers which define any. */
  static Map<Long, Integer> oldPropertySlots(
      long selfId, PropertyHolder holder, Overlay<Long, WorldObject> objects) {
    Map<Long, Integer> offsets = new LinkedHashMap<>();
    int offset = slots(holder).definitionCount();
    if (offset > 0) {
      offsets.put(selfId, 0);
    }
    for (long ancestorId : ancestryFromParents(holder.parents(), objects)) {
      int count = slots(record(ancestorId, objects)).definitionCount();
      if (count > 0) {
        offsets.put(ancestorId, offset);
        offset += count;
      }
    }
    return offsets;
  }

  /**
   * The slot of one definition in the first parent which inherits it. A parent record built
   * without its inherited slots falls back to the definition itself.
   */
  static WorldProperty directParentProperty(
      List<Long> parents,
      long definerId,
      int definition,
      Overlay<Long, WorldObject> objects,
      Map<Long, Map<Long, Integer>> parentOffsets) {
    for (long parentId : parents) {
      WorldObject parent = record(parentId, objects);
      Map<Long, Integer> offsets =
          parentOffsets.computeIfAbsent(parentId, id -> oldPropertySlots(id, parent, objects));
      Integer offset = offsets.get(definerId);
      if (offset != null) {
        if (offset + definition < parent.properties().size()) {
          return parent.properties().get(offset + definition);
        }
        break;
      }
    }
    return record(definerId, objects).properties().get(definition);
  }

  /**
   * Gives every child of an object that object's parents in its place, and unlinks it from its own
   * (the inheritance steps of Toast objects.cc bf_recycle). Children are moved one at a time, and
   * the ones moved before a refused child stay moved, as they do in Toast. Returns whether every
   * child was accepted.
   */
  static boolean spliceOut(long objectId, WorldEdit edit) {
    Overlay<Long, WorldObject> objects = edit.objects();
    WorldObject target = record(objectId, objects);
    List<AnonymousObjectValue> anonymous = anonymousBelow(descendantsOf(objectId, objects), edit);
    for (long childId : target.children()) {
      List<Long> parents =
          splicedParents(record(childId, objects).parents(), objectId, target.parents());
      if (!changeParents(childId, parents, anonymous, edit)) {
        return false;
      }
    }
    for (AnonymousObjectValue identity : anonymous) {
      WorldAnonymousObject child = Objects.requireNonNull(edit.anonymousObjects().get(identity));
      if (child.parents().contains(objectId)
          && !changeParents(
              identity, splicedParents(child.parents(), objectId, target.parents()), edit)) {
        return false;
      }
    }
    relinkParents(objectId, List.of(), objects);
    return true;
  }

  private static List<Long> splicedParents(
      List<Long> parents, long removed, List<Long> replacements) {
    Set<Long> spliced = new LinkedHashSet<>();
    for (long parentId : parents) {
      if (parentId == removed) {
        spliced.addAll(replacements);
      } else {
        spliced.add(parentId);
      }
    }
    return List.copyOf(spliced);
  }

  /** A clear slot for a newly inherited definition; a +c one belongs to the object's owner. */
  private static WorldProperty clearSlot(WorldProperty source, long owner) {
    return new WorldProperty(
        source.name(),
        source.value(),
        source.perms().chownable() ? owner : source.owner(),
        source.perms(),
        true,
        false);
  }

  private static WorldProperties slots(PropertyHolder holder) {
    return (WorldProperties) holder.properties();
  }

  private static WorldObject record(long objectId, Overlay<Long, WorldObject> objects) {
    @Nullable WorldObject object = objects.get(objectId);
    if (object == null) {
      throw new IllegalArgumentException("inheritance graph names missing object #" + objectId);
    }
    return object;
  }

  private static WorldObject withRelations(
      WorldObject object, List<Long> parents, List<Long> children) {
    return new WorldObject(
        object.id(),
        object.name(),
        object.flags(),
        object.owner(),
        object.location(),
        object.lastMove(),
        parents,
        object.contents(),
        children,
        object.verbs(),
        object.properties());
  }

  static WorldObject withProperties(WorldObject object, List<WorldProperty> properties) {
    return new WorldObject(
        object.id(),
        object.name(),
        object.flags(),
        object.owner(),
        object.location(),
        object.lastMove(),
        object.parents(),
        object.contents(),
        object.children(),
        object.verbs(),
        properties);
  }

  private static WorldAnonymousObject withProperties(
      WorldAnonymousObject object, List<Long> parents, List<WorldProperty> properties) {
    return new WorldAnonymousObject(
        object.name(), object.flags(), object.owner(), parents, object.verbs(), properties);
  }
}
