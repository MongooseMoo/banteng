package world.mongoose.banteng.world;

import java.util.ArrayList;
import java.util.List;

/** Splits a command line or a preposition into words, following ToastStunt parse_cmd.cc. */
public final class CommandWords {
  private CommandWords() {}

  /** Port of parse_into_words: only spaces delimit, and escaping consumes the next character. */
  public static List<String> split(String input) {
    List<String> words = new ArrayList<>();
    boolean inQuotes = false;
    int index = 0;
    while (index < input.length() && input.charAt(index) == ' ') {
      index++;
    }
    while (index < input.length()) {
      StringBuilder word = new StringBuilder();
      while (index < input.length() && (inQuotes || input.charAt(index) != ' ')) {
        char character = input.charAt(index++);
        if (character == '"') {
          inQuotes = !inQuotes;
        } else if (character == '\\') {
          if (index < input.length()) {
            word.append(input.charAt(index++));
          }
        } else {
          word.append(character);
        }
      }
      while (index < input.length() && input.charAt(index) == ' ') {
        index++;
      }
      words.add(word.toString());
    }
    return List.copyOf(words);
  }
}
