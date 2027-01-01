package world.mongoose.banteng.world;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.value.ValueSemantics;

/** An object's verbs in definition order, with an index of their names made at first need. */
final class WorldVerbs extends AbstractList<WorldVerb> implements RandomAccess {
  /** Objects with fewer verbs are searched without an index. */
  private static final int INDEXED_SIZE = 6;
  private static final int[] NONE = {};

  /** The verbs with each whole name, and those with a name that has an abbreviation point. */
  private static final class Index {
    private final Map<String, int[]> whole;
    private final int[] starred;

    private Index(Map<String, int[]> whole, int[] starred) {
      this.whole = whole;
      this.starred = starred;
    }
  }

  private final List<WorldVerb> verbs;
  // Threads that race to make this make equal ones.
  private volatile @Nullable Index index;

  private WorldVerbs(List<WorldVerb> verbs) {
    this.verbs = List.copyOf(verbs);
  }

  static WorldVerbs copyOf(List<WorldVerb> verbs) {
    return verbs instanceof WorldVerbs owned ? owned : new WorldVerbs(verbs);
  }

  /** The first verb from {@code from} on that a lowercase word names, or -1. */
  int find(String word, int from) {
    if (verbs.size() < INDEXED_SIZE) {
      for (int position = from; position < verbs.size(); position++) {
        if (matches(verbs.get(position).namesValue(), word)) return position;
      }
      return -1;
    }
    Index made = index;
    if (made == null) {
      made = makeIndex();
      index = made;
    }
    int found = -1;
    for (int position : made.whole.getOrDefault(word, NONE)) {
      if (position >= from) {
        found = position;
        break;
      }
    }
    for (int position : made.starred) {
      if (found >= 0 && position >= found) break;
      if (position >= from && matches(verbs.get(position).namesValue(), word)) return position;
    }
    return found;
  }

  private Index makeIndex() {
    Map<String, int[]> whole = new HashMap<>();
    int[] starred = NONE;
    for (int position = 0; position < verbs.size(); position++) {
      boolean star = false;
      String names = verbs.get(position).names();
      // A space before the first name is an empty name, which an empty word matches.
      if (names.startsWith(" ")) whole.merge("", new int[] {position}, WorldVerbs::join);
      for (String name : names.split(" ", -1)) {
        if (name.indexOf('*') >= 0) {
          star = true;
        } else if (!name.isEmpty()) {
          char[] folded = name.toCharArray();
          for (int at = 0; at < folded.length; at++) folded[at] = lowerLatin1(folded[at]);
          whole.merge(new String(folded), new int[] {position}, WorldVerbs::join);
        }
      }
      if (star) starred = join(starred, new int[] {position});
    }
    return new Index(whole, starred);
  }

  private static int[] join(int[] first, int[] second) {
    int[] joined = Arrays.copyOf(first, first.length + second.length);
    System.arraycopy(second, 0, joined, first.length, second.length);
    return joined;
  }

  /**
   * Toast utils.cc verbcasecmp, in place over the verb's names: every '*' in a name is an
   * abbreviation point (the name matches once the word ends after one), and a '*' ending a
   * name accepts any suffix.
   */
  private static boolean matches(StringValue names, String word) {
    int length = names.length();
    int words = word.length();
    int v = 0;
    while (v < length) {
      int w = 0;
      boolean starSeen = false;
      boolean starAtEnd = false;
      while (true) {
        while (v < length && names.byteAt(v) == '*') {
          v++;
          starSeen = true;
          starAtEnd = v >= length || names.byteAt(v) == ' ';
        }
        if (v >= length
            || names.byteAt(v) == ' '
            || w >= words
            || lowerLatin1(names.byteAt(v)) != word.charAt(w)) {
          break;
        }
        w++;
        v++;
      }
      boolean nameEnded = v >= length || names.byteAt(v) == ' ';
      if (w >= words ? starSeen || nameEnded : starAtEnd) {
        return true;
      }
      while (v < length && names.byteAt(v) != ' ') v++;
      while (v < length && names.byteAt(v) == ' ') v++;
    }
    return false;
  }

  /** The Locale.ROOT lowercase of one Latin-1 character, as String.toLowerCase gives it. */
  private static char lowerLatin1(int code) {
    return code < 0x80 ? (char) ValueSemantics.foldAscii(code) : Character.toLowerCase((char) code);
  }

  @Override
  public WorldVerb get(int position) {
    return verbs.get(position);
  }

  @Override
  public int size() {
    return verbs.size();
  }
}
