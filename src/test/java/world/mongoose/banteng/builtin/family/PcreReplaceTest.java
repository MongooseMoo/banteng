package world.mongoose.banteng.builtin.family;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.StringValue;

/** Toast pcre_moo.cc bf_pcre_replace over dependencies/pcrs.c. */
final class PcreReplaceTest {
  @ParameterizedTest
  @CsvSource(
      delimiter = '~',
      quoteCharacter = '`',
      value = {
        "abcabc~s/b/X/~aXcabc",
        "abcabc~s/b/X/g~aXcaXc",
        "abc~s/x*/-/g~-a-b-c-",
        "ABC~s/b/x/i~AxC",
        "ab~s/(a)(b)/$2$1/~ba",
        "a/b~s|/|:|~a:b",
        "aXb~s/x/-/~aXb",
      })
  void substitutesLikePcrs(String subject, String command, String expected) {
    assertEquals(BuiltinResult.value(StringValue.of(expected)), replace(subject, command));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '~',
      value = {
        "s/a~Syntax error while parsing command (-301)",
        "s/a/b/c/d~Syntax error while parsing command (-301)",
        "s/a/$2/~Backreference out of range (-304)",
      })
  void reportsPcrsCompileErrors(String command, String problem) {
    assertEquals(
        BuiltinResult.raised(ErrorValue.E_INVARG,
            StringValue.of("Compile error:  (pcrs:) " + problem), new IntegerValue(0)),
        replace("a", command));
  }

  private static BuiltinResult replace(String subject, String command) {
    return new PcreService().replace(List.of(StringValue.of(subject), StringValue.of(command)));
  }
}
