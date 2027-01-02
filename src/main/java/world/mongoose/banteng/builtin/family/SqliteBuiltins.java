package world.mongoose.banteng.builtin.family;
import java.util.Optional;
import java.util.Set;
import world.mongoose.banteng.builtin.ArgType;
import world.mongoose.banteng.builtin.BuiltinRegistrar;
import world.mongoose.banteng.builtin.BuiltinPermissionRule;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.builtin.BuiltinSpec;
import world.mongoose.banteng.builtin.CallShape;
import world.mongoose.banteng.builtin.ConfinedFileRoot;


import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import world.mongoose.banteng.value.CNumberScan;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.FloatValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.world.WorldTxn;
import org.jspecify.annotations.Nullable;
import org.sqlite.Function;
import org.sqlite.SQLiteConnection;
import org.sqlite.SQLiteLimits;
import org.sqlite.SQLiteException;

/** Catalog-scoped owner of Toast-compatible transient SQLite connections. */
public final class SqliteBuiltins {
  private static final Set<ArgType> ANY = Set.of(ArgType.ANY);
  private static final Set<ArgType> INTEGER = Set.of(ArgType.INTEGER);
  private static final Set<ArgType> STRING = Set.of(ArgType.STRING);
  public void register(List<BuiltinSpec> entries) {
    BuiltinRegistrar registrar = new BuiltinRegistrar(entries);
    registrar.builtin("sqlite_open", List.of(new CallShape(List.of(STRING), List.of(INTEGER), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> open(call.arguments(), call.world()));
    registrar.builtin("sqlite_close", List.of(new CallShape(List.of(INTEGER), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> close(call.arguments()));
    registrar.builtin("sqlite_handles", List.of(new CallShape(List.of(), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> handles());
    registrar.builtin("sqlite_info", List.of(new CallShape(List.of(INTEGER), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> info(call.arguments()));
    registrar.builtin("sqlite_query", List.of(new CallShape(List.of(INTEGER, STRING), List.of(ANY), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> query(call.arguments(), call.threadMode()));
    registrar.builtin("sqlite_execute", List.of(new CallShape(
    List.of(INTEGER, STRING, Set.of(ArgType.LIST)),
    List.of(),
    Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> execute(call.arguments(), call.threadMode()));
    registrar.builtin("sqlite_last_insert_row_id", List.of(new CallShape(List.of(INTEGER), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> lastInsertRowId(call.arguments()));
    registrar.builtin("sqlite_limit", List.of(new CallShape(List.of(INTEGER, ANY, INTEGER), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> limit(call.arguments()));
    registrar.builtin("sqlite_interrupt", List.of(new CallShape(List.of(INTEGER), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> interrupt(call.arguments()));
  }

  private static final int MAX_HANDLES = 20;
  private static final int PARSE_TYPES = 2;
  private static final int PARSE_OBJECTS = 4;
  private static final int SANITIZE_STRINGS = 8;
  private static final Map<String, Integer> LIMIT_CATEGORIES = limitCategories();
  private static final Pattern DECIMAL_INTEGER = Pattern.compile("[+-]?[0-9]+");
  /** The spellings strtod reads as a NaN. */
  private static final Pattern NOT_A_NUMBER = Pattern.compile("[+-]?nan(\\([a-z0-9_]*\\))?");
  private static final Pattern DECIMAL_REAL = Pattern.compile(
      "[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:e[+-]?[0-9]+)?");
  private static final Pattern HEX_REAL = Pattern.compile(
      "[+-]?0x(?:[0-9a-f]+(?:\\.[0-9a-f]*)?|\\.[0-9a-f]+)(?:p[+-]?[0-9]+)?");

  private final UnorderedMap<Database> databases = new UnorderedMap<>();
  private final ConfinedFileRoot files;
  private int nextHandle = 1;

  public SqliteBuiltins(ConfinedFileRoot files) {
    this.files = files;
  }

  private synchronized BuiltinResult open(List<MooValue> arguments, WorldTxn world) {
    // Toast compares the unsigned number of handles with the option, so a negative one is no limit.
    if (databases.size() >= Integer.toUnsignedLong(
        (int) HostBuiltins.serverIntegerOption(world, "sqlite_max_handles", MAX_HANDLES))) {
      return BuiltinResult.raised(ErrorValue.E_QUOTA,
          StringValue.of("Too many database connections open."), new IntegerValue(0));
    }
    String unresolved = ((StringValue) arguments.get(0)).text();
    int options =
        arguments.size() == 2 ? (int) integer(arguments.get(1)) : PARSE_TYPES | PARSE_OBJECTS;
    String path = unresolved;
    String url = "jdbc:sqlite:" + unresolved;
    if (!unresolved.equals(":memory:") && !unresolved.isEmpty()) {
      Path file = files.resolve(unresolved);
      if (file == null) {
        return BuiltinResult.error(ErrorValue.E_INVARG);
      }
      path = "files/" + (unresolved.startsWith("/") ? unresolved.substring(1) : unresolved);
      for (long open : databases.keys()) {
        if (Objects.requireNonNull(databases.get(open)).path.equals(path)) {
          return BuiltinResult.raised(ErrorValue.E_INVARG,
              StringValue.of("Database already open with handle: " + open), new IntegerValue(open));
        }
      }
      // The driver reads parameters from a plain name and trims it; a file: URI with every special
      // character escaped reaches SQLite as the name itself.
      url = "jdbc:sqlite:file:" + file.toUri().getRawPath();
    }

    int handle = nextHandle++;
    try {
      databases.put(handle, new Database(path, options, openConnection(url)));
      return BuiltinResult.value(new IntegerValue(handle));
    } catch (SQLException failure) {
      restartHandlesWhenNoneOpen();
      return BuiltinResult.raised(ErrorValue.E_NONE, errorText(failure), new IntegerValue(0));
    }
  }

  private static SQLiteConnection openConnection(String url) throws SQLException {
    Connection opened = DriverManager.getConnection(url);
    try {
      SQLiteConnection connection = opened.unwrap(SQLiteConnection.class);
      connection.setLimit(SQLiteLimits.SQLITE_LIMIT_SQL_LENGTH, 1_000_000_000);
      connection.setLimit(SQLiteLimits.SQLITE_LIMIT_FUNCTION_ARG, 127);
      Function.create(connection, "regexp", new Function() {
        @Override
        protected void xFunc() throws SQLException {
          String pattern = value_text(0);
          String subject = value_text(1);
          if (pattern == null) {
            error("SQLite REGEXP called with invalid pattern.");
          } else if (subject == null) {
            error("SQLite REGEXP called with invalid string.");
          } else {
            try {
              result(PcreService.containsMatch(subject, pattern) ? 1 : 0);
            } catch (PatternSyntaxException failure) {
              error(failure.getDescription());
            }
          }
        }
      }, 2, Function.FLAG_DETERMINISTIC);
      return connection;
    } catch (SQLException failure) {
      try {
        opened.close();
      } catch (SQLException closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  private void restartHandlesWhenNoneOpen() {
    if (databases.size() == 0) {
      nextHandle = 1;
    }
  }

  private static BuiltinResult invalidHandle(int handle) {
    return BuiltinResult.raised(ErrorValue.E_INVARG,
        StringValue.of("Invalid database handle"), new IntegerValue(handle));
  }

  private synchronized BuiltinResult close(List<MooValue> arguments) {
    int handle = handle(arguments);
    Database database = databases.get(handle);
    if (database == null) {
      return invalidHandle(handle);
    }
    if (database.locks.get() > 0) {
      return BuiltinResult.raised(ErrorValue.E_PERM,
          StringValue.of("Handle can't be closed until all worker threads are finished"),
          new IntegerValue(0));
    }
    try {
      database.connection.close();
      databases.remove(handle);
      restartHandlesWhenNoneOpen();
      return BuiltinResult.value(new IntegerValue(0));
    } catch (SQLException failure) {
      return BuiltinResult.error(ErrorValue.E_NONE);
    }
  }

  private synchronized BuiltinResult handles() {
    return BuiltinResult.value(
        new ListValue(
            databases.keys().stream()
                .map(IntegerValue::new)
                .map(MooValue.class::cast)
                .toList()));
  }

  private synchronized BuiltinResult info(List<MooValue> arguments) {
    Database database = databases.get(handle(arguments));
    if (database == null) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    Map<MooValue, MooValue> values = new LinkedHashMap<>();
    values.put(StringValue.of("path"), StringValue.of(database.path));
    values.put(StringValue.of("parse_types"), truth((database.options & PARSE_TYPES) != 0));
    values.put(StringValue.of("parse_objects"), truth((database.options & PARSE_OBJECTS) != 0));
    values.put(StringValue.of("sanitize_strings"), truth((database.options & SANITIZE_STRINGS) != 0));
    values.put(StringValue.of("locks"), new IntegerValue(database.locks.get()));
    return BuiltinResult.value(new MapValue(values));
  }

  private synchronized BuiltinResult query(List<MooValue> arguments, boolean threaded) {
    Database database = databases.get(handle(arguments));
    if (database == null) {
      return BuiltinResult.value(ErrorValue.E_INVARG);
    }
    String sql = ((StringValue) arguments.get(1)).text();
    boolean headers = arguments.size() == 3 && arguments.get(2).isTruthy();
    return run(database, threaded, () -> executeQuery(database, sql, headers));
  }

  private synchronized BuiltinResult execute(List<MooValue> arguments, boolean threaded) {
    Database database = databases.get(handle(arguments));
    if (database == null) {
      return BuiltinResult.value(ErrorValue.E_INVARG);
    }
    String sql = ((StringValue) arguments.get(1)).text();
    ListValue parameters = (ListValue) arguments.get(2);
    return run(database, threaded, () -> executePrepared(database, sql, parameters));
  }

  private BuiltinResult lastInsertRowId(List<MooValue> arguments) {
    Database database = database(handle(arguments));
    if (database == null) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    synchronized (database.executionLock) {
      try (Statement statement = database.connection.createStatement();
          ResultSet result = statement.executeQuery("SELECT last_insert_rowid()")) {
        return BuiltinResult.value(new IntegerValue(result.next() ? result.getLong(1) : 0));
      } catch (SQLException failure) {
        return errorResult(failure);
      }
    }
  }

  private BuiltinResult limit(List<MooValue> arguments) {
    Database database = database(handle(arguments));
    if (database == null) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    int category = category(arguments.get(1));
    if (category < 0 || category >= 12) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    try {
      int previous =
          database.connection.getDatabase().limit(category, (int) integer(arguments.get(2)));
      return BuiltinResult.value(new IntegerValue(previous));
    } catch (SQLException failure) {
      return errorResult(failure);
    }
  }

  private BuiltinResult interrupt(List<MooValue> arguments) {
    int handle = handle(arguments);
    Database database = database(handle);
    if (database == null) {
      return invalidHandle(handle);
    }
    @Nullable Statement active = database.activeStatement;
    if (active != null) {
      try {
        active.cancel();
      } catch (SQLException ignored) {
        // sqlite3_interrupt below is the authoritative connection-wide cancellation.
      }
    }
    try {
      database.connection.getDatabase().interrupt();
      return BuiltinResult.value(new IntegerValue(0));
    } catch (SQLException failure) {
      return errorResult(failure);
    }
  }

  /** Toast's sqlite3_exec: run each statement in turn and collect every row; stop at an error. */
  private BuiltinResult executeQuery(Database database, String sql, boolean headers) {
    synchronized (database.executionLock) {
      List<MooValue> rows = new ArrayList<>();
      try {
        for (String statementSql : SqliteStatements.split(sql)) {
          if (emptySql(database, statementSql)) {
            continue;
          }
          try (Statement statement = database.connection.createStatement()) {
            database.activeStatement = statement;
            if (statement.execute(statementSql)) {
              try (ResultSet result = statement.getResultSet()) {
                rows.addAll(rows(database, result, headers).elements());
              }
            }
          }
        }
        return BuiltinResult.value(new ListValue(rows));
      } catch (SQLException failure) {
        return errorResult(failure);
      } finally {
        database.activeStatement = null;
      }
    }
  }

  private BuiltinResult executePrepared(Database database, String sql, ListValue parameters) {
    synchronized (database.executionLock) {
      try {
        if (emptySql(database, sql)) {
          return BuiltinResult.value(StringValue.of("not an error"));
        }
        try (PreparedStatement statement = database.connection.prepareStatement(sql)) {
          database.activeStatement = statement;
          bind(statement, parameters, database.connection.getDatabase()
              .limit(SQLiteLimits.SQLITE_LIMIT_LENGTH.getId(), -1));
          boolean hasRows = statement.execute();
          if (!hasRows) {
            return BuiltinResult.value(new ListValue(List.of()));
          }
          try (ResultSet result = statement.getResultSet()) {
            return BuiltinResult.value(rows(database, result, false));
          }
        }
      } catch (SQLException failure) {
        return errorResult(failure);
      } finally {
        database.activeStatement = null;
      }
    }
  }

  /** JDBC expects a statement handle, which SQLite does not create for SQL containing only separators. */
  private static boolean emptySql(Database database, String sql) throws SQLException {
    int end = sql.indexOf('\0');
    if (end < 0) end = sql.length();
    int offset = 0;
    while (offset < end) {
      switch (sql.charAt(offset)) {
        case ' ', '\t', '\r', '\n', '\f', ';', '\uFEFF' -> offset++;
        case '-' -> {
          if (!sql.startsWith("--", offset)) return false;
          int newline = sql.indexOf('\n', offset + 2);
          offset = newline < 0 || newline >= end ? end : newline + 1;
        }
        case '/' -> {
          if (!sql.startsWith("/*", offset) || offset + 2 >= end) return false;
          int close = sql.indexOf("*/", offset + 2);
          offset = close < 0 || close >= end ? end : close + 2;
        }
        default -> { return false; }
      }
    }
    return sql.getBytes(StandardCharsets.UTF_8).length <= database.connection.getDatabase()
        .limit(SQLiteLimits.SQLITE_LIMIT_SQL_LENGTH.getId(), -1);
  }

  /** Runs a statement, which the database counts as a lock until it ends. */
  private static BuiltinResult run(Database database, boolean threaded, SqlWork work) {
    if (threaded) {
      return BuiltinResult.hostWork(new BuiltinResult.CountedWork() {
        @Override
        public void starting() {
          database.locks.incrementAndGet();
        }

        @Override
        public BuiltinResult call() {
          return runCounted(database, work);
        }
      });
    }
    database.locks.incrementAndGet();
    return runCounted(database, work);
  }

  private static BuiltinResult runCounted(Database database, SqlWork work) {
    try {
      return work.run();
    } finally {
      database.locks.decrementAndGet();
    }
  }

  private static void bind(PreparedStatement statement, ListValue parameters, int lengthLimit)
      throws SQLException {
    int available = statement.getParameterMetaData().getParameterCount();
    int index = 1;
    for (MooValue parameter : parameters.elements()) {
      if (index > available) break;
      switch (parameter) {
        case StringValue string -> bindText(statement, index, string.text(), lengthLimit);
        case IntegerValue integer -> statement.setLong(index, integer.value());
        case FloatValue floating -> statement.setDouble(index, floating.value());
        case ObjectValue object -> bindText(statement, index, "#" + object.value(), lengthLimit);
        default -> statement.setObject(index, null);
      }
      index++;
    }
  }

  /**
   * sqlite3_bind_text refuses text longer than SQLITE_LIMIT_LENGTH with SQLITE_TOOBIG. Toast
   * ignores bind results, so the parameter stays NULL; JDBC would instead fail the statement.
   */
  private static void bindText(PreparedStatement statement, int index, String text, int limit)
      throws SQLException {
    if (text.getBytes(StandardCharsets.UTF_8).length > limit) {
      statement.setObject(index, null);
    } else {
      statement.setString(index, text);
    }
  }

  private static ListValue rows(Database database, ResultSet result, boolean headers)
      throws SQLException {
    List<MooValue> rows = new ArrayList<>();
    ResultSetMetaData metadata = result.getMetaData();
    int columns = metadata.getColumnCount();
    while (result.next()) {
      List<MooValue> row = new ArrayList<>();
      for (int column = 1; column <= columns; column++) {
        Object typed = result.getObject(column);
        String raw = typed instanceof Double real && Double.isFinite(real)
            ? new FloatValue(real).toLiteral() : result.getString(column);
        MooValue value = databaseValue(database.options, raw);
        if (headers) {
          row.add(
              new ListValue(
                  List.of(StringValue.of(metadata.getColumnLabel(column)), value)));
        } else {
          row.add(value);
        }
      }
      rows.add(new ListValue(row));
    }
    return new ListValue(rows);
  }

  private static MooValue databaseValue(int options, @Nullable String raw) {
    if (raw == null) {
      return StringValue.of((options & PARSE_TYPES) == 0 ? "" : "NULL");
    }
    int terminator = raw.indexOf('\0');
    String value = terminator < 0 ? raw : raw.substring(0, terminator);
    if ((options & PARSE_TYPES) == 0) {
      return StringValue.of(sanitize(options, value));
    }
    if ((options & PARSE_OBJECTS) != 0 && value.startsWith("#")) {
      OptionalLong object = parseDecimalInteger(numericText(value.substring(1)));
      if (object.isPresent()) return new ObjectValue(object.orElseThrow());
    }
    String number = numericText(value).toLowerCase(Locale.ROOT);
    OptionalLong integer = parseDecimalInteger(number);
    if (integer.isPresent()) return new IntegerValue(integer.orElseThrow());
    if (number.equals("inf") || number.equals("+inf")
        || number.equals("infinity") || number.equals("+infinity")) {
      return new FloatValue(Double.POSITIVE_INFINITY);
    }
    if (number.equals("-inf") || number.equals("-infinity")) {
      return new FloatValue(Double.NEGATIVE_INFINITY);
    }
    if (NOT_A_NUMBER.matcher(number).matches()) {
      return new FloatValue(CNumberScan.strtod(number, 0).value());
    }
    if (DECIMAL_REAL.matcher(number).matches()) {
      return new FloatValue(Double.parseDouble(number));
    }
    if (HEX_REAL.matcher(number).matches()) {
      return new FloatValue(Double.parseDouble(number.indexOf('p') >= 0 ? number : number + "p0"));
    }
    return StringValue.of(sanitize(options, value));
  }

  private static OptionalLong parseDecimalInteger(String value) {
    if (!DECIMAL_INTEGER.matcher(value).matches()) return OptionalLong.empty();
    try {
      return OptionalLong.of(Long.parseLong(value));
    } catch (NumberFormatException overflow) {
      return OptionalLong.of(value.charAt(0) == '-' ? Long.MIN_VALUE : Long.MAX_VALUE);
    }
  }

  private static String numericText(String value) {
    int start = 0;
    while (start < value.length()) {
      char current = value.charAt(start);
      if (current != ' ' && (current < '\t' || current > '\r')) break;
      start++;
    }
    int end = value.length();
    while (end > start && value.charAt(end - 1) == ' ') end--;
    return value.substring(start, end);
  }

  private static String sanitize(int options, String value) {
    return (options & SANITIZE_STRINGS) == 0 ? value : value.replace('\n', '\t');
  }

  private synchronized @Nullable Database database(int handle) {
    return databases.get(handle);
  }

  private static int category(MooValue value) {
    if (value instanceof IntegerValue integer) {
      return (int) integer.value();
    }
    if (value instanceof StringValue string) {
      return LIMIT_CATEGORIES.getOrDefault(string.text(), -1);
    }
    return -1;
  }

  private static Map<String, Integer> limitCategories() {
    SQLiteLimits[] limits = SQLiteLimits.values();
    Map<String, Integer> values = new LinkedHashMap<>();
    for (int index = 0; index < Math.min(12, limits.length); index++) {
      values.put(limits[index].name().substring("SQLITE_".length()), limits[index].getId());
    }
    return Map.copyOf(values);
  }

  private static long integer(MooValue value) {
    return ((IntegerValue) value).value();
  }

  /** Toast sqlite.cc keeps a handle in an int, so only its low 32 bits count. */
  private static int handle(List<MooValue> arguments) {
    return (int) integer(arguments.get(0));
  }

  private static BuiltinResult errorResult(SQLException failure) {
    return BuiltinResult.value(errorText(failure));
  }

  /** What sqlite3_errmsg says, without the driver's own words around it. */
  private static StringValue errorText(SQLException failure) {
    String value = failure.getMessage();
    if (failure instanceof SQLiteException sqlite && value != null) {
      String prefix = sqlite.getResultCode() + " (";
      if (value.startsWith(prefix) && value.endsWith(")")) {
        value = value.substring(prefix.length(), value.length() - 1);
      }
    }
    return StringValue.of(value == null ? "SQLite error" : value);
  }

  private static IntegerValue truth(boolean value) {
    return new IntegerValue(value ? 1 : 0);
  }

  @FunctionalInterface
  private interface SqlWork {
    BuiltinResult run();
  }

  private static final class Database {
    private volatile @Nullable Statement activeStatement;
    private final SQLiteConnection connection;
    private final Object executionLock = new Object();
    private final AtomicInteger locks = new AtomicInteger();
    private final int options;
    private final String path;

    private Database(String path, int options, SQLiteConnection connection) {
      this.path = path;
      this.options = options;
      this.connection = connection;
    }
  }
}
