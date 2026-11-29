package world.mongoose.banteng.builtin.family;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import world.mongoose.banteng.builtin.ArgType;
import world.mongoose.banteng.builtin.BuiltinRegistrar;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.builtin.BuiltinSpec;
import world.mongoose.banteng.builtin.CallShape;
import world.mongoose.banteng.builtin.ValueLimits;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.world.WorldTxn;

/** Owns builtin registrations and implementations for this family. */
public final class BinaryBuiltins {
    private static final Set<ArgType> ANY = Set.of(ArgType.ANY);
    private static final Set<ArgType> STRING = Set.of(ArgType.STRING);

    private BinaryBuiltins() {
    }

    public static void registerDecode(List<BuiltinSpec> entries) {
        BuiltinRegistrar registrar = new BuiltinRegistrar(entries);
        registrar.builtin("decode_binary", List.of(new CallShape(List.of(STRING), List.of(ANY), Optional.empty()))).implementation(call -> decodeBinary(call.arguments(), call.world()));
    }

    public static void registerEncodeAndChr(List<BuiltinSpec> entries) {
        BuiltinRegistrar registrar = new BuiltinRegistrar(entries);
        registrar.builtin("encode_binary", List.of(new CallShape(List.of(), List.of(), Optional.of(ANY)))).implementation(call -> encodeBinary(call.arguments(), call.world()));
        registrar.builtin("chr", List.of(new CallShape(List.of(), List.of(), Optional.of(ANY)))).implementation(call -> chr(call.arguments(), call.world(), call.programmer()));
    }

    public static void registerBase64(List<BuiltinSpec> entries) {
        BuiltinRegistrar registrar = new BuiltinRegistrar(entries);
        registrar.builtin("encode_base64", List.of(new CallShape(List.of(STRING), List.of(ANY), Optional.empty()))).implementation(call -> encodeBase64(call.arguments(), call.world()));
        registrar.builtin("decode_base64", List.of(new CallShape(List.of(STRING), List.of(ANY), Optional.empty()))).implementation(call -> decodeBase64(call.arguments(), call.world()));
    }

    private static final byte[] BASE64_CHARS =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] URL_SAFE_BASE64_CHARS =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".getBytes(StandardCharsets.US_ASCII);
    /** Toast base64.cc decode tables: 80 marks an invalid byte and '=' decodes as 90. */
    private static final int INVALID_BASE64 = 80;
    private static final int[] BASE64_TABLE = base64Table(BASE64_CHARS);
    private static final int[] URL_SAFE_BASE64_TABLE = base64Table(URL_SAFE_BASE64_CHARS);

    private static int[] base64Table(byte[] alphabet) {
        int[] table = new int[256];
        Arrays.fill(table, INVALID_BASE64);
        for (int index = 0; index < alphabet.length; index++) {
            table[alphabet[index]] = index;
        }
        table['='] = 90;
        return table;
    }

    /** Encodes a MOO binary string, as Toast base64.cc bf_encode_base64. */
    private static BuiltinResult encodeBase64(List<MooValue> arguments, WorldTxn world) {
        boolean safe = arguments.size() > 1 && arguments.get(1).isTruthy();
        byte[] chars = safe ? URL_SAFE_BASE64_CHARS : BASE64_CHARS;
        Optional<byte[]> decoded = ((StringValue) arguments.getFirst()).binaryBytes();
        if (decoded.isEmpty()) {
            return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Invalid binary string"),
                    arguments.getFirst());
        }
        byte[] in = decoded.orElseThrow();
        int length = in.length;
        Optional<BuiltinResult> limit = ValueLimits.stringLengthError((length / 3) * 4L - 1, world);
        if (limit.isPresent()) {
            return limit.orElseThrow();
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream((length + 2) / 3 * 4);
        int position = 0;
        while (length - position >= 3) {
            int first = Byte.toUnsignedInt(in[position]);
            int second = Byte.toUnsignedInt(in[position + 1]);
            int third = Byte.toUnsignedInt(in[position + 2]);
            buffer.write(chars[first >> 2]);
            buffer.write(chars[((first & 0x03) << 4) | (second >> 4)]);
            buffer.write(chars[((second & 0x0f) << 2) | (third >> 6)]);
            buffer.write(chars[third & 0x3f]);
            position += 3;
        }
        if (length - position > 0) {
            int first = Byte.toUnsignedInt(in[position]);
            buffer.write(chars[first >> 2]);
            if (length - position == 2) {
                int second = Byte.toUnsignedInt(in[position + 1]);
                buffer.write(chars[((first & 0x03) << 4) | (second >> 4)]);
                buffer.write(chars[(second & 0x0f) << 2]);
            } else {
                buffer.write(chars[(first & 0x03) << 4]);
                if (!safe) {
                    buffer.write('=');
                }
            }
            if (!safe) {
                buffer.write('=');
            }
        }
        return BuiltinResult.value(StringValue.of(buffer.toByteArray()));
    }

    /** Decodes base64 text into a MOO binary string, as Toast base64.cc bf_decode_base64. */
    private static BuiltinResult decodeBase64(List<MooValue> arguments, WorldTxn world) {
        boolean safe = arguments.size() > 1 && arguments.get(1).isTruthy();
        int[] table = safe ? URL_SAFE_BASE64_TABLE : BASE64_TABLE;
        StringValue encoded = (StringValue) arguments.getFirst();
        byte[] in = encoded.bytes();
        int length = in.length;
        int pad = 0;
        for (byte current : in) {
            int value = Byte.toUnsignedInt(current);
            if (table[value] == INVALID_BASE64) {
                return BuiltinResult.raised(ErrorValue.E_INVARG,
                        StringValue.of("Invalid character in encoded data"), encoded);
            }
            if (pad > 0 && value != '=') {
                return BuiltinResult.raised(ErrorValue.E_INVARG,
                        StringValue.of("Pad character in encoded data"), encoded);
            }
            if (value == '=') {
                pad++;
            }
        }
        if (pad > 2) {
            return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Too many pad characters"), encoded);
        }
        if (length - pad == 1 || (!safe && length % 4 != 0)) {
            return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Invalid length"), encoded);
        }
        Optional<BuiltinResult> limit = ValueLimits.stringLengthError((length / 4) * 3L - 1, world);
        if (limit.isPresent()) {
            return limit.orElseThrow();
        }
        // Mirrors Toast's loop literally: an incomplete final block (only reachable in URL-safe mode)
        // is dropped, and the trim below reads whatever the last processed positions left in ar.
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(length / 4 * 3 + 3);
        int[] ar = new int[4];
        int[] block = new int[4];
        for (int index = 0; index < length + length % 4; index++) {
            if (index < length) {
                block[index % 4] = table[Byte.toUnsignedInt(in[index])];
                ar[index % 4] = Byte.toUnsignedInt(in[index]);
            } else {
                block[index % 4] = 0;
                ar[index % 4] = '=';
            }
            if (index % 4 == 3) {
                buffer.write((block[0] << 2) | (block[1] >> 4));
                buffer.write((block[1] << 4) | (block[2] >> 2));
                buffer.write((block[2] << 6) | block[3]);
            }
        }
        byte[] out = buffer.toByteArray();
        int size = out.length;
        if (size > 0) {
            if (ar[2] == '=') {
                size -= 2;
            } else if (ar[3] == '=') {
                size -= 1;
            }
        }
        return BuiltinResult.value(StringValue.of(out, 0, size).encodeBinary());
    }

    private static BuiltinResult decodeBinary(List<MooValue> arguments, WorldTxn world) {
        Optional<byte[]> bytes = ((StringValue) arguments.getFirst()).binaryBytes();
        if (bytes.isEmpty()) {
            return BuiltinResult.error(ErrorValue.E_INVARG);
        }
        byte[] decoded = bytes.orElseThrow();
        if (arguments.size() == 2 && arguments.get(1).isTruthy()) {
            return ValueLimits.enforceListValueLimit(
                    new ListValue(
                            java.util.stream.IntStream.range(0, decoded.length)
                                    .mapToObj(index -> new IntegerValue(Byte.toUnsignedInt(decoded[index])))
                                    .map(MooValue.class::cast)
                                    .toList()),
                    world);
        }

        List<MooValue> values = new ArrayList<>();
        ByteArrayOutputStream printable = new ByteArrayOutputStream();
        for (byte current : decoded) {
            int value = Byte.toUnsignedInt(current);
            if ((value >= 0x21 && value <= 0x7e) || value == ' ' || value == '\t') {
                printable.write(value);
            } else {
                if (printable.size() != 0) {
                    values.add(StringValue.of(printable.toByteArray()));
                    printable.reset();
                }
                values.add(new IntegerValue(value));
            }
        }
        if (printable.size() != 0) {
            values.add(StringValue.of(printable.toByteArray()));
        }
        // Toast list.cc bf_decode_binary refuses a result over max_list_value_bytes.
        return ValueLimits.enforceListValueLimit(new ListValue(values), world);
    }

    private static BuiltinResult encodeBinary(List<MooValue> arguments, WorldTxn world) {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        for (MooValue argument : arguments) {
            if (!appendBinaryBytes(raw, argument, 0, 255)) {
                return rawStreamError(raw, world);
            }
        }
        Optional<BuiltinResult> rawLimit = ValueLimits.stringLengthError(raw.size(), world);
        if (rawLimit.isPresent()) {
            return rawLimit.orElseThrow();
        }
        return ValueLimits.enforceStringLimit(StringValue.of(raw.toByteArray()).encodeBinary(), world);
    }

    private static BuiltinResult chr(List<MooValue> arguments, WorldTxn world, long programmer) {
        int minimum = world.isWizard(programmer) ? 0 : 32;
        int maximum = world.isWizard(programmer) ? 255 : 254;
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        for (MooValue argument : arguments) {
            if (!appendBinaryBytes(raw, argument, minimum, maximum)) {
                return rawStreamError(raw, world);
            }
        }
        Optional<BuiltinResult> rawLimit = ValueLimits.stringLengthError(raw.size(), world);
        if (rawLimit.isPresent()) {
            return rawLimit.orElseThrow();
        }
        byte[] bytes = raw.toByteArray();
        int length = 0;
        while (length < bytes.length && bytes[length] != 0) {
            length++;
        }
        return BuiltinResult.value(StringValue.of(Arrays.copyOf(bytes, length)));
    }

    /**
     * Toast list.cc encode_binary() writes into a TRY_STREAM stream, so bytes already written past
     * max_string_concat raise the quota before a later invalid element is reached.
     */
    private static BuiltinResult rawStreamError(ByteArrayOutputStream raw, WorldTxn world) {
        return ValueLimits.stringLengthError(raw.size(), world)
                .orElseGet(() -> BuiltinResult.error(ErrorValue.E_INVARG));
    }

    private static boolean appendBinaryBytes(
            ByteArrayOutputStream output, MooValue value, int minimum, int maximum) {
        if (value instanceof StringValue string) {
            output.writeBytes(string.bytes());
            return true;
        }
        if (value instanceof IntegerValue integer) {
            if (integer.value() < minimum || integer.value() > maximum) {
                return false;
            }
            output.write((int) integer.value());
            return true;
        }
        if (value instanceof ListValue list) {
            for (MooValue element : list.elements()) {
                if (!appendBinaryBytes(output, element, minimum, maximum)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }
}
