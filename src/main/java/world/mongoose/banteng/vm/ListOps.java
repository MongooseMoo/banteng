package world.mongoose.banteng.vm;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.builtin.ValueLimits;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.vm.VmState.Frame;
import world.mongoose.banteng.world.WorldTxn;

/** List and map construction operations. */
final class ListOps {
  private static final ListValue EMPTY_LIST = new ListValue(List.of());

  private ListOps() {}

  static void buildList(Frame frame, int count) {
    MooValue[] elements = new MooValue[count];
    for (int index = count - 1; index >= 0; index--) {
      elements[index] = frame.operandStack.pop();
    }
    frame.operandStack.push(new ListValue(Arrays.asList(elements)));
    frame.instructionPointer++;
  }

  static void appendList(Frame frame, VmState state, WorldTxn world, boolean first) {
    MooValue value = frame.operandStack.pop();
    if (first) {
      frame.operandStack.push(EMPTY_LIST.append(value));
      frame.instructionPointer++;
      return;
    }
    MooValue base = frame.operandStack.pop();
    if (!(base instanceof ListValue list)) {
      // Toast execute.cc OP_LIST_ADD_TAIL.
      ErrorOps.typeMismatch(state, base.type(), world, MooValue.Type.LIST);
      return;
    }
    pushCheckedList(frame, state, world, list.append(value));
  }

  static void extendList(Frame frame, VmState state, WorldTxn world, boolean first) {
    MooValue extension = frame.operandStack.pop();
    if (!(extension instanceof ListValue appended)) {
      if (!first) frame.operandStack.pop();
      // Toast execute.cc OP_CHECK_LIST_FOR_SPLICE.
      ErrorOps.typeMismatch(state, extension.type(), world, MooValue.Type.LIST);
      return;
    }
    if (first) {
      frame.operandStack.push(appended);
      frame.instructionPointer++;
      return;
    }
    MooValue base = frame.operandStack.pop();
    if (!(base instanceof ListValue list)) {
      // Toast execute.cc OP_LIST_APPEND.
      ErrorOps.typeMismatch(state, base.type(), world, MooValue.Type.LIST);
      return;
    }
    pushCheckedList(frame, state, world, list.concatenate(appended));
  }

  private static void pushCheckedList(
      Frame frame, VmState state, WorldTxn world, ListValue value) {
    pushChecked(frame, state, world, ValueLimits.enforceListValueLimit(value, world));
  }

  /**
   * Pushes a size-checked VM result, or applies Toast's PUSH_ERROR_UNLESS_QUOTA: a catchable
   * E_QUOTA or the out-of-seconds abort.
   */
  static void pushChecked(Frame frame, VmState state, WorldTxn world, BuiltinResult checked) {
    if (checked instanceof BuiltinResult.Value checkedValue) {
      frame.operandStack.push(checkedValue.value());
      frame.instructionPointer++;
      return;
    }
    if (checked instanceof BuiltinResult.ErrorResult error) {
      ErrorOps.raise(state, error.error(), world);
      return;
    }
    MooVm.applyBuiltinResult(checked, frame, state, world);
  }

  static void buildMap(Frame frame, VmState state, WorldTxn world, int count) {
    List<MooValue> keys = new ArrayList<>(count);
    List<MooValue> values = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      keys.add(frame.operandStack.pop());
      values.add(frame.operandStack.pop());
    }
    // Toast compiles a map literal to one OP_MAP_INSERT per entry (execute.cc), each refusing a
    // partial map larger than max_map_value_bytes, so every intermediate size is checked here.
    MapValue.Builder map = new MapValue.Builder();
    long bytes = MapValue.EMPTY_MAP_BYTES;
    for (int index = count - 1; index >= 0; index--) {
      MooValue key = keys.get(index);
      MooValue value = values.get(index);
      final Optional<Map.Entry<MooValue, MooValue>> replaced;
      try {
        replaced = map.replace(key, value);
      } catch (IllegalArgumentException error) {
        // Toast execute.cc OP_MAP_INSERT.
        ErrorOps.mapKeyMismatch(state, key.type(), world);
        return;
      }
      bytes += entryBytes(key, value, world);
      if (replaced.isPresent()) {
        bytes -= entryBytes(replaced.orElseThrow().getKey(), replaced.orElseThrow().getValue(), world);
      }
      Optional<BuiltinResult> quota = ValueLimits.mapBytesError(bytes, world);
      if (quota.isPresent()) {
        pushChecked(frame, state, world, quota.orElseThrow());
        return;
      }
    }
    frame.operandStack.push(map.build());
    frame.instructionPointer++;
  }

  /** One map entry's share of the map's value_bytes(), as MapValue measures it. */
  private static long entryBytes(MooValue key, MooValue value, WorldTxn world) {
    return MapValue.MAP_ENTRY_OVERHEAD_BYTES
        + ValueLimits.valueBytes(key, world)
        + ValueLimits.valueBytes(value, world);
  }
}
