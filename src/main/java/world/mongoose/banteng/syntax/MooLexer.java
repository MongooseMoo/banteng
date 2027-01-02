package world.mongoose.banteng.syntax;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.syntax.MooParser.OldKeyword;

/** The single lexer for stored and dynamically compiled MOO source. */
final class MooLexer {
  private static final Set<String> ERROR_NAMES = Set.of(
      "E_NONE", "E_TYPE", "E_DIV", "E_PERM", "E_PROPNF", "E_VERBNF", "E_VARNF",
      "E_INVIND", "E_RECMOVE", "E_MAXREC", "E_RANGE", "E_ARGS", "E_NACC", "E_INVARG",
      "E_QUOTA", "E_FLOAT", "E_FILE", "E_EXEC", "E_INTRPT");
  /**
   * The error names added after database version 4, the oldest read here, with the language
   * version that made each a keyword (Toast keywords.gperf, version.h).
   */
  private static final Map<String, Integer> NEW_ERROR_NAMES =
      Map.of("E_FILE", 8, "E_EXEC", 9, "E_INTRPT", 10);

  enum TokenKind {
    EOF,
    /** A token Toast reports and then ends the program at; its lexeme is the message. */
    MALFORMED,
    IDENTIFIER,
    INTEGER,
    FLOAT,
    STRING,
    UNCLOSED_STRING,
    OBJECT,
    ERROR,
    IF,
    ELSEIF,
    ELSE,
    ENDIF,
    WHILE,
    ENDWHILE,
    FOR,
    IN,
    ENDFOR,
    BREAK,
    CONTINUE,
    FORK,
    ENDFORK,
    TRY,
    EXCEPT,
    FINALLY,
    ENDTRY,
    RETURN,
    ANY,
    LEFT_PAREN,
    RIGHT_PAREN,
    LEFT_BRACE,
    RIGHT_BRACE,
    LEFT_BRACKET,
    RIGHT_BRACKET,
    COMMA,
    SEMICOLON,
    QUESTION,
    PIPE,
    DOT,
    RANGE,
    COLON,
    AT,
    DOLLAR,
    BACKTICK,
    APOSTROPHE,
    PLUS,
    MINUS,
    STAR,
    SLASH,
    PERCENT,
    CARET,
    TILDE,
    BANG,
    EQUAL,
    EQUAL_EQUAL,
    NOT_EQUAL,
    LESS_THAN,
    LESS_THAN_OR_EQUAL,
    GREATER_THAN,
    GREATER_THAN_OR_EQUAL,
    BIT_AND,
    BIT_OR,
    BIT_XOR,
    BIT_SHIFT_LEFT,
    BIT_SHIFT_RIGHT,
    AND_AND,
    OR_OR,
    FAT_ARROW,
    THIN_ARROW
  }

  record Token(
      TokenKind kind,
      String lexeme,
      int line,
      int column,
      int startOffset,
      int endOffset) {}

  private final String source;
  private final int languageVersion;
  private final OldKeyword oldKeyword;
  private int offset;
  private int line = 1;
  private int column = 1;

  MooLexer(String source) {
    this(source, Integer.MAX_VALUE, (line, word) -> {});
  }

  /** Reads source of a language version, telling {@code oldKeyword} of names later made keywords. */
  MooLexer(String source, int languageVersion, OldKeyword oldKeyword) {
    this.source = source;
    this.languageVersion = languageVersion;
    this.oldKeyword = oldKeyword;
  }

  Token next() {
    Token unclosedComment = skipIgnored();
    if (unclosedComment != null) {
      return unclosedComment;
    }
    int tokenLine = line;
    int tokenColumn = column;
    if (atEnd() || peek() > 0x7f) {
      return new Token(TokenKind.EOF, "", tokenLine, tokenColumn, offset, offset);
    }

    char current = advance();
    return switch (current) {
      case '(' -> token(TokenKind.LEFT_PAREN, tokenLine, tokenColumn);
      case ')' -> token(TokenKind.RIGHT_PAREN, tokenLine, tokenColumn);
      case '{' -> token(TokenKind.LEFT_BRACE, tokenLine, tokenColumn);
      case '}' -> token(TokenKind.RIGHT_BRACE, tokenLine, tokenColumn);
      case '[' -> token(TokenKind.LEFT_BRACKET, tokenLine, tokenColumn);
      case ']' -> token(TokenKind.RIGHT_BRACKET, tokenLine, tokenColumn);
      case ',' -> token(TokenKind.COMMA, tokenLine, tokenColumn);
      case ';' -> token(TokenKind.SEMICOLON, tokenLine, tokenColumn);
      case '?' -> token(TokenKind.QUESTION, tokenLine, tokenColumn);
      case ':' -> token(TokenKind.COLON, tokenLine, tokenColumn);
      case '.' ->
          match('.')
              ? token(TokenKind.RANGE, tokenLine, tokenColumn)
              : !atEnd() && isDigit(peek()) && (offset < 2 || source.charAt(offset - 2) != '.')
                  ? number(tokenLine, tokenColumn, true)
                  : token(TokenKind.DOT, tokenLine, tokenColumn);
      case '@' -> token(TokenKind.AT, tokenLine, tokenColumn);
      case '$' -> token(TokenKind.DOLLAR, tokenLine, tokenColumn);
      case '`' -> token(TokenKind.BACKTICK, tokenLine, tokenColumn);
      case '\'' -> token(TokenKind.APOSTROPHE, tokenLine, tokenColumn);
      case '+' -> token(TokenKind.PLUS, tokenLine, tokenColumn);
      case '-' ->
          token(match('>') ? TokenKind.THIN_ARROW : TokenKind.MINUS, tokenLine, tokenColumn);
      case '*' -> token(TokenKind.STAR, tokenLine, tokenColumn);
      case '/' -> token(TokenKind.SLASH, tokenLine, tokenColumn);
      case '%' -> token(TokenKind.PERCENT, tokenLine, tokenColumn);
      case '^' -> {
        if (!atEnd() && peek() == '.' && peekNext() != '.') {
          advance();
          yield token(TokenKind.BIT_XOR, tokenLine, tokenColumn);
        }
        yield token(TokenKind.CARET, tokenLine, tokenColumn);
      }
      case '~' -> token(TokenKind.TILDE, tokenLine, tokenColumn);
      case '!' -> token(match('=') ? TokenKind.NOT_EQUAL : TokenKind.BANG, tokenLine, tokenColumn);
      case '=' ->
          token(
              match('=')
                  ? TokenKind.EQUAL_EQUAL
                  : match('>') ? TokenKind.FAT_ARROW : TokenKind.EQUAL,
              tokenLine,
              tokenColumn);
      case '<' ->
          token(
              match('<')
                  ? TokenKind.BIT_SHIFT_LEFT
                  : match('=') ? TokenKind.LESS_THAN_OR_EQUAL : TokenKind.LESS_THAN,
              tokenLine,
              tokenColumn);
      case '>' ->
          token(
              match('>')
                  ? TokenKind.BIT_SHIFT_RIGHT
                  : match('=') ? TokenKind.GREATER_THAN_OR_EQUAL : TokenKind.GREATER_THAN,
              tokenLine,
              tokenColumn);
      case '&' -> {
        if (match('.')) {
          yield token(TokenKind.BIT_AND, tokenLine, tokenColumn);
        }
        require('&', tokenLine, tokenColumn);
        yield token(TokenKind.AND_AND, tokenLine, tokenColumn);
      }
      case '|' ->
          token(
              match('.') ? TokenKind.BIT_OR : match('|') ? TokenKind.OR_OR : TokenKind.PIPE,
              tokenLine,
              tokenColumn);
      case '"' -> string(tokenLine, tokenColumn);
      case '#' -> object(tokenLine, tokenColumn);
      default -> {
        if (isDigit(current)) {
          yield number(tokenLine, tokenColumn, false);
        }
        if (isIdentifierStart(current)) {
          yield identifier(tokenLine, tokenColumn);
        }
        throw error(tokenLine, tokenColumn, "unexpected character '" + current + "'");
      }
    };
  }

  private Token number(int tokenLine, int tokenColumn, boolean leadingDot) {
    while (!atEnd() && isDigit(peek())) {
      advance();
    }
    boolean floating = leadingDot;
    if (!leadingDot && !atEnd() && peek() == '.' && peekNext() != '.') {
      floating = true;
      advance();
      while (!atEnd() && isDigit(peek())) {
        advance();
      }
    }
    if (!atEnd() && (peek() == 'e' || peek() == 'E')) {
      int exponentDigit = offset + 1;
      if (exponentDigit < source.length()
          && (source.charAt(exponentDigit) == '+' || source.charAt(exponentDigit) == '-')) {
        exponentDigit++;
      }
      floating = true;
      advance();
      if (!atEnd() && (peek() == '+' || peek() == '-')) {
        advance();
      }
      if (exponentDigit >= source.length() || !isDigit(source.charAt(exponentDigit))) {
        return malformed(tokenLine, tokenColumn, "invalid float literal");
      }
      while (!atEnd() && isDigit(peek())) {
        advance();
      }
    }
    return token(floating ? TokenKind.FLOAT : TokenKind.INTEGER, tokenLine, tokenColumn);
  }

  private Token object(int tokenLine, int tokenColumn) {
    if (!atEnd() && peek() == '-') {
      advance();
    }
    int digitStart = offset;
    while (!atEnd() && isDigit(peek())) {
      advance();
    }
    if (digitStart == offset) {
      return malformed(tokenLine, tokenColumn, "object literal requires an object number");
    }
    return token(TokenKind.OBJECT, tokenLine, tokenColumn);
  }

  private Token string(int tokenLine, int tokenColumn) {
    int start = offset - 1;
    StringBuilder decoded = new StringBuilder();
    TokenKind kind = TokenKind.STRING;
    while (!atEnd() && peek() != '"') {
      if (peek() == '\\') {
        advance();
        if (atEnd()) break;
      }
      if (peek() == '\n') {
        // Toast consumes the newline as part of the unclosed token without counting a new line.
        offset++;
        column++;
        kind = TokenKind.UNCLOSED_STRING;
        break;
      }
      decoded.append(advance());
    }
    // Toast parser.y yylex: at a newline or EOF it reports "Missing quote" and still returns
    // the string token, so the parser goes on to the next token.
    if (kind == TokenKind.STRING) {
      if (atEnd()) {
        kind = TokenKind.UNCLOSED_STRING;
      } else {
        advance();
      }
    }
    return new Token(
        kind,
        decoded.toString(),
        tokenLine,
        tokenColumn,
        start,
        offset);
  }

  private Token identifier(int tokenLine, int tokenColumn) {
    while (!atEnd() && isIdentifierPart(peek())) {
      advance();
    }
    String lexeme = source.substring(tokenStart(tokenLine, tokenColumn), offset);
    String normalized = lexeme.toLowerCase(Locale.ROOT);
    TokenKind kind =
        switch (normalized) {
          case "if" -> TokenKind.IF;
          case "elseif" -> TokenKind.ELSEIF;
          case "else" -> TokenKind.ELSE;
          case "endif" -> TokenKind.ENDIF;
          case "while" -> TokenKind.WHILE;
          case "endwhile" -> TokenKind.ENDWHILE;
          case "for" -> TokenKind.FOR;
          case "in" -> TokenKind.IN;
          case "endfor" -> TokenKind.ENDFOR;
          case "break" -> TokenKind.BREAK;
          case "continue" -> TokenKind.CONTINUE;
          case "fork" -> TokenKind.FORK;
          case "endfork" -> TokenKind.ENDFORK;
          case "try" -> TokenKind.TRY;
          case "except" -> TokenKind.EXCEPT;
          case "finally" -> TokenKind.FINALLY;
          case "endtry" -> TokenKind.ENDTRY;
          case "return" -> TokenKind.RETURN;
          case "any" -> TokenKind.ANY;
          default -> isErrorName(lexeme) && !isOldName(lexeme)
              ? TokenKind.ERROR : TokenKind.IDENTIFIER;
        };
    return new Token(
        kind,
        kind == TokenKind.ERROR ? lexeme.toUpperCase(Locale.ROOT) : lexeme,
        tokenLine,
        tokenColumn,
        tokenStart(tokenLine, tokenColumn),
        offset);
  }

  private boolean isOldName(String lexeme) {
    if (NEW_ERROR_NAMES.getOrDefault(lexeme.toUpperCase(Locale.ROOT), 0) <= languageVersion) {
      return false;
    }
    oldKeyword.found(line, lexeme);
    return true;
  }

  static boolean isErrorName(String value) {
    return ERROR_NAMES.contains(value.toUpperCase(Locale.ROOT));
  }

  /** Skips blanks and comments, and returns what to report when a comment never ends. */
  private @Nullable Token skipIgnored() {
    boolean skipped;
    do {
      skipped = false;
      while (!atEnd() && (peek() == ' ' || (peek() >= '\t' && peek() <= '\r'))) {
        advance();
        skipped = true;
      }
      if (!atEnd() && peek() == '/' && peekNext() == '*') {
        int commentLine = line;
        int commentColumn = column;
        advanceInBlockComment();
        advanceInBlockComment();
        // Toast parser.y yylex reads the character after a '*' and, unless it is '/', goes on
        // after it, so the second star of "**/" does not begin the end of the comment.
        boolean closed = false;
        while (!closed && !atEnd()) {
          boolean star = peek() == '*';
          advanceInBlockComment();
          if (star && !atEnd()) {
            closed = peek() == '/';
            advanceInBlockComment();
          }
        }
        if (!closed) {
          return malformed(commentLine, commentColumn, "unterminated block comment");
        }
        skipped = true;
      }
    } while (skipped);
    return null;
  }

  private Token malformed(int tokenLine, int tokenColumn, String message) {
    return new Token(TokenKind.MALFORMED, message, tokenLine, tokenColumn, offset, offset);
  }

  private Token token(TokenKind kind, int tokenLine, int tokenColumn) {
    return new Token(
        kind,
        source.substring(tokenStart(tokenLine, tokenColumn), offset),
        tokenLine,
        tokenColumn,
        tokenStart(tokenLine, tokenColumn),
        offset);
  }

  private int tokenStart(int tokenLine, int tokenColumn) {
    if (tokenLine == line) {
      return offset - (column - tokenColumn);
    }
    throw error(tokenLine, tokenColumn, "tokens may not cross source lines");
  }

  private void require(char expected, int tokenLine, int tokenColumn) {
    if (!match(expected)) {
      throw error(tokenLine, tokenColumn, "expected '" + expected + "'");
    }
  }

  private boolean match(char expected) {
    if (atEnd() || peek() != expected) {
      return false;
    }
    advance();
    return true;
  }

  private char advance() {
    char current = source.charAt(offset++);
    if (current == '\n') {
      line++;
      column = 1;
    } else {
      column++;
    }
    return current;
  }

  private void advanceInBlockComment() {
    offset++;
    column++;
  }

  private char peek() {
    return source.charAt(offset);
  }

  private char peekNext() {
    return offset + 1 < source.length() ? source.charAt(offset + 1) : '\0';
  }

  private boolean atEnd() {
    return offset >= source.length();
  }

  private static boolean isDigit(char value) {
    return value >= '0' && value <= '9';
  }

  static boolean isIdentifierStart(char value) {
    return (value >= 'A' && value <= 'Z') || (value >= 'a' && value <= 'z') || value == '_';
  }

  static boolean isIdentifierPart(char value) {
    return isIdentifierStart(value) || isDigit(value);
  }

  private static MooParser.ParseException error(int line, int column, String message) {
    return new MooParser.ParseException(line, column, message);
  }
}
