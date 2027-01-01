package world.mongoose.banteng.vm;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.builtin.ValueLimits;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.ValueSemantics;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.value.MooValue.WaifValue;
import world.mongoose.banteng.vm.VmState.Frame;
import world.mongoose.banteng.vm.VmState.IndexContext;
import world.mongoose.banteng.world.WorldObject;
import world.mongoose.banteng.world.WorldTxn;

/** Indexing, slicing, and indexed-assignment operations. */
final class IndexOps {
  private IndexOps() {}

  static void index(Frame frame, VmState state, WorldTxn world, int parentDepth) {
    IndexContext context = frame.indexCollections.pop();
    MooValue index = frame.operandStack.pop();
    MooValue collection = frame.operandStack.pop();
    if (collection instanceof WaifValue waif) {
      if (parentDepth == 1) {
        frame.indexCollections.push(new IndexContext(collection, Optional.of(index), context.operandDepth()));
      }
      dispatchWaifIndexHandler(
          waif, ":_index", new ListValue(List.of(index)), frame, state, world);
      return;
    }
    if (parentDepth == 1 && !(collection instanceof ListValue) && !(collection instanceof MapValue)) {
      // An intermediate step of an indexed or range assignment is Toast's OP_PUSH_REF, which
      // accepts only lists, maps and waifs (execute.cc OP_PUSH_REF, WAIF_DICT build).
      ErrorOps.typeMismatch(state, collection.type(), world,
          MooValue.Type.LIST, MooValue.Type.MAP, MooValue.Type.WAIF);
      return;
    }
    if (parentDepth == 1 && collection instanceof ListValue && !(index instanceof IntegerValue)) {
      ErrorOps.typeMismatch(state, index.type(), world, MooValue.Type.INTEGER);
      return;
    }
    if (parentDepth == 1 && collection instanceof MapValue && ErrorOps.unhashable(index)) {
      ErrorOps.mapKeyMismatch(state, index.type(), world);
      return;
    }
    if (collection instanceof ListValue list && index instanceof IntegerValue integer) {
      MooValue value = list.get(integer.value()).orElse(null);
      if (value == null) {
        ErrorOps.raise(state, ErrorValue.E_RANGE, world);
        return;
      }
      if (parentDepth == 1) {
        frame.indexCollections.push(
            new IndexContext(collection, Optional.of(index), context.operandDepth()));
      }
      frame.operandStack.push(value);
      frame.instructionPointer++;
      return;
    }
    if (collection instanceof StringValue string && index instanceof IntegerValue integer) {
      if (integer.value() < 1 || integer.value() > string.length()) {
        ErrorOps.raise(state, ErrorValue.E_RANGE, world);
        return;
      }
      if (parentDepth == 1) {
        frame.indexCollections.push(
            new IndexContext(collection, Optional.of(index), context.operandDepth()));
      }
      byte[] bytes = string.bytes();
      frame.operandStack.push(
          StringValue.of(new byte[] {bytes[Math.toIntExact(integer.value() - 1)]}));
      frame.instructionPointer++;
      return;
    }
    if (collection instanceof MapValue map) {
      MooValue value;
      try {
        value = map.get(index).orElse(null);
      } catch (IllegalArgumentException error) {
        ErrorOps.raise(state, ErrorValue.E_TYPE, world);
        return;
      }
      if (value == null) {
        ErrorOps.raise(state, ErrorValue.E_RANGE, world);
        return;
      }
      if (parentDepth == 1) {
        frame.indexCollections.push(
            new IndexContext(collection, Optional.of(index), context.operandDepth()));
      }
      frame.operandStack.push(value);
      frame.instructionPointer++;
      return;
    }
    ErrorOps.raise(state, ErrorValue.E_TYPE, world);
  }

  private static int mapKeyPosition(
      List<Map.Entry<MooValue, MooValue>> entries, MooValue requested) {
    for (int index = 0; index < entries.size(); index++) {
      if (ValueSemantics.STANDARD.compare(entries.get(index).getKey(), requested, false) == 0) return index;
    }
    return -1;
  }

  static void boundaryIndex(
      Frame frame, VmState state, WorldTxn world, boolean last) {
    MooValue collection = frame.indexCollections.getFirst().collection();
    if (collection instanceof MapValue map) {
      var keys = map.orderedEntries().stream().map(Map.Entry::getKey).iterator();
      // Toast execute.cc EOP_FIRST and EOP_LAST push TYPE_NONE for an empty map.
      MooValue boundary = keys.hasNext() ? keys.next() : MooValue.NoneValue.NONE;
      if (last) {
        while (keys.hasNext()) {
          boundary = keys.next();
        }
      }
      frame.operandStack.push(boundary);
      frame.instructionPointer++;
      return;
    }
    int size;
    if (collection instanceof ListValue list) {
      size = list.size();
    } else if (collection instanceof StringValue string) {
      size = string.length();
    } else {
      // Toast execute.cc EOP_FIRST and EOP_LAST.
      ErrorOps.typeMismatch(state, collection.type(), world,
          MooValue.Type.STRING, MooValue.Type.LIST, MooValue.Type.MAP);
      return;
    }
    frame.operandStack.push(new IntegerValue(last || size == 0 ? size : 1));
    frame.instructionPointer++;
  }

  static void range(Frame frame, VmState state, WorldTxn world) {
    frame.indexCollections.pop();
    MooValue end = frame.operandStack.pop();
    MooValue start = frame.operandStack.pop();
    MooValue collection = frame.operandStack.pop();
    if (!(collection instanceof MapValue || collection instanceof ListValue
        || collection instanceof StringValue)) {
      ErrorOps.typeMismatch(state, collection.type(), world,
          MooValue.Type.LIST, MooValue.Type.MAP, MooValue.Type.STRING);
      return;
    }
    if (rangeBoundsMismatch(state, world, collection, start, end)) {
      return;
    }
    if (collection instanceof StringValue string
        && start instanceof IntegerValue first
        && end instanceof IntegerValue last) {
      if (last.value() < first.value()) {
        frame.operandStack.push(StringValue.of(new byte[0]));
        frame.instructionPointer++;
        return;
      }
      if (first.value() < 1 || last.value() > string.length()) {
        ErrorOps.raise(state, ErrorValue.E_RANGE, world);
        return;
      }
      frame.operandStack.push(string.slice(Math.toIntExact(first.value() - 1), Math.toIntExact(last.value())));
      frame.instructionPointer++;
      return;
    }
    if (collection instanceof MapValue map) {
      if (start instanceof ListValue
          || start instanceof MapValue
          || end instanceof ListValue
          || end instanceof MapValue) {
        ErrorOps.raise(state, ErrorValue.E_TYPE, world);
        return;
      }
      if (ValueSemantics.STANDARD.compare(start, end, false) > 0) {
        frame.operandStack.push(new MapValue(Map.of()));
        frame.instructionPointer++;
        return;
      }
      List<Map.Entry<MooValue, MooValue>> entries = map.orderedEntries();
      int firstPosition = mapKeyPosition(entries, start);
      int lastPosition = mapKeyPosition(entries, end);
      if (firstPosition < 0 || lastPosition < 0) {
        ErrorOps.raise(state, ErrorValue.E_RANGE, world);
        return;
      }
      MapValue selected = new MapValue(Map.of());
      for (int position = firstPosition; position <= lastPosition; position++) {
        Map.Entry<MooValue, MooValue> entry = entries.get(position);
        selected = selected.with(entry.getKey(), entry.getValue());
      }
      frame.operandStack.push(selected);
      frame.instructionPointer++;
      return;
    }
    if (!(collection instanceof ListValue list)
        || !(start instanceof IntegerValue first)
        || !(end instanceof IntegerValue last)) {
      ErrorOps.raise(state, ErrorValue.E_TYPE, world);
      return;
    }
    if (last.value() < first.value()) {
      frame.operandStack.push(new ListValue(List.of()));
      frame.instructionPointer++;
      return;
    }
    if (first.value() < 1 || last.value() > list.size()) {
      ErrorOps.raise(state, ErrorValue.E_RANGE, world);
      return;
    }
    frame.operandStack.push(
        new ListValue(
            list.elements().subList(Math.toIntExact(first.value() - 1), Math.toIntExact(last.value()))));
    frame.instructionPointer++;
  }

  /**
   * Toast's bound checks for a range read or range assignment on a list, map or string
   * (execute.cc OP_RANGE_REF and EOP_RANGESET): map bounds must be keys, list and string bounds
   * integers. Returns whether it raised.
   */
  private static boolean rangeBoundsMismatch(
      VmState state, WorldTxn world, MooValue collection, MooValue start, MooValue end) {
    if (collection instanceof MapValue) {
      if (ErrorOps.unhashable(end) || ErrorOps.unhashable(start)) {
        boolean endCollection = end instanceof ListValue || end instanceof MapValue
            || end instanceof MooValue.AnonymousObjectValue;
        ErrorOps.mapKeyMismatch(state, endCollection ? end.type() : start.type(), world);
        return true;
      }
      return false;
    }
    if (!(start instanceof IntegerValue) || !(end instanceof IntegerValue)) {
      ErrorOps.typeMismatch(state,
          end instanceof IntegerValue ? start.type() : end.type(), world, MooValue.Type.INTEGER);
      return true;
    }
    return false;
  }

  static void setIndex(Frame frame, VmState state, WorldTxn world, boolean parent) {
    IndexContext context = frame.indexCollections.pop();
    MooValue value = frame.operandStack.pop();
    MooValue key = parent ? context.key().orElseThrow() : frame.operandStack.pop();
    MooValue collection = parent ? context.collection() : frame.operandStack.pop();
    if (collection instanceof WaifValue waif) {
      dispatchWaifIndexHandler(
          waif, ":_set_index", new ListValue(List.of(key, value)), frame, state, world);
      return;
    }
    Optional<MooValue> replacement = replaceIndex(collection, key, value, state, world);
    if (replacement.isEmpty()) {
      return;
    }
    ListOps.pushChecked(frame, state, world, enforceCollectionLimit(replacement.orElseThrow(), world));
  }

  /**
   * Toast execute.cc OP_INDEXSET and EOP_RANGESET: a list result is checked against
   * max_list_value_bytes and a map result against max_map_value_bytes. String results are
   * checked where they are built.
   */
  private static BuiltinResult enforceCollectionLimit(MooValue updated, WorldTxn world) {
    return switch (updated) {
      case ListValue list -> ValueLimits.enforceListValueLimit(list, world);
      case MapValue map -> ValueLimits.enforceMapValueLimit(map, world);
      default -> BuiltinResult.value(updated);
    };
  }

  private static void dispatchWaifIndexHandler(
      WaifValue waif,
      String verbName,
      ListValue arguments,
      Frame frame,
      VmState state,
      WorldTxn world) {
    WorldObject waifClass = world.object(waif.classObject().value()).orElse(null);
    if (waifClass == null) {
      ErrorOps.raise(state, ErrorValue.E_INVIND, world);
      return;
    }
    if (!world.isWizard(waifClass.owner())) {
      ErrorOps.raise(state, ErrorValue.E_TYPE, world);
      return;
    }
    WorldTxn.ResolvedVerb verb =
        world.resolveVerb(waif.classObject().value(), verbName, true).orElse(null);
    if (verb == null) {
      ErrorOps.raise(state, ErrorValue.E_TYPE, world);
      return;
    }
    frame.instructionPointer++;
    if (!MooVm.callVerb(state, waif, verb, arguments, verbName, MooVm.VerbCallKind.NORMAL,
        Optional.empty(), Optional.empty(), Optional.empty(), world)) {
      ErrorOps.raise(state, ErrorValue.E_MAXREC, world, false);
    }
  }

  private static Optional<MooValue> replaceIndex(
      MooValue collection,
      MooValue key,
      MooValue value,
      VmState state,
      WorldTxn world) {
    if (collection instanceof MapValue map) {
      try {
        return Optional.of(map.with(key, value));
      } catch (IllegalArgumentException error) {
        ErrorOps.raise(state, ErrorValue.E_TYPE, world);
        return Optional.empty();
      }
    }
    if (collection instanceof ListValue list && key instanceof IntegerValue index) {
      if (index.value() < 1 || index.value() > list.size()) {
        ErrorOps.raise(state, ErrorValue.E_RANGE, world);
        return Optional.empty();
      }
      List<MooValue> replaced = new ArrayList<>(list.elements());
      replaced.set(Math.toIntExact(index.value() - 1), value);
      return Optional.of(new ListValue(replaced));
    }
    if (collection instanceof StringValue string
        && key instanceof IntegerValue index
        && value instanceof StringValue replacement) {
      if (index.value() < 1 || index.value() > string.length()) {
        ErrorOps.raise(state, ErrorValue.E_RANGE, world);
        return Optional.empty();
      }
      if (replacement.length() != 1) {
        ErrorOps.raise(state, ErrorValue.E_INVARG, world);
        return Optional.empty();
      }
      byte[] replaced = string.bytes();
      replaced[Math.toIntExact(index.value() - 1)] = replacement.bytes()[0];
      return Optional.of(StringValue.of(replaced));
    }
    ErrorOps.raise(state, ErrorValue.E_TYPE, world);
    return Optional.empty();
  }

  static void setRange(Frame frame, VmState state, WorldTxn world) {
    frame.indexCollections.pop();
    MooValue value = frame.operandStack.pop();
    MooValue end = frame.operandStack.pop();
    MooValue start = frame.operandStack.pop();
    MooValue collection = frame.operandStack.pop();
    MooValue updatedCollection;
    if (!(collection instanceof MapValue || collection instanceof ListValue
        || collection instanceof StringValue) || collection.type() != value.type()) {
      if (collection.type() != value.type()) {
        ErrorOps.typeMismatch(state, value.type(), world, collection.type());
      } else {
        ErrorOps.typeMismatch(state, collection.type(), world,
            MooValue.Type.LIST, MooValue.Type.MAP, MooValue.Type.STRING);
      }
      return;
    }
    if (rangeBoundsMismatch(state, world, collection, start, end)) {
      return;
    }
    if ((collection instanceof StringValue && value instanceof StringValue)
        || (collection instanceof ListValue && value instanceof ListValue)) {
      if (!(start instanceof IntegerValue first) || !(end instanceof IntegerValue last)) {
        ErrorOps.raise(state, ErrorValue.E_TYPE, world);
        return;
      }
      int length = collection instanceof StringValue string ? string.length() : ((ListValue) collection).size();
      if (first.value() > length + 1L || last.value() < 0) {
        ErrorOps.raise(state, ErrorValue.E_RANGE, world);
        return;
      }
      int prefix = first.value() <= 1 ? 0 : Math.toIntExact(first.value() - 1);
      int suffix = Math.toIntExact(Math.min(length, last.value()));
      if (collection instanceof StringValue string && value instanceof StringValue replacement) {
        byte[] original = string.bytes();
        byte[] inserted = replacement.bytes();
        long size = (long) prefix + inserted.length + length - suffix;
        Optional<BuiltinResult> error = ValueLimits.stringLengthError(size, world);
        if (error.isPresent()) {
          if (error.orElseThrow() instanceof BuiltinResult.ErrorResult quota) {
            ErrorOps.raise(state, quota.error(), world);
          } else {
            state.abortSecondsExhaustion();
          }
          return;
        }
        byte[] replaced = new byte[Math.toIntExact(size)];
        System.arraycopy(original, 0, replaced, 0, prefix);
        System.arraycopy(inserted, 0, replaced, prefix, inserted.length);
        System.arraycopy(original, suffix, replaced, prefix + inserted.length, length - suffix);
        updatedCollection = StringValue.of(replaced);
      } else {
        ListValue list = (ListValue) collection;
        ListValue replacement = (ListValue) value;
        List<MooValue> replaced = new ArrayList<>(list.elements().subList(0, prefix));
        replaced.addAll(replacement.elements());
        replaced.addAll(list.elements().subList(suffix, length));
        updatedCollection = new ListValue(replaced);
      }
    } else if (collection instanceof MapValue map && value instanceof MapValue replacement) {
      if (start instanceof ListValue
          || start instanceof MapValue
          || end instanceof ListValue
          || end instanceof MapValue) {
        ErrorOps.raise(state, ErrorValue.E_TYPE, world);
        return;
      }
      List<Map.Entry<MooValue, MooValue>> entries = map.orderedEntries();
      int firstPosition = mapKeyPosition(entries, start);
      int lastPosition = mapKeyPosition(entries, end);
      if (firstPosition < 0 || lastPosition < 0) {
        ErrorOps.raise(state, ErrorValue.E_RANGE, world);
        return;
      }
      MapValue replaced = new MapValue(Map.of());
      for (int position = 0; position < firstPosition; position++) {
        Map.Entry<MooValue, MooValue> entry = entries.get(position);
        replaced = replaced.with(entry.getKey(), entry.getValue());
      }
      for (Map.Entry<MooValue, MooValue> entry : replacement.orderedEntries()) {
        replaced = replaced.with(entry.getKey(), entry.getValue());
      }
      for (int position = lastPosition + 1; position < entries.size(); position++) {
        Map.Entry<MooValue, MooValue> entry = entries.get(position);
        replaced = replaced.with(entry.getKey(), entry.getValue());
      }
      updatedCollection = replaced;
    } else {
      ErrorOps.raise(state, ErrorValue.E_TYPE, world);
      return;
    }
    ListOps.pushChecked(frame, state, world, enforceCollectionLimit(updatedCollection, world));
  }

}
