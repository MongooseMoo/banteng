package world.mongoose.banteng.builtin.family;

import world.mongoose.banteng.builtin.BuiltinCall;
import world.mongoose.banteng.builtin.BuiltinResult;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.world.WorldTxn;
import org.jspecify.annotations.Nullable;

/** Toast-compatible PCRE surface backed by Java's bounded regular-expression engine. */
final class PcreService {
  private static final int MAX_CACHE_ENTRIES = 20;
  private static final int MAX_REPLACEMENT_REFERENCES = 32;
  private static final int MAX_QUANTIFIER_COUNT = 65_535;
  private static final Pattern COUNTED_QUANTIFIER = Pattern.compile("\\{([0-9]+)(?:,([0-9]*))?\\}");
  private final LinkedHashMap<CacheKey, CacheEntry> cache = new LinkedHashMap<>();

  synchronized BuiltinResult match(BuiltinCall call) {
    List<MooValue> arguments = call.arguments();
    String subject = ((StringValue) arguments.get(0)).text();
    String source = ((StringValue) arguments.get(1)).text();
    if (source.isEmpty()) {
      return invalidArgument();
    }
    boolean caseMatters = arguments.size() >= 3 && arguments.get(2).isTruthy();
    boolean findAll = arguments.size() < 4 || arguments.get(3).isTruthy();
    CacheEntry cachedPattern;
    try {
      cachedPattern = cached(source, caseMatters);
    } catch (PatternSyntaxException failure) {
      return invalidArgument();
    }

    Matcher matcher = cachedPattern.pattern.matcher(subject);
    List<MooValue> matches = new ArrayList<>();
    int limit = matchIterationLimit(call.world());
    int offset = 0;
    for (int iteration = 1; offset < subject.length() && matcher.find(offset); iteration++) {
      if (iteration >= limit) {
        return BuiltinResult.raised(ErrorValue.E_MAXREC,
            StringValue.of("Too many iterations of matching loop: " + iteration), new IntegerValue(0));
      }
      // pcre_moo.cc bf_pcre_match: every named group is reported, an unset one as "" at
      // {0, -1} (PCRE2_UNSET cast to int); numbered groups only when set.
      Map<MooValue, MooValue> groups = new LinkedHashMap<>();
      Translation translation = cachedPattern.translation;
      for (int group = 0; group <= translation.captureCount(); group++) {
        int javaGroup = translation.participating(matcher, group);
        String name = translation.names().get(group);
        if (javaGroup < 0 && name == null) {
          continue;
        }
        Map<MooValue, MooValue> detail = new LinkedHashMap<>();
        detail.put(
            StringValue.of("position"),
            new ListValue(
                List.of(
                    new IntegerValue(javaGroup < 0 ? 0 : matcher.start(javaGroup) + 1),
                    new IntegerValue(javaGroup < 0 ? -1 : matcher.end(javaGroup)))));
        detail.put(
            StringValue.of("match"),
            StringValue.of(javaGroup < 0 ? "" : matcher.group(javaGroup)));
        groups.put(StringValue.of(name == null ? Integer.toString(group) : name), new MapValue(detail));
      }
      matches.add(new MapValue(groups));
      if (!findAll) {
        break;
      }
      offset = matcher.end();
    }
    return BuiltinResult.value(new ListValue(matches));
  }

  private static int matchIterationLimit(WorldTxn world) {
    if (world.readObjectProperty(0, "server_options").orElse(null) instanceof ObjectValue options
        && world.readObjectProperty(options.value(), "pcre_match_max_iterations").orElse(null)
            instanceof IntegerValue configured) {
      long limit = Integer.toUnsignedLong((int) configured.value());
      return (int) Math.clamp(limit, 100L, 100_000_000L);
    }
    return 1_000;
  }

  synchronized BuiltinResult replace(List<MooValue> arguments) {
    String subject = ((StringValue) arguments.get(0)).text();
    Substitution substitution =
        Substitution.parse(((StringValue) arguments.get(1)).text());
    if (substitution == null) {
      return invalidArgument();
    }
    final Pattern pattern;
    final Translation translation;
    try {
      translation = translatePattern(substitution.pattern);
      pattern =
          Pattern.compile(
              translation.source(),
              substitution.insensitive
                  ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
                  : 0);
    } catch (PatternSyntaxException failure) {
      return invalidArgument();
    }
    Matcher matcher = pattern.matcher(subject);
    List<Object> replacement =
        translateReplacement(substitution.replacement, translation.captureCount());
    if (replacement == null) {
      return invalidArgument();
    }
    java.util.function.Function<java.util.regex.MatchResult, String> expand =
        result -> {
          StringBuilder text = new StringBuilder();
          for (Object part : replacement) {
            if (part instanceof Integer group) {
              int javaGroup = translation.participating(result, group);
              if (javaGroup >= 0) {
                text.append(result.group(javaGroup));
              }
            } else {
              text.append((String) part);
            }
          }
          return Matcher.quoteReplacement(text.toString());
        };
    final String replaced;
    try {
      replaced = substitution.global ? matcher.replaceAll(expand) : matcher.replaceFirst(expand);
    } catch (IllegalArgumentException failure) {
      return invalidArgument();
    }
    return BuiltinResult.value(StringValue.of(replaced));
  }

  /**
   * Splits a replacement template into literal strings and PCRE group numbers (Integer); null
   * when it is invalid.
   */
  private static @Nullable List<Object> translateReplacement(String source, int groupCount) {
    List<Object> parts = new ArrayList<>();
    StringBuilder translated = new StringBuilder(source.length());
    int references = 0;
    for (int index = 0; index < source.length(); index++) {
      char current = source.charAt(index);
      if (current == '\\' && index + 1 < source.length()) {
        translated.append(source.charAt(++index));
        continue;
      }
      if (current == '$' && index + 1 < source.length()) {
        char next = source.charAt(index + 1);
        long group = switch (next) {
          case '&' -> 0;
          case '+' -> groupCount;
          default -> -1;
        };
        if (isDecimalDigit(next)) {
          group = 0;
          while (index + 1 < source.length() && isDecimalDigit(source.charAt(index + 1))) {
            group = 10 * group + source.charAt(++index) - '0';
            if (group > groupCount) return null;
          }
        } else if (group >= 0) {
          index++;
        }
        if (group >= 0) {
          if (++references > MAX_REPLACEMENT_REFERENCES) return null;
          parts.add(translated.toString());
          translated.setLength(0);
          parts.add((int) group);
          continue;
        }
      }
      translated.append(current);
    }
    parts.add(translated.toString());
    return parts;
  }

  private static boolean isDecimalDigit(char value) {
    return value >= '0' && value <= '9';
  }

  static boolean containsMatch(String subject, String source) {
    return Pattern.compile(translatePattern(source).source()).matcher(subject).find();
  }

  synchronized BuiltinResult cacheStats() {
    List<MooValue> entries = new ArrayList<>();
    for (Map.Entry<CacheKey, CacheEntry> entry : cache.entrySet()) {
      entries.add(
          new ListValue(
              List.of(StringValue.of(entry.getKey().pattern), new IntegerValue(entry.getValue().hits))));
    }
    return BuiltinResult.value(new ListValue(entries));
  }

  private CacheEntry cached(String source, boolean caseMatters) {
    CacheKey key = new CacheKey(source, caseMatters);
    CacheEntry entry = cache.get(key);
    if (entry != null) {
      entry.hits++;
      return entry;
    }
    if (cache.size() >= MAX_CACHE_ENTRIES) {
      var leastUsed = cache.entrySet().stream()
          .min(Comparator.comparingLong(candidate -> candidate.getValue().hits)).orElseThrow();
      cache.remove(leastUsed.getKey());
    }
    Translation translation = translatePattern(source);
    Pattern compiled =
        Pattern.compile(
            translation.source(),
            caseMatters ? 0 : Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    CacheEntry added = new CacheEntry(compiled, translation);
    cache.put(key, added);
    return added;
  }

  private static Translation translatePattern(String pcreSource) {
    return new PatternTranslator(PcreLookbehind.check(pcreSource)).translate();
  }

  /** Rewrites PCRE group syntax: named groups, branch resets and backreferences. */
  private static final class PatternTranslator {
    private static final int OTHER = 0;
    private static final int CAPTURE = 1;
    private static final int BRANCH_RESET = 2;

    private final String source;
    private final StringBuilder translated;
    private final List<List<Integer>> javaGroups = new ArrayList<>();
    private final Map<Integer, String> names = new LinkedHashMap<>();
    /** Backreferences resolved once every group is known: insertion point and reference. */
    private final List<Map.Entry<Integer, String>> references = new ArrayList<>();
    private final ArrayDeque<int[]> frames = new ArrayDeque<>();
    private int pcreCount;
    private int javaCount;

    PatternTranslator(String source) {
      this.source = source;
      this.translated = new StringBuilder(source.length());
      javaGroups.add(new ArrayList<>(List.of(0)));
    }

    Translation translate() {
      Matcher quantifier = COUNTED_QUANTIFIER.matcher(source);
      boolean quoted = false;
      boolean inClass = false;
      for (int index = 0; index < source.length(); index++) {
        char current = source.charAt(index);
        if (source.startsWith("\\E", index) && quoted) {
          translated.append("\\E");
          quoted = false;
          index++;
          continue;
        }
        if (quoted) {
          translated.append(current);
          continue;
        }
        if (current == '\\' && index + 1 < source.length()) {
          char escape = source.charAt(index + 1);
          if ((escape == 'x' || escape == 'p' || escape == 'P')
              && source.startsWith("{", index + 2)) {
            int end = source.indexOf('}', index + 3);
            if (end < 0) throw new PatternSyntaxException("Unclosed escape", source, index);
            translated.append(source, index, end + 1);
            index = end;
            continue;
          }
          if (!inClass) {
            int end = backreference(index);
            if (end > 0) {
              index = end - 1;
              continue;
            }
          }
          translated.append(current).append(escape);
          quoted = escape == 'Q';
          index++;
          continue;
        }
        if (current == '[') inClass = true;
        if (current == ']') inClass = false;
        if (!inClass && current == '{') {
          if (quantifier.region(index, source.length()).lookingAt()) {
            checkQuantifierCount(source, quantifier, 1);
            checkQuantifierCount(source, quantifier, 2);
            translated.append(source, index, quantifier.end());
            index = quantifier.end() - 1;
          } else {
            translated.append("\\{");
          }
          continue;
        }
        if (inClass) {
          translated.append(current);
          continue;
        }
        if (current == '|') {
          int[] frame = frames.peek();
          if (frame != null && frame[0] == BRANCH_RESET) {
            frame[2] = Math.max(frame[2], pcreCount);
            pcreCount = frame[1];
          }
          translated.append(current);
          continue;
        }
        if (current == ')') {
          int[] frame = frames.poll();
          if (frame != null && frame[0] == BRANCH_RESET) {
            pcreCount = Math.max(frame[2], pcreCount);
          }
          translated.append(current);
          continue;
        }
        if (current != '(') {
          translated.append(current);
          continue;
        }
        index = group(index);
      }
      StringBuilder result = translated;
      for (int at = references.size() - 1; at >= 0; at--) {
        Map.Entry<Integer, String> reference = references.get(at);
        result.insert(reference.getKey(), resolve(reference.getValue()));
      }
      return new Translation(result.toString(), javaGroups, names);
    }

    /** Handles the '(' at {@code index}; returns the index of the last character consumed. */
    private int group(int index) {
      if (source.startsWith("(?|", index)) {
        frames.push(new int[] {BRANCH_RESET, pcreCount, pcreCount});
        translated.append("(?:");
        return index + 2;
      }
      if (source.startsWith("(?P=", index)) {
        int end = source.indexOf(')', index + 4);
        if (end > index + 4) {
          references.add(Map.entry(translated.length(), "name:" + source.substring(index + 4, end)));
          return end;
        }
      }
      String name = null;
      int nameEnd = -1;
      if (source.startsWith("(?P<", index)) {
        nameEnd = source.indexOf('>', index + 4);
        if (nameEnd > index + 4) name = source.substring(index + 4, nameEnd);
      } else if (source.startsWith("(?<", index)
          && !source.startsWith("(?<=", index)
          && !source.startsWith("(?<!", index)) {
        nameEnd = source.indexOf('>', index + 3);
        if (nameEnd > index + 3) name = source.substring(index + 3, nameEnd);
      } else if (source.startsWith("(?'", index)) {
        nameEnd = source.indexOf('\'', index + 3);
        if (nameEnd > index + 3) name = source.substring(index + 3, nameEnd);
      }
      boolean capture =
          name != null
              || index + 1 >= source.length()
              || (source.charAt(index + 1) != '?' && source.charAt(index + 1) != '*');
      if (!capture) {
        frames.push(new int[] {OTHER});
        translated.append('(');
        return index;
      }
      pcreCount++;
      javaCount++;
      while (javaGroups.size() <= pcreCount) {
        javaGroups.add(new ArrayList<>());
      }
      javaGroups.get(pcreCount).add(javaCount);
      if (name != null) {
        names.putIfAbsent(pcreCount, name);
      }
      frames.push(new int[] {CAPTURE});
      translated.append('(');
      return name != null ? nameEnd : index;
    }

    /**
     * Records a backreference escape at {@code index} (\\1, \\g{n}, \\g{-n}, \\k<name> and kin)
     * and returns the index after it, or -1 when the escape is not a backreference.
     */
    private int backreference(int index) {
      char escape = source.charAt(index + 1);
      if (escape >= '1' && escape <= '9') {
        int end = index + 1;
        while (end < source.length() && isDecimalDigit(source.charAt(end))) {
          end++;
        }
        references.add(Map.entry(translated.length(), "digits:" + source.substring(index + 1, end)));
        return end;
      }
      if (escape == 'g' && index + 2 < source.length()) {
        char next = source.charAt(index + 2);
        if (next == '{') {
          int end = source.indexOf('}', index + 3);
          if (end < 0) return -1;
          String body = source.substring(index + 3, end);
          references.add(Map.entry(translated.length(), groupReference(body)));
          return end + 1;
        }
        int end = index + 2;
        if (end < source.length() && (source.charAt(end) == '-' || source.charAt(end) == '+')) {
          end++;
        }
        int digitsStart = end;
        while (end < source.length() && isDecimalDigit(source.charAt(end))) {
          end++;
        }
        if (end == digitsStart) return -1;
        references.add(
            Map.entry(translated.length(), groupReference(source.substring(index + 2, end))));
        return end;
      }
      if (escape == 'k' && index + 2 < source.length()) {
        char open = source.charAt(index + 2);
        char close = open == '<' ? '>' : open == '\'' ? '\'' : open == '{' ? '}' : 0;
        if (close == 0) return -1;
        int end = source.indexOf(close, index + 3);
        if (end <= index + 3) return -1;
        references.add(
            Map.entry(translated.length(), "name:" + source.substring(index + 3, end)));
        return end + 1;
      }
      return -1;
    }

    private String groupReference(String body) {
      if (body.isEmpty()) {
        throw new PatternSyntaxException("empty group reference", source, 0);
      }
      char first = body.charAt(0);
      if (first == '-' || first == '+' || isDecimalDigit(first)) {
        int sign = first == '-' ? -1 : 1;
        String digits = first == '-' || first == '+' ? body.substring(1) : body;
        if (digits.isEmpty() || !digits.chars().allMatch(c -> c >= '0' && c <= '9')) {
          throw new PatternSyntaxException("bad group reference", source, 0);
        }
        // PCRE caps group numbers at 65535, so a longer number is a compile error, not an overflow.
        if (digits.length() > 9) {
          throw new PatternSyntaxException("subpattern number is too big", source, 0);
        }
        int value = Integer.parseInt(digits);
        if (first == '-') {
          // Relative to the groups opened so far.
          return "number:" + (pcreCount + 1 + sign * value);
        }
        if (first == '+') {
          return "number:" + (pcreCount + value);
        }
        return "number:" + value;
      }
      return "name:" + body;
    }

    private String resolve(String reference) {
      List<Integer> targets = new ArrayList<>();
      if (reference.startsWith("name:")) {
        String name = reference.substring(5);
        for (Map.Entry<Integer, String> entry : names.entrySet()) {
          if (entry.getValue().equals(name)) {
            targets.addAll(javaGroups.get(entry.getKey()));
          }
        }
      } else if (reference.startsWith("number:")) {
        int number = Integer.parseInt(reference.substring(7));
        if (number > 0 && number < javaGroups.size()) {
          targets.addAll(javaGroups.get(number));
        }
      } else {
        // \\digits: a backreference when below 10, led by 8 or 9, or naming an existing group;
        // otherwise up to three octal digits (PCRE2 pattern syntax, "Non-printing characters").
        String digits = reference.substring(7);
        long number = digits.length() > 9 ? Long.MAX_VALUE : Long.parseLong(digits);
        if (number < 10 || digits.charAt(0) == '8' || digits.charAt(0) == '9'
            || number < javaGroups.size()) {
          if (number < javaGroups.size()) {
            targets.addAll(javaGroups.get((int) number));
          }
        } else {
          int octal = 0;
          while (octal < Math.min(3, digits.length())
              && digits.charAt(octal) >= '0' && digits.charAt(octal) <= '7') {
            octal++;
          }
          return "\\0" + digits.substring(0, octal) + digits.substring(octal);
        }
      }
      if (targets.isEmpty()) {
        throw new PatternSyntaxException("reference to non-existent subpattern", source, 0);
      }
      StringBuilder alternatives = new StringBuilder("(?:");
      for (int target = 0; target < targets.size(); target++) {
        if (target > 0) alternatives.append('|');
        alternatives.append('\\').append(targets.get(target));
      }
      return alternatives.append(')').toString();
    }
  }

  private static void checkQuantifierCount(String source, Matcher quantifier, int group) {
    int count = 0;
    for (int index = quantifier.start(group); index < quantifier.end(group); index++) {
      count = 10 * count + source.charAt(index) - '0';
      if (count > MAX_QUANTIFIER_COUNT) {
        throw new PatternSyntaxException("Quantifier count exceeds 65535", source, index);
      }
    }
  }

  private static BuiltinResult invalidArgument() {
    return BuiltinResult.error(ErrorValue.E_INVARG);
  }

  private record CacheKey(String pattern, boolean caseMatters) {}

  private static final class CacheEntry {
    private long hits;
    private final Pattern pattern;
    private final Translation translation;

    private CacheEntry(Pattern pattern, Translation translation) {
      this.pattern = pattern;
      this.translation = translation;
    }
  }

  /**
   * A PCRE pattern rewritten for java.util.regex. Every PCRE capture becomes a plain Java group;
   * a PCRE group number can own several Java groups when branch resets (?|...) reuse it.
   */
  private record Translation(
      String source, List<List<Integer>> javaGroups, Map<Integer, String> names) {
    int captureCount() {
      return javaGroups.size() - 1;
    }

    /** The Java group that set PCRE group {@code group} in this match, or -1 when it is unset. */
    int participating(java.util.regex.MatchResult result, int group) {
      if (group >= javaGroups.size()) {
        return -1;
      }
      for (int javaGroup : javaGroups.get(group)) {
        if (result.start(javaGroup) >= 0) {
          return javaGroup;
        }
      }
      return -1;
    }
  }

  private record Substitution(
      String pattern, String replacement, boolean global, boolean insensitive) {
    private static @Nullable Substitution parse(String command) {
      if (command.length() < 4 || command.charAt(0) != 's') {
        return null;
      }
      char delimiter = command.charAt(1);
      int patternEnd = findDelimiter(command, 2, delimiter);
      if (patternEnd < 0) {
        return null;
      }
      int replacementEnd = findDelimiter(command, patternEnd + 1, delimiter);
      if (replacementEnd < 0) {
        return null;
      }
      String flags = command.substring(replacementEnd + 1);
      if (!flags.chars().allMatch(flag -> flag == 'g' || flag == 'i')) {
        return null;
      }
      return new Substitution(
          command.substring(2, patternEnd),
          command.substring(patternEnd + 1, replacementEnd),
          flags.indexOf('g') >= 0,
          flags.indexOf('i') >= 0);
    }

    private static int findDelimiter(String command, int start, char delimiter) {
      boolean escaped = false;
      for (int index = start; index < command.length(); index++) {
        char current = command.charAt(index);
        if (escaped) {
          escaped = false;
        } else if (current == '\\') {
          escaped = true;
        } else if (current == delimiter) {
          return index;
        }
      }
      return -1;
    }
  }
}
