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
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.value.MooValue.StringValue;

final class PcreLookbehindTest {
  /** Each offset was observed from libpcre2-8 10.42's pcre2_compile. */
  @ParameterizedTest
  @CsvSource(
      delimiter = ';',
      value = {
        "(?<=a+)b;0",
        "(?<!p(..?.)+).;0",
        "(?<=a?)b;0",
        "(?<=a{1,3})b;0",
        "(?<=a(b|cd))e;0",
        "(a+)(?<=\\1)b;4",
        "(?<=a*)b;0",
        "(?<=x(?<=a?)y)z;5",
        "(?<=a+(?<=b+)c)d;0",
        "(?<=(?<=b+)a+)d;4",
        "(?<=(?=(?<=a+)c)b)c;7",
        "(?<=a)(?<=b+)c(?<=d+);6",
        "(?<=(a(?<=b|c+)))d;6",
        "(?<=(?:)*b)c;0",
        "(?<=(?<=a)*b)c;0",
        "(?<=(a+){0}b)c;0",
        "(?<=\\Qab\\E+)c;0",
      })
  void rejectsVariableWidthLookbehindLikePcre2_10_42(String pattern, int offset) {
    PcreLookbehind.VariableWidthException failure = assertThrows(
        PcreLookbehind.VariableWidthException.class, () -> PcreLookbehind.check(pattern));
    assertEquals(offset, failure.getIndex());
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
        "abc;(?<=(?=b+)*b)c;2-3",
        "aab;(?<x>a)(?<=(?P=x))b;1-3",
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

  /** Each expectation was observed from libpcre2-8 10.42's pcre2_compile and pcre2_match. */
  @ParameterizedTest
  @CsvSource(
      delimiter = ';',
      value = {
        "ab;(?#(x(y)b;1-2;0",
        "ab;(?#(x(y)(b);1-2;1",
        "aaa;a(?#x)+;0-3;0",
        "aaa;a(?#x){2};0-2;0",
        "aa0;(a)\\1(?#)0;0-3;1",
        "abc;(?<=a(?#x)b)c;2-3;0",
      })
  void dropsCommentsLikePcre2_10_42(String subject, String pattern, String span, int groups) {
    Matcher matcher = Pattern.compile(PcreLookbehind.check(pattern)).matcher(subject);
    assertEquals(true, matcher.find());
    assertEquals(span, matcher.start() + "-" + matcher.end());
    assertEquals(groups, matcher.groupCount());
  }

  @ParameterizedTest
  @ValueSource(strings = {"a(?#x", "(?#x)*a"})
  void rejectsMalformedCommentsLikePcre2_10_42(String pattern) {
    assertThrows(
        PatternSyntaxException.class, () -> Pattern.compile(PcreLookbehind.check(pattern)));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = ';',
      value = {"ab;s/(?#(x(y)(b)/[$1]/;a[b]", "aa0;s/(a)\\1(?#)0/x/;x"})
  void replaceSeesCommentFreeGroups(String subject, String command, String expected) {
    BuiltinResult result =
        new PcreService().replace(List.of(StringValue.of(subject), StringValue.of(command)));
    assertEquals(new BuiltinResult.Value(StringValue.of(expected)), result);
  }

  /** PCRE rejects a group number beyond its limit at compile time; Banteng must not overflow. */
  @ParameterizedTest
  @ValueSource(strings = {"\\g{99999999999}", "\\g99999999999", "\\g{-99999999999}", "(?99999999999)"})
  void oversizedGroupReferenceIsAPatternError(String reference) {
    PcreService service = new PcreService();
    BuiltinResult missingGroup =
        service.replace(List.of(StringValue.of("aa"), StringValue.of("s/(a)\\g{9}/x/")));
    assertEquals(missingGroup,
        service.replace(List.of(StringValue.of("aa"), StringValue.of("s/(a)" + reference + "/x/"))));
  }

  @ParameterizedTest
  @ValueSource(strings = {"a{99999999999999999999}", "(?", "(?<abc", "[a", "\\"})
  void leavesMalformedSyntaxForTheCompiler(String pattern) {
    assertEquals(pattern, PcreLookbehind.check(pattern));
  }
}
