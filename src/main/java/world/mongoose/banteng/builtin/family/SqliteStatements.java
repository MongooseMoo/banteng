package world.mongoose.banteng.builtin.family;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits SQL text at the statement boundaries {@code sqlite3_exec} steps through.
 *
 * <p>JDBC prepares only the first statement of a string and does not expose SQLite's unparsed
 * tail, so the boundaries come from the state machine of SQLite 3.45.1's {@code
 * sqlite3_complete()} (src/complete.c): a top-level semicolon ends a statement, except that a
 * {@code CREATE TRIGGER} statement ends only at {@code ;END;}.
 */
final class SqliteStatements {
  private static final int SEMI = 0;
  private static final int WHITESPACE = 1;
  private static final int OTHER = 2;
  private static final int EXPLAIN = 3;
  private static final int CREATE = 4;
  private static final int TEMP = 5;
  private static final int TRIGGER = 6;
  private static final int END = 7;
  private static final int START = 1;

  private static final int[][] TRANSITIONS = {
    // SEMI WS OTHER EXPLAIN CREATE TEMP TRIGGER END
    {1, 0, 2, 3, 4, 2, 2, 2}, // 0 INVALID
    {1, 1, 2, 3, 4, 2, 2, 2}, // 1 START
    {1, 2, 2, 2, 2, 2, 2, 2}, // 2 NORMAL
    {1, 3, 3, 2, 4, 2, 2, 2}, // 3 EXPLAIN
    {1, 4, 2, 2, 2, 4, 5, 2}, // 4 CREATE
    {6, 5, 5, 5, 5, 5, 5, 5}, // 5 TRIGGER
    {6, 6, 5, 5, 5, 5, 5, 7}, // 6 SEMI
    {1, 7, 5, 5, 5, 5, 5, 5}, // 7 END
  };

  private SqliteStatements() {}

  /** Each statement's text including its terminating semicolon, then any unterminated tail. */
  static List<String> split(String sql) {
    int nul = sql.indexOf('\0');
    String text = nul < 0 ? sql : sql.substring(0, nul);
    List<String> statements = new ArrayList<>();
    int state = 0;
    int statementStart = 0;
    int index = 0;
    while (index < text.length()) {
      char current = text.charAt(index);
      int token;
      int next = index + 1;
      switch (current) {
        case ';' -> token = SEMI;
        case ' ', '\r', '\t', '\n', '\f' -> token = WHITESPACE;
        case '/' -> {
          if (!text.startsWith("/*", index)) {
            token = OTHER;
          } else {
            int close = text.indexOf("*/", index + 2);
            next = close < 0 ? text.length() : close + 2;
            token = WHITESPACE;
          }
        }
        case '-' -> {
          if (!text.startsWith("--", index)) {
            token = OTHER;
          } else {
            int newline = text.indexOf('\n', index);
            next = newline < 0 ? text.length() : newline + 1;
            token = WHITESPACE;
          }
        }
        case '[', '`', '"', '\'' -> {
          char closing = current == '[' ? ']' : current;
          int close = text.indexOf(closing, index + 1);
          next = close < 0 ? text.length() : close + 1;
          token = OTHER;
        }
        default -> {
          if (isIdentifierCharacter(current)) {
            int end = index + 1;
            while (end < text.length() && isIdentifierCharacter(text.charAt(end))) {
              end++;
            }
            token = keyword(text.substring(index, end));
            next = end;
          } else {
            token = OTHER;
          }
        }
      }
      state = TRANSITIONS[state][token];
      index = next;
      if (token == SEMI && state == START) {
        statements.add(text.substring(statementStart, index));
        statementStart = index;
      }
    }
    if (statementStart < text.length()) {
      statements.add(text.substring(statementStart));
    }
    return statements;
  }

  private static int keyword(String word) {
    if (word.equalsIgnoreCase("create")) return CREATE;
    if (word.equalsIgnoreCase("trigger")) return TRIGGER;
    if (word.equalsIgnoreCase("temp") || word.equalsIgnoreCase("temporary")) return TEMP;
    if (word.equalsIgnoreCase("end")) return END;
    if (word.equalsIgnoreCase("explain")) return EXPLAIN;
    return OTHER;
  }

  /** SQLite's IdChar: ASCII letters, digits, '_', '$', and every non-ASCII character. */
  private static boolean isIdentifierCharacter(char value) {
    return (value >= 'a' && value <= 'z')
        || (value >= 'A' && value <= 'Z')
        || (value >= '0' && value <= '9')
        || value == '_'
        || value == '$'
        || value >= 0x80;
  }
}
