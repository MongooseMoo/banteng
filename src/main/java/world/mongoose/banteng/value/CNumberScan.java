package world.mongoose.banteng.value;

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * The C library number scanners Toast's conversions call (numbers.cc parse_number, parse_object,
 * parse_float): glibc strtoimax(base 10) and strtod in the C locale. Each returns the value and
 * the index just past the text it consumed; an end equal to the start means nothing was read.
 */
public final class CNumberScan {
  /** The least decimal that rounds to a normal double: 2^-1022 less half the spacing below it. */
  private static final BigDecimal LEAST_NORMAL =
      new BigDecimal(Double.MIN_NORMAL).subtract(new BigDecimal(Double.MIN_VALUE).divide(new BigDecimal(4)));

  private CNumberScan() {}

  /** A scanned integer and the index after it. */
  public record IntegerScan(long value, int end) {}

  /** A scanned double and the index after it. */
  public record DoubleScan(double value, int end) {}

  /** C isspace in the C locale. */
  public static boolean isSpace(char character) {
    return character == ' ' || (character >= '\t' && character <= '\r');
  }

  /** strtoimax(text + start, &end, 10): saturates at the long range on overflow. */
  public static IntegerScan strtoimax(String text, int start) {
    int index = start;
    while (index < text.length() && isSpace(text.charAt(index))) {
      index++;
    }
    int numberStart = index;
    if (index < text.length() && (text.charAt(index) == '+' || text.charAt(index) == '-')) {
      index++;
    }
    int digitStart = index;
    while (index < text.length() && isDigit(text.charAt(index))) {
      index++;
    }
    if (index == digitStart) {
      return new IntegerScan(0, start);
    }
    BigInteger parsed = new BigInteger(text.substring(numberStart, index));
    long value = parsed.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0
        ? Long.MAX_VALUE
        : parsed.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) < 0
            ? Long.MIN_VALUE
            : parsed.longValue();
    return new IntegerScan(value, index);
  }

  /**
   * strtod(text + start, &end): leading whitespace, a sign, then "inf"/"infinity", "nan" with an
   * optional "(chars)", a hexadecimal float, or a decimal float, all letters case-insensitive.
   */
  public static DoubleScan strtod(String text, int start) {
    int index = start;
    while (index < text.length() && isSpace(text.charAt(index))) {
      index++;
    }
    boolean negative = false;
    if (index < text.length() && (text.charAt(index) == '+' || text.charAt(index) == '-')) {
      negative = text.charAt(index) == '-';
      index++;
    }
    DoubleScan magnitude = unsignedDouble(text, index);
    if (magnitude.end() == index) {
      return new DoubleScan(0.0, start);
    }
    return new DoubleScan(negative ? -magnitude.value() : magnitude.value(), magnitude.end());
  }

  /**
   * The conversion Toast's {@code (Num) double} cast compiles to on x86-64 (cvttsd2si): NaN and
   * values outside the long range give Long.MIN_VALUE, others truncate toward zero.
   */
  public static long truncateToLong(double value) {
    if (Double.isNaN(value) || value >= 0x1p63 || value < -0x1p63) {
      return Long.MIN_VALUE;
    }
    return (long) value;
  }

  /** The same for an {@code (int) double} cast (cvttsd2si with a 32-bit result). */
  public static int truncateToInt(double value) {
    return value > -0x1p31 - 1 && value < 0x1p31 ? (int) value : Integer.MIN_VALUE;
  }

  /**
   * Whether glibc's strtod sets ERANGE for a whole decimal number it read as {@code value}: when it
   * overflows, or when it is inexact and, rounded to 53 bits, still below the normal range.
   */
  public static boolean isRangeError(String decimal, double value) {
    double magnitude = Math.abs(value);
    if (magnitude > Double.MIN_NORMAL) {
      return Double.isInfinite(magnitude);
    }
    if (magnitude == 0.0) {
      for (int index = 0; index < decimal.length(); index++) {
        char character = decimal.charAt(index);
        if (character == 'e' || character == 'E') {
          return false;
        }
        if (character >= '1' && character <= '9') {
          return true;
        }
      }
      return false;
    }
    BigDecimal exact = new BigDecimal(decimal).abs();
    return exact.compareTo(new BigDecimal(magnitude)) != 0 && exact.compareTo(LEAST_NORMAL) < 0;
  }

  private static DoubleScan unsignedDouble(String text, int start) {
    if (startsWithIgnoringCase(text, start, "infinity")) {
      return new DoubleScan(Double.POSITIVE_INFINITY, start + 8);
    }
    if (startsWithIgnoringCase(text, start, "inf")) {
      return new DoubleScan(Double.POSITIVE_INFINITY, start + 3);
    }
    if (startsWithIgnoringCase(text, start, "nan")) {
      int end = start + 3;
      if (end < text.length() && text.charAt(end) == '(') {
        int close = end + 1;
        while (close < text.length() && isNanChar(text.charAt(close))) {
          close++;
        }
        if (close < text.length() && text.charAt(close) == ')') {
          end = close + 1;
        }
      }
      return new DoubleScan(Double.NaN, end);
    }
    if (start + 1 < text.length() && text.charAt(start) == '0'
        && (text.charAt(start + 1) == 'x' || text.charAt(start + 1) == 'X')) {
      DoubleScan hex = hexDouble(text, start + 2);
      if (hex.end() != start + 2) {
        return hex;
      }
      // "0x" with no hex digit after it: strtod reads the "0" alone.
      return new DoubleScan(0.0, start + 1);
    }
    return decimalDouble(text, start);
  }

  private static DoubleScan decimalDouble(String text, int start) {
    int index = start;
    int digits = 0;
    while (index < text.length() && isDigit(text.charAt(index))) {
      index++;
      digits++;
    }
    if (index < text.length() && text.charAt(index) == '.') {
      index++;
      while (index < text.length() && isDigit(text.charAt(index))) {
        index++;
        digits++;
      }
    }
    if (digits == 0) {
      return new DoubleScan(0.0, start);
    }
    index = exponentEnd(text, index, 'e', 'E');
    return new DoubleScan(Double.parseDouble(text.substring(start, index)), index);
  }

  private static DoubleScan hexDouble(String text, int start) {
    int index = start;
    int digits = 0;
    while (index < text.length() && isHexDigit(text.charAt(index))) {
      index++;
      digits++;
    }
    if (index < text.length() && text.charAt(index) == '.') {
      index++;
      while (index < text.length() && isHexDigit(text.charAt(index))) {
        index++;
        digits++;
      }
    }
    if (digits == 0) {
      return new DoubleScan(0.0, start);
    }
    int mantissaEnd = index;
    index = exponentEnd(text, index, 'p', 'P');
    String exponent = index == mantissaEnd ? "p0" : "p" + text.substring(mantissaEnd + 1, index);
    return new DoubleScan(
        Double.parseDouble("0x" + text.substring(start, mantissaEnd) + exponent), index);
  }

  /** An exponent marker is consumed only when at least one digit follows its optional sign. */
  private static int exponentEnd(String text, int index, char lower, char upper) {
    if (index >= text.length() || (text.charAt(index) != lower && text.charAt(index) != upper)) {
      return index;
    }
    int cursor = index + 1;
    if (cursor < text.length() && (text.charAt(cursor) == '+' || text.charAt(cursor) == '-')) {
      cursor++;
    }
    int digitStart = cursor;
    while (cursor < text.length() && isDigit(text.charAt(cursor))) {
      cursor++;
    }
    return cursor == digitStart ? index : cursor;
  }

  private static boolean startsWithIgnoringCase(String text, int start, String word) {
    return text.regionMatches(true, start, word, 0, word.length());
  }

  private static boolean isNanChar(char character) {
    return isDigit(character) || character == '_'
        || (character >= 'a' && character <= 'z') || (character >= 'A' && character <= 'Z');
  }

  private static boolean isDigit(char character) {
    return character >= '0' && character <= '9';
  }

  private static boolean isHexDigit(char character) {
    return isDigit(character)
        || (character >= 'a' && character <= 'f') || (character >= 'A' && character <= 'F');
  }
}
