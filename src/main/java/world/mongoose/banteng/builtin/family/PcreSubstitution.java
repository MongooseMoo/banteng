package world.mongoose.banteng.builtin.family;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** A parsed Perl-style s/// command, following ToastStunt dependencies/pcrs.c. */
record PcreSubstitution(
    String pattern, String template, int flags, boolean global, boolean trivial) {
  /** pcrs.h PCRS_MAX_SUBMATCHES, less the slot after the last reference. */
  private static final int MAX_REFERENCES = 32;
  /**
   * The references pcrs.c keeps for $` and $' (PCRS_MAX_SUBMATCHES and the one after it), which
   * also take the place of groups 33 and 34.
   */
  static final int BEFORE_MATCH = 33;
  static final int AFTER_MATCH = 34;
  private static final Pattern QUANTIFIER = Pattern.compile("[*+?]|\\{[0-9]+(?:,[0-9]*)?\\}");

  /**
   * pcrs_compile_command. The command letter is never checked, but it counts as a delimiter when
   * it equals the one after it. Null is a syntax error.
   */
  static @Nullable PcreSubstitution parse(String command) {
    if (command.length() < 4) {
      return null;
    }
    char delimiter = command.charAt(1);
    List<StringBuilder> tokens = new ArrayList<>(List.of(new StringBuilder()));
    boolean quoted = false;
    for (int index = 0; index < command.length(); index++) {
      char current = command.charAt(index);
      if (current == delimiter && !quoted) {
        if (tokens.size() == 4) {
          return null;
        }
        tokens.add(new StringBuilder());
        continue;
      }
      if (current == '\\' && !quoted) {
        quoted = true;
        if (index + 1 < command.length() && command.charAt(index + 1) == delimiter) {
          continue;
        }
      } else {
        quoted = false;
      }
      tokens.getLast().append(current);
    }
    if (tokens.size() != 4) {
      return null;
    }
    return compile(tokens.get(1).toString(), tokens.get(2).toString(), tokens.get(3).toString());
  }

  /** pcrs_parse_perl_options; letters it does not know are ignored. */
  private static PcreSubstitution compile(String pattern, String template, String options) {
    int flags = Pattern.UNIX_LINES;
    if (options.indexOf('i') >= 0) {
      flags |= Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
    }
    if (options.indexOf('m') >= 0) {
      flags |= Pattern.MULTILINE;
    }
    if (options.indexOf('s') >= 0) {
      flags |= Pattern.DOTALL;
    }
    String source = options.indexOf('x') >= 0 ? withoutExtendedSpace(pattern) : pattern;
    return new PcreSubstitution(
        options.indexOf('U') >= 0 ? ungreedy(source) : source, template, flags,
        options.indexOf('g') >= 0, options.indexOf('T') >= 0);
  }

  /**
   * PCRE2_EXTENDED: space and # comments outside a class are ignored. Each becomes an empty
   * (?#) comment, which still separates the tokens around it.
   */
  private static String withoutExtendedSpace(String pattern) {
    StringBuilder result = new StringBuilder(pattern.length());
    for (int index = 0; index < pattern.length(); ) {
      int end = literalEnd(pattern, index);
      if (end > index) {
        result.append(pattern, index, end);
        index = end;
        continue;
      }
      char current = pattern.charAt(index++);
      if (current == '#') {
        int newline = pattern.indexOf('\n', index);
        index = newline < 0 ? pattern.length() : newline + 1;
        result.append("(?#)");
      } else if (" \t\n\u000b\f\r".indexOf(current) >= 0) {
        result.append("(?#)");
      } else {
        result.append(current);
      }
    }
    return result.toString();
  }

  /** PCRE2_UNGREEDY: a quantifier is lazy unless a question mark follows it. */
  private static String ungreedy(String pattern) {
    StringBuilder result = new StringBuilder(pattern.length());
    Matcher quantifier = QUANTIFIER.matcher(pattern);
    for (int index = 0; index < pattern.length(); ) {
      int end = literalEnd(pattern, index);
      if (end == index
          && (pattern.startsWith("(?", index) || pattern.startsWith("(*", index))) {
        end = index + 2;
      }
      if (end > index) {
        result.append(pattern, index, end);
        index = end;
      } else if (quantifier.region(index, pattern.length()).lookingAt()) {
        result.append(quantifier.group());
        index = quantifier.end();
        if (pattern.startsWith("?", index)) {
          index++;
        } else if (pattern.startsWith("+", index)) {
          result.append('+');
          index++;
        } else {
          result.append('?');
        }
      } else {
        result.append(pattern.charAt(index++));
      }
    }
    return result.toString();
  }

  /** The end of the escape, \Q..\E run, comment or class at {@code index}, or {@code index}. */
  private static int literalEnd(String pattern, int index) {
    if (pattern.startsWith("\\Q", index)) {
      int end = pattern.indexOf("\\E", index + 2);
      return end < 0 ? pattern.length() : end + 2;
    }
    if (pattern.charAt(index) == '\\') {
      if (index + 1 < pattern.length() && "gkNopPx".indexOf(pattern.charAt(index + 1)) >= 0
          && pattern.startsWith("{", index + 2)) {
        int end = pattern.indexOf('}', index);
        return end < 0 ? pattern.length() : end + 1;
      }
      return Math.min(index + 2, pattern.length());
    }
    if (pattern.startsWith("(?#", index)) {
      int end = pattern.indexOf(')', index);
      return end < 0 ? pattern.length() : end + 1;
    }
    if (pattern.charAt(index) != '[') {
      return index;
    }
    int position = index + 1;
    if (pattern.startsWith("^", position)) {
      position++;
    }
    if (pattern.startsWith("]", position)) {
      position++;
    }
    while (position < pattern.length() && pattern.charAt(position) != ']') {
      int posix = pattern.startsWith("[:", position) ? pattern.indexOf(":]", position + 2) : -1;
      position = posix > 0 ? posix + 2 : position + (pattern.charAt(position) == '\\' ? 2 : 1);
    }
    return Math.min(position + 1, pattern.length());
  }

  /**
   * pcrs_compile_replacement: literal strings and references (Integer), which are PCRE
   * group numbers or {@link #BEFORE_MATCH} and {@link #AFTER_MATCH}, or null when a
   * reference is out of range.
   */
  @Nullable List<Object> replacement(int groupCount) {
    if (trivial) {
      return List.of(template);
    }
    List<Object> parts = new ArrayList<>();
    StringBuilder text = new StringBuilder(template.length());
    int references = 0;
    boolean quoted = false;
    for (int index = 0; index < template.length(); ) {
      char current = template.charAt(index);
      char next = index + 1 < template.length() ? template.charAt(index + 1) : '\0';
      if (current == '\\' && !quoted) {
        int escape = "tnrfae0".indexOf(next);
        if (next != '\0' && escape >= 0) {
          text.append("\t\n\r\f\u0007\u001b\0".charAt(escape));
          index += 2;
        } else if (next == 'x' && hexDigit(index + 2) >= 0 && hexDigit(index + 3) >= 0) {
          text.append((char) (16 * hexDigit(index + 2) + hexDigit(index + 3)));
          index += 4;
        } else {
          quoted = true;
          index++;
        }
        continue;
      }
      if (current == '$' && !quoted && ((next >= '0' && next <= '9') || "'`+&".indexOf(next) >= 0)) {
        if (++references > MAX_REFERENCES) {
          return null;
        }
        parts.add(text.toString());
        text.setLength(0);
        index += 2;
        int reference;
        if (next >= '0' && next <= '9') {
          int group = next - '0';
          while (index < template.length()
              && template.charAt(index) >= '0' && template.charAt(index) <= '9') {
            group = Math.min(10 * group + template.charAt(index++) - '0', groupCount + 1);
          }
          if (group > groupCount) {
            return null;
          }
          reference = group;
        } else {
          reference = switch (next) {
            case '+' -> groupCount;
            case '`' -> BEFORE_MATCH;
            case '\'' -> AFTER_MATCH;
            default -> 0;
          };
        }
        if (reference > AFTER_MATCH) {
          return null;
        }
        parts.add(reference);
        continue;
      }
      text.append(current);
      quoted = false;
      index++;
    }
    parts.add(text.toString());
    return parts;
  }

  private int hexDigit(int index) {
    return index < template.length() && template.charAt(index) < 0x80
        ? Character.digit(template.charAt(index), 16) : -1;
  }
}
