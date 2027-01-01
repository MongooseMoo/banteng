package world.mongoose.banteng.syntax;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.math.BigDecimal;
import java.util.function.DoubleFunction;
import java.util.function.UnaryOperator;

/** Canonically renders the complete MOO syntax tree accepted by {@link MooParser}. */
public final class MooUnparser {
  private static final int ASSIGNMENT_PRECEDENCE = 1;
  private static final int TERNARY_PRECEDENCE = 2;
  private static final int OR_PRECEDENCE = 3;
  private static final int AND_PRECEDENCE = OR_PRECEDENCE;
  private static final int COMPARISON_PRECEDENCE = 5;
  private static final int BITWISE_PRECEDENCE = 6;
  private static final int SHIFT_PRECEDENCE = 7;
  private static final int ADDITIVE_PRECEDENCE = 8;
  private static final int MULTIPLICATIVE_PRECEDENCE = 9;
  private static final int POWER_PRECEDENCE = 10;
  private static final int UNARY_PRECEDENCE = 11;
  private static final int POSTFIX_PRECEDENCE = 12;
  private static final int PRIMARY_PRECEDENCE = 13;

  private MooUnparser() {}

  /** Returns deterministic line-oriented MOO source for {@code program}. */
  public static String unparse(Ast.Program program) {
    return unparse(program, MooUnparser::canonicalVariableName);
  }

  /** Renders MOO source with the caller's spelling for each variable. */
  public static String unparse(Ast.Program program, UnaryOperator<String> variableName) {
    return unparse(program, false, MooUnparser::roundTripFloatLiteral, variableName);
  }

  /** Renders MOO source with the caller's float literal formatting. */
  public static String unparse(
      Ast.Program program, boolean parenthesize, DoubleFunction<String> floatLiteral) {
    return unparse(program, parenthesize, floatLiteral, MooUnparser::canonicalVariableName);
  }

  private static String unparse(Ast.Program program, boolean parenthesize,
      DoubleFunction<String> floatLiteral, UnaryOperator<String> variableName) {
    Objects.requireNonNull(program, "program");
    Renderer renderer = new Renderer(parenthesize, floatLiteral, variableName);
    renderer.statements(program.statements(), 0);
    return renderer.text.toString();
  }

  private static final class Renderer {
    private final StringBuilder text = new StringBuilder();
    private final boolean parenthesize;
    private final DoubleFunction<String> floatLiteral;
    private final UnaryOperator<String> variableName;

    private Renderer(boolean parenthesize, DoubleFunction<String> floatLiteral,
        UnaryOperator<String> variableName) {
      this.parenthesize = parenthesize;
      this.floatLiteral = floatLiteral;
      this.variableName = variableName;
    }

    private void statements(List<Ast.Statement> statements, int indentation) {
      for (Ast.Statement statement : statements) {
        statement(statement, indentation);
      }
    }

    private void statement(Ast.Statement statement, int indentation) {
      if (statement instanceof Ast.ExpressionStatement expressionStatement) {
        line(
            indentation, expression(expressionStatement.expression(), ASSIGNMENT_PRECEDENCE) + ";");
        return;
      }
      if (statement instanceof Ast.Return returnStatement) {
        line(
            indentation,
            returnStatement.value().isPresent()
                ? "return "
                    + expression(returnStatement.value().orElseThrow(), ASSIGNMENT_PRECEDENCE)
                    + ";"
                : "return;");
        return;
      }
      if (statement instanceof Ast.If ifStatement) {
        line(
            indentation, "if (" + expression(ifStatement.condition(), ASSIGNMENT_PRECEDENCE) + ")");
        statements(ifStatement.body(), indentation + 1);
        for (Ast.ElseIf elseIf : ifStatement.elseIfs()) {
          line(
              indentation,
              "elseif (" + expression(elseIf.condition(), ASSIGNMENT_PRECEDENCE) + ")");
          statements(elseIf.body(), indentation + 1);
        }
        if (!ifStatement.elseBody().isEmpty()) {
          line(indentation, "else");
          statements(ifStatement.elseBody(), indentation + 1);
        }
        line(indentation, "endif");
        return;
      }
      if (statement instanceof Ast.While whileStatement) {
        line(
            indentation,
            "while"
                + whileStatement
                    .loopVariable()
                    .map(name -> " " + variableName.apply(name))
                    .orElse("")
                + " ("
                + expression(whileStatement.condition(), ASSIGNMENT_PRECEDENCE)
                + ")");
        statements(whileStatement.body(), indentation + 1);
        line(indentation, "endwhile");
        return;
      }
      if (statement instanceof Ast.For forStatement) {
        line(
            indentation,
            "for "
                + variableName.apply(forStatement.variable())
                + forStatement
                    .indexVariable()
                    .map(index -> ", " + variableName.apply(index))
                    .orElse("")
                + (forStatement.rangeEnd().isPresent() ? " in [" : " in (")
                + expression(forStatement.iterable(), ASSIGNMENT_PRECEDENCE)
                + forStatement
                    .rangeEnd()
                    .map(end -> ".." + expression(end, ASSIGNMENT_PRECEDENCE) + "]")
                    .orElse(")"));
        statements(forStatement.body(), indentation + 1);
        line(indentation, "endfor");
        return;
      }
      if (statement instanceof Ast.Break breakStatement) {
        line(
            indentation,
            breakStatement
                .loopVariable()
                .map(name -> "break " + variableName.apply(name) + ";")
                .orElse("break;"));
        return;
      }
      if (statement instanceof Ast.Continue continueStatement) {
        line(
            indentation,
            continueStatement
                .loopVariable()
                .map(name -> "continue " + variableName.apply(name) + ";")
                .orElse("continue;"));
        return;
      }
      if (statement instanceof Ast.Fork forkStatement) {
        line(
            indentation,
            "fork"
                + forkStatement
                    .taskIdVariable()
                    .map(variable -> " " + variableName.apply(variable))
                    .orElse("")
                + " ("
                + expression(forkStatement.delay(), ASSIGNMENT_PRECEDENCE)
                + ")");
        statements(forkStatement.body(), indentation + 1);
        line(indentation, "endfork");
        return;
      }
      if (statement instanceof Ast.Try tryStatement) {
        line(indentation, "try");
        statements(tryStatement.body(), indentation + 1);
        for (Ast.ExceptClause clause : tryStatement.exceptClauses()) {
          line(
              indentation,
              "except"
                  + clause
                      .variable()
                      .map(variable -> " " + variableName.apply(variable))
                      .orElse("")
                  + " ("
                  + errors(clause.errors())
                  + ")");
          statements(clause.body(), indentation + 1);
        }
        if (tryStatement.finallyClause().isPresent()) {
          line(indentation, "finally");
          statements(tryStatement.finallyClause().orElseThrow().body(), indentation + 1);
        }
        line(indentation, "endtry");
        return;
      }
      throw new IllegalArgumentException("unsupported statement: " + statement);
    }

    private void line(int indentation, String line) {
      if (!text.isEmpty()) {
        text.append('\n');
      }
      text.append("  ".repeat(indentation)).append(line);
    }

    private String errors(Ast.ErrorSelector selector) {
      return switch (selector) {
        case Ast.AnyErrors ignored -> "ANY";
        case Ast.ErrorList list -> joinExpressions(list.expressions());
      };
    }

    private String expression(Ast.Expression expression, int minimumPrecedence) {
      int precedence = precedence(expression);
      String rendered;
      switch (expression) {
        case Ast.Identifier identifier -> {
          rendered = variableName.apply(identifier.name());
        }
        case Ast.IntegerLiteral integer -> {
          rendered = Long.toString(integer.value());
        }
        case Ast.FloatLiteral floating -> {
          if (!Double.isFinite(floating.value())) {
            throw new IllegalArgumentException("non-finite float literal");
          }
          rendered = floatLiteral.apply(floating.value());
        }
        case Ast.StringLiteral string -> {
          rendered = quote(string.value());
        }
        case Ast.ObjectLiteral object -> {
          rendered = "#" + object.value();
        }
        case Ast.ErrorLiteral error -> {
          rendered = error.name();
        }
        case Ast.ListLiteral list -> {
          rendered = "{" + joinExpressions(list.elements()) + "}";
        }
        case Ast.MapLiteral map -> {
          StringBuilder entries = new StringBuilder();
          for (Ast.MapEntry entry : map.entries()) {
            if (!entries.isEmpty()) {
              entries.append(", ");
            }
            entries
                .append(expression(entry.key(), ASSIGNMENT_PRECEDENCE))
                .append(" -> ")
                .append(expression(entry.value(), ASSIGNMENT_PRECEDENCE));
          }
          rendered = "[" + entries + "]";
        }
        case Ast.Splice splice -> {
          rendered = "@" + expression(splice.value(), UNARY_PRECEDENCE);
        }
        case Ast.ScatterElement element -> {
          rendered =
              (element.rest() ? "@" : element.optional() ? "?" : "")
                  + variableName.apply(element.name())
                  + element
                      .defaultValue()
                      .map(value -> " = " + expression(value, ASSIGNMENT_PRECEDENCE))
                      .orElse("");
        }
        case Ast.Call call -> {
          // Toast prints the name a builtin is registered with, and all of those are lower case.
          rendered = call.name().toLowerCase(Locale.ROOT) + "(" + joinExpressions(call.arguments()) + ")";
        }
        case Ast.VerbCall verbCall -> {
          Optional<String> name = staticName(verbCall.name());
          Optional<String> systemName = systemName(verbCall.object(), verbCall.name());
          rendered =
              systemName.map(value -> "$" + value).orElseGet(
                      () ->
                          expression(verbCall.object(), POSTFIX_PRECEDENCE)
                              + ":"
                              + (name.isEmpty()
                                  ? "("
                                      + expression(verbCall.name(), ASSIGNMENT_PRECEDENCE)
                                      + ")"
                                  : name.orElseThrow()))
                  + "("
                  + joinExpressions(verbCall.arguments())
                  + ")";
        }
        case Ast.Assignment assignment -> {
          rendered =
              assignmentTarget(assignment.target())
                  + " = "
                  + expression(assignment.value(), ASSIGNMENT_PRECEDENCE);
        }
        case Ast.PropertyAccess property -> {
          Optional<String> name = staticName(property.property());
          Optional<String> systemName = systemName(property.object(), property.property());
          rendered =
              systemName.map(value -> "$" + value).orElseGet(
                  () ->
                      propertyOwner(property.object())
                          + "."
                          + (name.isEmpty()
                              ? "("
                                  + expression(property.property(), ASSIGNMENT_PRECEDENCE)
                                  + ")"
                              : name.orElseThrow()));
        }
        case Ast.IndexAccess index -> {
          rendered =
              expression(index.collection(), POSTFIX_PRECEDENCE)
                  + "["
                  + expression(index.index(), ASSIGNMENT_PRECEDENCE)
                  + "]";
        }
        case Ast.RangeAccess range -> {
          rendered =
              expression(range.collection(), POSTFIX_PRECEDENCE)
                  + "["
                  + expression(range.start(), ASSIGNMENT_PRECEDENCE)
                  + ".."
                  + expression(range.end(), ASSIGNMENT_PRECEDENCE)
                  + "]";
        }
        case Ast.FirstIndex(_) -> {
          rendered = "^";
        }
        case Ast.LastIndex(_) -> {
          rendered = "$";
        }
        case Ast.Unary unary -> {
          rendered = operatorSpelling(unary.operator()) + expression(unary.operand(), UNARY_PRECEDENCE);
        }
        case Ast.Binary binary -> {
          int operatorPrecedence = binaryPrecedence(binary.operator());
          boolean rightAssociative = binary.operator() == Ast.BinaryOperator.POWER;
          rendered =
              expression(binary.left(), operatorPrecedence + (rightAssociative ? 1 : 0))
                  + " "
                  + operatorSpelling(binary.operator())
                  + " "
                  + expression(binary.right(), operatorPrecedence + (rightAssociative ? 0 : 1));
        }
        case Ast.Ternary ternary -> {
          rendered =
              expression(ternary.condition(), TERNARY_PRECEDENCE + 1)
                  + " ? "
                  + expression(ternary.trueExpression(), ASSIGNMENT_PRECEDENCE)
                  + " | "
                  + expression(ternary.falseExpression(), ASSIGNMENT_PRECEDENCE);
        }
        case Ast.Catch catchExpression -> {
          rendered =
              "`"
                  + expression(catchExpression.guarded(), ASSIGNMENT_PRECEDENCE)
                  + " ! "
                  + errors(catchExpression.errors())
                  + catchExpression
                      .fallback()
                      .map(value -> " => " + expression(value, ASSIGNMENT_PRECEDENCE))
                      .orElse("")
                  + "'";
        }
      }
      return precedence < minimumPrecedence
              || (parenthesize && minimumPrecedence > ASSIGNMENT_PRECEDENCE
                  && precedence < POSTFIX_PRECEDENCE)
          ? "(" + rendered + ")" : rendered;
    }

    /** Toast unparse.cc EXPR_PROP: the space keeps an integer and the dot from reading as a float. */
    private String propertyOwner(Ast.Expression object) {
      return expression(object, POSTFIX_PRECEDENCE)
          + (object instanceof Ast.IntegerLiteral ? " " : "");
    }

    private String assignmentTarget(Ast.AssignmentTarget target) {
      if (target instanceof Ast.VariableTarget variable) {
        return variableName.apply(variable.name());
      }
      if (target instanceof Ast.PropertyTarget property) {
        Optional<String> name = staticName(property.property());
        Optional<String> systemName = systemName(property.object(), property.property());
        if (systemName.isPresent()) {
          return "$" + systemName.orElseThrow();
        }
        return propertyOwner(property.object())
            + "."
            + (name.isEmpty()
                ? "(" + expression(property.property(), ASSIGNMENT_PRECEDENCE) + ")"
                : name.orElseThrow());
      }
      if (target instanceof Ast.IndexTarget index) {
        return expression(index.collection(), POSTFIX_PRECEDENCE)
            + "["
            + expression(index.index(), ASSIGNMENT_PRECEDENCE)
            + "]";
      }
      if (target instanceof Ast.RangeTarget range) {
        return expression(range.collection(), POSTFIX_PRECEDENCE)
            + "["
            + expression(range.start(), ASSIGNMENT_PRECEDENCE)
            + ".."
            + expression(range.end(), ASSIGNMENT_PRECEDENCE)
            + "]";
      }
      if (target instanceof Ast.ScatterTarget scatter) {
        StringBuilder elements = new StringBuilder();
        for (Ast.ScatterElement element : scatter.elements()) {
          if (!elements.isEmpty()) {
            elements.append(", ");
          }
          elements.append(expression(element, ASSIGNMENT_PRECEDENCE));
        }
        return "{" + elements + "}";
      }
      throw new IllegalArgumentException("unsupported assignment target: " + target);
    }

    private String joinExpressions(List<Ast.Expression> expressions) {
      StringBuilder joined = new StringBuilder();
      for (Ast.Expression expression : expressions) {
        if (!joined.isEmpty()) {
          joined.append(", ");
        }
        joined.append(expression(expression, ASSIGNMENT_PRECEDENCE));
      }
      return joined.toString();
    }
  }

  private static Optional<String> staticName(Ast.Expression expression) {
    if (!(expression instanceof Ast.StringLiteral string) || !MooParser.isIdentifier(string.value())) {
      return Optional.empty();
    }
    return Optional.of(string.value());
  }

  private static Optional<String> systemName(Ast.Expression object, Ast.Expression name) {
    if (!(object instanceof Ast.ObjectLiteral literal) || literal.value() != 0) {
      return Optional.empty();
    }
    return staticName(name);
  }

  private static String canonicalVariableName(String name) {
    return switch (name.toLowerCase(Locale.ROOT)) {
      case "num" -> "NUM";
      case "obj" -> "OBJ";
      case "str" -> "STR";
      case "list" -> "LIST";
      case "err" -> "ERR";
      case "int" -> "INT";
      case "float" -> "FLOAT";
      case "map" -> "MAP";
      case "anon" -> "ANON";
      case "waif" -> "WAIF";
      case "bool" -> "BOOL";
      default -> name;
    };
  }

  private static String roundTripFloatLiteral(double value) {
    String rendered = Double.toString(value);
    double magnitude = Math.abs(value);
    if (rendered.indexOf('E') >= 0 && magnitude >= 0.0001 && magnitude < 1.0e15) {
      rendered = BigDecimal.valueOf(value).toPlainString();
      if (rendered.indexOf('.') < 0) {
        rendered += ".0";
      }
    }
    return rendered;
  }

  private static int precedence(Ast.Expression expression) {
    if (expression instanceof Ast.Assignment) {
      return ASSIGNMENT_PRECEDENCE;
    }
    if (expression instanceof Ast.Ternary) {
      return TERNARY_PRECEDENCE;
    }
    if (expression instanceof Ast.Binary binary) {
      return binaryPrecedence(binary.operator());
    }
    if (expression instanceof Ast.Unary || expression instanceof Ast.Splice) {
      return UNARY_PRECEDENCE;
    }
    if (expression instanceof Ast.PropertyAccess
        || expression instanceof Ast.IndexAccess
        || expression instanceof Ast.VerbCall
        || expression instanceof Ast.Call) {
      return POSTFIX_PRECEDENCE;
    }
    return PRIMARY_PRECEDENCE;
  }

  private static int binaryPrecedence(Ast.BinaryOperator operator) {
    return switch (operator) {
      case OR -> OR_PRECEDENCE;
      case AND -> AND_PRECEDENCE;
      case EQUAL,
          NOT_EQUAL,
          LESS_THAN,
          LESS_THAN_OR_EQUAL,
          GREATER_THAN,
          GREATER_THAN_OR_EQUAL,
          IN ->
          COMPARISON_PRECEDENCE;
      case BITOR, BITAND, BITXOR -> BITWISE_PRECEDENCE;
      case BITSHL, BITSHR -> SHIFT_PRECEDENCE;
      case ADD, SUBTRACT -> ADDITIVE_PRECEDENCE;
      case MULTIPLY, DIVIDE, REMAINDER -> MULTIPLICATIVE_PRECEDENCE;
      case POWER -> POWER_PRECEDENCE;
    };
  }

  /** Returns the source spelling of a unary operator. */
  public static String operatorSpelling(Ast.UnaryOperator operator) {
    return switch (operator) {
      case NEGATE -> "-";
      case NOT -> "!";
      case COMPLEMENT -> "~";
    };
  }

  /** Returns the source spelling of a binary operator. */
  public static String operatorSpelling(Ast.BinaryOperator operator) {
    return switch (operator) {
      case ADD -> "+";
      case SUBTRACT -> "-";
      case MULTIPLY -> "*";
      case DIVIDE -> "/";
      case REMAINDER -> "%";
      case POWER -> "^";
      case EQUAL -> "==";
      case NOT_EQUAL -> "!=";
      case LESS_THAN -> "<";
      case LESS_THAN_OR_EQUAL -> "<=";
      case GREATER_THAN -> ">";
      case GREATER_THAN_OR_EQUAL -> ">=";
      case IN -> "in";
      case BITOR -> "|.";
      case BITAND -> "&.";
      case BITXOR -> "^.";
      case BITSHL -> "<<";
      case BITSHR -> ">>";
      case AND -> "&&";
      case OR -> "||";
    };
  }

  private static String quote(String value) {
    StringBuilder quoted = new StringBuilder(value.length() + 2).append('"');
    for (int index = 0; index < value.length(); index++) {
      char character = value.charAt(index);
      if (character == '"' || character == '\\') {
        quoted.append('\\');
      }
      quoted.append(character);
    }
    return quoted.append('"').toString();
  }
}
