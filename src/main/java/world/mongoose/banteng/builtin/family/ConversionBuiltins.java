package world.mongoose.banteng.builtin.family;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import world.mongoose.banteng.builtin.ArgType;
import world.mongoose.banteng.builtin.BuiltinRegistrar;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.builtin.ValueLimits;
import world.mongoose.banteng.builtin.BuiltinSpec;
import world.mongoose.banteng.builtin.CallShape;
import world.mongoose.banteng.value.CNumberScan;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.AnonymousObjectValue;
import world.mongoose.banteng.value.MooValue.BooleanValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.FloatValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.NoneValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.value.MooValue.WaifValue;

import world.mongoose.banteng.value.ValueSemantics;
import world.mongoose.banteng.world.WorldTxn;

/** Owns builtin registrations and implementations for this family. */
public final class ConversionBuiltins {
    private static final Set<ArgType> ANY = Set.of(ArgType.ANY);

    private ConversionBuiltins() {
    }

    public static void registerConversions(List<BuiltinSpec> entries) {
        BuiltinRegistrar registrar = new BuiltinRegistrar(entries);
        registrar.builtin("tostr", List.of(new CallShape(List.of(), List.of(), Optional.of(ANY)))).implementation(call ->
                limitedString(toStringValue(call.arguments()), call.world()));
        registrar.builtin("tofloat", List.of(new CallShape(List.of(ANY), List.of(), Optional.empty()))).implementation(call -> toFloat(call.arguments()));
        registrar.builtin("toint", List.of(new CallShape(List.of(ANY), List.of(), Optional.empty()))).implementation(call -> toInteger(call.arguments()));
        registrar.builtin("toliteral", List.of(new CallShape(List.of(ANY), List.of(), Optional.empty()))).implementation(call ->
                limitedString(toLiteral(call.arguments()), call.world()));
        registrar.builtin("toobj", List.of(new CallShape(List.of(ANY), List.of(), Optional.empty()))).implementation(call -> toObject(call.arguments()));
        registrar.builtin("equal", List.of(new CallShape(List.of(ANY, ANY), List.of(), Optional.empty()))).implementation(call ->
                equalValues(call.arguments(), call.hosts().valueSemantics()));
    }

    public static void registerTypeOf(List<BuiltinSpec> entries) {
        BuiltinRegistrar registrar = new BuiltinRegistrar(entries);
        registrar.builtin("typeof", List.of(new CallShape(List.of(ANY), List.of(), Optional.empty()))).implementation(call -> typeOf(call.arguments()));
    }

    public static BuiltinResult toStringValue(List<MooValue> arguments) {
        StringBuilder text = new StringBuilder();
        for (MooValue argument : arguments) {
            text.append(
                    switch (argument) {
                        case StringValue string -> string.text();
                        case IntegerValue integer -> Long.toString(integer.value());
                        case BooleanValue bool -> bool.toLiteral();
                        case FloatValue floating -> floating.toLiteral();
                        case ObjectValue object -> object.toLiteral();
                        case AnonymousObjectValue anonymous -> anonymous.toString();
                        case WaifValue waif -> waif.toString();
                        case ErrorValue error -> errorDescription(error);
                        case ListValue _ -> "{list}";
                        case MapValue _ -> "[map]";
                        // Toast list.cc stream_add_tostr panics for this value.
                        case NoneValue none -> none.toLiteral();
                    });
        }
        return BuiltinResult.value(StringValue.of(text.toString()));
    }

    /** Toast bf_tostr/bf_toliteral build in a TRY_STREAM stream bounded by max_string_concat. */
    private static BuiltinResult limitedString(BuiltinResult built, WorldTxn world) {
        return ValueLimits.enforceStringLimit(
                (StringValue) ((BuiltinResult.Value) built).value(), world);
    }

    private static String errorDescription(ErrorValue error) {
        return error.description();
    }

    private static BuiltinResult toFloat(List<MooValue> arguments) {
        MooValue argument = arguments.getFirst();
        if (argument instanceof FloatValue floating) {
            return BuiltinResult.value(floating);
        }
        if (argument instanceof IntegerValue integer) {
            return BuiltinResult.value(new FloatValue(integer.value()));
        }
        if (argument instanceof ObjectValue object) {
            return BuiltinResult.value(new FloatValue(object.value()));
        }
        if (argument instanceof ErrorValue error) {
            return BuiltinResult.value(new FloatValue(error.code()));
        }
        if (argument instanceof StringValue string) {
            return parseToastFloat(string.text());
        }
        if (argument instanceof NoneValue) {
            return BuiltinResult.value(new FloatValue(0.0));
        }
        return BuiltinResult.error(ErrorValue.E_TYPE);
    }

    private static BuiltinResult toInteger(List<MooValue> arguments) {
        MooValue argument = arguments.getFirst();
        if (argument instanceof IntegerValue integer) {
            return BuiltinResult.value(integer);
        }
        if (argument instanceof BooleanValue bool) {
            return BuiltinResult.value(new IntegerValue(bool.value() ? 1 : 0));
        }
        if (argument instanceof FloatValue floating) {
            return Double.isFinite(floating.value())
                    ? BuiltinResult.value(new IntegerValue((long) floating.value()))
                    : BuiltinResult.error(ErrorValue.E_FLOAT);
        }
        if (argument instanceof ObjectValue object) {
            return BuiltinResult.value(new IntegerValue(object.value()));
        }
        if (argument instanceof ErrorValue error) {
            return BuiltinResult.value(new IntegerValue(error.code()));
        }
        if (argument instanceof StringValue string) {
            return BuiltinResult.value(new IntegerValue(parseToastNumber(string.text(), 0, true)));
        }
        if (argument instanceof NoneValue) {
            return BuiltinResult.value(new IntegerValue(0));
        }
        return BuiltinResult.error(ErrorValue.E_TYPE);
    }

    private static BuiltinResult toLiteral(List<MooValue> arguments) {
        return BuiltinResult.value(StringValue.of(arguments.getFirst().toLiteral()));
    }

    private static BuiltinResult toObject(List<MooValue> arguments) {
        MooValue argument = arguments.getFirst();
        if (argument instanceof ObjectValue object) {
            return BuiltinResult.value(object);
        }
        if (argument instanceof IntegerValue integer) {
            return BuiltinResult.value(new ObjectValue(integer.value()));
        }
        if (argument instanceof BooleanValue bool) {
            return BuiltinResult.value(new ObjectValue(bool.value() ? 1 : 0));
        }
        if (argument instanceof FloatValue floating) {
            return Double.isFinite(floating.value())
                    ? BuiltinResult.value(new ObjectValue((long) floating.value()))
                    : BuiltinResult.error(ErrorValue.E_FLOAT);
        }
        if (argument instanceof ErrorValue error) {
            return BuiltinResult.value(new ObjectValue(error.code()));
        }
        if (argument instanceof StringValue string) {
            return BuiltinResult.value(new ObjectValue(parseToastObjectId(string.text())));
        }
        if (argument instanceof NoneValue) {
            return BuiltinResult.value(new ObjectValue(0));
        }
        return BuiltinResult.error(ErrorValue.E_TYPE);
    }

    /**
     * Toast numbers.cc parse_float, as become_float uses it: spaces, one optional minus, then
     * strtod (which takes its own whitespace and sign), then only spaces; a non-finite result is
     * E_INVARG.
     */
    private static BuiltinResult parseToastFloat(String text) {
        int index = 0;
        while (index < text.length() && text.charAt(index) == ' ') {
            index++;
        }
        boolean negative = index < text.length() && text.charAt(index) == '-';
        if (negative) {
            index++;
        }
        CNumberScan.DoubleScan scan = CNumberScan.strtod(text, index);
        if (scan.end() == index || !onlySpacesFrom(text, scan.end())
                || !Double.isFinite(scan.value())) {
            return BuiltinResult.error(ErrorValue.E_INVARG);
        }
        return BuiltinResult.value(new FloatValue(negative ? -scan.value() : scan.value()));
    }

    /**
     * Toast numbers.cc parse_number from {@code start}, giving 0 where it fails (become_integer):
     * strtoimax, then strtod when allowed and the integer read stopped at nothing, '.', 'e' or
     * 'E', then only spaces.
     */
    private static long parseToastNumber(String text, int start, boolean tryFloatingPoint) {
        CNumberScan.IntegerScan integer = CNumberScan.strtoimax(text, start);
        long result = integer.value();
        int end = integer.end();
        if (tryFloatingPoint && (end == start || (end < text.length()
                && (text.charAt(end) == '.' || text.charAt(end) == 'e' || text.charAt(end) == 'E')))) {
            CNumberScan.DoubleScan floating = CNumberScan.strtod(text, start);
            result = CNumberScan.truncateToLong(floating.value());
            end = floating.end();
        }
        return end == start || !onlySpacesFrom(text, end) ? 0 : result;
    }

    /** Toast numbers.cc parse_object: spaces, an optional '#', then parse_number. */
    private static long parseToastObjectId(String text) {
        int index = 0;
        while (index < text.length() && text.charAt(index) == ' ') {
            index++;
        }
        if (index < text.length() && text.charAt(index) == '#') {
            index++;
        }
        return parseToastNumber(text, index, false);
    }

    private static boolean onlySpacesFrom(String text, int index) {
        for (int cursor = index; cursor < text.length(); cursor++) {
            if (text.charAt(cursor) != ' ') {
                return false;
            }
        }
        return true;
    }

    private static BuiltinResult equalValues(
            List<MooValue> arguments, ValueSemantics valueSemantics) {
        return BuiltinResult.value(
                new IntegerValue(
                        valueSemantics.equal(arguments.get(0), arguments.get(1), true) ? 1 : 0));
    }

    private static BuiltinResult typeOf(List<MooValue> arguments) {
        return BuiltinResult.value(new IntegerValue(arguments.getFirst().type().code()));
    }
}
