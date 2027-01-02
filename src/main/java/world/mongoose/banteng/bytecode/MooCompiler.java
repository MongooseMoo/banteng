package world.mongoose.banteng.bytecode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import world.mongoose.banteng.bytecode.BytecodeProgram.AstPath;
import world.mongoose.banteng.bytecode.BytecodeProgram.HandlerSpec;
import world.mongoose.banteng.bytecode.BytecodeProgram.Instruction;
import world.mongoose.banteng.bytecode.BytecodeProgram.Opcode;
import world.mongoose.banteng.syntax.Ast;
import world.mongoose.banteng.syntax.MooParser;
import world.mongoose.banteng.syntax.MooUnparser;
import world.mongoose.banteng.value.MooValue.FloatValue;

/** Lowers parsed MOO syntax directly into executable bytecode. */
public final class MooCompiler {
  private int catchSequence;
  /** Each variable's spelling in the program's name table, by its lower-case name. */
  private final Map<String, String> variableSpellings = new HashMap<>();
  private final Map<FloatValue, FloatValue> floatLiterals = new HashMap<>();
  /**
   * One String instance per distinct (case-sensitive) string literal of a program, as Toast's
   * code_gen.cc add_literal keeps one literal per equal value; WAIF propdefs compare names by
   * that identity.
   */
  private final Map<String, String> stringLiterals = new HashMap<>();
  /** Whether literals are interned JVM-wide, as Toast interns strings while loading a database. */
  private boolean internLiterals;
  private final List<List<String>> activeLoopVariables = new ArrayList<>();
  private final List<Integer> activeLoopStarts = new ArrayList<>();
  private final List<List<Integer>> activeLoopBreaks = new ArrayList<>();
  private final IdentityHashMap<Ast.Expression, AstPath> callPaths = new IdentityHashMap<>();
  private final IdentityHashMap<Ast, AstPath> controlPaths = new IdentityHashMap<>();

  /** Parses and compiles one MOO verb body. */
  public BytecodeProgram compile(String source) {
    return compile(MooParser.parse(source));
  }

  /**
   * Loads a program stored by a server of {@code languageVersion}, warning and rewriting calls to
   * absent builtins. A word that became a keyword since then is still a name in it (Toast
   * parser.y parse_program): the first such use is warned of, and variables of such a name get
   * underscores added until no other variable has the name.
   */
  public BytecodeProgram compileStored(String source, int languageVersion,
      Predicate<String> knownBuiltin, Consumer<Diagnostic> warning) {
    internLiterals = true;
    List<Diagnostic> oldNames = new ArrayList<>();
    Ast.Program program = MooParser.parseStored(source, languageVersion,
        knownBuiltins(source, knownBuiltin, warning), name -> name, (line, word) -> {
          if (oldNames.isEmpty()) {
            oldNames.add(new Diagnostic(line, "Renaming old use of new keyword: " + word));
            warning.accept(oldNames.getFirst());
          }
        });
    if (!oldNames.isEmpty()) {
      Map<String, String> renamed = renamedVariables(LayoutCompiler.variables(program));
      program = MooParser.parseStored(source, languageVersion,
          knownBuiltins(source, knownBuiltin, repeated -> {}),
          name -> renamed.getOrDefault(name.toLowerCase(java.util.Locale.ROOT), name),
          (line, word) -> {});
    }
    return compile(program);
  }

  private static Map<String, String> renamedVariables(LayoutCompiler.Variables variables) {
    Map<String, String> renamed = new HashMap<>();
    Set<String> used = new HashSet<>(variables.names());
    for (int slot = 0; slot < variables.names().size(); slot++) {
      String name = variables.names().get(slot);
      if (!MooParser.isErrorName(name)) continue;
      StringBuilder replacement = new StringBuilder(variables.spellings().get(slot));
      String folded;
      do {
        folded = replacement.append('_').toString().toLowerCase(java.util.Locale.ROOT);
      } while (used.contains(folded));
      used.add(folded);
      renamed.put(name, replacement.toString());
    }
    return renamed;
  }

  private static UnaryOperator<Ast.Call> knownBuiltins(
      String source, Predicate<String> knownBuiltin, Consumer<Diagnostic> warning) {
    return call -> {
      if (knownBuiltin.test(call.name())) {
        return call;
      }
      warning.accept(unknownBuiltinDiagnostic(source, call).value());
      List<Ast.Expression> arguments = new ArrayList<>(call.arguments().size() + 1);
      arguments.add(new Ast.StringLiteral(call.name()));
      arguments.addAll(call.arguments());
      return new Ast.Call("call_function", arguments, call.span());
    };
  }

  /** Parses and compiles one MOO verb body while retaining user-facing diagnostics. */
  public CompilationResult compileResult(String source) {
    return compileResult(source, name -> true);
  }

  /** Compiles against the target's available builtin names as well as language syntax. */
  public CompilationResult compileResult(String source, Predicate<String> knownBuiltin) {
    Objects.requireNonNull(source, "source");
    MooParser.ParseResult parsed = MooParser.parseResult(source);
    Ast.Program program = parsed.program().orElseThrow();
    List<PositionedDiagnostic> positionedDiagnostics = new ArrayList<>();
    parsed.diagnostics().stream()
        .map(
            diagnostic ->
                new PositionedDiagnostic(
                    new Diagnostic(
                        diagnostic.line(), programmingDiagnostic(diagnostic.message())),
                    diagnostic.column()))
        .forEach(positionedDiagnostics::add);
    positionedDiagnostics.addAll(controlFlowDiagnostics(program));
    callPaths.clear();
    controlPaths.clear();
    indexCallPaths(program);
    for (Ast.Expression expression : callPaths.keySet()) {
      if (expression instanceof Ast.Call call
          && !call.name().equalsIgnoreCase("pass") && !knownBuiltin.test(call.name())) {
        positionedDiagnostics.add(unknownBuiltinDiagnostic(source, call));
      }
    }
    positionedDiagnostics.sort(
        Comparator.comparingInt((PositionedDiagnostic diagnostic) -> diagnostic.value().line())
            .thenComparingInt(PositionedDiagnostic::column));
    List<Diagnostic> diagnostics =
        positionedDiagnostics.stream().map(PositionedDiagnostic::value).toList();
    for (int index = 0; index < diagnostics.size(); index++) {
      if (diagnostics.get(index).message().equals("syntax error")) {
        diagnostics = diagnostics.subList(0, index + 1);
        break;
      }
    }
    if (!diagnostics.isEmpty()) {
      return new CompilationResult(Optional.empty(), diagnostics);
    }
    return new CompilationResult(Optional.of(compile(program)), List.of());
  }

  private static PositionedDiagnostic unknownBuiltinDiagnostic(String source, Ast.Call call) {
    int end = call.span().orElseThrow().endOffset() - 1;
    int line = 1 + (int) source.substring(0, end).chars().filter(value -> value == '\n').count();
    int column = end - source.lastIndexOf('\n', end);
    return new PositionedDiagnostic(
        new Diagnostic(line, "Unknown built-in function: " + call.name()), column);
  }

  private static String programmingDiagnostic(String parserMessage) {
    return switch (parserMessage) {
      case "'^' is only valid inside an index expression" ->
          "Illegal context for `^' expression.";
      case "'$' is only valid inside an index expression" ->
          "Illegal context for `$' expression.";
      case "unterminated block comment" -> "End of program while in a comment";
      case "unterminated string literal" -> "Missing quote";
      case "object literal requires an object number", "invalid object literal" ->
          "Malformed object number";
      case "invalid float literal" -> "Malformed floating-point literal";
      case "non-finite float literal" -> "Floating-point literal out of range";
      case "scatter assignment requires variable targets" ->
          "Scattering assignment targets must be simple variables.";
      case "scatter assignment requires at least one target" ->
          "Empty list in scattering assignment.";
      case "scatter assignment has multiple rest targets" ->
          "More than one `@' target in scattering assignment.";
      case "scatter assignment has too many targets" ->
          "Too many targets in scattering assignment.";
      case "invalid assignment target" -> "Illegal expression on left side of assignment.";
      case "unreachable except clause" -> "Unreachable EXCEPT clause";
      case "too many except clauses" -> "Too many EXCEPT clauses (max. 255)";
      default -> "syntax error";
    };
  }

  private static List<PositionedDiagnostic> controlFlowDiagnostics(Ast.Program program) {
    List<PositionedDiagnostic> diagnostics = new ArrayList<>();
    collectControlFlowDiagnostics(program.statements(), new ArrayList<>(), diagnostics);
    return List.copyOf(diagnostics);
  }

  private static void collectControlFlowDiagnostics(
      List<Ast.Statement> statements,
      List<List<String>> loopScopes,
      List<PositionedDiagnostic> diagnostics) {
    for (Ast.Statement statement : statements) {
      if (statement instanceof Ast.Break breakStatement) {
        collectLoopExitDiagnostic(
            "break", breakStatement.loopVariable(), breakStatement.span(), loopScopes, diagnostics);
      } else if (statement instanceof Ast.Continue continueStatement) {
        collectLoopExitDiagnostic(
            "continue",
            continueStatement.loopVariable(),
            continueStatement.span(),
            loopScopes,
            diagnostics);
      } else if (statement instanceof Ast.While whileStatement) {
        loopScopes.add(
            LoopNames.normalize(whileStatement.loopVariable().map(List::of).orElseGet(List::of)));
        collectControlFlowDiagnostics(whileStatement.body(), loopScopes, diagnostics);
        loopScopes.removeLast();
      } else if (statement instanceof Ast.For forStatement) {
        loopScopes.add(
            LoopNames.normalize(
                forStatement
                    .indexVariable()
                    .map(index -> List.of(forStatement.variable(), index))
                    .orElseGet(() -> List.of(forStatement.variable()))));
        collectControlFlowDiagnostics(forStatement.body(), loopScopes, diagnostics);
        loopScopes.removeLast();
      } else if (statement instanceof Ast.If ifStatement) {
        collectControlFlowDiagnostics(ifStatement.body(), loopScopes, diagnostics);
        for (Ast.ElseIf elseIf : ifStatement.elseIfs()) {
          collectControlFlowDiagnostics(elseIf.body(), loopScopes, diagnostics);
        }
        collectControlFlowDiagnostics(ifStatement.elseBody(), loopScopes, diagnostics);
      } else if (statement instanceof Ast.Fork forkStatement) {
        collectControlFlowDiagnostics(forkStatement.body(), new ArrayList<>(), diagnostics);
      } else if (statement instanceof Ast.Try tryStatement) {
        collectControlFlowDiagnostics(tryStatement.body(), loopScopes, diagnostics);
        for (Ast.ExceptClause exceptClause : tryStatement.exceptClauses()) {
          collectControlFlowDiagnostics(exceptClause.body(), loopScopes, diagnostics);
        }
        tryStatement
            .finallyClause()
            .ifPresent(
                clause -> collectControlFlowDiagnostics(clause.body(), loopScopes, diagnostics));
      }
    }
  }

  private static void collectLoopExitDiagnostic(
      String kind,
      Optional<String> requestedLoop,
      Optional<Ast.SourceSpan> span,
      List<List<String>> loopScopes,
      List<PositionedDiagnostic> diagnostics) {
    boolean valid = LoopNames.find(loopScopes, names -> names, requestedLoop) >= 0;
    if (valid) {
      return;
    }
    String message =
        requestedLoop
            .map(requested -> "Invalid loop name in `" + kind + "' statement: " + requested)
            .orElse("No enclosing loop for `" + kind + "' statement");
    diagnostics.add(
        new PositionedDiagnostic(
            new Diagnostic(span.map(Ast.SourceSpan::line).orElse(1), message),
            span.map(Ast.SourceSpan::column).orElse(1)));
  }

  private record PositionedDiagnostic(Diagnostic value, int column) {}

  /** One source-located compilation failure in Toast's programming-feedback form. */
  public record Diagnostic(int line, String message) {
    /** Creates a valid one-based diagnostic. */
    public Diagnostic {
      if (line < 1) {
        throw new IllegalArgumentException("diagnostic line must be positive");
      }
      Objects.requireNonNull(message, "message");
    }

    /** Returns the exact line emitted by Toast's programming protocol. */
    public String display() {
      return "Line " + line + ":  " + message;
    }
  }

  /** A compiled program or its ordered source diagnostics. */
  public record CompilationResult(
      Optional<BytecodeProgram> program, List<Diagnostic> diagnostics) {
    /** Takes immutable snapshots of the result members. */
    public CompilationResult {
      Objects.requireNonNull(program, "program");
      diagnostics = List.copyOf(diagnostics);
      if (program.isPresent() != diagnostics.isEmpty()) {
        throw new IllegalArgumentException("compilation result must contain a program or diagnostics");
      }
    }
  }

  /** Compiles one parsed MOO verb body. */
  public BytecodeProgram compile(Ast.Program program) {
    List<Instruction> instructions = new ArrayList<>();
    List<BytecodeProgram> forkVectors = new ArrayList<>();
    LayoutCompiler.Variables variables = LayoutCompiler.variables(program);
    variableSpellings.clear();
    for (int slot = 0; slot < variables.names().size(); slot++) {
      variableSpellings.put(variables.names().get(slot), variables.spellings().get(slot));
    }
    catchSequence = 0;
    floatLiterals.clear();
    stringLiterals.clear();
    activeLoopVariables.clear();
    activeLoopStarts.clear();
    activeLoopBreaks.clear();
    callPaths.clear();
    controlPaths.clear();
    indexCallPaths(program);
    for (Ast.Statement statement : program.statements()) {
      compileStatement(statement, instructions, forkVectors);
    }
    if (program.statements().isEmpty() || !(program.statements().getLast() instanceof Ast.Return)) {
      int firstImplicitInstruction = instructions.size();
      instructions.add(new Instruction(Opcode.PUSH_INTEGER, 0));
      instructions.add(new Instruction(Opcode.RETURN));
      assignSourceLine(
          instructions,
          firstImplicitInstruction,
          instructions.size(),
          instructions.size() == 2
              ? OptionalInt.of(1)
              : OptionalInt.of(instructions.get(firstImplicitInstruction - 1).sourceLine()));
    }
    List<String> names = new ArrayList<>(variables.names());
    List<String> spellings = new ArrayList<>(variables.spellings());
    collectTemporaryNames(instructions, forkVectors, names);
    spellings.addAll(names.subList(spellings.size(), names.size()));
    return slotProgram(new BytecodeProgram(instructions, forkVectors, unparse(program)), names, spellings);
  }

  /** Toast unparse.cc prints a variable from the program's name table, so with its first spelling. */
  private String unparse(Ast.Program program) {
    return MooUnparser.unparse(program, name ->
        Objects.requireNonNull(variableSpellings.get(name.toLowerCase(java.util.Locale.ROOT))));
  }

  private static void collectTemporaryNames(List<Instruction> instructions,
      List<BytecodeProgram> forks, List<String> names) {
    for (Instruction instruction : instructions) {
      instruction.handler().flatMap(HandlerSpec::catchVariable).ifPresent(name -> {
        if (!names.contains(name)) names.add(name);
      });
    }
    for (BytecodeProgram fork : forks) collectTemporaryNames(fork.instructions(), fork.forkVectors(), names);
  }

  private static BytecodeProgram slotProgram(BytecodeProgram program, List<String> names,
      List<String> spellings) {
    List<Instruction> code = new ArrayList<>();
    for (Instruction instruction : program.instructions()) {
      Opcode opcode = instruction.opcode();
      boolean local = opcode == Opcode.LOAD_LOCAL || opcode == Opcode.STORE_LOCAL;
      List<Integer> destinations = new ArrayList<>();
      if (opcode == Opcode.SCATTER) {
        for (var binding : instruction.scatterBindings()) {
          destinations.add(names.indexOf(binding.name().toLowerCase(java.util.Locale.ROOT)));
        }
      } else if (opcode == Opcode.ITERATE || opcode == Opcode.ITERATE_RANGE) {
        for (String encoded : instruction.text().orElseThrow().split(",", -1)) {
          String name = encoded.replaceFirst("^[@?$]", "");
          destinations.add(names.indexOf(name.toLowerCase(java.util.Locale.ROOT)));
        }
      }
      Optional<HandlerSpec> handler = instruction.handler().map(spec -> new HandlerSpec(
          spec.catchTarget(), spec.catchVariable(), spec.catchesAny(), spec.caughtErrors(),
          spec.structuredCatchBinding(), spec.finallyTarget(), spec.endTarget(),
          spec.catchVariable().map(names::indexOf).orElse(-1), spec.dynamicErrors(),
          spec.start()));
      int slot = local ? names.indexOf(instruction.text().orElseThrow()
          .toLowerCase(java.util.Locale.ROOT)) : -1;
      code.add(new Instruction(opcode,
          local ? java.util.OptionalLong.of(slot) : instruction.operand(),
          opcode == Opcode.LOAD_LOCAL ? Optional.of(spellings.get(slot))
              : local ? Optional.empty() : instruction.text(), handler, instruction.sourceLine(),
          instruction.astPath(), local ? Math.toIntExact(instruction.operand().orElse(0)) : 0,
          destinations));
    }
    clearLastReads(code);
    return new BytecodeProgram(code, program.forkVectors().stream()
        .map(fork -> slotProgram(fork, names, spellings)).toList(), program.source(), names, spellings);
  }

  /** Toast's reverse basic-block pass: only definite replacement/end makes a read clearable. */
  private static void clearLastReads(List<Instruction> code) {
    java.util.SortedSet<Integer> boundaries = new java.util.TreeSet<>();
    java.util.BitSet insideHandler = new java.util.BitSet(code.size());
    int protectedUntil = 0;
    boundaries.add(0);
    boundaries.add(code.size());
    for (int index = 0; index < code.size(); index++) {
      if (index < protectedUntil) insideHandler.set(index);
      Instruction instruction = code.get(index);
      switch (instruction.opcode()) {
        case JUMP, JUMP_IF_FALSE, JUMP_IF_TRUE, ITERATE, ITERATE_RANGE -> {
          boundaries.add(index + 1);
          boundaries.add(Math.toIntExact(instruction.operand().orElseThrow()));
        }
        case ENTER_HANDLER -> {
          boundaries.add(index); boundaries.add(index + 1);
          HandlerSpec handler = instruction.handler().orElseThrow();
          int protectedEnd =
              handler.finallyTarget() >= 0 ? handler.finallyTarget() : handler.endTarget();
          if (handler.catchTarget() >= 0) protectedEnd = Math.min(protectedEnd, handler.catchTarget());
          protectedUntil = Math.max(protectedUntil, protectedEnd);
          if (handler.catchTarget() >= 0) boundaries.add(handler.catchTarget());
          if (handler.finallyTarget() >= 0) boundaries.add(handler.finallyTarget());
          boundaries.add(handler.endTarget());
        }
        case SCATTER -> {
          boundaries.add(index);
          boundaries.add(Math.toIntExact(instruction.operand().orElseThrow()));
          for (var binding : instruction.scatterBindings()) {
            if (binding.defaultTarget() >= 0) boundaries.add(binding.defaultTarget());
          }
        }
        case FORK, LEAVE_HANDLER, END_FINALLY, LEAVE_LOOP -> {
          boundaries.add(index); boundaries.add(index + 1);
        }
        default -> {}
      }
    }
    List<Integer> blocks = new ArrayList<>(boundaries);
    for (int block = 1; block < blocks.size(); block++) {
      java.util.BitSet unused = new java.util.BitSet();
      for (int index = blocks.get(block) - 1; index >= blocks.get(block - 1); index--) {
        Instruction instruction = code.get(index);
        int slot = switch (instruction.opcode()) {
          case LOAD_LOCAL, STORE_LOCAL ->
              Math.toIntExact(instruction.operand().orElseThrow());
          default -> 0;
        };
        switch (instruction.opcode()) {
          case RETURN -> { if (!insideHandler.get(index)) unused.set(0, 32); }
          case STORE_LOCAL -> { if (slot < 32 && !insideHandler.get(index)) unused.set(slot); }
          case LOAD_LOCAL -> {
            if (slot < 32 && unused.get(slot)) {
              unused.clear(slot);
              code.set(index, new Instruction(Opcode.PUSH_CLEAR, instruction.operand(),
                  instruction.text(), instruction.handler(), instruction.sourceLine(),
                  instruction.astPath(), instruction.localAux(), instruction.localSlots()));
            }
          }
          case CALL_VERB, INDEX, SET_INDEX, SET_PARENT_INDEX -> { unused.clear(5); unused.clear(10, 16); }
          // These builtins can inspect the calling environment.
          case CALL -> {
            String name = instruction.text().orElseThrow();
            if (name.equalsIgnoreCase("pass") || name.equalsIgnoreCase("eval")
                || name.equalsIgnoreCase("call_function")) unused.clear();
          }
          default -> {}
        }
      }
    }
  }

  private AstPath callPath(Ast.Expression call) {
    AstPath path = callPaths.get(call);
    if (path == null) {
      throw new IllegalStateException("compiled call has no indexed AST path");
    }
    return path;
  }

  private AstPath controlPath(Ast control) {
    AstPath path = controlPaths.get(control);
    if (path == null) {
      throw new IllegalStateException("compiled control has no indexed AST path");
    }
    return path;
  }

  private void indexCallPaths(Ast.Program program) {
    for (int index = 0; index < program.statements().size(); index++) {
      indexStatement(program.statements().get(index), new AstPath(List.of(index)));
    }
  }

  private void indexStatements(List<Ast.Statement> statements, AstPath parent) {
    for (int index = 0; index < statements.size(); index++) {
      indexStatement(statements.get(index), parent.child(index));
    }
  }

  private void indexStatement(Ast.Statement statement, AstPath path) {
    if (statement instanceof Ast.If conditional) {
      indexExpression(conditional.condition(), path.child(0));
      indexStatements(conditional.body(), path.child(1));
      for (int index = 0; index < conditional.elseIfs().size(); index++) {
        Ast.ElseIf elseIf = conditional.elseIfs().get(index);
        indexExpression(elseIf.condition(), path.child(2, index, 0));
        indexStatements(elseIf.body(), path.child(2, index, 1));
      }
      indexStatements(conditional.elseBody(), path.child(3));
      return;
    }
    if (statement instanceof Ast.While loop) {
      indexExpression(loop.condition(), path.child(0));
      indexStatements(loop.body(), path.child(1));
      return;
    }
    if (statement instanceof Ast.For loop) {
      controlPaths.put(loop, path);
      indexExpression(loop.iterable(), path.child(0));
      loop.rangeEnd().ifPresent(end -> indexExpression(end, path.child(1)));
      indexStatements(loop.body(), path.child(2));
      return;
    }
    if (statement instanceof Ast.Break || statement instanceof Ast.Continue) {
      controlPaths.put(statement, path);
      return;
    }
    if (statement instanceof Ast.Fork fork) {
      indexExpression(fork.delay(), path.child(0));
      indexStatements(fork.body(), path.child(1));
      return;
    }
    if (statement instanceof Ast.Try guarded) {
      controlPaths.put(guarded, path);
      indexStatements(guarded.body(), path.child(0));
      for (int index = 0; index < guarded.exceptClauses().size(); index++) {
        Ast.ExceptClause clause = guarded.exceptClauses().get(index);
        controlPaths.put(clause, path.child(1, index));
        indexErrorSelector(clause.errors(), path.child(3, index));
        indexStatements(clause.body(), path.child(1, index));
      }
      guarded.finallyClause().ifPresent(clause -> indexStatements(clause.body(), path.child(2)));
      return;
    }
    if (statement instanceof Ast.Return returned) {
      returned.value().ifPresent(value -> indexExpression(value, path.child(0)));
      return;
    }
    if (statement instanceof Ast.ExpressionStatement expression) {
      indexExpression(expression.expression(), path.child(0));
    }
  }

  private void indexExpression(Ast.Expression expression, AstPath path) {
    if (expression instanceof Ast.Call call) {
      callPaths.put(call, path);
      for (int index = 0; index < call.arguments().size(); index++) {
        indexExpression(call.arguments().get(index), path.child(0, index));
      }
      return;
    }
    if (expression instanceof Ast.VerbCall call) {
      callPaths.put(call, path);
      indexExpression(call.object(), path.child(0));
      indexExpression(call.name(), path.child(1));
      for (int index = 0; index < call.arguments().size(); index++) {
        indexExpression(call.arguments().get(index), path.child(2, index));
      }
      return;
    }
    if (expression instanceof Ast.ListLiteral list) {
      for (int index = 0; index < list.elements().size(); index++) {
        indexExpression(list.elements().get(index), path.child(0, index));
      }
      return;
    }
    if (expression instanceof Ast.MapLiteral map) {
      for (int index = 0; index < map.entries().size(); index++) {
        Ast.MapEntry entry = map.entries().get(index);
        indexExpression(entry.key(), path.child(0, index, 0));
        indexExpression(entry.value(), path.child(0, index, 1));
      }
      return;
    }
    if (expression instanceof Ast.Splice splice) {
      indexExpression(splice.value(), path.child(0));
      return;
    }
    if (expression instanceof Ast.ScatterElement scatter) {
      scatter.defaultValue().ifPresent(value -> indexExpression(value, path.child(0)));
      return;
    }
    if (expression instanceof Ast.Assignment assignment) {
      indexTarget(assignment.target(), path.child(0));
      indexExpression(assignment.value(), path.child(1));
      return;
    }
    if (expression instanceof Ast.PropertyAccess property) {
      indexExpression(property.object(), path.child(0));
      indexExpression(property.property(), path.child(1));
      return;
    }
    if (expression instanceof Ast.IndexAccess index) {
      controlPaths.put(index, path);
      indexExpression(index.collection(), path.child(0));
      indexExpression(index.index(), path.child(1));
      return;
    }
    if (expression instanceof Ast.RangeAccess range) {
      indexExpression(range.collection(), path.child(0));
      indexExpression(range.start(), path.child(1));
      indexExpression(range.end(), path.child(2));
      return;
    }
    if (expression instanceof Ast.Unary unary) {
      indexExpression(unary.operand(), path.child(0));
      return;
    }
    if (expression instanceof Ast.Binary binary) {
      indexExpression(binary.left(), path.child(0));
      indexExpression(binary.right(), path.child(1));
      return;
    }
    if (expression instanceof Ast.Ternary ternary) {
      indexExpression(ternary.condition(), path.child(0));
      indexExpression(ternary.trueExpression(), path.child(1));
      indexExpression(ternary.falseExpression(), path.child(2));
      return;
    }
    if (expression instanceof Ast.Catch caught) {
      controlPaths.put(caught, path);
      indexErrorSelector(caught.errors(), path.child(3));
      indexExpression(caught.guarded(), path.child(0));
      caught.fallback().ifPresent(value -> indexExpression(value, path.child(1)));
    }
  }

  private void indexErrorSelector(Ast.ErrorSelector selector, AstPath path) {
    if (selector instanceof Ast.ErrorList list) {
      for (int index = 0; index < list.expressions().size(); index++) {
        indexExpression(list.expressions().get(index), path.child(index));
      }
    }
  }

  private void indexTarget(Ast.AssignmentTarget target, AstPath path) {
    if (target instanceof Ast.PropertyTarget property) {
      indexExpression(property.object(), path.child(0));
      indexExpression(property.property(), path.child(1));
      return;
    }
    if (target instanceof Ast.IndexTarget index) {
      controlPaths.put(index, path);
      indexExpression(index.collection(), path.child(0));
      indexExpression(index.index(), path.child(1));
      return;
    }
    if (target instanceof Ast.RangeTarget range) {
      controlPaths.put(range, path);
      indexExpression(range.collection(), path.child(0));
      indexExpression(range.start(), path.child(1));
      indexExpression(range.end(), path.child(2));
      return;
    }
    if (target instanceof Ast.ScatterTarget scatter) {
      for (int index = 0; index < scatter.elements().size(); index++) {
        Ast.ScatterElement element = scatter.elements().get(index);
        if (element.defaultValue().isPresent()) {
          indexExpression(element.defaultValue().orElseThrow(), path.child(index, 0));
        }
      }
    }
  }

  private void compileStatement(
      Ast.Statement statement, List<Instruction> instructions, List<BytecodeProgram> forkVectors) {
    int firstInstruction = instructions.size();
    compileStatementBody(statement, instructions, forkVectors);
    assignSourceLine(
        instructions, firstInstruction, instructions.size(), statementSourceLine(statement));
  }

  private void compileStatementBody(
      Ast.Statement statement, List<Instruction> instructions, List<BytecodeProgram> forkVectors) {
    if (statement instanceof Ast.Return returnStatement) {
      if (returnStatement.value().isPresent()) {
        compileExpression(returnStatement.value().orElseThrow(), instructions);
      } else {
        instructions.add(new Instruction(Opcode.PUSH_INTEGER, 0));
      }
      instructions.add(new Instruction(Opcode.RETURN));
      return;
    }
    if (statement instanceof Ast.ExpressionStatement expressionStatement) {
      compileExpression(expressionStatement.expression(), instructions);
      instructions.add(new Instruction(Opcode.POP));
      return;
    }
    if (statement instanceof Ast.If ifStatement) {
      compileIf(ifStatement, instructions, forkVectors);
      return;
    }
    if (statement instanceof Ast.While whileStatement) {
      int conditionTarget = instructions.size();
      compileExpression(whileStatement.condition(), instructions);
      // Toast EOP_WHILE_ID keeps the condition's value in the loop's own variable.
      whileStatement.loopVariable().ifPresent(variable -> {
        instructions.add(new Instruction(Opcode.DUP));
        instructions.add(
            new Instruction(Opcode.STORE_LOCAL, BytecodeProgram.UNCOUNTED_STORE, variable));
      });
      int exitJump = addJump(Opcode.JUMP_IF_FALSE, instructions);
      List<Integer> breakJumps = new ArrayList<>();
      activeLoopVariables.add(
          LoopNames.normalize(whileStatement.loopVariable().map(List::of).orElseGet(List::of)));
      activeLoopStarts.add(conditionTarget);
      activeLoopBreaks.add(breakJumps);
      compileStatements(whileStatement.body(), instructions, forkVectors);
      activeLoopVariables.removeLast();
      activeLoopStarts.removeLast();
      activeLoopBreaks.removeLast();
      instructions.add(new Instruction(Opcode.JUMP, conditionTarget));
      int loopExit = instructions.size();
      patchJump(exitJump, loopExit, instructions);
      for (int breakJump : breakJumps) {
        patchJump(breakJump, loopExit, instructions);
      }
      return;
    }
    if (statement instanceof Ast.For forStatement) {
      compileExpression(forStatement.iterable(), instructions);
      forStatement.rangeEnd().ifPresent(end -> compileExpression(end, instructions));
      int iterate = instructions.size();
      String variables =
          forStatement
              .indexVariable()
              .map(index -> forStatement.variable() + "," + index)
              .orElse(forStatement.variable());
      instructions.add(
          new Instruction(
              forStatement.rangeEnd().isPresent() ? Opcode.ITERATE_RANGE : Opcode.ITERATE,
              -1,
              variables,
              controlPath(forStatement)));
      List<Integer> breakJumps = new ArrayList<>();
      activeLoopVariables.add(
          LoopNames.normalize(
              forStatement
                  .indexVariable()
                  .map(index -> List.of(forStatement.variable(), index))
                  .orElseGet(() -> List.of(forStatement.variable()))));
      activeLoopStarts.add(iterate);
      activeLoopBreaks.add(breakJumps);
      compileStatements(forStatement.body(), instructions, forkVectors);
      activeLoopVariables.removeLast();
      activeLoopStarts.removeLast();
      activeLoopBreaks.removeLast();
      instructions.add(new Instruction(Opcode.JUMP, iterate));
      int loopExit = instructions.size();
      instructions.add(new Instruction(Opcode.LEAVE_LOOP, iterate));
      patchNumericOperand(iterate, loopExit, instructions);
      for (int breakJump : breakJumps) {
        patchJump(breakJump, loopExit, instructions);
      }
      return;
    }
    if (statement instanceof Ast.Break breakStatement) {
      int loopIndex =
          LoopNames.find(activeLoopVariables, names -> names, breakStatement.loopVariable());
      if (loopIndex < 0) {
        throw new IllegalArgumentException(
            "unknown loop variable: " + breakStatement.loopVariable().orElse("<unnamed>"));
      }
      int breakJump = addJump(Opcode.JUMP, controlPath(breakStatement), instructions);
      activeLoopBreaks.get(loopIndex).add(breakJump);
      return;
    }
    if (statement instanceof Ast.Continue continueStatement) {
      int loopIndex =
          LoopNames.find(activeLoopVariables, names -> names, continueStatement.loopVariable());
      if (loopIndex < 0) {
        throw new IllegalArgumentException(
            "Invalid loop name: " + continueStatement.loopVariable().orElse("<unnamed>"));
      }
      instructions.add(
          new Instruction(
              Opcode.JUMP,
              activeLoopStarts.get(loopIndex),
              controlPath(continueStatement)));
      return;
    }
    if (statement instanceof Ast.Fork forkStatement) {
      int vectorIndex = forkVectors.size();
      compileExpression(forkStatement.delay(), instructions);
      List<Instruction> childInstructions = new ArrayList<>();
      List<BytecodeProgram> childForkVectors = new ArrayList<>();
      compileStatements(forkStatement.body(), childInstructions, childForkVectors);
      if (forkStatement.body().isEmpty()
          || !(forkStatement.body().getLast() instanceof Ast.Return)) {
        int firstImplicitInstruction = childInstructions.size();
        childInstructions.add(new Instruction(Opcode.PUSH_INTEGER, 0));
        childInstructions.add(new Instruction(Opcode.RETURN));
        assignSourceLine(
            childInstructions,
            firstImplicitInstruction,
            childInstructions.size(),
            childInstructions.size() == 2
                ? expressionSourceLine(forkStatement.delay())
                : OptionalInt.of(childInstructions.get(firstImplicitInstruction - 1).sourceLine()));
      }
      forkVectors.add(
          new BytecodeProgram(
              childInstructions,
              childForkVectors,
              unparse(new Ast.Program(forkStatement.body()))));
      instructions.add(new Instruction(Opcode.FORK, vectorIndex));
      instructions.add(
          forkStatement
              .taskIdVariable()
              .<Instruction>map(variable -> new Instruction(
                  Opcode.STORE_LOCAL, BytecodeProgram.UNCOUNTED_STORE, variable))
              .orElseGet(() -> new Instruction(Opcode.POP)));
      return;
    }
    if (statement instanceof Ast.Try tryStatement) {
      compileTry(tryStatement, instructions, forkVectors);
      return;
    }
    throw new AssertionError("unreachable MOO statement variant: " + statement);
  }

  private void compileIf(
      Ast.If statement, List<Instruction> instructions, List<BytecodeProgram> forkVectors) {
    List<Integer> endJumps = new ArrayList<>();
    compileExpression(statement.condition(), instructions);
    int nextBranch = addJump(Opcode.JUMP_IF_FALSE, instructions);
    compileStatements(statement.body(), instructions, forkVectors);
    endJumps.add(addJump(Opcode.JUMP, instructions));
    patchJump(nextBranch, instructions.size(), instructions);

    for (Ast.ElseIf elseIf : statement.elseIfs()) {
      compileExpression(elseIf.condition(), instructions);
      nextBranch = addJump(Opcode.JUMP_IF_FALSE, instructions);
      compileStatements(elseIf.body(), instructions, forkVectors);
      endJumps.add(addJump(Opcode.JUMP, instructions));
      patchJump(nextBranch, instructions.size(), instructions);
    }
    compileStatements(statement.elseBody(), instructions, forkVectors);
    int endTarget = instructions.size();
    for (int jump : endJumps) {
      patchJump(jump, endTarget, instructions);
    }
  }

  private void compileTry(
      Ast.Try statement, List<Instruction> instructions, List<BytecodeProgram> forkVectors) {
    for (Ast.ExceptClause clause : statement.exceptClauses()) {
      compileDynamicErrors(clause.errors(), instructions);
    }
    int ownerEnter = instructions.size();
    instructions.add(new Instruction(Opcode.JUMP, -1));

    int clauseCount = statement.exceptClauses().size();
    int[] clauseEnters = new int[clauseCount];
    for (int index = clauseCount - 1; index >= 0; index--) {
      clauseEnters[index] = instructions.size();
      instructions.add(new Instruction(Opcode.JUMP, -1));
    }

    compileStatements(statement.body(), instructions, forkVectors);

    int[] normalCleanupTargets = new int[clauseCount];
    for (int index = 0; index < clauseCount; index++) {
      normalCleanupTargets[index] = instructions.size();
      instructions.add(new Instruction(Opcode.LEAVE_HANDLER));
    }
    int ownerCleanupTarget = instructions.size();
    instructions.add(new Instruction(Opcode.LEAVE_HANDLER));

    int[] catchTargets = new int[clauseCount];
    for (int index = 0; index < clauseCount; index++) {
      Ast.ExceptClause clause = statement.exceptClauses().get(index);
      catchTargets[index] = instructions.size();
      compileStatements(clause.body(), instructions, forkVectors);
      instructions.add(new Instruction(Opcode.LEAVE_HANDLER));
    }

    int finallyTarget = -1;
    if (statement.finallyClause().isPresent()) {
      finallyTarget = instructions.size();
      compileStatements(statement.finallyClause().orElseThrow().body(), instructions, forkVectors);
      instructions.add(new Instruction(Opcode.END_FINALLY));
    }
    int endTarget = instructions.size();
    instructions.set(
        ownerEnter,
        new Instruction(
            new HandlerSpec(
                -1, Optional.empty(), false, List.of(), false, finallyTarget, endTarget, -1, false,
                ownerEnter),
            controlPath(statement), (int) statement.exceptClauses().stream()
                .filter(clause -> dynamicErrors(clause.errors())).count()));

    int pendingSelectors = 0;
    for (int index = 0; index < clauseCount; index++) {
      Ast.ExceptClause clause = statement.exceptClauses().get(index);
      boolean catchesAny = clause.errors() instanceof Ast.AnyErrors;
      List<String> caughtErrors =
          clause.errors() instanceof Ast.ErrorList errors ? errors.staticNames().orElse(List.of()) : List.of();
      int nextCleanupTarget =
          index + 1 < clauseCount ? normalCleanupTargets[index + 1] : ownerCleanupTarget;
      instructions.set(
          clauseEnters[index],
          new Instruction(
              new HandlerSpec(
                  catchTargets[index],
                  clause.variable(),
                  catchesAny,
                  caughtErrors,
                  true,
                  -1,
                  nextCleanupTarget, -1, dynamicErrors(clause.errors()), clauseEnters[index]),
              controlPath(clause), pendingSelectors));
      if (dynamicErrors(clause.errors())) pendingSelectors++;
    }
  }

  private void compileStatements(
      List<Ast.Statement> statements,
      List<Instruction> instructions,
      List<BytecodeProgram> forkVectors) {
    for (Ast.Statement statement : statements) {
      compileStatement(statement, instructions, forkVectors);
    }
  }

  private void compileExpression(Ast.Expression expression, List<Instruction> instructions) {
    int firstInstruction = instructions.size();
    compileExpressionBody(expression, instructions);
    assignSourceLine(
        instructions, firstInstruction, instructions.size(), expressionSourceLine(expression));
  }

  private void compileExpressionBody(Ast.Expression expression, List<Instruction> instructions) {
    if (expression instanceof Ast.IntegerLiteral integer) {
      instructions.add(new Instruction(Opcode.PUSH_INTEGER, integer.value()));
      return;
    }
    if (expression instanceof Ast.FloatLiteral floating) {
      FloatValue literal = new FloatValue(floating.value());
      FloatValue interned = floatLiterals.computeIfAbsent(literal, value -> value);
      instructions.add(
          new Instruction(Opcode.PUSH_FLOAT, Double.doubleToRawLongBits(interned.value())));
      return;
    }
    if (expression instanceof Ast.StringLiteral string) {
      instructions.add(new Instruction(
          Opcode.PUSH_STRING, stringLiterals.computeIfAbsent(
              string.value(), value -> internLiterals ? value.intern() : value)));
      return;
    }
    if (expression instanceof Ast.ObjectLiteral object) {
      instructions.add(new Instruction(Opcode.PUSH_OBJECT, object.value()));
      return;
    }
    if (expression instanceof Ast.ErrorLiteral error) {
      instructions.add(new Instruction(Opcode.PUSH_ERROR, error.name()));
      return;
    }
    if (expression instanceof Ast.Identifier identifier) {
      instructions.add(new Instruction(Opcode.LOAD_LOCAL, identifier.name()));
      return;
    }
    if (expression instanceof Ast.ListLiteral list) {
      compileArguments(list.elements(), instructions);
      return;
    }
    if (expression instanceof Ast.MapLiteral map) {
      for (Ast.MapEntry entry : map.entries()) {
        compileExpression(entry.value(), instructions);
        compileExpression(entry.key(), instructions);
      }
      instructions.add(new Instruction(Opcode.BUILD_MAP, map.entries().size()));
      return;
    }
    if (expression instanceof Ast.Call call) {
      compileArguments(call.arguments(), instructions);
      instructions.add(new Instruction(Opcode.CALL, call.name(), callPath(call)));
      return;
    }
    if (expression instanceof Ast.VerbCall call) {
      compileExpression(call.object(), instructions);
      compileExpression(call.name(), instructions);
      compileArguments(call.arguments(), instructions);
      instructions.add(new Instruction(Opcode.CALL_VERB, callPath(call)));
      return;
    }
    if (expression instanceof Ast.PropertyAccess property) {
      compileExpression(property.object(), instructions);
      compileExpression(property.property(), instructions);
      instructions.add(new Instruction(Opcode.GET_PROPERTY));
      return;
    }
    if (expression instanceof Ast.IndexAccess index) {
      compileExpression(index.collection(), instructions);
      instructions.add(new Instruction(Opcode.ENTER_INDEX));
      compileExpression(index.index(), instructions);
      instructions.add(new Instruction(Opcode.INDEX, controlPath(index)));
      return;
    }
    if (expression instanceof Ast.RangeAccess range) {
      compileExpression(range.collection(), instructions);
      instructions.add(new Instruction(Opcode.ENTER_INDEX));
      compileExpression(range.start(), instructions);
      compileExpression(range.end(), instructions);
      instructions.add(new Instruction(Opcode.RANGE));
      return;
    }
    if (expression instanceof Ast.FirstIndex) {
      instructions.add(new Instruction(Opcode.FIRST));
      return;
    }
    if (expression instanceof Ast.LastIndex) {
      instructions.add(new Instruction(Opcode.LAST));
      return;
    }
    if (expression instanceof Ast.Assignment assignment) {
      compileAssignment(assignment, instructions);
      return;
    }
    if (expression instanceof Ast.Unary unary) {
      compileExpression(unary.operand(), instructions);
      instructions.add(
          new Instruction(
              switch (unary.operator()) {
                case NEGATE -> Opcode.NEGATE;
                case NOT -> Opcode.NOT;
                case COMPLEMENT -> Opcode.COMPLEMENT;
              }));
      return;
    }
    if (expression instanceof Ast.Binary binary) {
      compileBinary(binary, instructions);
      return;
    }
    if (expression instanceof Ast.Ternary ternary) {
      compileTernary(ternary, instructions);
      return;
    }
    if (expression instanceof Ast.Catch catchExpression) {
      compileCatch(catchExpression, instructions);
      return;
    }
    if (expression instanceof Ast.Splice) {
      throw new IllegalArgumentException("splice expression requires list or argument context");
    }
    if (expression instanceof Ast.ScatterElement) {
      throw new IllegalArgumentException("scatter element requires assignment-target context");
    }
    throw new AssertionError("unreachable MOO expression variant: " + expression);
  }

  private void compileArguments(List<Ast.Expression> arguments, List<Instruction> instructions) {
    if (arguments.isEmpty()) instructions.add(new Instruction(Opcode.BUILD_LIST, 0));
    for (int index = 0; index < arguments.size(); index++) {
      Ast.Expression argument = arguments.get(index);
      if (argument instanceof Ast.Splice splice) {
        compileExpression(splice.value(), instructions);
        instructions.add(new Instruction(Opcode.LIST_EXTEND, index == 0 ? 1 : 0));
      } else {
        compileExpression(argument, instructions);
        instructions.add(new Instruction(Opcode.LIST_APPEND, index == 0 ? 1 : 0));
      }
    }
  }

  private void compileAssignment(Ast.Assignment assignment, List<Instruction> instructions) {
    if (assignment.target() instanceof Ast.VariableTarget variable) {
      compileExpression(assignment.value(), instructions);
      instructions.add(new Instruction(Opcode.DUP));
      instructions.add(new Instruction(Opcode.STORE_LOCAL, variable.name()));
      return;
    }
    if (assignment.target() instanceof Ast.PropertyTarget property) {
      compileExpression(property.object(), instructions);
      compileExpression(property.property(), instructions);
      compileExpression(assignment.value(), instructions);
      instructions.add(new Instruction(Opcode.SET_PROPERTY));
      return;
    }
    if (assignment.target() instanceof Ast.IndexTarget || assignment.target() instanceof Ast.RangeTarget) {
      Ast.AssignmentTarget target = assignment.target();
      Ast.Expression root = target instanceof Ast.IndexTarget index ? index.collection()
          : ((Ast.RangeTarget) target).collection();
      List<Ast.IndexAccess> parents = new ArrayList<>();
      while (root instanceof Ast.IndexAccess parent) {
        parents.addFirst(parent);
        root = parent.collection();
      }
      if (root instanceof Ast.PropertyAccess property) {
        compileExpression(property.object(), instructions);
        compileExpression(property.property(), instructions);
        instructions.add(new Instruction(Opcode.DUP_PAIR));
        instructions.add(new Instruction(Opcode.GET_PROPERTY));
      } else if (root instanceof Ast.Identifier owner) {
        instructions.add(new Instruction(Opcode.LOAD_LOCAL, owner.name()));
      } else {
        throw new IllegalArgumentException("indexed assignment requires a local or property owner");
      }
      for (Ast.IndexAccess parent : parents) {
        instructions.add(new Instruction(Opcode.ENTER_INDEX));
        compileExpression(parent.index(), instructions);
        instructions.add(new Instruction(Opcode.INDEX, 1, controlPath(parent)));
      }
      instructions.add(new Instruction(Opcode.ENTER_INDEX));
      if (target instanceof Ast.IndexTarget index) {
        compileExpression(index.index(), instructions);
      } else if (target instanceof Ast.RangeTarget range) {
        compileExpression(range.start(), instructions);
        compileExpression(range.end(), instructions);
      }
      compileExpression(assignment.value(), instructions);
      instructions.add(new Instruction(Opcode.PUT_TEMP));
      instructions.add(target instanceof Ast.IndexTarget
          ? new Instruction(Opcode.SET_INDEX, controlPath(target)) : new Instruction(Opcode.SET_RANGE));
      for (int index = parents.size() - 1; index >= 0; index--) {
        instructions.add(new Instruction(Opcode.SET_PARENT_INDEX, controlPath(parents.get(index))));
      }
      if (root instanceof Ast.Identifier owner) {
        instructions.add(new Instruction(Opcode.STORE_LOCAL, owner.name()));
      } else {
        instructions.add(new Instruction(Opcode.SET_PROPERTY));
        instructions.add(new Instruction(Opcode.POP));
      }
      instructions.add(new Instruction(Opcode.PUSH_TEMP));
      return;
    }
    if (assignment.target() instanceof Ast.ScatterTarget scatter) {
      compileExpression(assignment.value(), instructions);
      int scatterInstruction = instructions.size();
      instructions.add(new Instruction(Opcode.SCATTER, 0, ""));
      List<String> encodedElements = new ArrayList<>();
      for (Ast.ScatterElement element : scatter.elements()) {
        if (element.defaultValue().isPresent()) {
          encodedElements.add("$" + element.name() + ":" + instructions.size());
          compileExpression(element.defaultValue().orElseThrow(), instructions);
          instructions.add(new Instruction(Opcode.STORE_LOCAL, element.name()));
        } else {
          encodedElements.add((element.rest() ? "@" : element.optional() ? "?" : "") + element.name());
        }
      }
      instructions.set(scatterInstruction,
          new Instruction(Opcode.SCATTER, instructions.size(), String.join(",", encodedElements)));
      return;
    }
    throw new AssertionError("unreachable assignment target variant: " + assignment.target());
  }

  private void compileBinary(Ast.Binary binary, List<Instruction> instructions) {
    compileExpression(binary.left(), instructions);
    if (binary.operator() == Ast.BinaryOperator.AND || binary.operator() == Ast.BinaryOperator.OR) {
      instructions.add(new Instruction(Opcode.DUP));
      Opcode jumpOpcode =
          binary.operator() == Ast.BinaryOperator.AND ? Opcode.JUMP_IF_FALSE : Opcode.JUMP_IF_TRUE;
      int endJump = addJump(jumpOpcode, instructions);
      instructions.add(new Instruction(Opcode.POP));
      compileExpression(binary.right(), instructions);
      patchJump(endJump, instructions.size(), instructions);
      return;
    }
    compileExpression(binary.right(), instructions);
    instructions.add(new Instruction(binaryOpcode(binary.operator())));
  }

  private void compileTernary(Ast.Ternary ternary, List<Instruction> instructions) {
    compileExpression(ternary.condition(), instructions);
    int falseJump = addJump(Opcode.JUMP_IF_FALSE, instructions);
    compileExpression(ternary.trueExpression(), instructions);
    int endJump = addJump(Opcode.JUMP, instructions);
    patchJump(falseJump, instructions.size(), instructions);
    compileExpression(ternary.falseExpression(), instructions);
    patchJump(endJump, instructions.size(), instructions);
  }

  private void compileCatch(Ast.Catch expression, List<Instruction> instructions) {
    compileDynamicErrors(expression.errors(), instructions);
    String caughtLocal = "$caught" + catchSequence++;
    AstPath ownerPath = controlPath(expression);
    int ownerEnter = instructions.size();
    instructions.add(new Instruction(Opcode.JUMP, -1));
    int clauseEnter = instructions.size();
    instructions.add(new Instruction(Opcode.JUMP, -1));
    compileExpression(expression.guarded(), instructions);
    instructions.add(new Instruction(Opcode.LEAVE_HANDLER));
    int ownerCleanupTarget = instructions.size();
    instructions.add(new Instruction(Opcode.LEAVE_HANDLER));
    int catchTarget = instructions.size();
    if (expression.fallback().isPresent()) {
      compileExpression(expression.fallback().orElseThrow(), instructions);
    } else {
      instructions.add(new Instruction(Opcode.LOAD_LOCAL, 1, caughtLocal));
    }
    instructions.add(new Instruction(Opcode.LEAVE_HANDLER));
    int endTarget = instructions.size();
    boolean catchesAny = expression.errors() instanceof Ast.AnyErrors;
    List<String> caughtErrors =
        expression.errors() instanceof Ast.ErrorList errors ? errors.staticNames().orElse(List.of()) : List.of();
    instructions.set(
        ownerEnter,
        new Instruction(
            new HandlerSpec(
                -1, Optional.empty(), false, List.of(), false, -1, endTarget, -1, false, ownerEnter),
            ownerPath,
            dynamicErrors(expression.errors()) ? 1 : 0));
    instructions.set(
        clauseEnter,
        new Instruction(
            new HandlerSpec(
                catchTarget,
                Optional.of(caughtLocal),
                catchesAny,
                caughtErrors,
                false,
                -1,
                ownerCleanupTarget, -1, dynamicErrors(expression.errors()), clauseEnter),
            ownerPath.child(2, 0)));
  }

  private static boolean dynamicErrors(Ast.ErrorSelector selector) {
    return selector instanceof Ast.ErrorList list && list.staticNames().isEmpty();
  }

  private void compileDynamicErrors(Ast.ErrorSelector selector, List<Instruction> instructions) {
    if (dynamicErrors(selector)) {
      compileArguments(((Ast.ErrorList) selector).expressions(), instructions);
    }
  }

  private static OptionalInt statementSourceLine(Ast.Statement statement) {
    if (statement instanceof Ast.Return returnStatement) {
      return returnStatement
          .span()
          .map(span -> OptionalInt.of(span.line()))
          .orElseGet(
              () ->
                  returnStatement
                      .value()
                      .map(MooCompiler::expressionSourceLine)
                      .orElseGet(OptionalInt::empty));
    }
    if (statement instanceof Ast.ExpressionStatement expressionStatement) {
      return expressionStatement
          .span()
          .map(span -> OptionalInt.of(span.line()))
          .orElseGet(() -> expressionSourceLine(expressionStatement.expression()));
    }
    if (statement instanceof Ast.If ifStatement) {
      return ifStatement
          .span()
          .map(span -> OptionalInt.of(span.line()))
          .orElseGet(() -> expressionSourceLine(ifStatement.condition()));
    }
    if (statement instanceof Ast.While whileStatement) {
      return expressionSourceLine(whileStatement.condition());
    }
    if (statement instanceof Ast.For forStatement) {
      return expressionSourceLine(forStatement.iterable());
    }
    if (statement instanceof Ast.Fork forkStatement) {
      return expressionSourceLine(forkStatement.delay());
    }
    if (statement instanceof Ast.Try tryStatement && !tryStatement.body().isEmpty()) {
      return statementSourceLine(tryStatement.body().getFirst());
    }
    return OptionalInt.empty();
  }

  private static OptionalInt expressionSourceLine(Ast.Expression expression) {
    Optional<Ast.SourceSpan> span =
        switch (expression) {
          case Ast.Identifier value -> value.span();
          case Ast.IntegerLiteral value -> value.span();
          case Ast.FloatLiteral value -> value.span();
          case Ast.StringLiteral value -> value.span();
          case Ast.ObjectLiteral value -> value.span();
          case Ast.ErrorLiteral value -> value.span();
          case Ast.ListLiteral value -> value.span();
          case Ast.MapLiteral value -> value.span();
          case Ast.Call value -> value.span();
          case Ast.VerbCall value -> value.span();
          case Ast.Assignment value -> value.span();
          case Ast.IndexAccess value -> value.span();
          case Ast.RangeAccess value -> value.span();
          case Ast.FirstIndex value -> value.span();
          case Ast.LastIndex value -> value.span();
          case Ast.Unary value -> value.span();
          case Ast.Binary value -> value.span();
          case Ast.Ternary value -> value.span();
          default -> Optional.empty();
        };
    if (span.isPresent()) {
      return OptionalInt.of(span.orElseThrow().line());
    }
    if (expression instanceof Ast.Splice splice) {
      return expressionSourceLine(splice.value());
    }
    if (expression instanceof Ast.ScatterElement scatter) {
      return scatter.defaultValue().map(MooCompiler::expressionSourceLine).orElseGet(OptionalInt::empty);
    }
    if (expression instanceof Ast.VerbCall call) {
      return expressionSourceLine(call.object());
    }
    if (expression instanceof Ast.PropertyAccess property) {
      return expressionSourceLine(property.object());
    }
    if (expression instanceof Ast.Unary unary) {
      return expressionSourceLine(unary.operand());
    }
    if (expression instanceof Ast.Catch catchExpression) {
      return expressionSourceLine(catchExpression.guarded());
    }
    return OptionalInt.empty();
  }

  private static void assignSourceLine(
      List<Instruction> instructions, int start, int end, OptionalInt sourceLine) {
    if (sourceLine.isEmpty()) {
      return;
    }
    for (int index = start; index < end; index++) {
      Instruction instruction = instructions.get(index);
      if (instruction.sourceLine() == 0) {
        instructions.set(
            index,
            new Instruction(
                instruction.opcode(),
                instruction.operand(),
                instruction.text(),
                instruction.handler(),
                sourceLine.orElseThrow(),
                instruction.astPath()));
      }
    }
  }

  private static Opcode binaryOpcode(Ast.BinaryOperator operator) {
    return switch (operator) {
      case ADD -> Opcode.ADD;
      case SUBTRACT -> Opcode.SUBTRACT;
      case MULTIPLY -> Opcode.MULTIPLY;
      case DIVIDE -> Opcode.DIVIDE;
      case REMAINDER -> Opcode.REMAINDER;
      case POWER -> Opcode.POWER;
      case BITOR -> Opcode.BITOR;
      case BITAND -> Opcode.BITAND;
      case BITXOR -> Opcode.BITXOR;
      case BITSHL -> Opcode.BITSHL;
      case BITSHR -> Opcode.BITSHR;
      case EQUAL -> Opcode.EQUAL;
      case NOT_EQUAL -> Opcode.NOT_EQUAL;
      case LESS_THAN -> Opcode.LESS_THAN;
      case LESS_THAN_OR_EQUAL -> Opcode.LESS_THAN_OR_EQUAL;
      case GREATER_THAN -> Opcode.GREATER_THAN;
      case GREATER_THAN_OR_EQUAL -> Opcode.GREATER_THAN_OR_EQUAL;
      case IN -> Opcode.IN;
      case AND, OR -> throw new AssertionError("short-circuit operator reached direct lowering");
    };
  }

  private static int addJump(Opcode opcode, List<Instruction> instructions) {
    int index = instructions.size();
    instructions.add(new Instruction(opcode, -1));
    return index;
  }

  private static int addJump(
      Opcode opcode, AstPath astPath, List<Instruction> instructions) {
    int index = instructions.size();
    instructions.add(new Instruction(opcode, -1, astPath));
    return index;
  }

  private static void patchJump(int instructionIndex, int target, List<Instruction> instructions) {
    patchNumericOperand(instructionIndex, target, instructions);
  }

  private static void patchNumericOperand(
      int instructionIndex, int target, List<Instruction> instructions) {
    Instruction previous = instructions.get(instructionIndex);
    Instruction replacement =
        new Instruction(
            previous.opcode(),
            java.util.OptionalLong.of(target),
            previous.text(),
            previous.handler(),
            previous.sourceLine(),
            previous.astPath());
    instructions.set(instructionIndex, replacement);
  }
}
