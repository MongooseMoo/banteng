package world.mongoose.banteng.builtin.family;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.PatternSyntaxException;
import org.jspecify.annotations.Nullable;

/**
 * PCRE2 10.42's fixed-length lookbehind rule, which Toast links.
 *
 * <p>Each top-level branch of a lookbehind must match a fixed number of characters, and every
 * group nested inside it must have branches of one length. Java accepts bounded variable-width
 * lookbehinds and rejects every backreference inside one, so this pass rejects what PCRE2 rejects
 * and rewrites each fixed-length backreference inside a lookbehind into an equivalent fixed-width
 * lookahead that Java accepts. It also drops (?#...) comments. The returned source is still PCRE
 * syntax.
 */
final class PcreLookbehind {
  private static final int VARIABLE = -1;

  private final String source;
  private final StringBuilder output;
  private final Map<Integer, Integer> groupLengths = new HashMap<>();
  private final Map<String, Integer> groupNumbers = new HashMap<>();
  private int position;
  private int groupCount;
  private int lookbehindDepth;
  /** Where the innermost lookbehind whose width counts here starts, or -1 outside one. */
  private int fixedFrom = -1;

  /** PCRE2 error 125, whose description and index are PCRE2's own message and offset. */
  static final class VariableWidthException extends PatternSyntaxException {
    private static final long serialVersionUID = 1L;

    private VariableWidthException(String pattern, int offset) {
      super("lookbehind assertion is not fixed length", pattern, offset);
    }
  }

  private PcreLookbehind(String source) {
    this.source = source;
    this.output = new StringBuilder(source.length());
  }

  static String check(String source) {
    PcreLookbehind checker = new PcreLookbehind(source);
    while (checker.position < source.length()) {
      checker.alternation();
      if (checker.position < source.length()) {
        // An unmatched ')' is left for the regular-expression compiler to report.
        checker.copy(1);
      }
    }
    return checker.output.toString();
  }

  /** Parses branches up to an unconsumed ')' or the end, returning each branch's length. */
  private List<Integer> alternation() {
    List<Integer> branches = new ArrayList<>();
    branches.add(sequence());
    while (peek('|')) {
      copy(1);
      branches.add(sequence());
    }
    return branches;
  }

  private int sequence() {
    int length = 0;
    skipComments();
    while (position < source.length() && !peek('|') && !peek(')')) {
      // PCRE2 ignores a lookahead's quantifier, but not that of any other empty item.
      boolean lookahead = isLookahead();
      int width = quantified(item());
      length = lookahead ? length : add(length, width);
      if (length == VARIABLE && fixedFrom >= 0) {
        throw new VariableWidthException(source, fixedFrom);
      }
      skipComments();
    }
    return length;
  }

  /**
   * Drops (?#...) comments, which PCRE2 10.42 removes while parsing and Java does not accept. A
   * quantifier after a comment still applies to the item before it, and a digit after one starts
   * a new literal rather than extending a preceding escape such as \1 or \01, so such a digit is
   * written as a hexadecimal escape.
   */
  private void skipComments() {
    boolean skipped = false;
    while (source.startsWith("(?#", position)) {
      int end = source.indexOf(')', position + 3);
      if (end < 0) {
        throw new PatternSyntaxException("missing ) after (?# comment", source, position);
      }
      position = end + 1;
      skipped = true;
    }
    if (skipped && position < source.length() && isDigit(source.charAt(position))) {
      output.append("\\x3");
    }
  }

  private int quantified(int length) {
    skipComments();
    if (position >= source.length()) {
      return length;
    }
    char current = source.charAt(position);
    int repeated;
    if (current == '?' || current == '*' || current == '+') {
      copy(1);
      repeated = VARIABLE;
    } else if (current == '{' && countedQuantifierEnd() > 0) {
      int end = countedQuantifierEnd();
      String body = source.substring(position + 1, end);
      copy(end + 1 - position);
      int comma = body.indexOf(',');
      if (comma < 0) {
        repeated = multiply(length, count(body));
      } else if (body.substring(0, comma).equals(body.substring(comma + 1))) {
        repeated = multiply(length, count(body.substring(0, comma)));
      } else {
        repeated = VARIABLE;
      }
    } else {
      return length;
    }
    if (peek('?') || peek('+')) {
      copy(1);
    }
    return repeated;
  }

  /** Index of the '}' closing a PCRE2 10.42 counted quantifier at the cursor, or -1. */
  private int countedQuantifierEnd() {
    int index = position + 1;
    int digits = 0;
    while (index < source.length() && isDigit(source.charAt(index))) {
      index++;
      digits++;
    }
    if (digits == 0) {
      return -1;
    }
    if (index < source.length() && source.charAt(index) == ',') {
      index++;
      while (index < source.length() && isDigit(source.charAt(index))) {
        index++;
      }
    }
    return index < source.length() && source.charAt(index) == '}' ? index : -1;
  }

  private int item() {
    char current = source.charAt(position);
    return switch (current) {
      case '\\' -> escape();
      case '[' -> characterClass();
      case '(' -> group();
      case '^', '$' -> {
        copy(1);
        yield 0;
      }
      default -> {
        // PCRE2 counts code points; a surrogate pair is one character.
        copy(Character.charCount(source.codePointAt(position)));
        yield 1;
      }
    };
  }

  private int escape() {
    if (position + 1 >= source.length()) {
      copy(1);
      return 1;
    }
    char escape = source.charAt(position + 1);
    return switch (escape) {
      case 'Q' -> {
        int end = source.indexOf("\\E", position + 2);
        int literalEnd = end < 0 ? source.length() : end;
        int length = literalEnd - (position + 2);
        copy((end < 0 ? source.length() : end + 2) - position);
        yield length;
      }
      case 'E' -> {
        copy(2);
        yield 0;
      }
      case 'b', 'B', 'A', 'z', 'Z', 'G', 'K' -> {
        copy(2);
        yield 0;
      }
      case 'R', 'X' -> {
        copy(2);
        yield VARIABLE;
      }
      case 'x', 'o', 'p', 'P', 'N' -> {
        if (position + 2 < source.length() && source.charAt(position + 2) == '{') {
          int end = source.indexOf('}', position + 3);
          copy((end < 0 ? source.length() : end + 1) - position);
        } else if (escape == 'x') {
          int end = position + 2;
          while (end < source.length() && end < position + 4 && isHex(source.charAt(end))) {
            end++;
          }
          copy(end - position);
        } else if (escape == 'p' || escape == 'P') {
          copy(Math.min(3, source.length() - position));
        } else {
          copy(2);
        }
        yield 1;
      }
      case 'c' -> {
        copy(Math.min(3, source.length() - position));
        yield 1;
      }
      case 'g' -> {
        yield backreference(gReference());
      }
      case 'k' -> {
        yield backreference(kReference());
      }
      default -> {
        if (escape == '0') {
          int end = position + 2;
          while (end < source.length() && end < position + 4 && isOctal(source.charAt(end))) {
            end++;
          }
          copy(end - position);
          yield 1;
        }
        if (isDigit(escape)) {
          yield backreference(numericReference());
        }
        copy(2);
        yield 1;
      }
    };
  }

  /** A parsed backreference: its text span, and the group it names, or -1 if unresolved. */
  private record Reference(int end, int group) {}

  private Reference numericReference() {
    int end = position + 1;
    long number = 0;
    while (end < source.length() && isDigit(source.charAt(end))) {
      number = Math.min(10 * number + source.charAt(end) - '0', Integer.MAX_VALUE);
      end++;
    }
    return new Reference(end, (int) number);
  }

  private Reference gReference() {
    int start = position + 2;
    boolean braced = start < source.length() && source.charAt(start) == '{';
    int nameStart = braced ? start + 1 : start;
    int end = nameStart;
    if (end < source.length() && (source.charAt(end) == '-' || source.charAt(end) == '+')) {
      end++;
    }
    while (end < source.length()
        && (braced ? source.charAt(end) != '}' : isDigit(source.charAt(end)))) {
      end++;
    }
    String reference = source.substring(nameStart, end);
    int close = braced && end < source.length() ? end + 1 : end;
    return new Reference(close, resolve(reference));
  }

  private Reference kReference() {
    int open = position + 2;
    if (open >= source.length()) {
      return new Reference(open, -1);
    }
    char closing = switch (source.charAt(open)) {
      case '<' -> '>';
      case '\'' -> '\'';
      case '{' -> '}';
      default -> '\0';
    };
    int end = closing == '\0' ? -1 : source.indexOf(closing, open + 1);
    if (end < 0) {
      return new Reference(open, -1);
    }
    return new Reference(end + 1, groupNumbers.getOrDefault(source.substring(open + 1, end), -1));
  }

  private int resolve(String reference) {
    if (reference.isEmpty()) {
      return -1;
    }
    try {
      int number = Integer.parseInt(reference);
      if (reference.charAt(0) == '-') {
        return groupCount + number + 1;
      }
      if (reference.charAt(0) == '+') {
        return groupCount + number;
      }
      return number;
    } catch (NumberFormatException named) {
      return groupNumbers.getOrDefault(reference, -1);
    }
  }

  private int backreference(Reference reference) {
    Integer known = groupLengths.get(reference.group());
    if (known == null && fixedFrom >= 0) {
      // PCRE2 finds the width of a group that follows; here it is not known yet.
      throw new PatternSyntaxException("reference to a later group", source, position);
    }
    int length = known == null ? VARIABLE : known;
    if (lookbehindDepth > 0 && length != VARIABLE) {
      output.append("(?:(?=\\").append(reference.group()).append(")[\\s\\S]{").append(length)
          .append("})");
      position = reference.end();
    } else {
      copy(reference.end() - position);
    }
    return length;
  }

  private int characterClass() {
    int index = position + 1;
    if (index < source.length() && source.charAt(index) == '^') {
      index++;
    }
    if (index < source.length() && source.charAt(index) == ']') {
      index++;
    }
    while (index < source.length() && source.charAt(index) != ']') {
      if (source.charAt(index) == '\\') {
        index += 2;
      } else if (source.startsWith("[:", index)) {
        int end = source.indexOf(":]", index + 2);
        index = end < 0 ? index + 1 : end + 2;
      } else {
        index++;
      }
    }
    copy(Math.min(index + 1, source.length()) - position);
    return 1;
  }

  private int group() {
    if (source.startsWith("(*", position)) {
      skipPastClose();
      return 0;
    }
    int enclosing = fixedFrom;
    if (isLookahead()) {
      copy(3);
      fixedFrom = -1;
      groupBody();
      fixedFrom = enclosing;
      return 0;
    }
    if (source.startsWith("(?<=", position) || source.startsWith("(?<!", position)) {
      fixedFrom = position;
      copy(4);
      lookbehindDepth++;
      groupBody();
      lookbehindDepth--;
      fixedFrom = enclosing;
      return 0;
    }
    if (source.startsWith("(?(", position)) {
      copy(2);
      if (source.startsWith("(?", position)) {
        group();
      } else {
        skipPastClose();
      }
      return equalLength(groupBody());
    }
    String name = captureName();
    if (name != null || !source.startsWith("(?", position)) {
      int number = ++groupCount;
      if (name != null) {
        groupNumbers.put(name, number);
        copy(nameEnd() + 1 - position);
      } else {
        copy(1);
      }
      int length = equalLength(groupBody());
      groupLengths.put(number, length);
      return length;
    }
    if (source.startsWith("(?P=", position)) {
      int end = source.indexOf(')', position);
      if (end > 0) {
        return backreference(new Reference(
            end + 1, groupNumbers.getOrDefault(source.substring(position + 4, end), -1)));
      }
    }
    if (isRecursion()) {
      // Java has no recursion and refuses the pattern, whatever width is returned.
      skipPastClose();
      return 0;
    }
    int colon = optionEnd();
    if (colon > 0 && source.charAt(colon) == ')') {
      copy(colon + 1 - position);
      return 0;
    }
    // (?: (?| (?> and (?flags: all group without capturing.
    copy(colon > 0 ? colon + 1 - position : Math.min(3, source.length() - position));
    return equalLength(groupBody());
  }

  /** Parses a group's branches and its closing ')'. */
  private List<Integer> groupBody() {
    List<Integer> branches = alternation();
    if (peek(')')) {
      copy(1);
    }
    return branches;
  }

  private @Nullable String captureName() {
    int start;
    if (source.startsWith("(?P<", position)) {
      start = position + 4;
    } else if ((source.startsWith("(?<", position) || source.startsWith("(?'", position))
        && position + 3 < source.length()
        && source.charAt(position + 3) != '='
        && source.charAt(position + 3) != '!') {
      start = position + 3;
    } else {
      return null;
    }
    int end = nameEnd();
    return end > start ? source.substring(start, end) : null;
  }

  private int nameEnd() {
    char closing = source.charAt(position + 2) == '\'' ? '\'' : '>';
    return source.indexOf(closing, position + 3);
  }

  private boolean isLookahead() {
    return source.startsWith("(?=", position) || source.startsWith("(?!", position);
  }

  private boolean isRecursion() {
    if (position + 2 >= source.length()) {
      return false;
    }
    char kind = source.charAt(position + 2);
    return kind == 'R' || kind == '&' || kind == '+' || kind == '-' || isDigit(kind)
        || source.startsWith("(?P>", position);
  }

  /** Index of the ':' or ')' ending an inline option setting such as (?i or (?-x, or -1. */
  private int optionEnd() {
    int index = position + 2;
    while (index < source.length()) {
      char current = source.charAt(index);
      if (current == ':' || current == ')') {
        return index;
      }
      if (!Character.isLetter(current) && current != '-' && current != '^') {
        return current == '|' || current == '>' ? index : -1;
      }
      index++;
    }
    return -1;
  }

  private void skipPastClose() {
    int end = source.indexOf(')', position);
    copy((end < 0 ? source.length() : end + 1) - position);
  }

  private static int equalLength(List<Integer> branches) {
    int first = branches.getFirst();
    for (int branch : branches) {
      if (branch != first) {
        return VARIABLE;
      }
    }
    return first;
  }

  private static int add(int left, int right) {
    if (left == VARIABLE || right == VARIABLE) {
      return VARIABLE;
    }
    return (int) Math.min((long) left + right, Integer.MAX_VALUE);
  }

  /** A decimal repeat count, capped so oversized counts reach the translator's own limit check. */
  private static long count(String digits) {
    long count = 0;
    for (int index = 0; index < digits.length(); index++) {
      count = Math.min(10 * count + digits.charAt(index) - '0', Integer.MAX_VALUE);
    }
    return count;
  }

  private static int multiply(int length, long count) {
    if (length == VARIABLE) {
      return VARIABLE;
    }
    return (int) Math.min(length * count, Integer.MAX_VALUE);
  }

  private boolean peek(char expected) {
    return position < source.length() && source.charAt(position) == expected;
  }

  private void copy(int count) {
    output.append(source, position, position + count);
    position += count;
  }

  private static boolean isDigit(char value) {
    return value >= '0' && value <= '9';
  }

  private static boolean isOctal(char value) {
    return value >= '0' && value <= '7';
  }

  private static boolean isHex(char value) {
    return isDigit(value) || (value >= 'a' && value <= 'f') || (value >= 'A' && value <= 'F');
  }
}
