package world.mongoose.banteng.builtin.family;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Semaphore;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.builtin.ArgType;
import world.mongoose.banteng.builtin.BuiltinCall;
import world.mongoose.banteng.logging.ServerLog;
import world.mongoose.banteng.builtin.BuiltinPermissionRule;
import world.mongoose.banteng.builtin.BuiltinRegistrar;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.builtin.BuiltinSpec;
import world.mongoose.banteng.builtin.CallShape;
import world.mongoose.banteng.host.Aspell;
import world.mongoose.banteng.host.NativeCurl;
import world.mongoose.banteng.host.PosixExec;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.world.WorldTxn;

/** Owns builtin registrations and implementations for this family. */
public final class HostBuiltins {
    private static final Set<ArgType> ANY = Set.of(ArgType.ANY);
    private static final Set<ArgType> INTEGER = Set.of(ArgType.INTEGER);
    private static final Set<ArgType> STRING = Set.of(ArgType.STRING);
    private static final Set<ArgType> LIST = Set.of(ArgType.LIST);

    private HostBuiltins() {
    }

    public static void registerEnvironment(List<BuiltinSpec> entries) {
        BuiltinRegistrar registrar = new BuiltinRegistrar(entries);
        registrar.builtin("getenv", List.of(new CallShape(List.of(STRING), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).implementation(call -> {
            String value = System.getenv(((StringValue) call.arguments().getFirst()).text());
            return value == null ? BuiltinResult.value(new IntegerValue(0))
                    : BuiltinResult.value(StringValue.of(value).encodeBinary());
        });
    }

    public static void registerTransferAndText(List<BuiltinSpec> entries) {
        BuiltinRegistrar registrar = new BuiltinRegistrar(entries);
        registrar.builtin("curl", List.of(new CallShape(List.of(STRING), List.of(ANY, INTEGER), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).implementation(call -> curl(call.arguments(), call.world(), call.threadMode()));
        registrar.builtin("spellcheck", List.of(new CallShape(List.of(STRING), List.of(), Optional.empty()))).implementation(call -> spellcheck((StringValue) call.arguments().getFirst()));
        registrar.builtin("url_encode", List.of(new CallShape(List.of(STRING), List.of(), Optional.empty()))).implementation(call -> urlEncode((StringValue) call.arguments().getFirst()));
        registrar.builtin("url_decode", List.of(new CallShape(List.of(STRING), List.of(), Optional.empty()))).implementation(call -> urlDecode((StringValue) call.arguments().getFirst()));
    }

    /** Toast options.h EXEC_SUBDIR, relative to the server's working directory. */
    private static final String EXEC_SUBDIR = "executables/";
    /** Toast options.h EXEC_MAX_PROCESSES: the size of exec.cc's process table. */
    private static final Semaphore PROCESS_TABLE = new Semaphore(256);
    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    private static final boolean LINUX = System.getProperty("os.name", "").equals("Linux");

    /**
     * Host work for a task suspended in exec(). Toast lists such a task through exec.cc's
     * external task queue with the command path as its status (tasks.cc listing_closure), not on
     * the background thread pool.
     */
    public record ExecWait(String status, Callable<BuiltinResult> await) implements Callable<BuiltinResult> {
        @Override
        public BuiltinResult call() throws Exception {
            return await.call();
        }
    }

    public static void registerExec(List<BuiltinSpec> entries) {
        BuiltinRegistrar registrar = new BuiltinRegistrar(entries);
        registrar.builtin("exec", List.of(new CallShape(List.of(LIST), List.of(STRING, LIST), Optional.empty()))).implementation(HostBuiltins::exec);
    }

    /** Toast exec.cc:356-500 bf_exec, in its check order. */
    private static BuiltinResult exec(BuiltinCall call) {
        List<MooValue> arguments = call.arguments();
        List<MooValue> command = ((ListValue) arguments.getFirst()).elements();
        for (MooValue element : command) {
            if (!(element instanceof StringValue)) {
                return BuiltinResult.error(ErrorValue.E_INVARG);
            }
        }
        if (command.isEmpty()) {
            return BuiltinResult.error(ErrorValue.E_INVARG);
        }
        String cmd = ((StringValue) command.getFirst()).text();
        if (cmd.isEmpty() || cmd.startsWith("/") || cmd.startsWith("..")
                || cmd.contains("/.") || cmd.contains("./")
                || (WINDOWS && invalidWindowsPath(cmd))) {
            return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Invalid path"), new IntegerValue(0));
        }
        List<String> environment = new ArrayList<>();
        if (arguments.size() >= 3) {
            for (MooValue entry : ((ListValue) arguments.get(2)).elements()) {
                if (!(entry instanceof StringValue string)) {
                    return BuiltinResult.error(ErrorValue.E_INVARG);
                }
                environment.add(string.text());
            }
        }
        String path = EXEC_SUBDIR + cmd;
        byte @Nullable [] input = null;
        if (arguments.size() > 1) {
            Optional<byte[]> raw = ((StringValue) arguments.get(1)).binaryBytes();
            if (raw.isEmpty()) {
                return BuiltinResult.error(ErrorValue.E_INVARG);
            }
            input = raw.orElseThrow();
            for (byte b : input) {
                // Toast rejects input whose raw form contains ~00 (exec.cc:433-440).
                if (b == 0) {
                    return BuiltinResult.error(ErrorValue.E_INVARG);
                }
            }
        }
        if (!call.world().isWizard(call.programmer())) {
            return BuiltinResult.error(ErrorValue.E_PERM);
        }
        Path file;
        try {
            file = Path.of(path);
        } catch (InvalidPathException invalid) {
            return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Does not exist"), new IntegerValue(0));
        }
        if (!Files.exists(file)) {
            return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Does not exist"), new IntegerValue(0));
        }
        if (!Files.isRegularFile(file)) {
            return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Is not a file"), new IntegerValue(0));
        }
        List<String> args = new ArrayList<>();
        for (int i = 1; i < command.size(); i++) {
            args.add(((StringValue) command.get(i)).text());
        }
        // exec.cc:465-475: PATH first, then the caller's entries.
        List<String> childEnvironment = new ArrayList<>();
        if (WINDOWS) {
            String systemRoot = Objects.requireNonNullElse(System.getenv("SystemRoot"), "C:\\Windows");
            childEnvironment.add("PATH=" + systemRoot + "\\System32;" + systemRoot);
            childEnvironment.add("SystemRoot=" + systemRoot);
        } else {
            childEnvironment.add("PATH=/bin:/usr/bin");
        }
        childEnvironment.addAll(environment);
        byte @Nullable [] stdin = input;
        ServerLog log = call.hosts().serverLog();
        if (LINUX) {
            List<byte[]> argv = new ArrayList<>();
            for (MooValue element : command) {
                argv.add(((StringValue) element).bytes());
            }
            List<byte[]> envp = new ArrayList<>();
            for (String entry : childEnvironment) {
                envp.add(entry.getBytes(StringValue.charset()));
            }
            return BuiltinResult.hostWork(new ExecWait(path,
                    () -> runPosix(path, argv, envp, childEnvironment, stdin, log)));
        }
        return BuiltinResult.hostWork(new ExecWait(path,
                () -> runProcess(path, launchTarget(file), args, childEnvironment, stdin, log)));
    }

    /**
     * Linux exec through libc, matching exec_waiter_suspender and deal_with_child_exit
     * (exec.cc:288-354, 539-575). A killed task stops waiting; the child keeps running and is
     * reaped when it exits, as in Toast.
     */
    private static BuiltinResult runPosix(String path, List<byte[]> argv, List<byte[]> envp,
            List<String> environment, byte @Nullable [] input, ServerLog log) {
        if (!PROCESS_TABLE.tryAcquire()) {
            return BuiltinResult.error(ErrorValue.E_QUOTA);
        }
        PosixExec.Outcome outcome;
        try {
            outcome = PosixExec.run(path.getBytes(StringValue.charset()), argv, envp, input, pid -> {
                StringBuilder logLine = new StringBuilder("EXEC: ").append(path).append(" (").append(pid).append(')');
                for (String entry : environment) {
                    logLine.append(" [").append(entry).append(']');
                }
                log.info(logLine.toString());
            });
        } finally {
            PROCESS_TABLE.release();
        }
        return switch (outcome) {
            case PosixExec.Exited exited -> BuiltinResult.value(new ListValue(List.of(
                    new IntegerValue(exited.code()),
                    StringValue.of(exited.stdout()).encodeBinary(),
                    StringValue.of(exited.stderr()).encodeBinary())));
            // The child's perror("execve") then exit(-1): status 255 (exec.cc:245-247).
            case PosixExec.ExecFailed failed -> BuiltinResult.value(new ListValue(List.of(
                    new IntegerValue(255),
                    StringValue.of(""),
                    StringValue.of(("execve: " + failed.reason() + "\n").getBytes(StringValue.charset())).encodeBinary())));
            case PosixExec.ExecError ignored -> BuiltinResult.error(ErrorValue.E_EXEC);
        };
    }

    /** Windows spellings of the escapes Toast's '/' checks reject (drive letters, backslashes). */
    private static boolean invalidWindowsPath(String cmd) {
        return cmd.startsWith("\\") || (cmd.length() >= 2 && cmd.charAt(1) == ':')
                || cmd.contains("\\.") || cmd.contains(".\\");
    }

    /**
     * Windows cannot execve a script, so a PATHEXT sibling of the validated file (for example
     * test_io.bat beside test_io) is launched when present. POSIX launches the file itself.
     */
    private static Path launchTarget(Path file) {
        if (!WINDOWS) {
            return file;
        }
        String extensions = Objects.requireNonNullElse(System.getenv("PATHEXT"), ".COM;.EXE;.BAT;.CMD");
        String name = file.getFileName().toString().toUpperCase(Locale.ROOT);
        for (String extension : extensions.split(";", -1)) {
            if (!extension.isEmpty() && name.endsWith(extension.toUpperCase(Locale.ROOT))) {
                return file;
            }
        }
        for (String extension : extensions.split(";", -1)) {
            if (extension.isEmpty()) {
                continue;
            }
            Path sibling = file.resolveSibling(file.getFileName() + extension.toLowerCase(Locale.ROOT));
            if (Files.isRegularFile(sibling)) {
                return sibling;
            }
        }
        return file;
    }

    /**
     * exec_waiter_suspender and deal_with_child_exit (exec.cc:288-354, 539-575): starts the child,
     * writes stdin, waits for exit and returns {exit code, stdout, stderr} as binary strings. A
     * killed task stops waiting but, as in Toast, the child keeps running and is reaped later.
     */
    private static BuiltinResult runProcess(String path, Path launch, List<String> args,
            List<String> environment, byte @Nullable [] input, ServerLog log) throws InterruptedException {
        if (!PROCESS_TABLE.tryAcquire()) {
            return BuiltinResult.error(ErrorValue.E_QUOTA);
        }
        List<String> commandLine = new ArrayList<>();
        commandLine.add(launch.toAbsolutePath().toString());
        commandLine.addAll(args);
        ProcessBuilder builder = new ProcessBuilder(commandLine);
        Map<String, String> childEnvironment = builder.environment();
        childEnvironment.clear();
        for (String entry : environment) {
            int equals = entry.indexOf('=');
            if (equals > 0) {
                // execve passes duplicates and getenv() returns the first one.
                childEnvironment.putIfAbsent(entry.substring(0, equals), entry.substring(equals + 1));
            }
        }
        Process process;
        try {
            process = builder.start();
        } catch (IOException failed) {
            PROCESS_TABLE.release();
            // Toast's child prints perror("execve") and exits with status -1 (255).
            String message = Objects.requireNonNullElse(failed.getMessage(), "");
            int reason = message.indexOf(", ", message.indexOf("error="));
            String text = message.contains("error=") && reason >= 0 ? message.substring(reason + 2) : message;
            return BuiltinResult.value(new ListValue(List.of(new IntegerValue(255), StringValue.of(""),
                    StringValue.of(("execve: " + text + "\n").getBytes(StringValue.charset())).encodeBinary())));
        }
        var _ = process.onExit().whenComplete((_, _) -> PROCESS_TABLE.release());
        StringBuilder logLine = new StringBuilder("EXEC: ").append(path).append(" (").append(process.pid()).append(')');
        for (String entry : environment) {
            logLine.append(" [").append(entry).append(']');
        }
        log.info(logLine.toString());
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        Thread outReader = drain(process.getInputStream(), stdout);
        Thread errReader = drain(process.getErrorStream(), stderr);
        try (OutputStream stdinStream = process.getOutputStream()) {
            if (input != null) {
                stdinStream.write(input);
            }
        } catch (IOException failed) {
            return BuiltinResult.error(ErrorValue.E_EXEC);
        }
        int code = process.waitFor();
        outReader.join();
        errReader.join();
        return BuiltinResult.value(new ListValue(List.of(new IntegerValue(code),
                bytesValue(stdout), bytesValue(stderr))));
    }

    private static StringValue bytesValue(ByteArrayOutputStream output) {
        synchronized (output) {
            return StringValue.of(output.toByteArray()).encodeBinary();
        }
    }

    private static Thread drain(InputStream stream, ByteArrayOutputStream sink) {
        return Thread.ofVirtual().name("moo-exec-drain").start(() -> {
            byte[] buffer = new byte[1000];
            try (stream) {
                int count;
                while ((count = stream.read(buffer)) > 0) {
                    synchronized (sink) {
                        sink.write(buffer, 0, count);
                    }
                }
            } catch (IOException ignored) {
                // The pipe closed; what was read is the output.
            }
        });
    }

    private static BuiltinResult curl(List<MooValue> arguments, WorldTxn world, boolean threadMode) {
        long maximumTimeout = Math.max(1, serverIntegerOption(world, "curl_max_timeout", 300));
        long defaultTimeout = Math.clamp(serverIntegerOption(world, "curl_timeout", 60), 1, maximumTimeout);
        long requestedTimeout = arguments.size() > 2 ? ((IntegerValue) arguments.get(2)).value() : defaultTimeout;
        if (requestedTimeout < 1 || requestedTimeout > maximumTimeout) {
            return BuiltinResult.raised(ErrorValue.E_INVARG,
                    StringValue.of("Timeout must be between 1 and $server_options.curl_max_timeout seconds"),
                    new IntegerValue(requestedTimeout));
        }
        long configuredBytes = serverIntegerOption(world, "curl_max_response_bytes", 10 * 1024 * 1024);
        long maximumBytes = configuredBytes < 1 ? 10 * 1024 * 1024 : Math.min(configuredBytes, 256 * 1024 * 1024);
        String url = ((StringValue) arguments.getFirst()).text();
        boolean includeHeaders = arguments.size() > 1 && arguments.get(1).isTruthy();
        return threadMode
                ? BuiltinResult.hostWork(() -> curlTransfer(url, includeHeaders, requestedTimeout, maximumBytes))
                : curlTransfer(url, includeHeaders, requestedTimeout, maximumBytes);
    }

    private static long serverIntegerOption(WorldTxn world, String name, long fallback) {
        if (world.readObjectProperty(0, "server_options").orElse(null) instanceof ObjectValue options
                && world.readObjectProperty(options.value(), name).orElse(null) instanceof IntegerValue integer) {
            return integer.value();
        }
        return fallback;
    }

    private static BuiltinResult curlTransfer(String url, boolean headers, long timeout, long maximumBytes) {
        try {
            NativeCurl.Result result = NativeCurl.get(url, headers, timeout, maximumBytes);
            if (result.status() == 0) return BuiltinResult.value(StringValue.of(result.body()).encodeBinary());
            return curlError(result.overflowed() || result.status() == -1 ? ErrorValue.E_QUOTA : ErrorValue.E_INVARG,
                    result.overflowed() ? "Response exceeded the maximum allowed size" : result.message());
        } catch (IllegalStateException | LinkageError failure) {
            return curlError(ErrorValue.E_INVARG, "Could not perform curl transfer");
        }
    }

    private static BuiltinResult curlError(ErrorValue error, String message) {
        return BuiltinResult.value(new MapValue(Map.of(
                StringValue.of("error"), error, StringValue.of("message"), StringValue.of(message))));
    }

    private static BuiltinResult spellcheck(StringValue value) {
        try {
            Aspell.Result result = Aspell.check(value.bytes());
            return BuiltinResult.value(result.correct() != 0
                    ? new IntegerValue(result.correct())
                    : new ListValue(result.suggestions().stream().map(StringValue::of).map(MooValue.class::cast).toList()));
        } catch (IllegalStateException | LinkageError failure) {
            return BuiltinResult.error(ErrorValue.E_INVARG);
        }
    }

    private static BuiltinResult urlEncode(StringValue value) {
        StringBuilder encoded = new StringBuilder();
        String digits = "0123456789ABCDEF";
        for (byte raw : value.bytes()) {
            int b = Byte.toUnsignedInt(raw);
            if (b == 0) break;
            if ((b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z')
                    || (b >= '0' && b <= '9') || b == '-' || b == '_' || b == '.' || b == '~') {
                encoded.append((char) b);
            } else {
                encoded.append('%').append(digits.charAt(b >>> 4)).append(digits.charAt(b & 15));
            }
        }
        return BuiltinResult.value(StringValue.of(encoded.toString()));
    }

    private static BuiltinResult urlDecode(StringValue value) {
        byte[] input = value.bytes();
        ByteArrayOutputStream decoded = new ByteArrayOutputStream(input.length);
        for (int i = 0; i < input.length; i++) {
            int b = Byte.toUnsignedInt(input[i]);
            if (b == '%' && i + 2 < input.length) {
                int high = Character.digit((char) Byte.toUnsignedInt(input[i + 1]), 16);
                int low = Character.digit((char) Byte.toUnsignedInt(input[i + 2]), 16);
                if (high >= 0 && low >= 0) {
                    b = high * 16 + low;
                    i += 2;
                }
            }
            if (b == 0) break;
            decoded.write(b);
        }
        return BuiltinResult.value(StringValue.of(decoded.toByteArray()));
    }
}
