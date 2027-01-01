package world.mongoose.banteng.world;

import java.util.List;

/** Persistent preposition codes, in ToastStunt db_verbs.cc order. Never reorder. */
public final class Prepositions {
  private Prepositions() {}

  public static final List<List<String>> ALIASES = List.of(
      List.of("with", "using"), List.of("at", "to"), List.of("in front of"),
      List.of("in", "inside", "into"), List.of("on top of", "on", "onto", "upon"),
      List.of("out of", "from inside", "from"), List.of("over"), List.of("through"),
      List.of("under", "underneath", "beneath"), List.of("behind"), List.of("beside"),
      List.of("for", "about"), List.of("is"), List.of("as"), List.of("off", "off of"));

  public static String format(int code) {
    return code == -1 ? "none" : code == -2 ? "any" : String.join("/", ALIASES.get(code));
  }

  /**
   * verbs.cc match_prep_spec: the code of a preposition argument, -1 for none, -2 for any, or
   * {@link Integer#MIN_VALUE} when it names no preposition.
   */
  public static int parse(String text) {
    if (text.equalsIgnoreCase("none")) {
      return -1;
    }
    if (text.equalsIgnoreCase("any")) {
      return -2;
    }
    String name = text.startsWith("#") ? text.substring(1) : text;
    if (!name.isEmpty() && name.chars().allMatch(c -> c >= '0' && c <= '9')) {
      return number(name);
    }
    int slash = name.indexOf('/');
    List<String> words = CommandWords.split(slash < 0 ? name : name.substring(0, slash));
    for (int code = 0; code < ALIASES.size(); code++) {
      for (String alias : ALIASES.get(code)) {
        if (alias.equalsIgnoreCase(String.join(" ", words))
            && CommandWords.split(alias).size() == words.size()) {
          return code;
        }
      }
    }
    return Integer.MIN_VALUE;
  }

  private static int number(String digits) {
    try {
      int code = Integer.parseInt(digits);
      return code < ALIASES.size() ? code : Integer.MIN_VALUE;
    } catch (NumberFormatException tooLarge) {
      return Integer.MIN_VALUE;
    }
  }
}
