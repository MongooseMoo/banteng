package world.mongoose.banteng.value;

import java.util.concurrent.atomic.AtomicLong;
import world.mongoose.banteng.value.MooValue.BooleanValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.FloatValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;

/** Immutable runtime configuration for value operations. */
public record ValueSemantics(boolean promoteNumbers) {
  /** Stock Toast-compatible value behavior. */
  public static final ValueSemantics STANDARD = new ValueSemantics(false);
  private static final AtomicLong NEXT_IDENTITY_KEY_ORDER = new AtomicLong();

  // Java references, unlike Toast's native pointers, have no stable total order of their own.
  static long nextIdentityKeyOrder() {
    return NEXT_IDENTITY_KEY_ORDER.getAndIncrement();
  }

  /** Toast equality(), including recursive collections and the configured numeric extension. */
  // Toast listequal (list.cc:359) and mapequal (map.cc:766) test collection identity first.
  @SuppressWarnings("ReferenceEquality")
  public boolean equal(MooValue left, MooValue right, boolean caseMatters) {
    // The commonest kinds first: the test below asks each value for its type.
    if (left instanceof IntegerValue a && right instanceof IntegerValue b) {
      return a.value() == b.value();
    }
    if (left instanceof ObjectValue a && right instanceof ObjectValue b) {
      return a.value() == b.value();
    }
    if (left instanceof StringValue a && right instanceof StringValue b) {
      return a.length() == b.length() && compareStrings(a, b, caseMatters) == 0;
    }
    if (left.type() != right.type()) {
      if (left instanceof BooleanValue bool && right instanceof IntegerValue integer) {
        return integer.value() == (bool.value() ? 1 : 0);
      }
      if (right instanceof BooleanValue bool && left instanceof IntegerValue integer) {
        return integer.value() == (bool.value() ? 1 : 0);
      }
      return promoteNumbers && mixedNumbers(left, right) && number(left) == number(right);
    }
    return switch (left) {
      case IntegerValue integer -> integer.value() == ((IntegerValue) right).value();
      case ObjectValue object -> object.value() == ((ObjectValue) right).value();
      case ErrorValue error -> error == right;
      case BooleanValue bool -> bool == right;
      case FloatValue floating -> floating.value() == ((FloatValue) right).value();
      case StringValue string -> string.length() == ((StringValue) right).length()
          && compareStrings(string, (StringValue) right, caseMatters) == 0;
      case ListValue list -> {
        if (list == right) yield true;
        ListValue other = (ListValue) right;
        boolean same = list.size() == other.size();
        for (int index = 0; same && index < list.size(); index++) {
          same = equal(list.elements().get(index), other.elements().get(index), caseMatters);
        }
        yield same;
      }
      case MapValue map -> {
        if (map == right) yield true;
        MapValue other = (MapValue) right;
        var leftEntries = map.orderedEntries().iterator();
        var rightEntries = other.orderedEntries().iterator();
        boolean same = true;
        while (same && leftEntries.hasNext() && rightEntries.hasNext()) {
          var leftEntry = leftEntries.next();
          var rightEntry = rightEntries.next();
          same = equal(leftEntry.getKey(), rightEntry.getKey(), caseMatters)
              && equal(leftEntry.getValue(), rightEntry.getValue(), caseMatters);
        }
        yield same && !leftEntries.hasNext() && !rightEntries.hasNext();
      }
      case MooValue.AnonymousObjectValue anonymous -> anonymous == right;
      case MooValue.WaifValue waif -> waif == right;
      case MooValue.NoneValue _ -> true;
    };
  }

  /** Toast comparison with a stable runtime order for identity values. */
  public int compare(MooValue left, MooValue right, boolean caseMatters) {
    if (promoteNumbers && mixedNumbers(left, right)) {
      return compareNumbers(number(left), number(right));
    }
    if (left.type() != right.type()) {
      return left.type().runtimeCode() - right.type().runtimeCode();
    }
    return switch (left) {
      case IntegerValue integer -> Long.compare(integer.value(), ((IntegerValue) right).value());
      case ObjectValue object -> Long.compare(object.value(), ((ObjectValue) right).value());
      case ErrorValue error -> error.code() - ((ErrorValue) right).code();
      case StringValue string -> compareStrings(string, (StringValue) right, caseMatters);
      case FloatValue floating -> compareNumbers(floating.value(), ((FloatValue) right).value());
      case BooleanValue bool -> Boolean.compare(bool.value(), ((BooleanValue) right).value());
      case MooValue.AnonymousObjectValue anonymous ->
          Long.compareUnsigned(anonymous.keyOrder(), ((MooValue.AnonymousObjectValue) right).keyOrder());
      case MooValue.WaifValue waif ->
          Long.compareUnsigned(waif.keyOrder(), ((MooValue.WaifValue) right).keyOrder());
      // Toast utils.cc compare() panics here; two empty markers are the same value.
      case MooValue.NoneValue _ -> 0;
      case ListValue ignored -> throw new IllegalArgumentException("list comparison");
      case MapValue ignored -> throw new IllegalArgumentException("map comparison");
    };
  }

  /** Returns the one-based position of a matching list element or map value. */
  public int memberIndex(MooValue requested, MooValue collection, boolean caseMatters) {
    int index = 0;
    // Only numbers and booleans equal values of another type, so these two need no general test.
    if (collection instanceof ListValue list && requested instanceof ObjectValue object) {
      for (MooValue element : list.elements()) {
        index++;
        if (element instanceof ObjectValue other && other.value() == object.value()) return index;
      }
    } else if (collection instanceof ListValue list && requested instanceof StringValue string) {
      for (MooValue element : list.elements()) {
        index++;
        if (element instanceof StringValue other && other.length() == string.length()
            && compareStrings(string, other, caseMatters) == 0) {
          return index;
        }
      }
    } else if (collection instanceof ListValue list) {
      for (MooValue element : list.elements()) {
        index++;
        if (equal(requested, element, caseMatters)) return index;
      }
    } else if (collection instanceof MapValue map) {
      for (var entry : map.orderedEntries()) {
        index++;
        if (equal(requested, entry.getValue(), caseMatters)) return index;
      }
    }
    return 0;
  }

  private static int compareNumbers(double left, double right) {
    return left == right ? 0 : (left - right < 0.0 ? -1 : 1);
  }

  private static boolean mixedNumbers(MooValue left, MooValue right) {
    return (left instanceof IntegerValue && right instanceof FloatValue)
        || (left instanceof FloatValue && right instanceof IntegerValue);
  }

  private static double number(MooValue value) {
    return value instanceof IntegerValue integer ? integer.value() : ((FloatValue) value).value();
  }

  private static int compareStrings(StringValue left, StringValue right, boolean caseMatters) {
    for (int index = 0; ; index++) {
      int lhs = index < left.length() ? left.unsignedByteAt(index) : 0;
      int rhs = index < right.length() ? right.unsignedByteAt(index) : 0;
      if (!caseMatters) {
        lhs = foldAscii(lhs);
        rhs = foldAscii(rhs);
      }
      if (lhs != rhs || lhs == 0) return lhs - rhs;
    }
  }

  public static int foldAscii(int value) {
    return value >= 'A' && value <= 'Z' ? value + ('a' - 'A') : value;
  }

  public static boolean matchesAt(
      byte[] source, int position, byte[] what, boolean caseMatters) {
    if (position < 0 || position + what.length > source.length) {
      return false;
    }
    for (int index = 0; index < what.length; index++) {
      int sourceByte = Byte.toUnsignedInt(source[position + index]);
      int whatByte = Byte.toUnsignedInt(what[index]);
      if (!caseMatters) {
        sourceByte = foldAscii(sourceByte);
        whatByte = foldAscii(whatByte);
      }
      if (sourceByte != whatByte) {
        return false;
      }
    }
    return true;
  }
}
