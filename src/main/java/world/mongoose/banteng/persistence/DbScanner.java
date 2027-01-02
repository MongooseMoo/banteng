package world.mongoose.banteng.persistence;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.value.CNumberScan;
import world.mongoose.banteng.value.MooValue.StringValue;

/**
 * Shared line-oriented primitives for LambdaMOO database readers. As in Toast's db_io.cc only '\n'
 * ends a line, so text keeps its carriage returns.
 */
final class DbScanner implements Closeable {
  /** What C strtoll takes from the front of a line. */
  private static final Pattern INTEGER_PREFIX = Pattern.compile("\\s*([+-]?\\d+)");

  private final InputStream input;
  /** Hears of numbers and values that cannot be read whole; without it they end the reading. */
  private final @Nullable Consumer<String> log;
  private final byte[] buffer = new byte[64 * 1024];
  private int position;
  private int limit;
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

  /** Reads a file from a byte of it on. */
  static DbScanner at(Path file, long start, @Nullable Consumer<String> log)
      throws IOException {
    FileChannel channel = FileChannel.open(file);
    try {
      channel.position(start);
    } catch (IOException | RuntimeException failure) {
      channel.close();
      throw failure;
    }
    DbScanner scanner = new DbScanner(Channels.newInputStream(channel), log);
    scanner.bufferStart = start;
    return scanner;
  }

  /** Where in the file the next line starts. */
  long lineStart() throws IOException {
    startLine();
    return bufferStart + position;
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
      position = end + 1;
      return text;
    }
    StringBuilder text = new StringBuilder(limit - position);
    while (true) {
      text.append(text(position, end));
      if (end < limit) {
        position = end + 1;
        return text.toString();
      }
      if (!fill()) return text.toString();
      end = lineEnd();
    }
  }

  private boolean startLine() throws IOException {
    return position < limit || fill();
  }

  private int lineEnd() {
    int end = position;
    while (end < limit && buffer[end] != '\n') end++;
    return end;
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
    if (end > start && end < limit && buffer[end] == '\n'
        && (!integer || (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE))) {
      position = end + 1;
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
    position = end + 1;
    return value;
  }

  static int readCount(DbScanner input, String field) throws IOException {
    return count(readInt(input, field), field);
  }

  /** How many elements to make room for at first: a count is only what the file says. */
  static int capacity(int count) {
    return Math.min(count, 1 << 16);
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
    CNumberScan.DoubleScan number = CNumberScan.strtod(text, 0);
    if (number.end() == 0 || CNumberScan.isSpace(text.charAt(0)) || number.end() < text.length()) {
      if (input.log == null) throw malformed("invalid " + field + ": " + text);
      input.badNumber("DBIO_READ_FLOAT", text, input.log);
    }
    return number.value();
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

  /** Reads a property's name. */
  static String readPropertyName(DbScanner input) throws IOException {
    // Toast db_file.cc reads the database with string interning on (str_intern, db_io.cc:146):
    // equal names, and the literals of programs compiled at load, share one string, which WAIF
    // propdefs compare by identity.
    return requiredLine(input, "property name").intern();
  }

  static IOException malformed(String message) {
    return new IOException(message);
  }

  static IOException malformed(String message, Throwable cause) {
    return new IOException(message, cause);
  }
}
