package world.mongoose.banteng.builtin.family;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.StringValue;

/** Toast json.cc and its copy of yajl. */
final class JsonCodecTest {
  @ParameterizedTest
  @CsvSource(
      delimiter = ';',
      value = {
        "099999999999999999999.5e3;1e+23",
        "00x;0",
        "1e+5;100000.0",
        "\"#5|int\";0",
        "\"##5|obj\";#0",
        "\" #5|obj\";#0",
        "\"0x1p3|float\";8.0",
      })
  void readsNumbersWithTheCLibrary(String json, String literal) {
    assertEquals(literal, parse(json).toLiteral());
  }

  @ParameterizedTest
  @ValueSource(strings = {"1e+-5", "1e-+5", "-", "[00]", "1."})
  void refusesMalformedNumbers(String json) {
    assertThrows(IllegalArgumentException.class, () -> parse(json));
  }

  @Test
  void strictTextMayNotEndInYajlOnlySpace() {
    StringValue spaced = StringValue.of("1 \t\r\n");
    assertEquals("1", JsonCodec.parseStrict(spaced, JsonCodec.Mode.COMMON_SUBSET, 10).toLiteral());
    for (String text : new String[] {"1\u000b", "1\f", "01"}) {
      assertThrows(IllegalArgumentException.class,
          () -> JsonCodec.parseStrict(StringValue.of(text), JsonCodec.Mode.COMMON_SUBSET, 10));
    }
  }

  @Test
  void aBackslashBeforeATildeKeepsItRaw() {
    assertEquals("\"~0a\"", generate("\\~0a", false));
    assertEquals("\"\\\\~0a\"", generate("\\\\~0a", false));
    assertEquals("\"~0a\"", generate("\\~0a", true));
    assertEquals("\"~7e~2\"", generate("~7e~2", false));
  }

  @Test
  void rawControlBytesAreAlwaysEscaped() {
    assertEquals("\"\\u0001\\n~0a\"", generate("\u0001\n~0a", true));
  }

  private static MooValue parse(String json) {
    return JsonCodec.parse(StringValue.of(json), JsonCodec.Mode.EMBEDDED_TYPES, 10);
  }

  private static String generate(String text, boolean disableBinaryEscapes) {
    return JsonCodec.generate(
        StringValue.of(text), JsonCodec.Mode.COMMON_SUBSET, disableBinaryEscapes).text();
  }
}
