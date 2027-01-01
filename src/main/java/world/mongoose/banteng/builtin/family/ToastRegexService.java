package world.mongoose.banteng.builtin.family;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.StringValue;

/**
 * Toast's legacy match()/rmatch() engine: pattern.cc's translate_pattern followed by a port of
 * regexpr.c (re_compile_pattern, re_compile_fastmap, re_match_2, re_search_2) with the syntax
 * pattern.cc selects, RE_CONTEXT_INDEP_OPS. Line references are to Toast's src/regexpr.c.
 */
final class ToastRegexService {
  /** Toast has no such limit; this one only keeps a pattern from holding the server for good. */
  private static final long MAX_CHARACTER_READS = 1_000_000_000L;

  // enum regexp_compiled_ops (regexpr.c:41)
  private static final int C_END = 0;
  private static final int C_BOL = 1;
  private static final int C_EOL = 2;
  private static final int C_SET = 3;
  private static final int C_EXACT = 4;
  private static final int C_ANYCHAR = 5;
  private static final int C_START_MEMORY = 6;
  private static final int C_END_MEMORY = 7;
  private static final int C_MATCH_MEMORY = 8;
  private static final int C_JUMP = 9;
  private static final int C_STAR_JUMP = 10;
  private static final int C_FAILURE_JUMP = 11;
  private static final int C_UPDATE_FAILURE_JUMP = 12;
  private static final int C_DUMMY_FAILURE_JUMP = 13;
  private static final int C_BEGBUF = 14;
  private static final int C_ENDBUF = 15;
  private static final int C_WORDBEG = 16;
  private static final int C_WORDEND = 17;
  private static final int C_WORDBOUND = 18;
  private static final int C_NOTWORDBOUND = 19;
  private static final int C_SYNTAXSPEC = 20;
  private static final int C_NOTSYNTAXSPEC = 21;

  // enum regexp_syntax_op (regexpr.c:69)
  private static final int R_END = 0;
  private static final int R_NORMAL = 1;
  private static final int R_ANYCHAR = 2;
  private static final int R_QUOTE = 3;
  private static final int R_BOL = 4;
  private static final int R_EOL = 5;
  private static final int R_OPTIONAL = 6;
  private static final int R_STAR = 7;
  private static final int R_PLUS = 8;
  private static final int R_OR = 9;
  private static final int R_OPENPAR = 10;
  private static final int R_CLOSEPAR = 11;
  private static final int R_MEMORY = 12;
  private static final int R_OPENSET = 14;
  private static final int R_BEGBUF = 15;
  private static final int R_ENDBUF = 16;
  private static final int R_WORDCHAR = 17;
  private static final int R_NOTWORDCHAR = 18;
  private static final int R_WORDBEG = 19;
  private static final int R_WORDEND = 20;
  private static final int R_WORDBOUND = 21;
  private static final int R_NOTWORDBOUND = 22;
  private static final int R_NUM_OPS = 23;

  private static final int NUM_LEVELS = 5;
  private static final int MAX_NESTING = 100;
  private static final int RE_NREGS = 100;
  private static final int INITIAL_FAILURES = 128;
  private static final int MAX_FAILURES = 100_000;
  private static final int SWORD = 1;

  private static final int[] PLAIN_OPS = new int[256];
  private static final int[] QUOTED_OPS = new int[256];
  private static final int[] PRECEDENCES = new int[R_NUM_OPS];
  private static final int[] SYNTAX = new int[256];
  private static final int[] CASEFOLD = new int[256];

  static {
    // re_compile_initialize (regexpr.c:142) for RE_CONTEXT_INDEP_OPS alone.
    for (int a = 'a'; a <= 'z'; a++) {
      SYNTAX[a] = SWORD;
    }
    for (int a = 'A'; a <= 'Z'; a++) {
      SYNTAX[a] = SWORD;
    }
    for (int a = '0'; a <= '9'; a++) {
      SYNTAX[a] = SWORD;
    }
    Arrays.fill(PLAIN_OPS, R_NORMAL);
    Arrays.fill(QUOTED_OPS, R_NORMAL);
    for (int a = '0'; a <= '9'; a++) {
      QUOTED_OPS[a] = R_MEMORY;
    }
    PLAIN_OPS['\\'] = R_QUOTE;
    QUOTED_OPS['('] = R_OPENPAR;
    QUOTED_OPS[')'] = R_CLOSEPAR;
    QUOTED_OPS['|'] = R_OR;
    PLAIN_OPS['*'] = R_STAR;
    PLAIN_OPS['+'] = R_PLUS;
    PLAIN_OPS['?'] = R_OPTIONAL;
    PLAIN_OPS['['] = R_OPENSET;
    PLAIN_OPS['^'] = R_BOL;
    PLAIN_OPS['$'] = R_EOL;
    PLAIN_OPS['.'] = R_ANYCHAR;
    QUOTED_OPS['w'] = R_WORDCHAR;
    QUOTED_OPS['W'] = R_NOTWORDCHAR;
    QUOTED_OPS['<'] = R_WORDBEG;
    QUOTED_OPS['>'] = R_WORDEND;
    QUOTED_OPS['b'] = R_WORDBOUND;
    QUOTED_OPS['B'] = R_NOTWORDBOUND;
    QUOTED_OPS['`'] = R_BEGBUF;
    QUOTED_OPS['\''] = R_ENDBUF;
    Arrays.fill(PRECEDENCES, 4);
    PRECEDENCES[R_OR] = 2;
    PRECEDENCES[R_BOL] = 3;
    PRECEDENCES[R_EOL] = 3;
    PRECEDENCES[R_CLOSEPAR] = 1;
    PRECEDENCES[R_END] = 0;
    // pattern.cc init_casefold_once: C-locale isupper/tolower.
    for (int a = 0; a < 256; a++) {
      CASEFOLD[a] = a >= 'A' && a <= 'Z' ? a + ('a' - 'A') : a;
    }
  }

  BuiltinResult match(
      StringValue subject, StringValue toastPattern, boolean caseMatters, boolean reverse) {
    Objects.requireNonNull(subject, "subject");
    Objects.requireNonNull(toastPattern, "toastPattern");
    byte[] translated = translatePattern(toastPattern.bytes());
    Compiled compiled =
        translated == null ? null : compile(translated, caseMatters ? null : CASEFOLD);
    if (compiled == null) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    byte[] text = subject.bytes();
    int[] starts = new int[RE_NREGS];
    int[] ends = new int[RE_NREGS];
    int found =
        compiled.search(
            text, reverse ? text.length : 0, reverse ? -text.length : text.length, starts, ends);
    if (found == -1) {
      return BuiltinResult.value(new ListValue(List.of()));
    }
    if (found == -2) {
      return BuiltinResult.error(ErrorValue.E_QUOTA);
    }
    // pattern.cc match_pattern: 0-based open intervals become 1-based closed ones.
    List<MooValue> captures = new ArrayList<>(9);
    for (int group = 1; group <= 9; group++) {
      captures.add(
          new ListValue(
              List.of(new IntegerValue(starts[group] + 1L), new IntegerValue(ends[group]))));
    }
    return BuiltinResult.value(
        new ListValue(
            List.of(
                new IntegerValue(starts[0] + 1L),
                new IntegerValue(ends[0]),
                new ListValue(captures),
                subject)));
  }

  /** pattern.cc translate_pattern: '%' escapes become '\' escapes; returns null on failure. */
  private static byte @Nullable [] translatePattern(byte[] pattern) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(pattern.length * 2);
    int p = 0;
    while (p < pattern.length) {
      int c = pattern[p++] & 0xff;
      switch (c) {
        case '%' -> {
          if (p >= pattern.length) {
            return null;
          }
          c = pattern[p++] & 0xff;
          if (".*+?[^$|()123456789bB<>wW".indexOf(c) >= 0) {
            out.write('\\');
          }
          out.write(c);
        }
        case '\\' -> {
          out.write('\\');
          out.write('\\');
        }
        case '[' -> {
          out.write(c);
          c = p < pattern.length ? pattern[p++] & 0xff : 0;
          if (c == '^') {
            out.write(c);
            c = p < pattern.length ? pattern[p++] & 0xff : 0;
          }
          if (c == ']') {
            out.write(c);
            c = p < pattern.length ? pattern[p++] & 0xff : 0;
          }
          while (c != 0 && c != ']') {
            out.write(c);
            c = p < pattern.length ? pattern[p++] & 0xff : 0;
          }
          if (c == 0) {
            return null;
          }
          out.write(c);
        }
        default -> out.write(c);
      }
    }
    return out.toByteArray();
  }

  /** Thrown for every re_compile_pattern error exit; the caller answers E_INVARG. */
  private static final class CompileError extends Exception {
    private static final long serialVersionUID = 1L;

    CompileError() {
      super(null, null, false, false);
    }
  }

  /** re_compile_pattern (regexpr.c:255); null where it returns an error message. */
  private static @Nullable Compiled compile(byte[] regex, int @Nullable [] translate) {
    try {
      return new Compiler(regex, translate).compile();
    } catch (CompileError error) {
      return null;
    }
  }

  private static final class Compiler {
    private final byte[] regex;
    private final int @Nullable [] translate;
    private final int size;
    private byte[] pattern = new byte[256];
    private int patternOffset;
    private int pos;
    private final int[] starts = new int[NUM_LEVELS * MAX_NESTING];
    private int startsBase;
    private int currentLevel;
    private boolean usesRegisters;

    Compiler(byte[] regex, int @Nullable [] translate) {
      this.regex = regex;
      this.translate = translate;
      this.size = regex.length;
    }

    private int nextChar() throws CompileError {
      if (pos >= size) {
        throw new CompileError();
      }
      return regex[pos++] & 0xff;
    }

    private void store(int value) {
      if (patternOffset >= pattern.length) {
        pattern = Arrays.copyOf(pattern, pattern.length * 2 + 256);
      }
      pattern[patternOffset++] = (byte) value;
    }

    private void setLevelStart() {
      starts[startsBase + currentLevel] = patternOffset;
    }

    private int currentLevelStart() {
      return starts[startsBase + currentLevel];
    }

    private void putAddr(int offset, int addr) {
      int disp = addr - offset - 2;
      pattern[offset] = (byte) (disp & 0xff);
      pattern[offset + 1] = (byte) ((disp >> 8) & 0xff);
    }

    private void insertJump(int position, int type, int addr) {
      store(0);
      store(0);
      store(0);
      patternOffset -= 3;
      System.arraycopy(pattern, position, pattern, position + 3, patternOffset - position);
      pattern[position] = (byte) type;
      putAddr(position + 1, addr);
      patternOffset += 3;
    }

    Compiled compile() throws CompileError {
      int[] futureJumps = new int[MAX_NESTING];
      int numJumps = 0;
      int nextRegister = 1;
      int parenDepth = 0;
      int numOpenRegisters = 0;
      int[] openRegisters = new int[RE_NREGS];
      boolean beginningContext = true;
      int ch = 0;
      int op = -1;
      currentLevel = 0;
      setLevelStart();
      while (op != R_END) {
        if (pos >= size) {
          op = R_END;
        } else {
          ch = nextChar();
          if (translate != null) {
            ch = translate[ch];
          }
          op = PLAIN_OPS[ch];
          if (op == R_QUOTE) {
            ch = nextChar();
            op = QUOTED_OPS[ch];
          }
        }
        int level = PRECEDENCES[op];
        if (level > currentLevel) {
          for (currentLevel++; currentLevel < level; currentLevel++) {
            setLevelStart();
          }
          setLevelStart();
        } else if (level < currentLevel) {
          currentLevel = level;
          for (; numJumps > 0 && futureJumps[numJumps - 1] >= currentLevelStart(); numJumps--) {
            putAddr(futureJumps[numJumps - 1], patternOffset);
          }
        }
        switch (op) {
          case R_END -> {}
          case R_NORMAL -> storeOpcodeAndArg(C_EXACT, ch);
          case R_ANYCHAR -> storeOpcode(C_ANYCHAR);
          case R_BOL -> {
            if (!beginningContext) {
              throw new CompileError();
            }
            storeOpcode(C_BOL);
          }
          case R_EOL -> {
            boolean atEnd = pos >= size;
            boolean beforeOr = pos + 1 < size && regex[pos] == '\\' && regex[pos + 1] == '|';
            boolean beforeClose = pos + 1 < size && regex[pos] == '\\' && regex[pos + 1] == ')';
            if (!(atEnd || beforeOr || beforeClose)) {
              throw new CompileError();
            }
            storeOpcode(C_EOL);
          }
          case R_OPTIONAL -> {
            if (beginningContext) {
              throw new CompileError();
            }
            if (currentLevelStart() != patternOffset) {
              insertJump(currentLevelStart(), C_FAILURE_JUMP, patternOffset + 3);
            }
          }
          case R_STAR, R_PLUS -> {
            if (beginningContext) {
              throw new CompileError();
            }
            if (currentLevelStart() != patternOffset) {
              insertJump(currentLevelStart(), C_FAILURE_JUMP, patternOffset + 6);
              insertJump(patternOffset, C_STAR_JUMP, currentLevelStart());
              if (op == R_PLUS) {
                insertJump(currentLevelStart(), C_DUMMY_FAILURE_JUMP, currentLevelStart() + 6);
              }
            }
          }
          case R_OR -> {
            insertJump(currentLevelStart(), C_FAILURE_JUMP, patternOffset + 6);
            if (numJumps >= MAX_NESTING) {
              throw new CompileError();
            }
            store(C_JUMP);
            futureJumps[numJumps++] = patternOffset;
            store(0);
            store(0);
            setLevelStart();
          }
          case R_OPENPAR -> {
            setLevelStart();
            if (nextRegister < RE_NREGS) {
              usesRegisters = true;
              store(C_START_MEMORY);
              store(nextRegister);
              openRegisters[numOpenRegisters++] = nextRegister;
              nextRegister++;
            }
            parenDepth++;
            if (startsBase < (MAX_NESTING - 1) * NUM_LEVELS) {
              startsBase += NUM_LEVELS;
            } else {
              throw new CompileError();
            }
            currentLevel = 0;
            setLevelStart();
          }
          case R_CLOSEPAR -> {
            if (parenDepth <= 0) {
              throw new CompileError();
            }
            startsBase -= NUM_LEVELS;
            currentLevel = PRECEDENCES[R_OPENPAR];
            parenDepth--;
            if (parenDepth < numOpenRegisters) {
              usesRegisters = true;
              store(C_END_MEMORY);
              numOpenRegisters--;
              store(openRegisters[numOpenRegisters]);
            }
          }
          case R_MEMORY -> {
            if (ch == '0') {
              throw new CompileError();
            }
            usesRegisters = true;
            storeOpcodeAndArg(C_MATCH_MEMORY, ch - '0');
          }
          case R_OPENSET -> compileSet();
          case R_BEGBUF -> storeOpcode(C_BEGBUF);
          case R_ENDBUF -> storeOpcode(C_ENDBUF);
          case R_WORDCHAR -> storeOpcodeAndArg(C_SYNTAXSPEC, SWORD);
          case R_NOTWORDCHAR -> storeOpcodeAndArg(C_NOTSYNTAXSPEC, SWORD);
          case R_WORDBEG -> storeOpcode(C_WORDBEG);
          case R_WORDEND -> storeOpcode(C_WORDEND);
          case R_WORDBOUND -> storeOpcode(C_WORDBOUND);
          case R_NOTWORDBOUND -> storeOpcode(C_NOTWORDBOUND);
          default -> throw new IllegalStateException("unhandled regexpr op " + op);
        }
        beginningContext = op == R_OPENPAR || op == R_OR;
      }
      if (startsBase != 0) {
        throw new CompileError();
      }
      store(C_END);
      return new Compiled(Arrays.copyOf(pattern, patternOffset), translate, usesRegisters);
    }

    private void storeOpcode(int opcode) {
      setLevelStart();
      store(opcode);
    }

    private void storeOpcodeAndArg(int opcode, int argument) {
      setLevelStart();
      store(opcode);
      store(argument);
    }

    /** regexpr.c:584-635: a range runs from the folded first endpoint up to the folded second. */
    private void compileSet() throws CompileError {
      setLevelStart();
      store(C_SET);
      int offset = patternOffset;
      for (int a = 0; a < 256 / 8; a++) {
        store(0);
      }
      int ch = foldedNext();
      boolean complement = false;
      if (ch == '^') {
        complement = true;
        ch = foldedNext();
      }
      int prev = -1;
      boolean range = false;
      boolean firstChar = true;
      while (ch != ']' || firstChar) {
        firstChar = false;
        if (range) {
          for (int a = prev; a <= ch; a++) {
            setBit(offset, a);
          }
          prev = -1;
          range = false;
        } else if (prev != -1 && ch == '-') {
          range = true;
        } else {
          setBit(offset, ch);
          prev = ch;
        }
        ch = foldedNext();
      }
      if (range) {
        setBit(offset, '-');
      }
      if (complement) {
        for (int a = 0; a < 256 / 8; a++) {
          pattern[offset + a] ^= (byte) 0xff;
        }
      }
    }

    private int foldedNext() throws CompileError {
      int ch = nextChar();
      return translate != null ? translate[ch] : ch;
    }

    private void setBit(int offset, int bit) {
      pattern[offset + bit / 8] |= (byte) (1 << (bit & 7));
    }
  }

  /** Fastmap result: the bytes that can start a match, and regexpr.c's can_be_null. */
  private static final class Fastmap {
    private final boolean[] map;
    private final int canBeNull;

    Fastmap(boolean[] map, int canBeNull) {
      this.map = map;
      this.canBeNull = canBeNull;
    }

    boolean[] map() {
      return map;
    }

    int canBeNull() {
      return canBeNull;
    }
  }

  private static final class Compiled {
    private final byte[] code;
    private final int @Nullable [] translate;
    private final boolean usesRegisters;
    private final boolean[] fastmap;
    private final int canBeNull;
    private final int anchor;

    Compiled(byte[] code, int @Nullable [] translate, boolean usesRegisters) {
      this.code = code;
      this.translate = translate;
      this.usesRegisters = usesRegisters;
      // re_compile_fastmap (regexpr.c:858)
      Fastmap computed = fastmap(code, 0);
      this.fastmap = computed.map();
      this.canBeNull = computed.canBeNull();
      this.anchor = code[0] == C_BOL ? 1 : code[0] == C_BEGBUF ? 2 : 0;
    }

    private static int displacement(byte[] code, int at) {
      return (short) ((code[at] & 0xff) | ((code[at + 1] & 0xff) << 8));
    }

    /** re_do_compile_fastmap (regexpr.c:835). */
    private static Fastmap fastmap(byte[] code, int pos) {
      boolean[] map = new boolean[256];
      boolean[] visited = new boolean[code.length];
      int[] canBeNull = {0};
      fastmapAux(code, pos, visited, canBeNull, map);
      return new Fastmap(map, canBeNull[0]);
    }

    /** re_compile_fastmap_aux (regexpr.c:739). */
    private static void fastmapAux(
        byte[] code, int pos, boolean[] visited, int[] canBeNull, boolean[] map) {
      if (visited[pos]) {
        return;
      }
      visited[pos] = true;
      while (true) {
        switch (code[pos++]) {
          case C_END -> {
            canBeNull[0] = 1;
            return;
          }
          case C_BOL, C_BEGBUF, C_ENDBUF, C_WORDBEG, C_WORDEND, C_WORDBOUND, C_NOTWORDBOUND -> {}
          case C_SYNTAXSPEC -> {
            int syntax = code[pos++];
            for (int a = 0; a < 256; a++) {
              if (SYNTAX[a] == syntax) {
                map[a] = true;
              }
            }
            return;
          }
          case C_NOTSYNTAXSPEC -> {
            int syntax = code[pos++];
            for (int a = 0; a < 256; a++) {
              if (SYNTAX[a] != syntax) {
                map[a] = true;
              }
            }
            return;
          }
          case C_EOL -> {
            map['\n'] = true;
            if (canBeNull[0] == 0) {
              canBeNull[0] = 2;
            }
            return;
          }
          case C_SET -> {
            for (int a = 0; a < 256; a++) {
              if ((code[pos + (a >> 3)] & (1 << (a & 7))) != 0) {
                map[a] = true;
              }
            }
            return;
          }
          case C_EXACT -> {
            map[code[pos] & 0xff] = true;
            return;
          }
          case C_ANYCHAR -> {
            for (int a = 0; a < 256; a++) {
              if (a != '\n') {
                map[a] = true;
              }
            }
            return;
          }
          case C_START_MEMORY, C_END_MEMORY -> pos++;
          case C_MATCH_MEMORY -> {
            canBeNull[0] = 1;
            return;
          }
          case C_JUMP, C_DUMMY_FAILURE_JUMP, C_UPDATE_FAILURE_JUMP, C_STAR_JUMP -> {
            int a = displacement(code, pos);
            pos += 2 + a;
            if (visited[pos]) {
              return;
            }
            visited[pos] = true;
          }
          case C_FAILURE_JUMP -> {
            int a = displacement(code, pos);
            pos += 2;
            fastmapAux(code, pos + a, visited, canBeNull, map);
          }
          default -> throw new IllegalStateException("unknown regexpr opcode");
        }
      }
    }

    /**
     * re_search_2 (regexpr.c:1355) over one string: the match position, -1 for no match, or -2
     * when the matcher gave up.
     */
    int search(byte[] text, int pos, int range, int[] starts, int[] ends) {
      int size = text.length;
      boolean @Nullable [] map = canBeNull == 1 ? null : fastmap;
      int dir = 1;
      if (range < 0) {
        dir = -1;
        range = -range;
      }
      if (anchor == 2) {
        if (pos != 0) {
          return -1;
        }
        range = 0;
      }
      long[] budget = {MAX_CHARACTER_READS};
      for (; range >= 0; range--, pos += dir) {
        if (map != null) {
          if (dir == 1) {
            int at = pos;
            int partEnd = Math.min(pos + range, size);
            while (at < partEnd && !map[fold(text[at] & 0xff)]) {
              at++;
            }
            range -= at - pos;
            pos = at;
            if (pos == size && canBeNull == 0) {
              return -1;
            }
          } else {
            int at = pos;
            int partStart = pos - range;
            // At the end of the subject regexpr.c reads the string's terminating NUL.
            while (at != partStart && !map[fold(at < size ? text[at] & 0xff : 0)]) {
              at--;
            }
            range -= pos - at;
            pos = at;
          }
        }
        if (anchor == 1 && pos > 0 && text[pos - 1] != '\n') {
          continue;
        }
        int matched = match(text, pos, starts, ends, budget);
        if (matched >= 0) {
          return pos;
        }
        if (matched == -2) {
          return -2;
        }
      }
      return -1;
    }

    private int fold(int value) {
      return translate == null ? value : translate[value];
    }

    /**
     * re_match_2 (regexpr.c:881) with an empty second string. It rewrites star jumps in the
     * compiled code as Toast does. Registers keep values from abandoned paths, as in Toast.
     */
    private int match(byte[] string, int pos, int[] starts, int[] ends, long[] budget) {
      int size = string.length;
      int[] regmaybeText = new int[RE_NREGS];
      int[] regstartText = new int[RE_NREGS];
      int[] regendText = new int[RE_NREGS];
      Arrays.fill(regendText, -1);
      int[] failureText = new int[INITIAL_FAILURES];
      int[] failureCode = new int[INITIAL_FAILURES];
      int failureSp = 0;
      int text = pos;
      int pc = 0;
      while (true) {
        boolean fail = false;
        int op = code[pc++];
        switch (op) {
          case C_END -> {
            starts[0] = pos;
            ends[0] = text;
            for (int a = 1; a < RE_NREGS; a++) {
              if (!usesRegisters || regendText[a] == -1) {
                starts[a] = -1;
                ends[a] = -1;
              } else {
                starts[a] = regstartText[a];
                ends[a] = regendText[a];
              }
            }
            return text - pos;
          }
          case C_BOL -> fail = !(text == 0 || string[text - 1] == '\n');
          case C_EOL -> fail = !(text == size || string[text] == '\n');
          case C_SET -> {
            if (text == size) {
              fail = true;
            } else if (--budget[0] < 0) {
              return -2;
            } else {
              int ch = fold(string[text++] & 0xff);
              if ((code[pc + ch / 8] & (1 << (ch & 7))) != 0) {
                pc += 256 / 8;
              } else {
                fail = true;
              }
            }
          }
          case C_EXACT -> {
            if (text == size) {
              fail = true;
            } else if (--budget[0] < 0) {
              return -2;
            } else {
              int ch = fold(string[text++] & 0xff);
              fail = ch != (code[pc++] & 0xff);
            }
          }
          case C_ANYCHAR -> {
            if (text == size) {
              fail = true;
            } else if (--budget[0] < 0) {
              return -2;
            } else {
              fail = fold(string[text++] & 0xff) == '\n';
            }
          }
          case C_START_MEMORY -> regmaybeText[code[pc++]] = text;
          case C_END_MEMORY -> {
            int reg = code[pc++];
            regstartText[reg] = regmaybeText[reg];
            regendText[reg] = text;
          }
          case C_MATCH_MEMORY -> {
            int reg = code[pc++];
            if (regendText[reg] == -1) {
              fail = true;
            } else {
              for (int at = regstartText[reg]; at != regendText[reg]; at++) {
                if (text == size) {
                  fail = true;
                  break;
                }
                if (--budget[0] < 0) {
                  return -2;
                }
                int ch = fold(string[text++] & 0xff);
                if (fold(string[at] & 0xff) != ch) {
                  fail = true;
                  break;
                }
              }
            }
          }
          case C_STAR_JUMP -> {
            int a = displacement(code, pc);
            pc += 2;
            if (canUpdate(pc, a)) {
              // make_update_jump (regexpr.c:1187), then Cupdate_failure_jump and Cjump.
              pc -= 2;
              a += 3;
              code[pc - 1] = C_UPDATE_FAILURE_JUMP;
              code[pc] = (byte) (a & 0xff);
              code[pc + 1] = (byte) (a >> 8);
              failureText[failureSp - 1] = text;
              pc += 2 + displacement(code, pc);
            } else {
              // make_normal_jump (regexpr.c:1182): re-execute the opcode as Cjump.
              pc -= 3;
              code[pc] = C_JUMP;
            }
          }
          case C_UPDATE_FAILURE_JUMP -> {
            failureText[failureSp - 1] = text;
            pc += 2 + displacement(code, pc);
          }
          case C_JUMP -> pc += 2 + displacement(code, pc);
          case C_DUMMY_FAILURE_JUMP, C_FAILURE_JUMP -> {
            if (failureSp == failureText.length) {
              if (2 * failureText.length > MAX_FAILURES) {
                return -2;
              }
              failureText = Arrays.copyOf(failureText, failureText.length * 2);
              failureCode = Arrays.copyOf(failureCode, failureCode.length * 2);
            }
            int a = displacement(code, pc);
            pc += 2;
            if (op == C_DUMMY_FAILURE_JUMP) {
              int b = displacement(code, pc + 1);
              failureCode[failureSp] = pc + b + 3;
              failureText[failureSp] = -1;
              pc += a;
            } else {
              failureCode[failureSp] = pc + a;
              failureText[failureSp] = text;
            }
            failureSp++;
          }
          case C_BEGBUF -> fail = text != 0;
          case C_ENDBUF -> fail = text != size;
          case C_WORDBEG ->
              fail =
                  text == size
                      || SYNTAX[string[text] & 0xff] != SWORD
                      || (text != 0 && SYNTAX[string[text - 1] & 0xff] == SWORD);
          case C_WORDEND ->
              fail =
                  text == 0
                      || SYNTAX[string[text - 1] & 0xff] != SWORD
                      || (text != size && SYNTAX[string[text] & 0xff] == SWORD);
          case C_WORDBOUND ->
              fail =
                  !(text == 0
                      || text == size
                      || ((SYNTAX[string[text - 1] & 0xff] == SWORD)
                          ^ (SYNTAX[string[text] & 0xff] == SWORD)));
          case C_NOTWORDBOUND ->
              fail =
                  text == 0
                      || text == size
                      || !((SYNTAX[string[text - 1] & 0xff] == SWORD)
                          ^ (SYNTAX[string[text] & 0xff] == SWORD));
          case C_SYNTAXSPEC, C_NOTSYNTAXSPEC -> {
            if (text == size) {
              fail = true;
            } else if (--budget[0] < 0) {
              return -2;
            } else {
              int ch = fold(string[text++] & 0xff);
              boolean same = SYNTAX[ch] == code[pc++];
              fail = op == C_SYNTAXSPEC ? !same : same;
            }
          }
          default -> throw new IllegalStateException("unknown regexpr opcode " + op);
        }
        if (fail) {
          // fail: (regexpr.c:1320); dummy failure points (text -1) are skipped.
          while (true) {
            if (failureSp == 0) {
              return -1;
            }
            failureSp--;
            if (failureText[failureSp] != -1) {
              text = failureText[failureSp];
              pc = failureCode[failureSp];
              break;
            }
          }
        }
      }
    }

    /**
     * The Cstar_jump test (regexpr.c:1087-1180): an update jump is safe when the loop body's
     * first consuming operation cannot start what follows the loop and the body has no jumps.
     */
    private boolean canUpdate(int afterLoop, int displacement) {
      int p1 = afterLoop + displacement + 3;
      boolean[] map = fastmap(code, afterLoop).map();
      scan:
      while (true) {
        switch (code[p1++]) {
          case C_BOL, C_EOL, C_BEGBUF, C_ENDBUF, C_WORDBEG, C_WORDEND, C_WORDBOUND,
              C_NOTWORDBOUND -> {}
          case C_START_MEMORY, C_END_MEMORY -> p1++;
          case C_EXACT -> {
            if (map[code[p1++] & 0xff]) {
              return false;
            }
            break scan;
          }
          case C_ANYCHAR -> {
            for (int b = 0; b < 256; b++) {
              if (b != '\n' && map[b]) {
                return false;
              }
            }
            break scan;
          }
          case C_SET -> {
            for (int b = 0; b < 256; b++) {
              if ((code[p1 + (b >> 3)] & (1 << (b & 7))) != 0 && map[b]) {
                return false;
              }
            }
            p1 += 256 / 8;
            break scan;
          }
          default -> {
            return false;
          }
        }
      }
      while (p1 != afterLoop - 3) {
        switch (code[p1++]) {
          case C_END -> throw new IllegalStateException("Cend inside a star loop");
          case C_SET -> p1 += 256 / 8;
          case C_EXACT, C_START_MEMORY, C_END_MEMORY, C_MATCH_MEMORY, C_SYNTAXSPEC,
              C_NOTSYNTAXSPEC -> p1++;
          case C_JUMP, C_STAR_JUMP, C_FAILURE_JUMP, C_UPDATE_FAILURE_JUMP,
              C_DUMMY_FAILURE_JUMP -> {
            return false;
          }
          default -> {}
        }
      }
      return true;
    }
  }
}
