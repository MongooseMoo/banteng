package world.mongoose.banteng.builtin.family;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.bouncycastle.crypto.Digest;
import org.bouncycastle.crypto.digests.MD5Digest;
import org.bouncycastle.crypto.digests.RIPEMD160Digest;
import org.bouncycastle.crypto.digests.SHA1Digest;
import org.bouncycastle.crypto.digests.SHA224Digest;
import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.digests.SHA384Digest;
import org.bouncycastle.crypto.digests.SHA512Digest;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.macs.HMac;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.bouncycastle.crypto.params.KeyParameter;
import world.mongoose.banteng.builtin.ArgType;
import world.mongoose.banteng.builtin.BuiltinPermissionRule;
import world.mongoose.banteng.builtin.BuiltinRegistrar;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.builtin.ValueLimits;
import world.mongoose.banteng.builtin.BuiltinSpec;
import world.mongoose.banteng.builtin.CallShape;
import world.mongoose.banteng.host.Crypt;
import world.mongoose.banteng.host.NativeCallException;
import world.mongoose.banteng.logging.ServerLog;
import world.mongoose.banteng.value.CNumberScan;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.world.WorldTxn;

/** Owns builtin registrations and implementations for this family. */
public final class CryptoBuiltins {
    private static final Set<ArgType> ANY = Set.of(ArgType.ANY);
    private static final Set<ArgType> INTEGER = Set.of(ArgType.INTEGER);
    private static final Set<ArgType> STRING = Set.of(ArgType.STRING);

    private CryptoBuiltins() {
    }

    public static void register(List<BuiltinSpec> entries, SecureRandom secureRandom, Crypt crypt) {
        BuiltinRegistrar registrar = new BuiltinRegistrar(entries);
        registrar.builtin("crypt", List.of(new CallShape(List.of(STRING), List.of(STRING), Optional.empty()))).irrevocable().implementation(call -> crypt(call.arguments(), call.world(), call.programmer(), secureRandom, crypt));
        registrar.builtin("salt", List.of(new CallShape(List.of(STRING, STRING), List.of(), Optional.empty()))).implementation(call -> salt(call.arguments()));
        for (String input : List.of("string", "binary", "value")) {
            registrar.builtin(input + "_hash", List.of(new CallShape(List.of(input.equals("value") ? ANY : STRING),
                    List.of(STRING, ANY), Optional.empty()))).implementation(call -> hash(input, call.arguments(), call.world()));
            registrar.builtin(input + "_hmac", List.of(new CallShape(List.of(input.equals("value") ? ANY : STRING, STRING),
                    List.of(STRING, ANY), Optional.empty()))).implementation(call -> hmac(input, call.arguments(), call.world()));
        }
        registrar.builtin("argon2", List.of(
                new CallShape(
                        List.of(STRING, STRING),
                        List.of(INTEGER, INTEGER, INTEGER),
                        Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).implementation(call -> argon2(call.arguments()));
        registrar.builtin("argon2_verify", List.of(new CallShape(List.of(STRING, STRING), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).implementation(call ->
                argon2Verify(
                        call.arguments(), call.hosts().serverLog(), CryptoBuiltins::argon2Hash));
    }

    private static BuiltinResult crypt(List<MooValue> arguments, WorldTxn world, long programmer, SecureRandom secureRandom, Crypt crypt) {
        byte[] password = ((StringValue) arguments.getFirst()).bytes();
        String salt;
        if (arguments.size() == 1 || ((StringValue) arguments.get(1)).bytes().length < 2) {
            String alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789./";
            salt =
                    new String(
                            new char[]{
                                    alphabet.charAt(secureRandom.nextInt(alphabet.length())),
                                    alphabet.charAt(secureRandom.nextInt(alphabet.length()))
                            });
        } else {
            salt = ((StringValue) arguments.get(1)).text();
        }
        Optional<SaltPrefix> parsed = parsePrefix(salt);
        if (parsed.isEmpty()) {
            return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Invalid salt"), StringValue.of(salt));
        }
        SaltPrefix prefix = parsed.orElseThrow();
        boolean bcrypt = prefix.method() == SaltMethod.BCRYPT;
        if (!world.isWizard(programmer) && prefix.strength() != (bcrypt ? 5 : 0)) {
            return BuiltinResult.raised(ErrorValue.E_PERM,
                    StringValue.of("Cannot specify non-default strength"), new IntegerValue(prefix.strength()));
        }
        if (!bcrypt) {
            return BuiltinResult.value(StringValue.of(nativeCrypt(password, StringValue.of(salt).bytes(), crypt)));
        }
        // Toast hashes these itself (crypt_blowfish.c), which reads no more than 72 password bytes and
        // 29 salt characters. The system's crypt() checks the rest, so it is not shown the rest.
        String result = nativeCrypt(
                Arrays.copyOf(password, Math.min(password.length, 72)),
                StringValue.of(salt.substring(0, Math.min(salt.length(), 29))).bytes(), crypt);
        return result.startsWith("*")
                ? BuiltinResult.error(ErrorValue.E_INVARG) : BuiltinResult.value(StringValue.of(result));
    }

    private static BuiltinResult salt(List<MooValue> arguments) {
        String prefix = ((StringValue) arguments.getFirst()).text();
        String alphabet = "./0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
        Optional<SaltPrefix> parsed = parsePrefix(prefix);
        if (parsed.isEmpty() || (parsed.orElseThrow().method() == SaltMethod.OTHER && !prefix.isEmpty()
                && (prefix.length() < 2 || alphabet.indexOf(prefix.charAt(0)) < 0
                || alphabet.indexOf(prefix.charAt(1)) < 0))) {
            return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Invalid prefix"),
                    arguments.getFirst());
        }
        SaltMethod method = parsed.orElseThrow().method();
        long strength = parsed.orElseThrow().strength();
        boolean bcrypt = method == SaltMethod.BCRYPT;
        Optional<byte[]> decoded = ((StringValue) arguments.get(1)).binaryBytes();
        if (decoded.isEmpty()) {
            return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Invalid binary input"),
                    arguments.get(1));
        }
        byte[] bytes = decoded.orElseThrow();
        if (bytes.length < (bcrypt ? 16 : method == SaltMethod.OTHER ? 2 : 3) || prefix.startsWith("$2x$")) {
            return BuiltinResult.error(ErrorValue.E_INVARG);
        }
        if (bcrypt) {
            long cost = strength == 0 ? 5 : strength;
            String encoded = Base64.getEncoder().withoutPadding().encodeToString(Arrays.copyOf(bytes, 16));
            String base64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
            String bcryptAlphabet = "./ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
            StringBuilder output = new StringBuilder(prefix.substring(0, 4));
            output.append(cost < 10 ? "0" : "").append(cost).append('$');
            for (int index = 0; index < encoded.length(); index++) {
                output.append(bcryptAlphabet.charAt(base64.indexOf(encoded.charAt(index))));
            }
            return BuiltinResult.value(StringValue.of(output.toString()));
        }
        if (method == SaltMethod.OTHER) {
            return BuiltinResult.value(StringValue.of("" + alphabet.charAt(bytes[0] & 63)
                    + alphabet.charAt(bytes[1] & 63)));
        }
        StringBuilder output = new StringBuilder(prefix.substring(0, 3));
        if (strength != 0) {
            output.append("rounds=").append(strength).append('$');
        }
        int length = Math.min(bytes.length / 3 * 3, method == SaltMethod.MD5 ? 6 : 12);
        for (int index = 0; index < length; index += 3) {
            int word = Byte.toUnsignedInt(bytes[index])
                    | (Byte.toUnsignedInt(bytes[index + 1]) << 8)
                    | (Byte.toUnsignedInt(bytes[index + 2]) << 16);
            for (int shift = 0; shift < 24; shift += 6) {
                output.append(alphabet.charAt((word >>> shift) & 63));
            }
        }
        return BuiltinResult.value(StringValue.of(output.toString()));
    }

    /** The methods Toast's parse_prefix tells apart; every other prefix is left to the system. */
    private enum SaltMethod {
        OTHER,
        MD5,
        SHA2,
        BCRYPT
    }

    /** A salt's method and its rounds or cost, 0 when it names none. */
    private record SaltPrefix(SaltMethod method, long strength) {
    }

    /** Toast crypto.cc parse_prefix. Only the second character selects the first three methods. */
    private static Optional<SaltPrefix> parsePrefix(String prefix) {
        if (prefix.length() >= 3 && "156".indexOf(prefix.charAt(1)) >= 0) {
            if (prefix.startsWith("$1$")) {
                return Optional.of(new SaltPrefix(SaltMethod.MD5, 0));
            }
            return prefix.startsWith("$5$") || prefix.startsWith("$6$")
                    ? parseStrength(prefix, SaltMethod.SHA2, 3, "rounds=", 11, 1_000, 999_999_999)
                    : Optional.empty();
        }
        return prefix.startsWith("$2a$") || prefix.startsWith("$2x$") || prefix.startsWith("$2y$")
                ? parseStrength(prefix, SaltMethod.BCRYPT, 4, "", 7, 4, 31)
                : Optional.of(new SaltPrefix(SaltMethod.OTHER, 0));
    }

    /**
     * Reads the strength, which the last "$" after the method must end. Without such a "$" the
     * strength is 0, whatever the text.
     */
    private static Optional<SaltPrefix> parseStrength(
            String prefix, SaltMethod method, int start, String label, int shortest, long minimum, long maximum) {
        int end = prefix.lastIndexOf('$');
        if (end < start) {
            return Optional.of(new SaltPrefix(method, 0));
        }
        int number = start + label.length();
        if (prefix.length() < shortest || end <= number || !prefix.startsWith(label, start)) {
            return Optional.empty();
        }
        CNumberScan.IntegerScan scan = CNumberScan.strtoimax(prefix, number);
        return scan.end() == end && scan.value() >= minimum && scan.value() <= maximum
                ? Optional.of(new SaltPrefix(method, scan.value()))
                : Optional.empty();
    }

    private static String nativeCrypt(byte[] password, byte[] salt, Crypt crypt) {
        try {
            return crypt.hash(password, salt);
        } catch (NativeCallException failure) {
            return "*0";
        }
    }

    static BuiltinResult argon2(List<MooValue> arguments) {
        byte[] password = cStringBytes((StringValue) arguments.get(0));
        byte[] salt = cStringBytes((StringValue) arguments.get(1));
        // argon2.cc argon2_thread_callback narrows each setting to uint32_t.
        int iterations = optionalInt(arguments, 2, 3);
        int memoryKiB = optionalInt(arguments, 3, 4096);
        int parallelism = optionalInt(arguments, 4, 1);
        Optional<String> invalid = argon2Invalid(salt.length, iterations, memoryKiB, parallelism);
        if (invalid.isPresent()) {
            return BuiltinResult.value(new MapValue(Map.of(
                    StringValue.of("error"), ErrorValue.E_INVIND,
                    StringValue.of("message"), StringValue.of(invalid.orElseThrow()))));
        }
        byte[] hash = argon2Hash(password, salt, iterations, memoryKiB, parallelism, 32);
        Base64.Encoder encoder = Base64.getEncoder().withoutPadding();
        String encoded =
                "$argon2id$v=19$m="
                        + memoryKiB
                        + ",t="
                        + iterations
                        + ",p="
                        + parallelism
                        + "$"
                        + encoder.encodeToString(salt)
                        + "$"
                        + encoder.encodeToString(hash);
        return BuiltinResult.value(StringValue.of(encoded));
    }

    /** libargon2 core.c validate_inputs and argon2_error_message, in its check order. */
    private static Optional<String> argon2Invalid(
            int saltLength, int iterations, int memoryKiB, int parallelism) {
        if (saltLength < 8) {
            return Optional.of("Salt is too short");
        }
        if (Integer.compareUnsigned(memoryKiB, 8) < 0
                || Integer.compareUnsigned(memoryKiB, 8 * parallelism) < 0) {
            return Optional.of("Memory cost is too small");
        }
        if (iterations == 0) {
            return Optional.of("Time cost is too small");
        }
        if (iterations < 0) {
            // libargon2 would accept this many passes; Bouncy Castle counts them in an int.
            return Optional.of("Time cost is too large");
        }
        if (parallelism == 0) {
            return Optional.of("Too few lanes");
        }
        if (Integer.compareUnsigned(parallelism, 0xFFFFFF) > 0) {
            return Optional.of("Too many lanes");
        }
        // libargon2 reports a failed malloc; the blocks here come from the Java heap.
        if (Integer.toUnsignedLong(memoryKiB) > Runtime.getRuntime().maxMemory() / 1024) {
            return Optional.of("Memory allocation error");
        }
        return Optional.empty();
    }

    static BuiltinResult argon2Verify(
            List<MooValue> arguments, ServerLog serverLog, Argon2Hasher hasher) {
        String encoded = ((StringValue) arguments.get(0)).text();
        byte[] password = cStringBytes((StringValue) arguments.get(1));
        String[] fields = encoded.split("\\$", -1);
        if (fields.length != 6
                || !fields[0].isEmpty()
                || !fields[1].equals("argon2id")
                || !fields[2].equals("v=19")) {
            return BuiltinResult.value(new IntegerValue(0));
        }
        int memoryKiB = 0;
        int iterations = 0;
        int parallelism = 0;
        for (String parameter : fields[3].split(",", -1)) {
            String[] pair = parameter.split("=", 2);
            if (pair.length != 2) {
                return BuiltinResult.value(new IntegerValue(0));
            }
            final int value;
            try {
                value = Integer.parseInt(pair[1]);
            } catch (NumberFormatException malformed) {
                return BuiltinResult.value(new IntegerValue(0));
            }
            switch (pair[0]) {
                case "m" -> memoryKiB = value;
                case "t" -> iterations = value;
                case "p" -> parallelism = value;
                default -> {
                    return BuiltinResult.value(new IntegerValue(0));
                }
            }
        }
        if (memoryKiB <= 0 || iterations <= 0 || parallelism <= 0) {
            return BuiltinResult.value(new IntegerValue(0));
        }
        byte[] salt;
        try {
            salt = Base64.getDecoder().decode(fields[4]);
        } catch (IllegalArgumentException malformed) {
            return BuiltinResult.value(new IntegerValue(0));
        }
        byte[] expected;
        try {
            expected = Base64.getDecoder().decode(fields[5]);
        } catch (IllegalArgumentException malformed) {
            return BuiltinResult.value(new IntegerValue(0));
        }
        if (salt.length == 0 || expected.length == 0) {
            return BuiltinResult.value(new IntegerValue(0));
        }
        final byte[] actual;
        try {
            actual =
                    hasher.hash(password, salt, iterations, memoryKiB, parallelism, expected.length);
        } catch (RuntimeException failure) {
            serverLog.error(
                    "ARGON2 VERIFY: internal failure: " + failure.getClass().getSimpleName());
            return BuiltinResult.error(ErrorValue.E_QUOTA);
        }
        return BuiltinResult.value(new IntegerValue(MessageDigest.isEqual(expected, actual) ? 1 : 0));
    }

    private static byte[] argon2Hash(
            byte[] password,
            byte[] salt,
            int iterations,
            int memoryKiB,
            int parallelism,
            int outputLength) {
        Argon2Parameters parameters =
                new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                        .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                        .withIterations(iterations)
                        .withMemoryAsKB(memoryKiB)
                        .withParallelism(parallelism)
                        .withSalt(salt)
                        .build();
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(parameters);
        byte[] output = new byte[outputLength];
        generator.generateBytes(password, output);
        return output;
    }

    private static int optionalInt(List<MooValue> arguments, int index, int defaultValue) {
        return arguments.size() <= index
                ? defaultValue : (int) ((IntegerValue) arguments.get(index)).value();
    }

    private static byte[] cStringBytes(StringValue value) {
        byte[] bytes = value.bytes();
        int length = 0;
        while (length < bytes.length && bytes[length] != 0) {
            length++;
        }
        return Arrays.copyOf(bytes, length);
    }

    private static Optional<byte[]> hashInput(String input, MooValue value) {
        return switch (input) {
            case "binary" -> ((StringValue) value).binaryBytes();
            case "value" -> Optional.of(StringValue.of(value.toLiteral()).bytes());
            default -> Optional.of(((StringValue) value).bytes());
        };
    }

    /**
     * Toast crypto.cc writes the unparsed value or the decoded binary string into a TRY_STREAM stream
     * before it checks the algorithm, so input past max_string_concat is refused first.
     */
    private static Optional<BuiltinResult> inputLimit(
            String input, MooValue value, Optional<byte[]> message, WorldTxn world) {
        return switch (input) {
            case "binary" -> binaryLimit((StringValue) value, message, world);
            case "value" -> ValueLimits.stringLengthError(message.orElseThrow().length, world);
            default -> Optional.empty();
        };
    }

    /** The limit counts the decoded bytes, also those before a malformed escape. */
    private static Optional<BuiltinResult> binaryLimit(
            StringValue text, Optional<byte[]> decoded, WorldTxn world) {
        if (decoded.isPresent()) {
            return ValueLimits.stringLengthError(decoded.orElseThrow().length, world);
        }
        int length = 0;
        for (int index = 0; index < text.length(); index++, length++) {
            if (text.byteAt(index) == '~') {
                if (index + 2 >= text.length() || Character.digit(text.byteAt(index + 1), 16) < 0
                        || Character.digit(text.byteAt(index + 2), 16) < 0) {
                    break;
                }
                index += 2;
            }
        }
        return ValueLimits.stringLengthError(length, world);
    }

    private static BuiltinResult hash(String input, List<MooValue> arguments, WorldTxn world) {
        String algorithm = arguments.size() > 1
                ? ((StringValue) arguments.get(1)).text().toLowerCase(Locale.ROOT) : "sha256";
        Digest digest = switch (algorithm) {
            case "md5" -> new MD5Digest();
            case "sha1" -> new SHA1Digest();
            case "sha224" -> new SHA224Digest();
            case "sha256" -> new SHA256Digest();
            case "sha384" -> new SHA384Digest();
            case "sha512" -> new SHA512Digest();
            case "ripemd160" -> new RIPEMD160Digest();
            default -> null;
        };
        Optional<byte[]> message = hashInput(input, arguments.getFirst());
        Optional<BuiltinResult> limit = inputLimit(input, arguments.getFirst(), message, world);
        if (limit.isPresent()) {
            return limit.orElseThrow();
        }
        if (digest == null || message.isEmpty()) {
            return BuiltinResult.error(ErrorValue.E_INVARG);
        }
        byte[] bytes = message.orElseThrow();
        digest.update(bytes, 0, bytes.length);
        byte[] result = new byte[digest.getDigestSize()];
        digest.doFinal(result, 0);
        return digestResult(result, arguments.size() > 2 && arguments.get(2).isTruthy());
    }

    private static BuiltinResult hmac(String input, List<MooValue> arguments, WorldTxn world) {
        String algorithm = arguments.size() > 2
                ? ((StringValue) arguments.get(2)).text().toLowerCase(Locale.ROOT) : "sha256";
        HMac mac = switch (algorithm) {
            case "sha1" -> new HMac(new SHA1Digest());
            case "sha256" -> new HMac(new SHA256Digest());
            default -> null;
        };
        Optional<byte[]> message = hashInput(input, arguments.getFirst());
        Optional<BuiltinResult> limit = inputLimit(input, arguments.getFirst(), message, world);
        if (limit.isPresent()) {
            return limit.orElseThrow();
        }
        if (message.isEmpty()) {
            return BuiltinResult.error(ErrorValue.E_INVARG);
        }
        StringValue keyText = (StringValue) arguments.get(1);
        Optional<byte[]> key = keyText.binaryBytes();
        Optional<BuiltinResult> keyLimit = binaryLimit(keyText, key, world);
        if (keyLimit.isPresent()) {
            return keyLimit.orElseThrow();
        }
        if (mac == null || key.isEmpty()) {
            return BuiltinResult.error(ErrorValue.E_INVARG);
        }
        mac.init(new KeyParameter(key.orElseThrow()));
        byte[] bytes = message.orElseThrow();
        mac.update(bytes, 0, bytes.length);
        byte[] digest = new byte[mac.getMacSize()];
        mac.doFinal(digest, 0);
        return digestResult(digest, arguments.size() > 3 && arguments.get(3).isTruthy());
    }

    private static BuiltinResult digestResult(byte[] digest, boolean binary) {
        StringBuilder result = new StringBuilder(digest.length * (binary ? 3 : 2));
        for (byte current : digest) {
            int value = Byte.toUnsignedInt(current);
            if (binary) {
                result.append('~');
            }
            result.append("0123456789ABCDEF".charAt(value >>> 4));
            result.append("0123456789ABCDEF".charAt(value & 15));
        }
        return BuiltinResult.value(StringValue.of(result.toString()));
    }

    @FunctionalInterface
    interface Argon2Hasher {
        byte[] hash(
                byte[] password,
                byte[] salt,
                int iterations,
                int memoryKiB,
                int parallelism,
                int outputLength);
    }
}
