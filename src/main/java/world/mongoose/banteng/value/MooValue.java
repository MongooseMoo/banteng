package world.mongoose.banteng.value;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.TreeSet;
import java.util.TreeMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** The closed value family required by the first server slice. */
public sealed interface MooValue
    permits MooValue.IntegerValue,
        MooValue.BooleanValue,
        MooValue.FloatValue,
        MooValue.StringValue,
        MooValue.ObjectValue,
        MooValue.AnonymousObjectValue,
        MooValue.WaifValue,
        MooValue.ErrorValue,
        MooValue.ListValue,
        MooValue.MapValue,
        MooValue.NoneValue {

  /** Returns the persisted MOO type tag. */
  Type type();

  /** Returns this value's MOO truth. */
  boolean isTruthy();

  /** Returns source text for this value as a MOO literal. */
  String toLiteral();

  /** Contains anonymous or WAIF identities through collections, without following their bodies. */
  default boolean containsCollectibleReferences() {
    return referenceKinds() != 0;
  }

  /** Returns whether the value's byte size can depend on current WAIF properties. */
  default boolean containsWaifReferences() {
    return (referenceKinds() & 2) != 0;
  }

  private int referenceKinds() {
    return switch (this) {
      case AnonymousObjectValue ignored -> 1;
      case WaifValue ignored -> 2;
      case ListValue list -> list.referenceKinds;
      case MapValue map -> map.referenceKinds;
      default -> 0;
    };
  }

  /** Counts the immutable value representation, excluding the contents of WAIF property bodies. */
  default long valueBytesWithoutWaifProperties() {
    return switch (this) {
      case FloatValue ignored -> 24;
      case StringValue string -> 17L + string.length();
      case ListValue list -> list.valueBytes;
      case MapValue map -> map.valueBytes;
      case WaifValue ignored -> 72;
      default -> 16;
    };
  }

  /** Persisted type tags used by the values in this slice. */
  enum Type {
    INTEGER(0),
    OBJECT(1),
    STRING(2),
    ERROR(3),
    LIST(4),
    NONE(6),
    FLOAT(9),
    MAP(10),
    ANONYMOUS(12),
    WAIF(13),
    BOOLEAN(14);

    private final int code;

    Type(int code) {
      this.code = code;
    }

    /** Returns the database type code. */
    public int code() {
      return code;
    }

    /** Returns the runtime type code, including Toast's flag for complex values. */
    public int runtimeCode() {
      return switch (this) {
        case STRING, LIST, MAP, ANONYMOUS, WAIF -> code | 0x80;
        default -> code;
      };
    }

    /** Returns Toast's parse_type name for this type (unparse.cc). */
    public String toastName() {
      return switch (this) {
        case ANONYMOUS -> "anonymous object";
        case BOOLEAN -> "bool";
        case NONE -> "unknown type";
        default -> name().toLowerCase(java.util.Locale.ROOT);
      };
    }

  }

  /** A signed 64-bit MOO integer. */
  record IntegerValue(long value) implements MooValue {
    @Override
    public Type type() {
      return Type.INTEGER;
    }

    @Override
    public boolean isTruthy() {
      return value != 0;
    }

    @Override
    public String toLiteral() {
      return Long.toString(value);
    }

    @Override
    public String toString() {
      return toLiteral();
    }
  }

  /** A distinct Toast boolean value with integer-compatible equality at the VM boundary. */
  enum BooleanValue implements MooValue {
    FALSE(false),
    TRUE(true);

    private final boolean value;

    BooleanValue(boolean value) {
      this.value = value;
    }

    /** Returns the canonical value for {@code value}. */
    public static BooleanValue of(boolean value) {
      return value ? TRUE : FALSE;
    }

    /** Returns the primitive truth payload. */
    public boolean value() {
      return value;
    }

    @Override
    public Type type() {
      return Type.BOOLEAN;
    }

    @Override
    public boolean isTruthy() {
      return value;
    }

    @Override
    public String toLiteral() {
      return value ? "true" : "false";
    }

    @Override
    public String toString() {
      return toLiteral();
    }
  }

  /**
   * Toast's TYPE_NONE: what {@code ^} and {@code $} yield for an empty map (execute.cc EOP_FIRST,
   * EOP_LAST), and the content of a local variable that holds no value.
   */
  enum NoneValue implements MooValue {
    NONE;

    @Override
    public Type type() {
      return Type.NONE;
    }

    @Override
    public boolean isTruthy() {
      return false;
    }

    @Override
    public String toLiteral() {
      return ">>Unknown value<<";
    }

    @Override
    public String toString() {
      return toLiteral();
    }
  }

  /** An immutable IEEE-754 binary64 MOO float. */
  final class FloatValue implements MooValue {
    private final double value;

    public FloatValue(double value) {
      this.value = value;
    }

    /** Returns the primitive binary64 payload. */
    public double value() {
      return value;
    }

    @Override
    public Type type() {
      return Type.FLOAT;
    }

    @Override
    public boolean isTruthy() {
      return value != 0.0;
    }

    @Override
    public String toLiteral() {
      if (value == 0.0) {
        return Double.doubleToRawLongBits(value) < 0 ? "-0.0" : "0.0";
      }
      if (Double.isInfinite(value)) return value < 0.0 ? "-inf.0" : "inf.0";
      if (Double.isNaN(value)) return Double.doubleToRawLongBits(value) < 0 ? "-nan.0" : "nan.0";
      String formatted = String.format(Locale.ROOT, "%.15g", new BigDecimal(value));
      int exponent = Math.max(formatted.indexOf('e'), formatted.indexOf('E'));
      String significand = exponent < 0 ? formatted : formatted.substring(0, exponent);
      String suffix = exponent < 0 ? "" : formatted.substring(exponent);
      if (significand.indexOf('.') >= 0) {
        int end = significand.length();
        while (end > 0 && significand.charAt(end - 1) == '0') {
          end--;
        }
        if (end > 0 && significand.charAt(end - 1) == '.') {
          end--;
        }
        significand = significand.substring(0, end);
      }
      if (significand.indexOf('.') < 0 && suffix.isEmpty()) {
        significand += ".0";
      }
      return significand + suffix;
    }

    @Override
    public boolean equals(Object other) {
      return this == other || (other instanceof FloatValue floating && value == floating.value);
    }

    @Override
    public int hashCode() {
      return Double.hashCode(value == 0.0 ? 0.0 : value);
    }

    @Override
    public String toString() {
      return toLiteral();
    }
  }

  /** An immutable binary MOO string represented as owned Latin-1 bytes. */
  final class StringValue implements MooValue {
    /** Decodes Toast binary escapes, rejecting malformed escape sequences. */
    public Optional<byte[]> binaryBytes() {
      byte[] binary = bytes();
      ByteArrayOutputStream raw = new ByteArrayOutputStream(binary.length);
      for (int index = 0; index < binary.length; index++) {
        int value = Byte.toUnsignedInt(binary[index]);
        if (value != '~') {
          raw.write(value);
          continue;
        }
        if (index + 2 >= binary.length) {
          return Optional.empty();
        }
        int high = Character.digit((char) Byte.toUnsignedInt(binary[++index]), 16);
        int low = Character.digit((char) Byte.toUnsignedInt(binary[++index]), 16);
        if (high < 0 || low < 0) {
          return Optional.empty();
        }
        raw.write((high << 4) | low);
      }

      return Optional.of(raw.toByteArray());
    }

    /** Escapes this string as Toast binary input. */
    public StringValue encodeBinary() {
      ByteArrayOutputStream encoded = new ByteArrayOutputStream(bytes.length);
      for (byte current : bytes) {
        int value = Byte.toUnsignedInt(current);
        if (value != '~' && ((value >= 0x21 && value <= 0x7e) || value == ' ')) {
          encoded.write(value);
        } else {
          encoded.write('~');
          encoded.write(Character.toUpperCase(Character.forDigit(value >>> 4, 16)));
          encoded.write(Character.toUpperCase(Character.forDigit(value & 0x0f, 16)));
        }
      }
      return StringValue.of(encoded.toByteArray());
    }

    private static final Charset CHARSET = StandardCharsets.ISO_8859_1;
    private final byte[] bytes;
    /**
     * This value's text, kept so that every text() of one value is the same String instance. Toast
     * shares one string pointer between a value and what stores it (add_property's str_ref), and
     * WAIF propdefs compare those pointers; Banteng compares these instances.
     */
    private volatile @Nullable String text;

    private StringValue(byte[] ownedBytes) {
      bytes = ownedBytes;
    }

    private StringValue(byte[] ownedBytes, String text) {
      bytes = ownedBytes;
      this.text = text;
    }

    /** Creates a binary string by taking a defensive copy of {@code bytes}. */
    public static StringValue of(byte[] bytes) {
      return new StringValue(Arrays.copyOf(bytes, bytes.length));
    }

    /** Creates a binary string from a slice of a caller-owned byte buffer. */
    public static StringValue of(byte[] bytes, int from, int to) {
      Objects.checkFromToIndex(from, to, bytes.length);
      return new StringValue(Arrays.copyOfRange(bytes, from, to));
    }

    /** Encodes {@code text} as one Latin-1 byte per character. */
    public static StringValue of(String text) {
      byte[] encoded = text.getBytes(CHARSET);
      for (int index = 0; index < text.length(); index++) {
        if (text.charAt(index) > 0xff) {
          return new StringValue(encoded);
        }
      }
      return new StringValue(encoded, text);
    }

    /** Returns the one encoding used by MOO strings and their external streams. */
    public static Charset charset() {
      return CHARSET;
    }

    /** Returns a defensive copy of the binary string contents. */
    public byte[] bytes() {
      return Arrays.copyOf(bytes, bytes.length);
    }

    /** Reads one unsigned byte without copying or exposing the owned contents. */
    int unsignedByteAt(int index) {
      return Byte.toUnsignedInt(bytes[index]);
    }

    /** Decodes the binary string as Latin-1 text without losing any byte values. */
    public String text() {
      String cached = text;
      if (cached == null) {
        synchronized (bytes) {
          cached = text;
          if (cached == null) {
            cached = new String(bytes, CHARSET);
            text = cached;
          }
        }
      }
      return cached;
    }

    /** Returns the byte length of this string. */
    public int length() {
      return bytes.length;
    }

    /** Returns one byte as an unsigned Latin-1 character code, without copying. */
    public int byteAt(int index) {
      return bytes[index] & 0xFF;
    }

    /** Concatenates two immutable strings into one allocation. */
    public StringValue concatenate(StringValue right) {
      byte[] combined = Arrays.copyOf(bytes, Math.addExact(bytes.length, right.bytes.length));
      System.arraycopy(right.bytes, 0, combined, bytes.length, right.bytes.length);
      return new StringValue(combined);
    }

    /** Copies the requested zero-based range of this string. */
    public StringValue slice(int start, int end) {
      Objects.checkFromToIndex(start, end, bytes.length);
      return new StringValue(Arrays.copyOfRange(bytes, start, end));
    }

    /** Returns the zero-based case-insensitive byte position of {@code needle}, or -1. */
    public int indexOfIgnoringCase(StringValue needle) {
      if (needle.bytes.length == 0) {
        return 0;
      }
      int lastStart = bytes.length - needle.bytes.length;
      for (int start = 0; start <= lastStart; start++) {
        int offset = 0;
        while (offset < needle.bytes.length
            && foldAscii(bytes[start + offset]) == foldAscii(needle.bytes[offset])) {
          offset++;
        }
        if (offset == needle.bytes.length) {
          return start;
        }
      }
      return -1;
    }

    @Override
    public Type type() {
      return Type.STRING;
    }

    @Override
    public boolean isTruthy() {
      return bytes.length != 0;
    }

    @Override
    public String toLiteral() {
      StringBuilder literal = new StringBuilder(bytes.length + 2);
      literal.append('"');
      for (byte value : bytes) {
        int unsigned = Byte.toUnsignedInt(value);
        if (unsigned == '"' || unsigned == '\\') {
          literal.append('\\');
        }
        literal.append((char) unsigned);
      }
      return literal.append('"').toString();
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      if (!(other instanceof StringValue string)) {
        return false;
      }
      // Toast utils.cc equality(): strcasecmp folds ASCII letters only.
      if (bytes.length != string.bytes.length) {
        return false;
      }
      for (int index = 0; index < bytes.length; index++) {
        if (foldAscii(bytes[index]) != foldAscii(string.bytes[index])) {
          return false;
        }
      }
      return true;
    }

    @Override
    public int hashCode() {
      int hash = 1;
      for (byte value : bytes) {
        hash = 31 * hash + Byte.toUnsignedInt(foldAscii(value));
      }
      return hash;
    }

    @Override
    public String toString() {
      return toLiteral();
    }


    private static byte foldAscii(byte value) {
      int unsigned = Byte.toUnsignedInt(value);
      if (unsigned >= 'A' && unsigned <= 'Z') {
        return (byte) (unsigned + ('a' - 'A'));
      }
      return value;
    }
  }

  /** A signed 64-bit MOO object reference. */
  record ObjectValue(long value) implements MooValue {
    @Override
    public Type type() {
      return Type.OBJECT;
    }

    @Override
    public boolean isTruthy() {
      return false;
    }

    @Override
    public String toLiteral() {
      return "#" + value;
    }

    @Override
    public String toString() {
      return toLiteral();
    }
  }

  /** An anonymous MOO object whose runtime identity is its Java reference. */
  final class AnonymousObjectValue implements MooValue {
    private final long keyOrder = ValueSemantics.nextIdentityKeyOrder();

    long keyOrder() {
      return keyOrder;
    }

    @Override
    public Type type() {
      return Type.ANONYMOUS;
    }

    @Override
    public boolean isTruthy() {
      return false;
    }

    @Override
    public String toLiteral() {
      return "*anonymous*";
    }

    @Override
    public String toString() {
      return toLiteral();
    }
  }

  /**
   * A MOO WAIF with identity semantics and an immutable owner. Its class is #-1 once an access has
   * seen the class object gone (Toast waif.cc invalidate_waif sets w->_class in place).
   */
  final class WaifValue implements MooValue {
    private final long keyOrder = ValueSemantics.nextIdentityKeyOrder();
    private volatile ObjectValue classObject;
    private volatile ObjectValue owner;

    public WaifValue(ObjectValue classObject, ObjectValue owner) {
      this.classObject = classObject;
      this.owner = owner;
    }

    /** A WAIF a database refers to before the part that describes it has been read. */
    public static WaifValue undescribed() {
      return new WaifValue(new ObjectValue(-1), new ObjectValue(-1));
    }

    /** Gives an {@link #undescribed} WAIF what its database says of it, before anything uses it. */
    public void describe(ObjectValue itsClass, ObjectValue itsOwner) {
      classObject = itsClass;
      owner = itsOwner;
    }

    long keyOrder() {
      return keyOrder;
    }

    /** Returns this WAIF's class object. */
    public ObjectValue classObject() {
      return classObject;
    }

    /** Marks this WAIF invalid: its class becomes #-1 for every holder of it. */
    public void invalidateClass() {
      classObject = new ObjectValue(-1);
    }

    /** Returns this WAIF's owner. */
    public ObjectValue owner() {
      return owner;
    }

    @Override
    public Type type() {
      return Type.WAIF;
    }

    @Override
    public boolean isTruthy() {
      return false;
    }

    @Override
    public String toLiteral() {
      return "[[class = " + classObject + ", owner = " + owner + "]]";
    }

    @Override
    public String toString() {
      return "[[waif]]";
    }
  }

  /** The supported Toast MOO error values. */
  enum ErrorValue implements MooValue {
    E_NONE(0),
    E_TYPE(1),
    E_DIV(2),
    E_PERM(3),
    E_PROPNF(4),
    E_VERBNF(5),
    E_VARNF(6),
    E_INVIND(7),
    E_RECMOVE(8),
    E_MAXREC(9),
    E_RANGE(10),
    E_ARGS(11),
    E_NACC(12),
    E_INVARG(13),
    E_QUOTA(14),
    E_FLOAT(15),
    E_FILE(16),
    E_EXEC(17),
    E_INTRPT(18);

    private final int code;

    ErrorValue(int code) {
      this.code = code;
    }

    /** Returns the database error code. */
    public int code() {
      return code;
    }

    /** Returns Toast's user-facing description for this error. */
    public String description() {
      return switch (this) {
        case E_NONE -> "No error";
        case E_TYPE -> "Type mismatch";
        case E_DIV -> "Division by zero";
        case E_PERM -> "Permission denied";
        case E_PROPNF -> "Property not found";
        case E_VERBNF -> "Verb not found";
        case E_VARNF -> "Variable not found";
        case E_INVIND -> "Invalid indirection";
        case E_RECMOVE -> "Recursive move";
        case E_MAXREC -> "Too many verb calls";
        case E_RANGE -> "Range error";
        case E_ARGS -> "Incorrect number of arguments";
        case E_NACC -> "Move refused by destination";
        case E_INVARG -> "Invalid argument";
        case E_QUOTA -> "Resource limit exceeded";
        case E_FLOAT -> "Floating-point arithmetic error";
        case E_FILE -> "File error";
        case E_EXEC -> "Exec error";
        case E_INTRPT -> "Interrupted";
      };
    }

    /** Returns the supported error for {@code code}, if present. */
    public static Optional<ErrorValue> fromCode(long code) {
      for (ErrorValue error : values()) {
        if (error.code == code) {
          return Optional.of(error);
        }
      }
      return Optional.empty();
    }

    @Override
    public Type type() {
      return Type.ERROR;
    }

    @Override
    public boolean isTruthy() {
      return false;
    }

    @Override
    public String toLiteral() {
      return name();
    }
  }

  /** An immutable heterogeneous MOO list with one-based access. */
  final class ListValue implements MooValue {
    private final ListElements elements;
    private final int referenceKinds;
    private final long valueBytes;

    /** Creates a list by taking an immutable snapshot of {@code elements}. */
    public ListValue(List<? extends MooValue> elements) {
      this.elements = ListElements.copyOf(elements);
      int references = 0;
      long bytes = 32;
      for (int index = 0; index < this.elements.size(); index++) {
        MooValue element = this.elements.get(index);
        references |= element.referenceKinds();
        bytes += element.valueBytesWithoutWaifProperties();
      }
      this.referenceKinds = references;
      this.valueBytes = bytes;
    }

    private ListValue(ListElements elements, int referenceKinds, long valueBytes) {
      this.elements = elements;
      this.referenceKinds = referenceKinds;
      this.valueBytes = valueBytes;
    }

    /** Returns the immutable element snapshot. */
    public List<MooValue> elements() {
      return elements;
    }

    /** Returns the number of elements. */
    public int size() {
      return elements.size();
    }

    /** Returns the one-based element, or empty when the index is outside the list. */
    public Optional<MooValue> get(long oneBasedIndex) {
      if (oneBasedIndex < 1 || oneBasedIndex > elements.size()) {
        return Optional.empty();
      }
      return Optional.of(elements.get((int) oneBasedIndex - 1));
    }

    /** Returns this list followed by every element of {@code other}. */
    public ListValue concatenate(ListValue other) {
      return new ListValue(elements.appendAll(other.elements), referenceKinds | other.referenceKinds,
          valueBytes + other.valueBytes - 32);
    }

    /** Returns this list with {@code value} appended. */
    public ListValue append(MooValue value) {
      return new ListValue(elements.append(value), referenceKinds | value.referenceKinds(),
          valueBytes + value.valueBytesWithoutWaifProperties());
    }

    /** Returns this list with the element at a zero-based index replaced. */
    public ListValue with(int index, MooValue value) {
      MooValue previous = elements.get(index);
      ListElements updated = elements.with(index, value);
      // Another element may still hold the kinds of reference the replaced one held.
      if (previous.referenceKinds() != 0) {
        return new ListValue(updated);
      }
      return new ListValue(updated, referenceKinds | value.referenceKinds(),
          valueBytes - previous.valueBytesWithoutWaifProperties()
              + value.valueBytesWithoutWaifProperties());
    }

    @Override
    public Type type() {
      return Type.LIST;
    }

    @Override
    public boolean isTruthy() {
      return !elements.isEmpty();
    }

    @Override
    public String toLiteral() {
      StringBuilder literal = new StringBuilder("{");
      for (int index = 0; index < elements.size(); index++) {
        if (index != 0) {
          literal.append(", ");
        }
        literal.append(elements.get(index).toLiteral());
      }
      return literal.append('}').toString();
    }

    @Override
    public boolean equals(Object other) {
      return this == other || (other instanceof ListValue list && elements.equals(list.elements));
    }

    @Override
    public int hashCode() {
      return elements.hashCode();
    }

    @Override
    public String toString() {
      return toLiteral();
    }
  }

  /** An immutable MOO map whose entry traversal follows Toast map insertion topology. */
  final class MapValue implements MooValue {
    // In key order. A map whose keys all have an order makes this from its tree when first asked;
    // threads that race here make equal immutable maps.
    private @Nullable Map<MooValue, MooValue> entries;
    private final @Nullable MapNode lookupRoot;
    private final int size;
    // Whether every key has an order, which NaN has not.
    private final boolean ordered;
    private final int referenceKinds;
    private final long valueBytes;

    /** Builds a uniquely owned map without copying it after each inserted entry. */
    public static final class Builder {
      private final Set<MooValue> scalarKeys =
          new TreeSet<>((left, right) -> ValueSemantics.STANDARD.compare(left, right, false));
      private final List<Map.Entry<MooValue, MooValue>> floatBindings = new ArrayList<>();
      private @Nullable MapNode root;
      private boolean hasNan;

      /** Inserts a key, returning false for an existing Toast-comparison-equal key. */
      public boolean add(MooValue key, MooValue value) {
        if (!remember(key)) return false;
        if (key instanceof FloatValue) floatBindings.add(Map.entry(key, value));
        root = insertLookupNode(root, key, value, false);
        return true;
      }

      /** Inserts or replaces a binding using the same tree insertion as immutable updates. */
      public void put(MooValue key, MooValue value) {
        replace(key, value);
      }

      /**
       * Inserts or replaces a binding like {@link #put}, returning the binding it replaced, so a
       * caller can size each intermediate map as Toast's OP_MAP_INSERT does.
       */
      public Optional<Map.Entry<MooValue, MooValue>> replace(MooValue key, MooValue value) {
        Map.@Nullable Entry<MooValue, MooValue> previous =remember(key) ? null : binding(key);
        if (key instanceof FloatValue) floatBindings.add(Map.entry(key, value));
        root = insertLookupNode(root, key, value, false);
        return Optional.ofNullable(previous);
      }

      private Map.@Nullable Entry<MooValue, MooValue> binding(MooValue key) {
        MapNode node = find(root, key);
        return node == null ? null : Map.entry(node.key, node.value);
      }

      private boolean remember(MooValue key) {
        requireInsertableKey(key);
        if (isNan(key)) {
          hasNan = true;
          return true;
        } else {
          return scalarKeys.add(key);
        }
      }

      /** Freezes the map and relinquishes the builder's mutable tree. */
      public MapValue build() {
        LinkedHashMap<MooValue, MooValue> entries = new LinkedHashMap<>();
        boolean emittedFloats = false;
        List<MapNode> pending = new ArrayList<>();
        MapNode current = root;
        while (current != null || !pending.isEmpty()) {
          while (current != null) {
            pending.add(current);
            current = current.left;
          }
          MapNode node = pending.removeLast();
          if (node.key instanceof FloatValue) {
            if (!emittedFloats) {
              appendFloatBindings(entries);
              emittedFloats = true;
            }
          } else {
            entries.put(node.key, node.value);
          }
          current = node.right;
        }
        MapValue result = new MapValue(entries, root, !hasNan);
        root = null;
        scalarKeys.clear();
        floatBindings.clear();
        return result;
      }

      private void appendFloatBindings(Map<MooValue, MooValue> entries) {
        Map<MooValue, MooValue> segment =
            new TreeMap<>((left, right) -> ValueSemantics.STANDARD.compare(left, right, false));
        // NaN compares greater in both directions: every insertion starts before the
        // latest NaN, while finite keys within each intervening segment are sorted.
        for (Map.Entry<MooValue, MooValue> binding : floatBindings.reversed()) {
          FloatValue key = (FloatValue) binding.getKey();
          if (Double.isNaN(key.value())) {
            entries.putAll(segment);
            segment.clear();
            entries.put(key, binding.getValue());
          } else if (scalarKeys.remove(key)) {
            segment.put(key, binding.getValue());
          }
        }
        entries.putAll(segment);
      }

    }

    /**
     * Creates a map by inserting each of {@code entries}, which are then kept in key order. NaN
     * keys have no order, so a map with one keeps the order given.
     */
    public MapValue(Map<? extends MooValue, ? extends MooValue> entries) {
      LinkedHashMap<MooValue, MooValue> owned = new LinkedHashMap<>();
      MapNode root = null;
      boolean ordered = true;
      for (Map.Entry<? extends MooValue, ? extends MooValue> entry : entries.entrySet()) {
        requireInsertableKey(entry.getKey());
        ordered &= !isNan(entry.getKey());
        root = insertLookupNode(root, entry.getKey(), entry.getValue(), false);
      }
      if (ordered) {
        for (Map.Entry<MooValue, MooValue> entry : orderedEntries(root)) {
          owned.put(entry.getKey(), entry.getValue());
        }
      } else {
        owned.putAll(entries);
      }
      this(owned, root, ordered);
    }

    private MapValue(
        Map<MooValue, MooValue> entries, @Nullable MapNode lookupRoot, boolean ordered) {
      this.entries = Collections.unmodifiableMap(entries);
      this.lookupRoot = lookupRoot;
      this.size = entries.size();
      this.ordered = ordered;
      Size measured = measure(entries);
      this.referenceKinds = measured.referenceKinds();
      this.valueBytes = measured.bytes();
    }

    /** A map of ordered keys whose size and contents are already measured. */
    private MapValue(MapNode lookupRoot, int size, int referenceKinds, long valueBytes) {
      this.lookupRoot = lookupRoot;
      this.size = size;
      this.ordered = true;
      this.referenceKinds = referenceKinds;
      this.valueBytes = valueBytes;
    }

    private static boolean isNan(MooValue key) {
      return key instanceof FloatValue floating && Double.isNaN(floating.value());
    }

    private record Size(int referenceKinds, long bytes) {}

    /** value_bytes() of an empty map. */
    public static final long EMPTY_MAP_BYTES = 32;
    /** value_bytes() each map entry adds beyond its key's and value's own bytes. */
    public static final long MAP_ENTRY_OVERHEAD_BYTES = 24;

    private static Size measure(Map<MooValue, MooValue> entries) {
      int references = 0;
      long bytes = EMPTY_MAP_BYTES;
      for (Map.Entry<MooValue, MooValue> entry : entries.entrySet()) {
        MooValue key = entry.getKey();
        MooValue value = entry.getValue();
        references |= key.referenceKinds() | value.referenceKinds();
        bytes += MAP_ENTRY_OVERHEAD_BYTES
            + key.valueBytesWithoutWaifProperties() + value.valueBytesWithoutWaifProperties();
      }
      return new Size(references, bytes);
    }

    /** Returns the immutable entry snapshot in key order. */
    public Map<MooValue, MooValue> entries() {
      Map<MooValue, MooValue> made = entries;
      if (made == null) {
        LinkedHashMap<MooValue, MooValue> inOrder = new LinkedHashMap<>();
        for (Map.Entry<MooValue, MooValue> entry : orderedEntries(lookupRoot)) {
          inOrder.put(entry.getKey(), entry.getValue());
        }
        made = Collections.unmodifiableMap(inOrder);
        entries = made;
      }
      return made;
    }

    /** Returns the existing lookup tree's in-order entry traversal, as Toast mapforeach does. */
    public List<Map.Entry<MooValue, MooValue>> orderedEntries() {
      return List.copyOf(orderedEntries(lookupRoot));
    }

    private static List<Map.Entry<MooValue, MooValue>> orderedEntries(@Nullable MapNode root) {
      List<Map.Entry<MooValue, MooValue>> ordered = new ArrayList<>();
      List<MapNode> pending = new ArrayList<>();
      MapNode current = root;
      while (current != null || !pending.isEmpty()) {
        while (current != null) {
          pending.add(current);
          current = current.left;
        }
        MapNode node = pending.removeLast();
        ordered.add(Map.entry(node.key, node.value));
        current = node.right;
      }
      return ordered;
    }

    /** Returns the number of entries. */
    public int size() {
      return size;
    }

    /** Returns the value for an equal scalar key, if present. */
    public Optional<MooValue> get(MooValue key) {
      return get(key, false);
    }

    /** Returns the value for an equal scalar key using the requested string-case rule. */
    public Optional<MooValue> get(MooValue key, boolean caseMatters) {
      requireScalarKey(key);
      if (key instanceof AnonymousObjectValue || key instanceof WaifValue) {
        for (Map.Entry<MooValue, MooValue> entry : entries().entrySet()) {
          if (ValueSemantics.STANDARD.equal(entry.getKey(), key, false)) {
            return Optional.of(entry.getValue());
          }
        }
        return Optional.empty();
      }
      MapNode current = lookupRoot;
      while (current != null) {
        int comparison = ValueSemantics.STANDARD.compare(current.key, key, caseMatters);
        if (comparison == 0) {
          return Optional.of(current.value);
        }
        if (caseMatters) {
          comparison = ValueSemantics.STANDARD.compare(current.key, key, false);
        }
        current = comparison < 0 ? current.right : current.left;
      }
      return Optional.empty();
    }

    /** Returns an immutable map with {@code key} bound to {@code value}. */
    public MapValue with(MooValue key, MooValue value) {
      requireInsertableKey(key);
      if (ordered && !isNan(key)) {
        return withOrderedKey(key, value);
      }
      LinkedHashMap<MooValue, MooValue> replacement = new LinkedHashMap<>();
      boolean inserted = false;
      for (Map.Entry<MooValue, MooValue> entry : entries().entrySet()) {
        int comparison = ValueSemantics.STANDARD.compare(entry.getKey(), key, false);
        if (!inserted && comparison >= 0) {
          replacement.put(key, value);
          inserted = true;
        }
        if (comparison != 0) {
          replacement.put(entry.getKey(), entry.getValue());
        }
      }
      if (!inserted) {
        replacement.put(key, value);
      }
      return new MapValue(replacement, insertLookupNode(lookupRoot, key, value, true), false);
    }

    private MapValue withOrderedKey(MooValue key, MooValue value) {
      MapNode previous = find(lookupRoot, key);
      MapNode root = insertLookupNode(lookupRoot, key, value, true);
      // Another entry may still hold the kinds of reference the replaced one held.
      if (previous != null
          && (previous.key.referenceKinds() | previous.value.referenceKinds()) != 0) {
        LinkedHashMap<MooValue, MooValue> replacement = new LinkedHashMap<>();
        for (Map.Entry<MooValue, MooValue> entry : orderedEntries(root)) {
          replacement.put(entry.getKey(), entry.getValue());
        }
        return new MapValue(replacement, root, true);
      }
      long bytes = valueBytes + key.valueBytesWithoutWaifProperties()
          + value.valueBytesWithoutWaifProperties();
      if (previous == null) {
        bytes += MAP_ENTRY_OVERHEAD_BYTES;
      } else {
        bytes -= previous.key.valueBytesWithoutWaifProperties()
            + previous.value.valueBytesWithoutWaifProperties();
      }
      return new MapValue(root, previous == null ? size + 1 : size,
          referenceKinds | key.referenceKinds() | value.referenceKinds(), bytes);
    }

    private static @Nullable MapNode find(@Nullable MapNode root, MooValue key) {
      MapNode current = root;
      while (current != null) {
        int comparison = ValueSemantics.STANDARD.compare(current.key, key, false);
        if (comparison == 0) return current;
        current = comparison < 0 ? current.right : current.left;
      }
      return null;
    }

    @Override
    public Type type() {
      return Type.MAP;
    }

    @Override
    public boolean isTruthy() {
      return size != 0;
    }

    @Override
    public String toLiteral() {
      StringBuilder literal = new StringBuilder("[");
      int index = 0;
      for (Map.Entry<MooValue, MooValue> entry : entries().entrySet()) {
        if (index++ != 0) {
          literal.append(", ");
        }
        literal
            .append(entry.getKey().toLiteral())
            .append(" -> ")
            .append(entry.getValue().toLiteral());
      }
      return literal.append(']').toString();
    }

    @Override
    public boolean equals(Object other) {
      return this == other || (other instanceof MapValue map && entries().equals(map.entries()));
    }

    @Override
    public int hashCode() {
      return entries().hashCode();
    }

    @Override
    public String toString() {
      return toLiteral();
    }

    private static void requireScalarKey(MooValue key) {
      if (key instanceof ListValue || key instanceof MapValue) {
        throw new IllegalArgumentException("MOO map keys must be scalar");
      }
    }

    /** Toast map.cc mapinsert panics for a none key; it is refused here like a collection. */
    private static void requireInsertableKey(MooValue key) {
      requireScalarKey(key);
      if (key == NoneValue.NONE) {
        throw new IllegalArgumentException("MOO map keys must have a value");
      }
    }

    /**
     * Toast's map.cc mapinsert. When another map shares the tree, the nodes the insertion changes
     * are copied first, which are only those beside its path, and the rest stay shared.
     */
    private static MapNode insertLookupNode(
        @Nullable MapNode root, MooValue key, MooValue value, boolean shared) {
      if (root == null) {
        MapNode inserted = new MapNode(key, value);
        inserted.red = false;
        return inserted;
      }

      MapNode head = new MapNode(key, value);
      @Nullable MapNode grandparent = null;
      @Nullable MapNode parent = null;
      @Nullable MapNode iterator = shared ? new MapNode(root) : root;
      MapNode greatGrandparent = head;
      head.right = iterator;
      int direction = 0;
      int lastDirection = 0;

      while (true) {
        boolean inserted = iterator == null;
        if (iterator == null) {
          iterator = new MapNode(key, value);
          Objects.requireNonNull(parent).setLink(direction, iterator);
        } else if (isRed(iterator.left) && isRed(iterator.right)) {
          iterator.red = true;
          if (shared) {
            iterator.left = new MapNode(Objects.requireNonNull(iterator.left));
            iterator.right = new MapNode(Objects.requireNonNull(iterator.right));
          }
          Objects.requireNonNull(iterator.left).red = false;
          Objects.requireNonNull(iterator.right).red = false;
        }

        if (isRed(iterator) && isRed(parent)) {
          int grandparentDirection = greatGrandparent.right == grandparent ? 1 : 0;
          MapNode nonNullParent = Objects.requireNonNull(parent);
          MapNode nonNullGrandparent = Objects.requireNonNull(grandparent);
          if (iterator == nonNullParent.link(lastDirection)) {
            greatGrandparent.setLink(
                grandparentDirection, rotateSingle(nonNullGrandparent, 1 - lastDirection));
          } else {
            greatGrandparent.setLink(
                grandparentDirection, rotateDouble(nonNullGrandparent, 1 - lastDirection));
          }
        }

        if (inserted) break;
        int comparison = ValueSemantics.STANDARD.compare(iterator.key, key, false);
        if (comparison == 0) {
          iterator.key = key;
          iterator.value = value;
          break;
        }

        lastDirection = direction;
        direction = comparison < 0 ? 1 : 0;
        if (grandparent != null) {
          greatGrandparent = grandparent;
        }
        grandparent = parent;
        parent = iterator;
        iterator = iterator.link(direction);
        if (shared && iterator != null) {
          iterator = new MapNode(iterator);
          parent.setLink(direction, iterator);
        }
      }

      root = head.right;
      root.red = false;
      return root;
    }

    private static boolean isRed(@Nullable MapNode node) {
      return node != null && node.red;
    }

    private static MapNode rotateSingle(MapNode root, int direction) {
      MapNode saved = Objects.requireNonNull(root.link(1 - direction));
      root.setLink(1 - direction, saved.link(direction));
      saved.setLink(direction, root);
      root.red = true;
      saved.red = false;
      return saved;
    }

    private static MapNode rotateDouble(MapNode root, int direction) {
      root.setLink(
          1 - direction,
          rotateSingle(Objects.requireNonNull(root.link(1 - direction)), 1 - direction));
      return rotateSingle(root, direction);
    }

    private static final class MapNode {
      private MooValue key;
      private MooValue value;
      private boolean red = true;
      private @Nullable MapNode left;
      private @Nullable MapNode right;

      private MapNode(MooValue key, MooValue value) {
        this.key = key;
        this.value = value;
      }

      private MapNode(MapNode original) {
        key = original.key;
        value = original.value;
        red = original.red;
        left = original.left;
        right = original.right;
      }

      private @Nullable MapNode link(int direction) {
        return direction == 0 ? left : right;
      }

      private void setLink(int direction, @Nullable MapNode node) {
        if (direction == 0) {
          left = node;
        } else {
          right = node;
        }
      }
    }

  }
}
