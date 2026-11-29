package world.mongoose.banteng.builtin.family;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.StringValue;

/** Anchors follow Toast's regexpr.c compiled with RE_CONTEXT_INDEP_OPS (pattern.cc). */
final class ToastRegexServiceTest {
  private final ToastRegexService service = new ToastRegexService();

  /** Subjects use '/' for a newline; the span is the 1-based match start and end, or "none". */
  @ParameterizedTest
  @CsvSource(
      delimiter = ';',
      value = {
        "a/b;^b;false;3-3",
        "ab;^b;false;none",
        "a/;^;true;3-2",
        "a/b;a$;false;1-1",
        "ab;a$;false;none",
        "xa/b;%(^b%);false;4-4",
        "xa/b;x%|^b;true;4-4",
        "abab;%<b;true;none",
      })
  void anchorsMatchAtLineBoundaries(String subject, String pattern, boolean reverse, String span) {
    BuiltinResult result =
        service.match(
            StringValue.of(subject.replace('/', '\n')), StringValue.of(pattern), false, reverse);
    List<MooValue> found = ((ListValue) ((BuiltinResult.Value) result).value()).elements();
    assertEquals(span, found.isEmpty() ? "none" : value(found.get(0)) + "-" + value(found.get(1)));
  }

  private static long value(MooValue integer) {
    return ((IntegerValue) integer).value();
  }

  @ParameterizedTest
  @ValueSource(strings = {"a^b", "^^a", "[a]^", "%w^", "a*^"})
  void rejectsCaretOutsideBeginningContext(String pattern) {
    assertEquals(
        new BuiltinResult.ErrorResult(ErrorValue.E_INVARG),
        service.match(StringValue.of("abc"), StringValue.of(pattern), false, false));
  }
}
