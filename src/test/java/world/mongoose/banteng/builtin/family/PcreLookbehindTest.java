package world.mongoose.banteng.builtin.family;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class PcreLookbehindTest {
  @ParameterizedTest
  @ValueSource(
      strings = {
        "(?<=a+)b",
        "(?<!p(..?.)+).",
        "(?<=a?)b",
        "(?<=a{1,3})b",
        "(?<=a(b|cd))e",
        "(a+)(?<=\\1)b",
        "(?<=a*)b",
        "(?<=x(?<=a?)y)z",
      })
  void rejectsVariableWidthLookbehindLikePcre2_10_42(String pattern) {
    assertThrows(PatternSyntaxException.class, () -> PcreLookbehind.check(pattern));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = ';',
      value = {
        "abd cd xd;(?<=ab|c)d;2-3,5-6",
        "ababc abc;(?<=(?:ab){2})c;4-5",
        "aab;(a)(?<=\\1)b;1-3",
        "xab;(a)(?<=\\1)b;1-3",
        "aab;(?<x>a)(?<=\\k<x>)b;1-3",
        "ab;(?<=a(?=b+))b;1-2",
        "ab cb;(?<=a)b;1-2",
        "ab;(?<=a{1,1})b;1-2",
        "aab;a+b;0-3",
      })
  void acceptsFixedWidthLookbehindAndKeepsMatches(String subject, String pattern, String spans) {
    Matcher matcher = Pattern.compile(PcreLookbehind.check(pattern)).matcher(subject);
    List<String> found = new ArrayList<>();
    while (matcher.find()) {
      found.add(matcher.start() + "-" + matcher.end());
    }
    assertEquals(spans, String.join(",", found));
  }

  @ParameterizedTest
  @ValueSource(strings = {"a{99999999999999999999}", "(?", "(?<abc", "[a", "\\"})
  void leavesMalformedSyntaxForTheCompiler(String pattern) {
    assertEquals(pattern, PcreLookbehind.check(pattern));
  }
}
