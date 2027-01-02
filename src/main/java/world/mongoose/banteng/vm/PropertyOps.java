package world.mongoose.banteng.vm;

import java.util.Locale;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.builtin.BuiltinCatalog;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.NoneValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.value.MooValue.WaifValue;
import world.mongoose.banteng.vm.VmState.Frame;
import world.mongoose.banteng.world.Access;
import world.mongoose.banteng.world.WorldProperty;
import world.mongoose.banteng.world.WorldResult;
import world.mongoose.banteng.world.WorldTxn;

/** Local and world-property operations. */
final class PropertyOps {
  private PropertyOps() {}

  static void loadLocal(Frame frame, int slot, boolean clear, VmState state, WorldTxn world) {
    MooValue value = frame.locals[slot];
    if (value == NoneValue.NONE) {
      String name = frame.program.instructions().get(frame.instructionPointer).text()
          .orElse(frame.program.variableNames().get(slot));
      ErrorOps.notFound(state, ErrorValue.E_VARNF, new ObjectValue(-1), name, world, true);
      return;
    }
    frame.operandStack.push(value);
    if (clear) frame.locals[slot] = NoneValue.NONE;
    frame.instructionPointer++;
  }

  /**
   * Toast execute.cc OP_GET_PROP, OP_PUSH_GET_PROP and OP_PUT_PROP: the name is blamed when it is
   * not a string, else the receiver, and the expected type is object when the blamed value is a
   * string and string otherwise (so {@code 1.foo} reports "expected string; got integer").
   */
  private static void propertyTypeMismatch(
      VmState state, MooValue name, MooValue receiver, WorldTxn world) {
    MooValue.Type incorrect = name instanceof StringValue ? receiver.type() : name.type();
    ErrorOps.typeMismatch(state, incorrect, world,
        incorrect == MooValue.Type.STRING ? MooValue.Type.OBJECT : MooValue.Type.STRING);
  }

  /**
   * The value of a property that someone added to an object and the running verb may read, or null
   * if reading it takes {@link #getProperty}: a built-in name, another kind of receiver, or an error.
   */
  static @Nullable MooValue plainValue(
      MooValue receiver, MooValue name, VmState state, WorldTxn world) {
    if (!(name instanceof StringValue propertyName) || !(receiver instanceof ObjectValue object)
        || world.object(object.value()).isEmpty()) {
      return null;
    }
    String nameText = propertyName.text();
    WorldProperty property = world.property(object.value(), nameText).orElse(null);
    if (property == null || WorldProperty.isReservedName(nameText)
        || !Access.canRead(world, state.programmer(), property.owner(), property.perms())) {
      return null;
    }
    return property.clear() ? world.readObjectProperty(object.value(), nameText).orElse(null)
        : property.value();
  }

  static void getProperty(
      Frame frame, VmState state, WorldTxn world, BuiltinCatalog builtins) {
    MooValue name = frame.operandStack.pop();
    MooValue receiver = frame.operandStack.pop();
    // Each kind has a method of its own: HotSpot inlines no hot method over 325 bytes.
    if (name instanceof StringValue propertyName && receiver instanceof ObjectValue object) {
      getObjectProperty(frame, state, world, builtins, object, propertyName.text());
    } else {
      getOtherProperty(frame, state, world, builtins, name, receiver);
    }
  }

  private static void getOtherProperty(
      Frame frame, VmState state, WorldTxn world, BuiltinCatalog builtins, MooValue name,
      MooValue receiver) {
    if (!(name instanceof StringValue propertyName)) {
      propertyTypeMismatch(state, name, receiver, world);
      return;
    }
    String nameText = propertyName.text();
    if (receiver instanceof WaifValue waif) {
      // Toast waif.cc waif_get_prop: update the WAIF, answer the built-in names, then require a
      // valid class.
      world.syncWaif(waif);
      if (nameText.equalsIgnoreCase("class")) {
        frame.operandStack.push(waif.classObject());
        frame.instructionPointer++;
        return;
      }
      if (nameText.equalsIgnoreCase("owner")) {
        frame.operandStack.push(waif.owner());
        frame.instructionPointer++;
        return;
      }
      if (nameText.equalsIgnoreCase("wizard") || nameText.equalsIgnoreCase("programmer")) {
        frame.operandStack.push(new IntegerValue(0));
        frame.instructionPointer++;
        return;
      }
      if (world.object(waif.classObject().value()).isEmpty()) {
        ErrorOps.raise(state, ErrorValue.E_INVIND, world);
        return;
      }
      WorldProperty property = world.waifProperty(waif, nameText).orElse(null);
      if (property != null) {
        long programmer = state.programmer();
        if (!Access.canRead(world, programmer, property.owner(), property.perms())) {
          ErrorOps.raise(state, ErrorValue.E_PERM, world);
          return;
        }
      }
      MooValue value = world.readWaifProperty(waif, nameText).orElse(null);
      if (value == null) {
        ErrorOps.notFound(state, ErrorValue.E_PROPNF, receiver, nameText, world, true);
        return;
      }
      frame.operandStack.push(value);
      frame.instructionPointer++;
      return;
    }
    if (receiver instanceof AnonymousObjectValue anonymous) {
      if (world.anonymousObject(anonymous).isEmpty()) {
        ErrorOps.raise(state, ErrorValue.E_INVIND, world);
        return;
      }
      if (refusesProtected(nameText, state, world, builtins)) return;
      WorldProperty property = world.property(anonymous, nameText).orElse(null);
      if (property != null) {
        long programmer = state.programmer();
        if (!Access.canRead(world, programmer, property.owner(), property.perms())) {
          ErrorOps.raise(state, ErrorValue.E_PERM, world);
          return;
        }
      }
      MooValue value = world.readObjectProperty(anonymous, nameText).orElse(null);
      if (value == null) {
        ErrorOps.notFound(state, ErrorValue.E_PROPNF, receiver, nameText, world, true);
        return;
      }
      frame.operandStack.push(value);
      frame.instructionPointer++;
      return;
    }
    propertyTypeMismatch(state, name, receiver, world);
  }

  private static void getObjectProperty(
      Frame frame, VmState state, WorldTxn world, BuiltinCatalog builtins, ObjectValue object,
      String nameText) {
    if (world.object(object.value()).isEmpty()) {
      // Toast execute.cc OP_GET_PROP: an invalid object gives E_INVIND before any lookup.
      ErrorOps.raise(state, ErrorValue.E_INVIND, world);
      return;
    }
    WorldProperty property = world.property(object.value(), nameText).orElse(null);
    if (property != null) {
      long programmer = state.programmer();
      if (!Access.canRead(world, programmer, property.owner(), property.perms())) {
        ErrorOps.raise(state, ErrorValue.E_PERM, world);
        return;
      }
    }
    // The slot found is the value too, unless it takes its parent's or a built-in name hides it.
    MooValue value;
    if (property != null && !property.clear() && !WorldProperty.isReservedName(nameText)) {
      value = property.value();
    } else {
      if (refusesProtected(nameText, state, world, builtins)) return;
      value = world.readObjectProperty(object.value(), nameText).orElse(null);
    }
    if (value == null) {
      ErrorOps.notFound(state, ErrorValue.E_PROPNF, object, nameText, world, true);
      return;
    }
    frame.operandStack.push(value);
    frame.instructionPointer++;
  }

  static void setProperty(
      Frame frame, VmState state, WorldTxn world, BuiltinCatalog builtins) {
    MooValue value = frame.operandStack.pop();
    MooValue name = frame.operandStack.pop();
    MooValue receiver = frame.operandStack.pop();
    if (!(name instanceof StringValue propertyName)) {
      propertyTypeMismatch(state, name, receiver, world);
      return;
    }
    String nameText = propertyName.text();
    if (receiver instanceof WaifValue waif) {
      WorldResult<MooValue> result =
          world.writeWaifProperty(waif, nameText, value, state.programmer());
      if (!propagateWriteFailure(result, receiver, nameText, state, world)) {
        return;
      }
      frame.operandStack.push(value);
      frame.instructionPointer++;
      return;
    }
    if (receiver instanceof AnonymousObjectValue anonymous) {
      WorldResult<MooValue> result =
          world.writeObjectProperty(anonymous, nameText, value, state.programmer(),
              builtins.protectsProperty(nameText));
      if (!propagateWriteFailure(result, receiver, nameText, state, world)) {
        return;
      }
      frame.operandStack.push(value);
      frame.instructionPointer++;
      return;
    }
    if (!(receiver instanceof ObjectValue object)) {
      propertyTypeMismatch(state, name, receiver, world);
      return;
    }
    boolean wizardBit = nameText.equalsIgnoreCase("wizard");
    boolean wasWizard = wizardBit && world.isWizard(object.value());
    WorldResult<MooValue> result =
        world.writeObjectProperty(object.value(), nameText, value, state.programmer(),
            builtins.protectsProperty(nameText));
    if (!propagateWriteFailure(result, receiver, nameText, state, world)) {
      return;
    }
    if (wizardBit && wasWizard != value.isTruthy()) {
      // Toast execute.cc OP_PUT_PROP logs each change of a wizard bit, with a traceback.
      state.effects().stageLogLine((wasWizard ? "DE" : "") + "WIZARDED: #" + object.value()
          + " by programmer #" + state.programmer());
      ErrorOps.currentTraceback(state, world, wasWizard ? "Wizard bit unset." : "Wizard bit set.")
          .forEach(state.effects()::stageLogLine);
    }
    frame.operandStack.push(value);
    frame.instructionPointer++;
  }

  /** Raises E_PERM for a protected built-in property (Toast execute.cc bi_prop_protected). */
  private static boolean refusesProtected(
      String name, VmState state, WorldTxn world, BuiltinCatalog builtins) {
    if (!builtins.protectsProperty(name) || world.isWizard(state.programmer())) return false;
    ErrorOps.raise(state, ErrorValue.E_PERM, world);
    return true;
  }

  /** A missing property on assignment raises Toast's PUSH_X_NOT_FOUND details (execute.cc OP_PUT_PROP). */
  private static boolean propagateWriteFailure(
      WorldResult<MooValue> result, MooValue receiver, String name, VmState state, WorldTxn world) {
    if (result instanceof WorldResult.Failed<MooValue> failed
        && failed.reason().value() == ErrorValue.E_PROPNF) {
      ErrorOps.notFound(state, ErrorValue.E_PROPNF, receiver, name, world, true);
      return false;
    }
    return ErrorOps.propagateWorldFailure(result, state, world);
  }

  static String normalize(String name) {
    return name.toLowerCase(Locale.ROOT);
  }
}
