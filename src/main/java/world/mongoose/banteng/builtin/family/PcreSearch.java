package world.mongoose.banteng.builtin.family;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Searches one subject with java.util.regex under PCRE2's match limit, so that no pattern can hold
 * the server. Toast allows ten million backtracking steps from each start position (pcre_moo.cc
 * init_global_match_context); a step here is one character read.
 */
final class PcreSearch {
  /** pcre2_get_error_message for PCRE2_ERROR_MATCHLIMIT and PCRE2_ERROR_DEPTHLIMIT. */
  private static final String MATCH_LIMIT_ERROR = "match limit exceeded (-47)";
  private static final String DEPTH_LIMIT_ERROR = "matching depth limit exceeded (-53)";

  private static final long MATCH_LIMIT = 10_000_000L;

  private final Subject subject;
  private final Matcher matcher;

  PcreSearch(Pattern pattern, String subject) {
    this.subject = new Subject(subject);
    matcher = pattern.matcher(this.subject);
    matcher.useTransparentBounds(true);
    matcher.useAnchoringBounds(false);
  }

  /**
   * Compiles a pattern to backtrack as PCRE2 does. A reference to a group switches off the memo
   * java.util.regex keeps of a loop's failed positions, without which a search that Toast gives up
   * could end. At the start of a match group 1 is unset, so the reference changes no result.
   */
  static Pattern compile(String source, int flags) {
    Pattern pattern = Pattern.compile(source, flags);
    return source.indexOf('(') < 0 ? pattern : Pattern.compile("(?!\\1)" + source, flags);
  }

  /** The last match. */
  Matcher matcher() {
    return matcher;
  }

  /** Finds the first match that starts at {@code offset} or later. */
  boolean find(int offset) throws MatchLimitException {
    try {
      subject.allow();
      return matcher.find(offset);
    } catch (ReadLimitException spentOnAllStartsTogether) {
      // The limit is for each start position, which find() does not show.
      return findFromEachStart(offset);
    } catch (StackOverflowError deep) {
      throw new MatchLimitException(DEPTH_LIMIT_ERROR);
    }
  }

  private boolean findFromEachStart(int offset) throws MatchLimitException {
    try {
      for (int start = offset; start <= subject.length(); start++) {
        subject.allow();
        matcher.region(start, subject.length());
        if (matcher.lookingAt()) {
          return true;
        }
      }
      return false;
    } catch (ReadLimitException limit) {
      throw new MatchLimitException(MATCH_LIMIT_ERROR);
    } catch (StackOverflowError deep) {
      throw new MatchLimitException(DEPTH_LIMIT_ERROR);
    }
  }

  static final class MatchLimitException extends Exception {
    private static final long serialVersionUID = 1L;

    private MatchLimitException(String error) {
      super(error, null, false, false);
    }
  }

  private static final class ReadLimitException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private ReadLimitException() {
      super(null, null, false, false);
    }
  }

  /** The subject text, which counts the reads the matcher makes. */
  private static final class Subject implements CharSequence {
    private final String text;
    private long reads;

    private Subject(String text) {
      this.text = text;
    }

    /** Scanning a long subject is not backtracking, so its length adds to the limit. */
    private void allow() {
      reads = MATCH_LIMIT + 4L * text.length();
    }

    @Override
    public char charAt(int index) {
      if (--reads < 0) {
        throw new ReadLimitException();
      }
      return text.charAt(index);
    }

    @Override
    public int length() {
      return text.length();
    }

    @Override
    public CharSequence subSequence(int start, int end) {
      return text.substring(start, end);
    }

    @Override
    public String toString() {
      return text;
    }
  }
}
