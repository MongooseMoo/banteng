package world.mongoose.banteng.persistence;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.value.MooValue.StringValue;

/** Shared line-oriented primitives for LambdaMOO database readers. */
final class DbScanner implements Closeable {
  /** What C strtod and strtoll take from the front of a line. */
  private static final Pattern FLOAT_PREFIX =
      Pattern.compile("\\s*([+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?)");
  private static final Pattern INTEGER_PREFIX = Pattern.compile("\\s*([+-]?\\d+)");

  private final InputStream input;
  /** Hears of numbers and values that cannot be read whole; without it they end the reading. */
  private final @Nullable Consumer<String> log;
  private final byte[] buffer = new byte[64 * 1024];
  private int position;
  private int limit;
  private boolean skipLineFeed;
  /** Where in the file the buffer's first byte is. */
  private long bufferStart;

  /** Reads strictly: a damaged number or an unknown type is an error. */
  DbScanner(InputStream input) {
    this(input, null);
  }

  /** Reads damaged values as Toast db_io.cc does, telling {@code log} of each. */
  DbScanner(InputStream input, @Nullable Consumer<String> log) {
    this.input = input;
    this.log = log;
  }

  /** Reports a value whose type is not known; Toast dbio_read_var then reads it as 0. */
  void unknownType(int tag) throws IOException {
    if (log == null) throw malformed("unsupported value tag " + tag);
    log.accept("DBIO_READ_VAR: Unknown type (" + tag + ") at DB file pos. "
        + (bufferStart + position));
  }

  @Override
  public void close() throws IOException {
    input.close();
  }

  @Nullable String readLine() throws IOException {
    if (!startLine()) return null;
    int end = lineEnd();
    if (end < limit) {
      String text = text(position, end);
      consumeEnd(end);
      return text;
    }
    StringBuilder text = new StringBuilder(limit - position);
    while (true) {
      text.append(text(position, end));
      if (end < limit) {
        consumeEnd(end);
        return text.toString();
      }
      if (!fill()) return text.toString();
      end = lineEnd();
    }
  }

  private boolean startLine() throws IOException {
    if (position >= limit && !fill()) return false;
    if (skipLineFeed) {
      skipLineFeed = false;
      if (buffer[position] == '\n') {
        position++;
        if (position == limit && !fill()) return false;
      }
    }
    return true;
  }

  private int lineEnd() {
    int end = position;
    while (end < limit && buffer[end] != '\r' && buffer[end] != '\n') end++;
    return end;
  }

  private void consumeEnd(int end) {
    skipLineFeed = buffer[end] == '\r';
    position = end + 1;
  }

  private boolean fill() throws IOException {
    bufferStart += limit;
    position = 0;
    limit = Math.max(0, input.read(buffer));
    return limit > 0;
  }

  private String text(int from, int to) {
    return new String(buffer, from, to - from, StringValue.charset());
  }

  private long readDecimal(String field, boolean integer) throws IOException {
    if (!startLine()) throw malformed("unexpected end of file while reading " + field);
    int end = position;
    boolean negative = buffer[end] == '-';
    if (negative || buffer[end] == '+') end++;
    int start = end;
    long magnitude = 0;
    // Longer numbers use the JDK parser, including the signed 64-bit limits.
    while (end < limit && end - start < 18) {
      int digit = buffer[end] - '0';
      if (digit < 0 || digit > 9) break;
      magnitude = magnitude * 10 + digit;
      end++;
    }
    long value = negative ? -magnitude : magnitude;
    if (end > start && end < limit && (buffer[end] == '\r' || buffer[end] == '\n')
        && (!integer || (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE))) {
      consumeEnd(end);
      return value;
    }
    String line = requiredLine(this, field);
    if (log == null) return integer ? parseInt(line, field) : parseLong(line, field);
    return leadingInteger(line, log);
  }

  /** The number C strtoll finds at the front of a line, as Toast db_io.cc dbio_read_num. */
  private long leadingInteger(String line, Consumer<String> warnings) {
    Matcher number = INTEGER_PREFIX.matcher(line);
    boolean found = number.lookingAt();
    if (!found || number.start(1) > 0 || number.end() < line.length()) {
      badNumber("DBIO_READ_NUM", line, warnings);
    }
    if (!found) return 0;
    String digits = number.group(1);
    try {
      return Long.parseLong(digits);
    } catch (NumberFormatException tooLong) {
      return digits.startsWith("-") ? Long.MIN_VALUE : Long.MAX_VALUE;
    }
  }

  private void badNumber(String reader, String line, Consumer<String> warnings) {
    warnings.accept(reader + ": Bad number: \"" + line + "\n\" at file pos. "
        + (bufferStart + position));
  }

  StringValue readStringValue() throws IOException {
    if (!startLine()) throw malformed("unexpected end of file while reading string value");
    int end = lineEnd();
    if (end == limit) return StringValue.of(requiredLine(this, "string value"));
    StringValue value = StringValue.of(buffer, position, end);
    consumeEnd(end);
    return value;
  }

  static int readCount(DbScanner input, String field) throws IOException {
    return count(readInt(input, field), field);
  }

  static int parseCount(String text, String field) throws IOException {
    return count(parseInt(text, field), field);
  }

  private static int count(int value, String field) throws IOException {
    if (value < 0) {
      throw malformed(field + " must not be negative");
    }
    return value;
  }

  static int readInt(DbScanner input, String field) throws IOException {
    return (int) input.readDecimal(field, true);
  }

  static int parseInt(String text, String field) throws IOException {
    try {
      return Integer.parseInt(text);
    } catch (NumberFormatException error) {
      throw malformed("invalid " + field + ": " + text, error);
    }
  }

  static long readLong(DbScanner input, String field) throws IOException {
    return input.readDecimal(field, false);
  }

  static long parseLong(String text, String field) throws IOException {
    try {
      return Long.parseLong(text);
    } catch (NumberFormatException error) {
      throw malformed("invalid " + field + ": " + text, error);
    }
  }

  static double readDouble(DbScanner input, String field) throws IOException {
    String text = requiredLine(input, field);
    Matcher number = FLOAT_PREFIX.matcher(text);
    boolean found = number.lookingAt();
    if (!found || number.start(1) > 0 || number.end() < text.length()) {
      if (input.log == null) throw malformed("invalid " + field + ": " + text);
      input.badNumber("DBIO_READ_FLOAT", text, input.log);
    }
    return found ? Double.parseDouble(number.group(1)) : 0.0;
  }

  static void requireExact(DbScanner input, String expected, String field) throws IOException {
    String actual = requiredLine(input, field);
    if (!actual.equals(expected)) {
      throw malformed("invalid " + field + ": " + actual);
    }
  }

  static String requiredLine(DbScanner input, String field) throws IOException {
    String line = input.readLine();
    if (line == null) {
      throw malformed("unexpected end of file while reading " + field);
    }
    return line;
  }

  /** Reads a property-name line, which ends only at '\n', so a stored '\r' stays in the name. */
  static String readPropertyName(DbScanner input) throws IOException {
    if (!input.startLine()) throw malformed("unexpected end of file while reading property name");
    StringBuilder name = new StringBuilder();
    while (true) {
      int end = input.position;
      while (end < input.limit && input.buffer[end] != '\n') end++;
      name.append(input.text(input.position, end));
      if (end < input.limit) {
        input.position = end + 1;
        // Toast db_file.cc reads the database with string interning on (str_intern, db_io.cc:146):
        // equal names, and the literals of programs compiled at load, share one string, which WAIF
        // propdefs compare by identity.
        return name.toString().intern();
      }
      if (!input.fill()) throw malformed("unexpected end of file while reading property name");
    }
  }

  static IOException malformed(String message) {
    return new IOException(message);
  }

  static IOException malformed(String message, Throwable cause) {
    return new IOException(message, cause);
  }
}
