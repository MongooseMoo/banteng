package world.mongoose.banteng.builtin;
import world.mongoose.banteng.builtin.family.SqliteBuiltins;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.bytecode.BytecodeProgram;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;
import world.mongoose.banteng.builtin.family.ConversionBuiltins;
import world.mongoose.banteng.builtin.family.ConnectionBuiltins;

import world.mongoose.banteng.builtin.family.AstBuiltins;
import world.mongoose.banteng.builtin.family.BinaryBuiltins;
import world.mongoose.banteng.builtin.family.HostBuiltins;
import world.mongoose.banteng.builtin.family.CryptoBuiltins;
import world.mongoose.banteng.builtin.family.FileIoBuiltins;
import world.mongoose.banteng.builtin.family.JsonBuiltins;
import world.mongoose.banteng.builtin.family.ListBuiltins;
import world.mongoose.banteng.builtin.family.MapBuiltins;
import world.mongoose.banteng.builtin.family.MathBuiltins;
import world.mongoose.banteng.builtin.family.NoiseBuiltins;
import world.mongoose.banteng.builtin.family.RandomBuiltins;
import world.mongoose.banteng.builtin.family.RegexBuiltins;
import world.mongoose.banteng.builtin.family.ObjectBuiltins;
import world.mongoose.banteng.builtin.family.PropertyBuiltins;
import world.mongoose.banteng.builtin.family.ServerBuiltins;
import world.mongoose.banteng.builtin.family.StringBuiltins;
import world.mongoose.banteng.builtin.family.TaskBuiltins;
import world.mongoose.banteng.builtin.family.TimeBuiltins;
import world.mongoose.banteng.builtin.family.VerbBuiltins;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;

import world.mongoose.banteng.world.WorldProperty;
import world.mongoose.banteng.world.WorldTxn;

/** The explicit builtin catalog required by the first managed runtime path. */
public final class BuiltinCatalog {
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  public static final long DEFAULT_MAX_QUEUED_OUTPUT = 65_536;
  private static final long MIN_POSITIVE_MAX_QUEUED_OUTPUT = 2_048;

  private final List<BuiltinSpec> manifest;
  private final FileIoBuiltins fileIo;
  private final BuiltinHosts hosts;
  private final Optional<ConnectionBuiltins.ListenerControl> listenerControl;
  private final Random random;
  private final SqliteBuiltins sqlite;
  private final Random floatingRandom;
  private final Map<String, BuiltinSpec> specs;
  private volatile ServerOptions serverOptions =
      new ServerOptions(Set.of(), Set.of(), DEFAULT_MAX_QUEUED_OUTPUT);

  private record ServerOptions(
      Set<String> protectedFunctions, Set<String> protectedProperties, long maxQueuedOutput) {}

  /** Creates a catalog from one complete standalone host composition. */
  public BuiltinCatalog(BuiltinHosts hosts) {
    this.hosts = Objects.requireNonNull(hosts, "hosts");
    listenerControl = Optional.empty();
    ConfinedFileRoot files = new ConfinedFileRoot(Path.of("files"));
    fileIo = new FileIoBuiltins(files);
    sqlite = new SqliteBuiltins(files);
    random = new Random();
    floatingRandom = new Random();
    manifest = buildManifest();
    specs = indexManifest(manifest);
  }

  /** Creates a catalog from listener ownership and one complete host composition. */
  public BuiltinCatalog(ConnectionBuiltins.ListenerControl listenerControl, BuiltinHosts hosts) {
    this.hosts = Objects.requireNonNull(hosts, "hosts");
    this.listenerControl = Optional.of(Objects.requireNonNull(listenerControl, "listenerControl"));
    ConfinedFileRoot files = new ConfinedFileRoot(Path.of("files"));
    fileIo = new FileIoBuiltins(files);
    sqlite = new SqliteBuiltins(files);
    random = new Random();
    floatingRandom = new Random();
    manifest = buildManifest();
    specs = indexManifest(manifest);
  }

  /** Returns the standalone invocation composition retained by this catalog. */
  public BuiltinHosts hosts() {
    return hosts;
  }

  private List<BuiltinSpec> buildManifest() {
    List<BuiltinSpec> entries = new ArrayList<>();
    TaskBuiltins.registerGroup0(entries, this);
    HostBuiltins.registerEnvironment(entries);
    VerbBuiltins.registerRespondTo(entries);
    ServerBuiltins.registerValueSizes(entries);
    ListBuiltins.registerLength(entries);
    MathBuiltins.register(entries);
    RandomBuiltins.register(entries, () -> random, () -> floatingRandom, SECURE_RANDOM);
    TimeBuiltins.register(entries);
    TaskBuiltins.registerGroup1(entries, this);
    ListBuiltins.registerListEdits(entries);
    MapBuiltins.register(entries);
    JsonBuiltins.register(entries);
    ListBuiltins.registerSetsAndSort(entries);
    StringBuiltins.registerExplode(entries);
    ListBuiltins.registerReverse(entries);
    StringBuiltins.registerSubstitutionAndAnsi(entries, random);
    NoiseBuiltins.register(entries);
    StringBuiltins.registerSearchAndCompare(entries);
    CryptoBuiltins.register(entries, SECURE_RANDOM, hosts.crypt());
    BinaryBuiltins.registerDecode(entries);
    VerbBuiltins.registerDisassemble(entries);
    HostBuiltins.registerTransferAndText(entries);
    BinaryBuiltins.registerEncodeAndChr(entries);
    BinaryBuiltins.registerBase64(entries);
    PropertyBuiltins.register(entries);
    VerbBuiltins.registerDefinitionEdits(entries);
    ObjectBuiltins.registerLifecycleAndTopology(entries);
    VerbBuiltins.registerMetadataAndCode(entries, this);
    ObjectBuiltins.registerMovementAndWaifs(entries);
    ConnectionBuiltins.registerSwitchPlayer(entries, listenerControl);
    TaskBuiltins.registerGroup2(entries, this);
    ConnectionBuiltins.registerInventory(entries, listenerControl, () -> serverOptions.maxQueuedOutput());
    RegexBuiltins.registerLegacy(entries);
    ConnectionBuiltins.registerOptionsAndListeners(entries, listenerControl);
    TaskBuiltins.registerGroup3(entries, this);
    ConnectionBuiltins.registerNotify(entries, listenerControl, () -> serverOptions.maxQueuedOutput());
    ConversionBuiltins.registerConversions(entries);
    TaskBuiltins.registerGroup4(entries, this);
    ConversionBuiltins.registerTypeOf(entries);
    ServerBuiltins.registerVersionAndFunctions(entries, this);
    fileIo.register(entries);
    HostBuiltins.registerExec(entries);
    RegexBuiltins.registerPcre(entries);
    sqlite.register(entries);
    ServerBuiltins.registerDiagnostics(entries, this, hosts.serverLog());
    ObjectBuiltins.registerResetMaximum(entries);
    TaskBuiltins.registerGroup5(entries, this);
    ServerBuiltins.registerShutdownAndDatabase(entries);
    AstBuiltins.register(entries, this);
    return List.copyOf(entries);
  }

  private static Map<String, BuiltinSpec> indexManifest(List<BuiltinSpec> manifest) {
    Map<String, BuiltinSpec> indexed = new LinkedHashMap<>();
    for (BuiltinSpec spec : manifest) {
      if (indexed.putIfAbsent(spec.name(), spec) != null) {
        throw new IllegalStateException("duplicate builtin manifest entry: " + spec.name());
      }
    }
    return Collections.unmodifiableMap(indexed);
  }

  /** Returns the immutable production manifest in registration order. */
  public List<BuiltinSpec> manifest() {
    return manifest;
  }

  /** Finds one canonical builtin contract case-insensitively. */
  public Optional<BuiltinSpec> spec(String name) {
    BuiltinSpec spec = specs.get(name);
    return Optional.ofNullable(spec != null ? spec : specs.get(name.toLowerCase(Locale.ROOT)));
  }

  /** A builtin as one catalog knows it. */
  private record Link(BuiltinCatalog catalog, BuiltinSpec spec) {}

  /** The builtin a CALL instruction names, or null. */
  @SuppressWarnings("ReferenceEquality") // a link is good only for the catalog that made it
  public @Nullable BuiltinSpec spec(BytecodeProgram.Instruction call) {
    if (call.link() instanceof Link(BuiltinCatalog catalog, BuiltinSpec linked) && catalog == this) {
      return linked;
    }
    BuiltinSpec found = spec(call.text().orElseThrow()).orElse(null);
    if (found != null) {
      call.setLink(new Link(this, found));
    }
    return found;
  }

  /**
   * What a CALL instruction's builtin gives when that takes only a look at its arguments, else null:
   * {@link #invoke} then does the call whole, every refusal and error included.
   */
  public @Nullable MooValue valueOfArguments(
      BytecodeProgram.Instruction call, List<MooValue> arguments) {
    BuiltinSpec spec = spec(call);
    if (spec == null) return null;
    Function<List<MooValue>, BuiltinResult> function = spec.ofArguments();
    if (function == null || !accepts(spec, arguments)) return null;
    Set<String> guarded = serverOptions.protectedFunctions();
    if (!guarded.isEmpty() && guarded.contains(spec.name())) return null;
    return function.apply(arguments) instanceof BuiltinResult.Value value ? value.value() : null;
  }

  /** Validates and invokes one exact manifest entry. */
  public BuiltinResult invoke(BuiltinSpec spec, BuiltinCall call) {
    List<MooValue> arguments = call.arguments();
    WorldTxn world = call.world();
    long programmer = call.programmer();
    MooValue receiver = call.receiver();
    if (!(receiver instanceof ObjectValue object && object.value() == 0)
        && serverOptions.protectedFunctions().contains(spec.name())) {
      String wrapper = "bf_" + spec.name();
      if (world.verb(0, wrapper, true).isPresent()) {
        return new BuiltinResult.ProtectedCall(wrapper, new ListValue(arguments));
      }
      if (!world.isWizard(programmer)) return BuiltinResult.error(ErrorValue.E_PERM);
    }
    if (!acceptsArity(spec, arguments.size())) {
      return wrongArity(spec, arguments.size());
    }
    if (!accepts(spec, arguments) && !isPromotedFloatMath(spec, call)) {
      return BuiltinResult.error(ErrorValue.E_TYPE);
    }
    if (!spec.permission().allows(world, programmer)) {
      return BuiltinResult.error(ErrorValue.E_PERM);
    }
    return spec.implementation().invoke(call);
  }

  private static BuiltinResult wrongArity(BuiltinSpec spec, int given) {
    int minimum = spec.callShapes().stream().mapToInt(shape -> shape.required().size()).min().orElseThrow();
    int maximum = spec.callShapes().stream().anyMatch(shape -> shape.variadic().isPresent()) ? -1
        : spec.callShapes().stream().mapToInt(shape -> shape.required().size() + shape.optional().size()).max().orElseThrow();
    String expected = minimum == maximum ? Integer.toString(minimum) : minimum + "-" + maximum;
    return BuiltinResult.raised(ErrorValue.E_ARGS,
        StringValue.of("Incorrect number of arguments (expected " + expected + "; got " + given + ")"),
        new IntegerValue(0));
  }

  /** Float functions take integers too when numbers are promoted. */
  private static boolean isPromotedFloatMath(BuiltinSpec spec, BuiltinCall call) {
    return call.hosts().valueSemantics().promoteNumbers()
        && switch (spec.name()) {
          case "acos", "acosh", "asin", "asinh", "atan", "atan2", "atanh", "cbrt", "ceil", "cos", "cosh", "exp", "floor", "log", "log10", "sin", "sinh", "sqrt", "tan", "tanh" -> true;
          default -> false;
        }
        && call.arguments().stream().allMatch(argument -> ArgType.NUMBER.accepts(argument));
  }

  private static boolean acceptsArity(BuiltinSpec spec, int arguments) {
    List<CallShape> shapes = spec.callShapes();
    for (int index = 0; index < shapes.size(); index++) {
      if (shapes.get(index).acceptsArity(arguments)) return true;
    }
    return false;
  }

  private static boolean accepts(BuiltinSpec spec, List<MooValue> arguments) {
    List<CallShape> shapes = spec.callShapes();
    for (int index = 0; index < shapes.size(); index++) {
      if (shapes.get(index).accepts(arguments)) return true;
    }
    return false;
  }

  /** The cached $server_options.max_queued_output, in bytes. */
  public long maxQueuedOutput() {
    return serverOptions.maxQueuedOutput();
  }

  /** Whether $server_options.protect_NAME keeps a built-in property from all but wizards. */
  public boolean protectsProperty(String name) {
    Set<String> names = serverOptions.protectedProperties();
    return !names.isEmpty() && names.contains(name.toLowerCase(Locale.ROOT));
  }

  /** Loads the cached builtin and property protection flags and output capacity. */
  public void reloadServerOptions(WorldTxn world) {
    Set<String> protectedFunctions = new LinkedHashSet<>();
    Set<String> protectedProperties = new LinkedHashSet<>();
    long maxQueuedOutput = DEFAULT_MAX_QUEUED_OUTPUT;
    if (world.readObjectProperty(0, "server_options").orElse(null) instanceof ObjectValue options) {
      if (world.readObjectProperty(options.value(), "max_queued_output").orElse(null)
          instanceof IntegerValue configured) {
        long value = configured.value();
        maxQueuedOutput = value > 0 ? Math.max(MIN_POSITIVE_MAX_QUEUED_OUTPUT, value) : value;
      }
      for (BuiltinSpec spec : manifest) {
        if (isProtected(world, options, spec.name())) {
          protectedFunctions.add(spec.name());
        }
      }
      for (String name : WorldProperty.RESERVED_NAMES) {
        if (isProtected(world, options, name)) {
          protectedProperties.add(name);
        }
      }
    }
    serverOptions = new ServerOptions(
        Set.copyOf(protectedFunctions), Set.copyOf(protectedProperties), maxQueuedOutput);
  }

  private static boolean isProtected(WorldTxn world, ObjectValue options, String name) {
    return world.readObjectProperty(options.value(), "protect_" + name)
        .map(MooValue::isTruthy).orElse(false);
  }

}
