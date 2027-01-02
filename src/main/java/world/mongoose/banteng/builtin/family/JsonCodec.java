package world.mongoose.banteng.builtin.family;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import world.mongoose.banteng.value.CNumberScan;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.BooleanValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.FloatValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.value.MooValue.WaifValue;

/** Toast-compatible JSON translation for the two JSON builtins. */
final class JsonCodec {
  enum Mode {
    COMMON_SUBSET,
    EMBEDDED_TYPES;

    static Optional<Mode> parse(StringValue value) {
      String name = value.text();
      return switch (name.toLowerCase(Locale.ROOT)) {
        case "common-subset" -> Optional.of(COMMON_SUBSET);
        case "embedded-types" -> Optional.of(EMBEDDED_TYPES);
        default -> Optional.empty();
      };
    }
  }

  private JsonCodec() {}

  static StringValue generate(MooValue value, Mode mode, boolean disableBinaryEscapes) {
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    generateValue(output, value, mode, disableBinaryEscapes);
    return StringValue.of(output.toByteArray());
  }

  /**
   * Parses like Toast's yajl configuration (json.cc json_parse_string): comments allowed, UTF-8
   * checked, and anything after the first complete value is never read.
   */
  static MooValue parse(StringValue source, Mode mode, int maxDepth) {
    return new Parser(source.bytes(), mode, maxDepth, true).parseValue();
  }

  /** The strict form of json_parse_string: no comments, and only whitespace after the value. */
  static MooValue parseStrict(StringValue source, Mode mode, int maxDepth) {
    Parser parser = new Parser(source.bytes(), mode, maxDepth, false);
    MooValue value = parser.parseValue();
    // Here json_parse_string itself skips space, and not the vertical tab and form feed yajl takes.
    while (!parser.atEnd() && " \t\r\n".indexOf(parser.peek()) >= 0) {
      parser.position++;
    }
    if (!parser.atEnd()) {
      throw new IllegalArgumentException("text after the JSON value");
    }
    return value;
  }

  private static void generateValue(
      ByteArrayOutputStream output,
      MooValue value,
      Mode mode,
      boolean disableBinaryEscapes) {
    if (value instanceof IntegerValue integer) {
      ascii(output, Long.toString(integer.value()));
    } else if (value instanceof FloatValue floating) {
      if (!Double.isFinite(floating.value())) {
        throw new IllegalArgumentException("JSON cannot represent a non-finite float");
      }
      // yajl_gen_double: "%.15g", with ".0" appended when the text has no '.' or 'e'.
      ascii(output, floating.toLiteral());
    } else if (value instanceof BooleanValue bool) {
      ascii(output, bool.value() ? "true" : "false");
    } else if (value instanceof ObjectValue object) {
      quoted(
          output,
          StringValue.of("#" + object.value() + (mode == Mode.EMBEDDED_TYPES ? "|obj" : ""))
              .bytes(),
          disableBinaryEscapes);
    } else if (value instanceof ErrorValue error) {
      quoted(
          output,
          StringValue.of(error.name() + (mode == Mode.EMBEDDED_TYPES ? "|err" : ""))
              .bytes(),
          disableBinaryEscapes);
    } else if (value instanceof StringValue string) {
      byte[] bytes = string.bytes();
      if (mode == Mode.EMBEDDED_TYPES && hasTypeSuffix(bytes)) {
        ByteArrayOutputStream typed = new ByteArrayOutputStream(bytes.length + 4);
        typed.writeBytes(bytes);
        typed.writeBytes(StringValue.of("|str").bytes());
        bytes = typed.toByteArray();
      }
      quoted(output, bytes, disableBinaryEscapes);
    } else if (value instanceof ListValue list) {
      output.write('[');
      for (int index = 0; index < list.elements().size(); index++) {
        if (index != 0) {
          output.write(',');
        }
        generateValue(output, list.elements().get(index), mode, disableBinaryEscapes);
      }
      output.write(']');
    } else if (value instanceof MapValue map) {
      output.write('{');
      int index = 0;
      for (Map.Entry<MooValue, MooValue> entry : map.entries().entrySet()) {
        if (index++ != 0) {
          output.write(',');
        }
        generateKey(output, entry.getKey(), mode, disableBinaryEscapes);
        output.write(':');
        generateValue(output, entry.getValue(), mode, disableBinaryEscapes);
      }
      output.write('}');
    } else if (value instanceof AnonymousObjectValue || value instanceof WaifValue) {
      throw new IllegalArgumentException("JSON cannot represent this MOO value");
    } else {
      throw new IllegalArgumentException("unsupported MOO value");
    }
  }

  private static void generateKey(
      ByteArrayOutputStream output,
      MooValue key,
      Mode mode,
      boolean disableBinaryEscapes) {
    if (key instanceof StringValue string) {
      byte[] bytes = string.bytes();
      if (mode == Mode.EMBEDDED_TYPES && hasTypeSuffix(bytes)) {
        ByteArrayOutputStream typed = new ByteArrayOutputStream(bytes.length + 4);
        typed.writeBytes(bytes);
        typed.writeBytes(StringValue.of("|str").bytes());
        bytes = typed.toByteArray();
      }
      quoted(output, bytes, disableBinaryEscapes);
      return;
    }
    String suffix = "";
    if (mode == Mode.EMBEDDED_TYPES) {
      suffix =
          key instanceof IntegerValue
              ? "|int"
              : key instanceof FloatValue
                  ? "|float"
                  : key instanceof ObjectValue
                      ? "|obj"
                      : key instanceof ErrorValue
                          ? "|err"
                          : key instanceof BooleanValue ? "|bool" : "";
    }
    if (key instanceof IntegerValue integer) {
      quoted(
          output,
          StringValue.of(Long.toString(integer.value()) + suffix).bytes(),
          disableBinaryEscapes);
    } else if (key instanceof FloatValue floating) {
      quoted(
          output,
          StringValue.of(floating.toLiteral() + suffix).bytes(),
          disableBinaryEscapes);
    } else if (key instanceof BooleanValue bool) {
      quoted(
          output,
          StringValue.of((bool.value() ? "true" : "false") + suffix).bytes(),
          disableBinaryEscapes);
    } else if (key instanceof ObjectValue object) {
      quoted(output, StringValue.of("#" + object.value() + suffix).bytes(), disableBinaryEscapes);
    } else if (key instanceof ErrorValue error) {
      quoted(output, StringValue.of(error.name() + suffix).bytes(), disableBinaryEscapes);
    } else {
      throw new IllegalArgumentException("JSON object key is not representable");
    }
  }

  /** yajl_encode.c yajl_string_encode2. */
  private static void quoted(
      ByteArrayOutputStream output, byte[] bytes, boolean disableBinaryEscapes) {
    output.write('"');
    for (int index = 0; index < bytes.length; index++) {
      int value = Byte.toUnsignedInt(bytes[index]);
      if (value == '\\' && index + 1 < bytes.length && bytes[index + 1] == '~') {
        // "\~" is a tilde that starts no binary escape.
        output.write('~');
        index++;
        continue;
      }
      if (!disableBinaryEscapes && value == '~' && index + 2 < bytes.length
          && (bytes[index + 1] == '0' || bytes[index + 1] == '1')
          && Character.digit((char) Byte.toUnsignedInt(bytes[index + 2]), 16) >= 0) {
        char low = (char) bytes[index + 2];
        int decoded = ((bytes[index + 1] - '0') << 4) | Character.digit(low, 16);
        String escape = decoded == '\t' ? "" : shortEscape(decoded);
        ascii(output, escape.isEmpty() ? "\\u00" + (char) bytes[index + 1] + low : escape);
        index += 2;
        continue;
      }
      String escape = shortEscape(value);
      if (!escape.isEmpty()) {
        ascii(output, escape);
      } else if (value < 0x20) {
        ascii(output, String.format(Locale.ROOT, "\\u%04X", value));
      } else {
        output.write(value);
      }
    }
    output.write('"');
  }

  /** The two-character escape of a byte, or an empty string when it has none. */
  private static String shortEscape(int value) {
    return switch (value) {
      case '"' -> "\\\"";
      case '\\' -> "\\\\";
      case '\b' -> "\\b";
      case '\f' -> "\\f";
      case '\n' -> "\\n";
      case '\r' -> "\\r";
      case '\t' -> "\\t";
      default -> "";
    };
  }

  private static boolean hasTypeSuffix(byte[] value) {
    return endsWith(value, "|obj")
        || endsWith(value, "|int")
        || endsWith(value, "|float")
        || endsWith(value, "|err")
        || endsWith(value, "|str")
        || endsWith(value, "|bool");
  }

  private static boolean endsWith(byte[] value, String suffix) {
    byte[] expected = StringValue.of(suffix).bytes();
    if (expected.length > value.length) {
      return false;
    }
    for (int index = 1; index <= expected.length; index++) {
      if (value[value.length - index] != expected[expected.length - index]) {
        return false;
      }
    }
    return true;
  }

  private static void ascii(ByteArrayOutputStream output, String value) {
    output.writeBytes(StringValue.of(value).bytes());
  }

  private static final class Parser {
    private final byte[] input;
    private final Mode mode;
    private final int maxDepth;
    private final boolean comments;
    private int position;
    private int depth;

    Parser(byte[] input, Mode mode, int maxDepth, boolean comments) {
      this.input = input.clone();
      this.mode = mode;
      this.maxDepth = maxDepth;
      this.comments = comments;
    }

    MooValue parseValue() {
      skipWhitespace();
      if (atEnd()) {
        throw new IllegalArgumentException("missing JSON value");
      }
      return switch (peek()) {
        case '"' -> typedString(parseString());
        case '[' -> parseArray();
        case '{' -> parseObject();
        case 't' -> literal("true", BooleanValue.TRUE);
        case 'f' -> literal("false", BooleanValue.FALSE);
        case 'n' -> literal("null", ErrorValue.E_NONE);
        default -> parseNumber();
      };
    }

    /** json.cc handle_start_map/handle_start_array: refuse a container once maxDepth are open. */
    private void openContainer() {
      if (depth >= maxDepth) {
        throw new IllegalArgumentException("JSON nesting is too deep");
      }
      depth++;
    }

    private MooValue parseArray() {
      openContainer();
      consume('[');
      skipWhitespace();
      List<MooValue> values = new ArrayList<>();
      if (consumeIf(']')) {
        depth--;
        return new ListValue(values);
      }
      while (true) {
        values.add(parseValue());
        skipWhitespace();
        if (consumeIf(']')) {
          depth--;
          return new ListValue(values);
        }
        consume(',');
      }
    }

    private MooValue parseObject() {
      openContainer();
      consume('{');
      skipWhitespace();
      MapValue map = new MapValue(Map.of());
      if (consumeIf('}')) {
        depth--;
        return map;
      }
      while (true) {
        skipWhitespace();
        if (atEnd() || peek() != '"') {
          throw new IllegalArgumentException("JSON object key must be a string");
        }
        MooValue key = typedString(parseString());
        if (map.get(key).isPresent()) {
          throw new IllegalArgumentException("duplicate JSON object key");
        }
        skipWhitespace();
        consume(':');
        MooValue value = parseValue();
        map = map.with(key, value);
        skipWhitespace();
        if (consumeIf('}')) {
          depth--;
          return map;
        }
        consume(',');
      }
    }

    private MooValue parseNumber() {
      int start = position;
      consumeIf('-');
      int integerStart = position;
      if (consumeIf('0')) {
        // A leading zero is a complete JSON integer token.
      } else {
        consumeDigits();
      }
      if (position == integerStart) {
        throw new IllegalArgumentException("invalid JSON number");
      }
      boolean floating = false;
      if (consumeIf('.')) {
        floating = true;
        int fractionStart = position;
        consumeDigits();
        if (position == fractionStart) {
          throw new IllegalArgumentException("invalid JSON fraction");
        }
      }
      if (consumeIf('e') || consumeIf('E')) {
        floating = true;
        if (!consumeIf('+')) {
          consumeIf('-');
        }
        int exponentStart = position;
        consumeDigits();
        if (position == exponentStart) {
          throw new IllegalArgumentException("invalid JSON exponent");
        }
      }
      int end = position;
      if (!floating) {
        // yajl gives json.cc handle_number the text without its end, so strtol reads on over digits
        // that follow a complete "0". Inside a container they are an error afterwards.
        while (end < input.length && input[end] >= '0' && input[end] <= '9') {
          end++;
        }
        try {
          long integer = Long.parseLong(text(start, end));
          if (integer != Long.MIN_VALUE) {
            return new IntegerValue(integer);
          }
        } catch (NumberFormatException ignored) {
          // As below MININT, which is one above the least long, strtod reads the number instead.
        }
      }
      String number = text(start, end == position ? end : input.length);
      CNumberScan.DoubleScan scan = CNumberScan.strtod(number, 0);
      if (CNumberScan.isRangeError(number.substring(0, scan.end()), scan.value())) {
        throw new IllegalArgumentException("JSON number is outside float range");
      }
      return new FloatValue(scan.value());
    }

    private String text(int start, int end) {
      return new String(input, start, end - start, StringValue.charset());
    }

    /** yajl_lex.c yajl_lex_string: validates the token, then yajl_string_decode decodes it. */
    private StringValue parseString() {
      consume('"');
      int start = position;
      while (true) {
        if (atEnd()) {
          throw new IllegalArgumentException("unterminated JSON string");
        }
        int current = take();
        if (current == '"') {
          break;
        }
        if (current == '\\') {
          if (atEnd()) {
            throw new IllegalArgumentException("unfinished JSON escape");
          }
          int escaped = take();
          if (escaped == 'u') {
            for (int index = 0; index < 4; index++) {
              if (atEnd() || Character.digit((char) take(), 16) < 0) {
                throw new IllegalArgumentException("invalid JSON unicode escape");
              }
            }
          } else if ("\"\\/bfnrt".indexOf(escaped) < 0) {
            throw new IllegalArgumentException("invalid JSON escape");
          }
        } else if (current < 0x20) {
          throw new IllegalArgumentException("unescaped control byte in JSON string");
        } else if (current > 0x7f) {
          utf8Continuation(current);
        }
      }
      return StringValue.of(decode(start, position - 1));
    }

    /** yajl_lex.c yajl_lex_utf8_char: checks only the lead byte's shape and its continuations. */
    private void utf8Continuation(int lead) {
      int continuations;
      if ((lead >> 5) == 0x6) {
        continuations = 1;
      } else if ((lead >> 4) == 0xe) {
        continuations = 2;
      } else if ((lead >> 3) == 0x1e) {
        continuations = 3;
      } else {
        throw new IllegalArgumentException("invalid UTF-8 in JSON string");
      }
      for (int index = 0; index < continuations; index++) {
        if (atEnd() || (take() >> 6) != 0x2) {
          throw new IllegalArgumentException("invalid UTF-8 in JSON string");
        }
      }
    }

    /**
     * yajl_encode.c yajl_string_decode over input[start, end), where input[end] is the closing
     * quote. Every byte a \\u escape produces is written as a ~XX binary escape.
     */
    private byte[] decode(int start, int end) {
      ByteArrayOutputStream output = new ByteArrayOutputStream(end - start);
      int index = start;
      while (index < end) {
        int current = Byte.toUnsignedInt(input[index]);
        if (current != '\\') {
          output.write(current);
          index++;
          continue;
        }
        index++;
        switch (Byte.toUnsignedInt(input[index])) {
          case '"' -> output.write('"');
          case '\\' -> output.write('\\');
          case '/' -> output.write('/');
          case 'b' -> binaryEscape(output, 0x08);
          case 'f' -> binaryEscape(output, 0x0c);
          case 'n' -> binaryEscape(output, 0x0a);
          case 'r' -> binaryEscape(output, 0x0d);
          case 't' -> output.write('\t');
          case 'u' -> {
            int codePoint = hexCodeUnit(index + 1);
            index += 4;
            if ((codePoint & 0xFC00) == 0xD800) {
              index++;
              if (index + 1 < end && input[index] == '\\' && input[index + 1] == 'u') {
                int surrogate = hexCodeUnit(index + 2);
                codePoint =
                    ((codePoint & 0x3F) << 10)
                        | ((((codePoint >> 6) & 0xF) + 1) << 16)
                        | (surrogate & 0x3FF);
                index += 5;
                utf32ToUtf8(output, codePoint);
              } else {
                // Toast writes '?' and its index step skips the byte after the escape.
                output.write('?');
              }
            } else {
              utf32ToUtf8(output, codePoint);
            }
          }
          default -> output.write('?');
        }
        index++;
      }
      return output.toByteArray();
    }

    private int hexCodeUnit(int from) {
      int value = 0;
      for (int index = from; index < from + 4; index++) {
        value = (value << 4) | Character.digit((char) Byte.toUnsignedInt(input[index]), 16);
      }
      return value;
    }

    /** yajl_encode.c Utf32toUtf8: each UTF-8 byte as ~XX, even plain ASCII. */
    private static void utf32ToUtf8(ByteArrayOutputStream output, int codePoint) {
      if (codePoint < 0x80) {
        binaryEscape(output, codePoint);
      } else if (codePoint < 0x800) {
        binaryEscape(output, (codePoint >> 6) | 0xC0);
        binaryEscape(output, (codePoint & 0x3F) | 0x80);
      } else if (codePoint < 0x10000) {
        binaryEscape(output, (codePoint >> 12) | 0xE0);
        binaryEscape(output, ((codePoint >> 6) & 0x3F) | 0x80);
        binaryEscape(output, (codePoint & 0x3F) | 0x80);
      } else if (codePoint < 0x200000) {
        binaryEscape(output, (codePoint >> 18) | 0xF0);
        binaryEscape(output, ((codePoint >> 12) & 0x3F) | 0x80);
        binaryEscape(output, ((codePoint >> 6) & 0x3F) | 0x80);
        binaryEscape(output, (codePoint & 0x3F) | 0x80);
      } else {
        output.write('?');
      }
    }

    private static void binaryEscape(ByteArrayOutputStream output, int value) {
      output.write('~');
      output.write(Character.toUpperCase(Character.forDigit(value >>> 4, 16)));
      output.write(Character.toUpperCase(Character.forDigit(value & 0x0f, 16)));
    }

    private MooValue typedString(StringValue string) {
      if (mode != Mode.EMBEDDED_TYPES) {
        return string;
      }
      byte[] value = string.bytes();
      if (endsWith(value, "|obj")) {
        String number = prefix(value, 4);
        return new ObjectValue(
            CNumberScan.strtoimax(number, number.startsWith("#") ? 1 : 0).value());
      }
      if (endsWith(value, "|int")) {
        return new IntegerValue(CNumberScan.strtoimax(prefix(value, 4), 0).value());
      }
      if (endsWith(value, "|float")) {
        return new FloatValue(CNumberScan.strtod(prefix(value, 6), 0).value());
      }
      if (endsWith(value, "|err")) {
        String name = prefix(value, 4).toUpperCase(Locale.ROOT);
        try {
          return ErrorValue.valueOf(name);
        } catch (IllegalArgumentException unknown) {
          return ErrorValue.E_NONE;
        }
      }
      if (endsWith(value, "|str")) {
        return StringValue.of(prefix(value, 4));
      }
      if (endsWith(value, "|bool")) {
        return BooleanValue.of(prefix(value, 5).equals("true"));
      }
      return string;
    }

    private static String prefix(byte[] value, int suffixLength) {
      return new String(
          value, 0, value.length - suffixLength, StringValue.charset());
    }

    private MooValue literal(String expected, MooValue value) {
      for (int index = 0; index < expected.length(); index++) {
        if (atEnd() || take() != expected.charAt(index)) {
          throw new IllegalArgumentException("invalid JSON literal");
        }
      }
      return value;
    }

    private void consumeDigits() {
      while (!atEnd() && peek() >= '0' && peek() <= '9') {
        position++;
      }
    }

    /** Skips whitespace and yajl comments (yajl_lex.c yajl_lex_comment). */
    private void skipWhitespace() {
      while (!atEnd()) {
        int current = peek();
        if (current == '/' && comments) {
          skipComment();
          continue;
        }
        if (!CNumberScan.isSpace((char) current)) {
          return;
        }
        position++;
      }
    }

    private void skipComment() {
      position++;
      if (atEnd()) {
        return;
      }
      int kind = take();
      if (kind == '/') {
        while (!atEnd()) {
          if (take() == '\n') {
            return;
          }
        }
        return;
      }
      if (kind != '*') {
        throw new IllegalArgumentException("invalid JSON comment");
      }
      while (!atEnd()) {
        if (take() == '*' && !atEnd() && peek() == '/') {
          position++;
          return;
        }
      }
    }

    private void consume(int expected) {
      skipWhitespace();
      if (atEnd() || take() != expected) {
        throw new IllegalArgumentException("unexpected JSON token");
      }
    }

    private boolean consumeIf(int expected) {
      if (!atEnd() && peek() == expected) {
        position++;
        return true;
      }
      return false;
    }

    private int take() {
      return Byte.toUnsignedInt(input[position++]);
    }

    private int peek() {
      return Byte.toUnsignedInt(input[position]);
    }

    private boolean atEnd() {
      return position >= input.length;
    }
  }
}
