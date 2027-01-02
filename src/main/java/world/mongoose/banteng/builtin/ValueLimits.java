package world.mongoose.banteng.builtin;
import java.util.Map;
import java.util.Optional;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.value.MooValue.WaifValue;
import world.mongoose.banteng.world.WorldProperty;
import world.mongoose.banteng.world.WorldTxn;

public final class ValueLimits {
    private ValueLimits() {
    }
    private static final long DEFAULT_MAX_VALUE_BYTES = 64_537_861L;
    private static final long MIN_VALUE_BYTES_LIMIT = 1_021L;
    private static final long MIN_STRING_LIMIT = 1_021L;
    private static final long MAX_VALUE_BYTES_LIMIT = 2_147_482_626L;

    public static long valueBytes(MooValue value, WorldTxn world) {
        return value.valueBytesWithoutWaifProperties() + waifPropertyBytes(value, world);
    }

    private static long waifPropertyBytes(MooValue value, WorldTxn world) {
        if (!value.containsWaifReferences()) return 0;
        return switch (value) {
            case ListValue list -> {
                long bytes = 0;
                for (MooValue element : list.elements()) {
                    bytes += waifPropertyBytes(element, world);
                }
                yield bytes;
            }
            case MapValue map -> {
                long bytes = 0;
                for (Map.Entry<MooValue, MooValue> entry : map.entries().entrySet()) {
                    bytes += waifPropertyBytes(entry.getKey(), world);
                    bytes += waifPropertyBytes(entry.getValue(), world);
                }
                yield bytes;
            }
            case WaifValue waif -> {
                long bytes = 0;
                // Toast waif.cc waif_bytes runs update_waif_propdefs first.
                world.syncWaif(waif);
                var body = world.waif(waif).orElse(null);
                long flat = body == null ? -1 : body.unclearedBytesWithoutWaifs();
                if (flat >= 0) {
                    bytes = flat;
                } else if (body != null) {
                    for (WorldProperty property : body.properties()) {
                        if (!property.clear()) {
                            bytes += valueBytes(property.value(), world);
                        }
                    }
                }
                yield bytes;
            }
            default -> 0;
        };
    }

    /** Whether a list stays below every size limit there can be with one more element. */
    public static boolean surelyFits(ListValue list, MooValue added) {
        return !list.containsWaifReferences() && !added.containsWaifReferences()
                && list.valueBytesWithoutWaifProperties() + added.valueBytesWithoutWaifProperties()
                        <= MIN_VALUE_BYTES_LIMIT;
    }

    /** Applies Toast's checked-list producer limit to a newly constructed value. */
    public static BuiltinResult enforceListValueLimit(MooValue value, WorldTxn world) {
        return withinBytesLimit(valueBytes(value, world), "max_list_value_bytes", world)
                ? BuiltinResult.value(value)
                : quotaResult(world);
    }

    /** Applies Toast's max_map_value_bytes check (execute.cc OP_MAP_INSERT, OP_INDEXSET, EOP_RANGESET). */
    public static BuiltinResult enforceMapValueLimit(MooValue value, WorldTxn world) {
        return mapBytesError(valueBytes(value, world), world).orElseGet(() -> BuiltinResult.value(value));
    }

    /** Checks a map size in value_bytes() units against max_map_value_bytes. */
    public static Optional<BuiltinResult> mapBytesError(long bytes, WorldTxn world) {
        return withinBytesLimit(bytes, "max_map_value_bytes", world)
                ? Optional.empty()
                : Optional.of(quotaResult(world));
    }

    /** Applies Toast's stream limit to a string a builtin built (streams.cc grow under TRY_STREAM). */
    public static BuiltinResult enforceStringLimit(StringValue value, WorldTxn world) {
        return stringLengthError(value.length(), world).orElseGet(() -> BuiltinResult.value(value));
    }

    /** No option can lower a limit below its minimum, so a smaller value fits without reading it. */
    private static boolean withinBytesLimit(long bytes, String option, WorldTxn world) {
        return bytes <= MIN_VALUE_BYTES_LIMIT || bytes <= valueBytesLimit(option, world);
    }

    /** Reads a Toast server.h SVO_MAX_{LIST,MAP}_VALUE_BYTES option with its canonicalization. */
    private static long valueBytesLimit(String option, WorldTxn world) {
        MooValue serverOptions = world.readObjectProperty(0, "server_options").orElse(null);
        if (serverOptions instanceof ObjectValue options
                && world.readObjectProperty(options.value(), option).orElse(null)
                        instanceof IntegerValue configured) {
            long requested = configured.value();
            return requested <= 0 || requested > MAX_VALUE_BYTES_LIMIT
                    ? MAX_VALUE_BYTES_LIMIT
                    : Math.max(MIN_VALUE_BYTES_LIMIT, requested);
        }
        return DEFAULT_MAX_VALUE_BYTES;
    }

    /** Toast make_space_pack / PUSH_ERROR_UNLESS_QUOTA: E_QUOTA when catchable, else a seconds abort. */
    private static BuiltinResult quotaResult(WorldTxn world) {
        MooValue serverOptions = world.readObjectProperty(0, "server_options").orElse(null);
        boolean catchable = serverOptions instanceof ObjectValue options
                && world.readObjectProperty(options.value(), "max_concat_catchable")
                        .map(MooValue::isTruthy)
                        .orElse(false);
        return catchable
                ? BuiltinResult.error(ErrorValue.E_QUOTA)
                : new BuiltinResult.SecondsAbort();
    }

  /** Checks the configured string limit before the VM allocates a concatenation. */
  public static Optional<BuiltinResult> stringLengthError(long length, WorldTxn world) {
    if (length <= MIN_STRING_LIMIT) {
      return Optional.empty();
    }
    long maximumLength = 64_537_861L;
    MooValue serverOptions = world.readObjectProperty(0, "server_options").orElse(null);
    if (serverOptions instanceof ObjectValue options) {
      if (world.readObjectProperty(options.value(), "max_string_concat").orElse(null)
          instanceof IntegerValue configured) {
        maximumLength =
            configured.value() <= 0
                ? Long.MAX_VALUE
                : Math.max(MIN_STRING_LIMIT, Math.min(2_147_482_626L, configured.value()));
      }
    }
    if (length > maximumLength) {
      return Optional.of(quotaResult(world));
    }
    return Optional.empty();
  }
}
