package world.mongoose.banteng.server;

import world.mongoose.banteng.world.DurableTask;
import world.mongoose.banteng.world.ActiveConnection;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import world.mongoose.banteng.builtin.family.ConnectionBuiltins;
import world.mongoose.banteng.logging.ServerLog;
import world.mongoose.banteng.runtime.MooRuntime;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import org.jspecify.annotations.Nullable;

/** The concrete blocking socket server for the first managed vertical slice. */
public final class MooServer implements AutoCloseable, ConnectionBuiltins.ListenerControl {
  private static final int MAX_LINE_BYTES = ConnectionBuiltins.MAX_LINE_BYTES;
  /** getaddrinfo() keeps the low 16 bits of a port. */
  private static final int MAX_PORT = 0xFFFF;
  private final java.util.function.Supplier<MooRuntime> runtime;
  private final ServerLog serverLog;
  private final InetAddress listenAddress;
  private final ServerSocket primaryListener;
  private final Listener primary;
  private final int primaryPort;
  private final Map<Integer, Listener> listeners = new ConcurrentHashMap<>();
  private final Map<Long, Socket> connections = new ConcurrentHashMap<>();
  private final Map<Long, ConnectionOutput> outputs = new ConcurrentHashMap<>();
  private final Map<Long, Boolean> binaryConnections = new ConcurrentHashMap<>();
  private final AtomicBoolean serving = new AtomicBoolean();
  private final AtomicBoolean closed = new AtomicBoolean();
  private final CountDownLatch closedLatch = new CountDownLatch(1);
  private final AtomicLong nextConnectionId = new AtomicLong(-2);
  /** The listeners opened after the primary one; guarded by this. */
  private long listenersOpened;
  private final AtomicReference<Optional<Socket>> pendingConnect =
      new AtomicReference<>(Optional.empty());

  /** Binds the transport around the application's deferred runtime reference. */
  public MooServer(
      String address, int port, java.util.function.Supplier<MooRuntime> runtime, ServerLog serverLog)
      throws IOException {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
    this.serverLog = Objects.requireNonNull(serverLog, "serverLog");
    listenAddress = InetAddress.getByName(address);
    primaryListener = new ServerSocket();
    try {
      primaryListener.bind(new InetSocketAddress(listenAddress, port));
    } catch (IOException | RuntimeException failure) {
      try {
        primaryListener.close();
      } catch (IOException closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
    primaryPort = primaryListener.getLocalPort();
    primary =
        new Listener(
            0,
            primaryListener,
            0,
            primaryPort,
            listenAddress.getAddress().length == 16,
            true,
            listenAddress.getHostAddress());
    listeners.put(primaryPort, primary);
  }

  /** Returns the bound port, including the assigned ephemeral port in tests. */
  public int port() {
    return primaryPort;
  }

  /** Accepts connections until the server is closed. */
  public void serve() {
    serve(() -> {});
  }

  /** Starts the runtime, enables process signal dispatch, then accepts connections. */
  public void serve(Runnable ready) {
    if (!serving.compareAndSet(false, true)) {
      throw new IllegalStateException("server is already serving");
    }
    try {
      runtime.get().startServer();
      ready.run();
      acceptConnections(primary);
    } finally {
      serving.set(false);
    }
  }

  private void acceptConnections(Listener listener) {
    while (!closed.get()
        && Objects.equals(listeners.get(listener.socket.getLocalPort()), listener)) {
      Socket socket;
      try {
        socket = listener.socket.accept();
      } catch (SocketException error) {
        if (closed.get() || listener.socket.isClosed()) {
          return;
        }
        throw new UncheckedIOException(error);
      } catch (IOException error) {
        throw new UncheckedIOException(error);
      }

      long connectionId = nextConnectionId.getAndDecrement();
      connections.put(connectionId, socket);
      if (closed.get()) {
        closeSocket(socket);
        connections.remove(connectionId, socket);
        return;
      }
      Thread.startVirtualThread(() -> handleConnection(socket, connectionId, listener));
    }
  }

  private void handleConnection(Socket socket, long connectionId, Listener listener) {
    boolean opened = false;
    try (socket;
        InputStream input = socket.getInputStream()) {
      ConnectionOutput connectionOutput = newOutput(socket);
      outputs.put(connectionId, connectionOutput);
      List<String> initialOutput =
          runtime.get().acceptConnection(
              connectionId, listener.handler, listener.printMessages, connectionInfo(socket, false));
      opened = true;
      connectionOutput.writeLines(initialOutput);
      ByteArrayOutputStream line = new ByteArrayOutputStream();
      boolean afterCarriageReturn = false;
      TelnetState telnet = TelnetState.NORMAL;
      ByteArrayOutputStream command = new ByteArrayOutputStream();
      byte[] inputBuffer = new byte[1024];
      while (true) {
        int inputCount = input.read(inputBuffer);
        if (line.size() >= MAX_LINE_BYTES) {
          logInputLimit(socket, "closed for exceeding MAX_LINE_BYTES!", line.size());
          return;
        }
        if (inputCount == -1) break;
        if (binaryConnections.containsKey(connectionId)) {
          connectionOutput.writeLines(
              runtime.get().receiveLine(
                  connectionId,
                  // Toast network.cc:547-548 queues binary input as raw_bytes_to_binary().
                  StringValue.of(inputBuffer, 0, inputCount).encodeBinary().text()));
          continue;
        }
        // Toast network.cc process_telnet_byte. The commands of one read are one out-of-band line.
        StringBuilder outOfBand = new StringBuilder();
        for (int inputIndex = 0; inputIndex < inputCount; inputIndex++) {
          int inputByte = Byte.toUnsignedInt(inputBuffer[inputIndex]);
          if (command.size() >= MAX_LINE_BYTES) {
            logInputLimit(socket, "exceeded MAX_LINE_BYTES in telnet command!", command.size());
            return;
          }
          if (telnet != TelnetState.NORMAL) {
            command.write(inputByte);
            telnet = telnet.after(inputByte);
            if (telnet == TelnetState.COMPLETE) {
              outOfBand.append(StringValue.of(command.toByteArray()).encodeBinary().text());
              telnet = TelnetState.NORMAL;
            }
          } else if (inputByte == TelnetState.IAC) {
            telnet = TelnetState.COMMAND;
            command.reset();
            command.write(inputByte);
          } else {
            if ((inputByte >= ' ' && inputByte < 0x7F) || inputByte == '\t') {
              line.write(inputByte);
            } else if ((inputByte == '\b' || inputByte == 0x7F) && line.size() > 0) {
              byte[] kept = line.toByteArray();
              line.reset();
              line.write(kept, 0, kept.length - 1);
            } else if (inputByte == '\r' || (inputByte == '\n' && !afterCarriageReturn)) {
              connectionOutput.writeLines(
                  runtime.get().receiveLine(connectionId, line.toString(StringValue.charset())));
              line.reset();
            }
            afterCarriageReturn = inputByte == '\r';
          }
        }
        if (!outOfBand.isEmpty()) {
          runtime.get().receiveOutOfBand(connectionId, outOfBand.toString());
        }
      }
    } catch (IOException error) {
      if (!closed.get() && !socket.isClosed()) {
        throw new UncheckedIOException(error);
      }
    } finally {
      if (opened) {
        runtime.get().closeConnection(connectionId);
      }
      outputs.remove(connectionId);
      binaryConnections.remove(connectionId);
      connections.remove(connectionId, socket);
    }
  }

  /** Where a connection's input is within a telnet command. */
  private enum TelnetState {
    NORMAL, COMMAND, OPTION, SUBNEGOTIATION, SUBNEGOTIATION_IAC, COMPLETE;

    private static final int IAC = 0xFF;
    private static final int SUBNEGOTIATION_END = 0xF0;
    private static final int SUBNEGOTIATION_BEGIN = 0xFA;
    private static final int WILL = 0xFB;
    private static final int DONT = 0xFE;

    private TelnetState after(int input) {
      return switch (this) {
        case COMMAND -> input == IAC ? NORMAL
            : input == SUBNEGOTIATION_BEGIN ? SUBNEGOTIATION
            : input >= WILL && input <= DONT ? OPTION : COMPLETE;
        case OPTION -> COMPLETE;
        case SUBNEGOTIATION -> input == IAC ? SUBNEGOTIATION_IAC : SUBNEGOTIATION;
        case SUBNEGOTIATION_IAC -> input == SUBNEGOTIATION_END ? COMPLETE : SUBNEGOTIATION;
        case NORMAL, COMPLETE -> throw new IllegalStateException("not in a telnet command");
      };
    }
  }

  private ConnectionOutput newOutput(Socket socket) throws IOException {
    socket.setTcpNoDelay(true);
    return new ConnectionOutput(
        socket.getOutputStream(), () -> runtime.get().builtins().maxQueuedOutput());
  }

  private void logInputLimit(Socket socket, String message, int bytes) {
    serverLog.error("Connection `%s` %s (%d /%d)".formatted(
        socket.getRemoteSocketAddress(), message, bytes, MAX_LINE_BYTES));
  }

  private static MapValue connectionInfo(Socket socket, boolean outbound) {
    Map<MooValue, MooValue> connectionInfo = new LinkedHashMap<>();
    String sourceAddress = socket.getLocalAddress().getHostAddress();
    String destinationAddress = socket.getInetAddress().getHostAddress();
    connectionInfo.put(StringValue.of("source_address"), StringValue.of(sourceAddress));
    connectionInfo.put(StringValue.of("source_ip"), StringValue.of(sourceAddress));
    connectionInfo.put(StringValue.of("source_port"), new IntegerValue(socket.getLocalPort()));
    connectionInfo.put(StringValue.of("destination_address"), StringValue.of(destinationAddress));
    connectionInfo.put(StringValue.of("destination_ip"), StringValue.of(destinationAddress));
    connectionInfo.put(StringValue.of("destination_port"), new IntegerValue(socket.getPort()));
    connectionInfo.put(
        StringValue.of("protocol"),
        StringValue.of(socket.getInetAddress().getAddress().length == 16 ? "IPv6" : "IPv4"));
    connectionInfo.put(StringValue.of("outbound"), new IntegerValue(outbound ? 1 : 0));
    connectionInfo.put(
        StringValue.of("TLS"), new MapValue(Map.of(StringValue.of("active"), new IntegerValue(0))));
    return new MapValue(connectionInfo);
  }

  /**
   * Binds and starts a dynamic listener owned by one MOO object. Returns the description it was
   * asked for, by which unlisten() finds it (Toast server.cc bf_listen returns l->desc).
   */
  @Override
  public synchronized int listen(
      long handler,
      int description,
      boolean ipv6,
      boolean printMessages,
      Optional<String> interfaceAddress)
      throws IOException {
    if (closed.get()) {
      throw new IllegalArgumentException("server is closed");
    }
    if (listeners.containsKey(description)
        || listeners.values().stream()
            .anyMatch(listener -> listener.description == description && listener.ipv6 == ipv6)) {
      throw new IllegalArgumentException("listener already exists for description " + description);
    }
    ServerSocket socket = new ServerSocket();
    try {
      InetAddress bindAddress =
          interfaceAddress.isPresent()
              ? lookUp(interfaceAddress.orElseThrow(), ipv6)
              : ipv6 ? InetAddress.getAllByName("::1")[0] : listenAddress;
      socket.bind(new InetSocketAddress(bindAddress, description & MAX_PORT));
      int descriptor = socket.getLocalPort();
      Listener listener =
          new Listener(
              ++listenersOpened,
              socket,
              handler,
              description,
              ipv6,
              printMessages,
              bindAddress.getHostAddress());
      if (listeners.putIfAbsent(descriptor, listener) != null) {
        throw new IllegalArgumentException("listener already exists on port " + descriptor);
      }
      Thread.startVirtualThread(() -> acceptConnections(listener));
      return description;
    } catch (IOException | RuntimeException error) {
      try {
        socket.close();
      } catch (IOException closeError) {
        error.addSuppressed(closeError);
      }
      throw error;
    }
  }

  /** Lists the active listeners, newest first (Toast server.cc new_slistener). */
  @Override
  public synchronized List<ConnectionBuiltins.ListenerDescription> listeners() {
    List<ConnectionBuiltins.ListenerDescription> result = new ArrayList<>();
    for (Listener listener : listeners.values().stream()
        .sorted(Comparator.comparingLong(Listener::order).reversed()).toList()) {
      result.add(
          new ConnectionBuiltins.ListenerDescription(
              listener.handler,
              listener.description,
              listener.socket.getLocalPort(),
              listener.ipv6,
              listener.printMessages,
              listener.interfaceAddress));
    }
    return List.copyOf(result);
  }

  /** Closes one dynamic listener without closing its accepted connections. */
  @Override
  public synchronized boolean unlisten(int description, boolean ipv6) {
    Map.Entry<Integer, Listener> selected =
        listeners.entrySet().stream()
            .filter(entry -> !Objects.equals(entry.getValue(), primary))
            .filter(entry -> entry.getValue().description == description)
            .filter(entry -> entry.getValue().ipv6 == ipv6)
            .findFirst()
            .orElse(null);
    if (selected == null) {
      return false;
    }
    Listener listener = selected.getValue();
    try {
      listener.socket.close();
      listeners.remove(selected.getKey(), listener);
      return true;
    } catch (IOException error) {
      return false;
    }
  }

  /** The first address of a host in one family; a failure's message is what getaddrinfo() says. */
  private static InetAddress lookUp(String host, boolean ipv6) throws UnknownHostException {
    String unknown = "Name or service not known";
    if (host.isEmpty()) {
      // InetAddress takes an empty name for the loopback address.
      throw new UnknownHostException(unknown);
    }
    InetAddress[] candidates;
    try {
      candidates = InetAddress.getAllByName(host);
    } catch (UnknownHostException failure) {
      String message = Objects.requireNonNullElse(failure.getMessage(), "");
      UnknownHostException described = new UnknownHostException(
          message.startsWith(host + ": ") ? message.substring(host.length() + 2) : unknown);
      described.initCause(failure);
      throw described;
    }
    for (InetAddress candidate : candidates) {
      if ((candidate.getAddress().length == 16) == ipv6) {
        return candidate;
      }
    }
    boolean isAddress = candidates[0].equals(literal(host));
    throw new UnknownHostException(
        isAddress ? "Address family for hostname not supported" : unknown);
  }

  private static @Nullable InetAddress literal(String host) {
    try {
      return InetAddress.ofLiteral(host);
    } catch (IllegalArgumentException aName) {
      return null;
    }
  }

  /** Opens an outbound socket and registers its negative MOO connection object atomically. */
  @Override
  public long openNetworkConnection(
      String host, int port, boolean ipv6, long listenerHandler, int timeoutMillis,
      world.mongoose.banteng.builtin.BuiltinHosts.OutboundConnectionRegistrar registration)
      throws IOException {
    if (closed.get()) {
      throw new IllegalArgumentException("invalid outbound connection");
    }
    if (port < 0) {
      // getaddrinfo() takes a negative number for a service's name.
      throw new UnknownHostException("Servname not supported for ai_socktype");
    }
    InetAddress remote = lookUp(host, ipv6);
    Socket socket = new Socket();
    long connectionId = nextConnectionId.getAndDecrement();
    try {
      connectWithAlarm(socket, new InetSocketAddress(remote, port & MAX_PORT), timeoutMillis);
      ConnectionOutput output = newOutput(socket);
      connections.put(connectionId, socket);
      outputs.put(connectionId, output);
      registration.register(
          connectionId, listenerHandler, connectionInfo(socket, true));
      return connectionId;
    } catch (IOException | RuntimeException failure) {
      outputs.remove(connectionId);
      connections.remove(connectionId, socket);
      closeSocket(socket);
      throw failure;
    }
  }

  private void connectWithAlarm(Socket socket, InetSocketAddress remote, int timeoutMillis)
      throws IOException {
    Optional<Socket> pending = Optional.of(socket);
    // Network builtins run one at a time on the scheduler's irrevocable path.
    pendingConnect.set(pending);
    try {
      if (closed.get()) throw new SocketException("Server is closed");
      socket.connect(remote, timeoutMillis);
    } catch (IOException failure) {
      if (!pendingConnect.compareAndSet(pending, Optional.empty())) {
        throw new SocketTimeoutException("Connection timed out");
      }
      throw failure;
    } catch (RuntimeException failure) {
      pendingConnect.compareAndSet(pending, Optional.empty());
      throw failure;
    }
    if (!pendingConnect.compareAndSet(pending, Optional.empty())) {
      throw new SocketTimeoutException("Connection timed out");
    }
  }

  private boolean closePendingConnect() {
    Optional<Socket> pending = pendingConnect.getAndSet(Optional.empty());
    pending.ifPresent(MooServer::closeSocket);
    return pending.isPresent();
  }

  /** Writes ordered lines to one accepted socket without closing it. */
  @Override
  public void writeConnection(long connectionId, List<String> lines) {
    ConnectionOutput output = outputs.get(connectionId);
    if (output != null) {
      output.writeLines(lines);
    }
  }

  /**
   * Queues one notify call's text. {@code noFlush} only decides whether notify() itself may drop
   * queued lines (network.cc enqueue_output's flush_ok), which the builtin has already checked.
   */
  @Override
  public void notifyConnection(
      long connectionId, String line, boolean noFlush, boolean noNewline) {
    ConnectionOutput output = outputs.get(connectionId);
    if (output != null) {
      output.enqueue(line, !noNewline);
    }
  }

  /** Writes the final boot message and closes one accepted socket. */
  @Override
  public void bootConnection(long connectionId, List<String> lines) {
    Socket socket = connections.get(connectionId);
    ConnectionOutput output = outputs.get(connectionId);
    if (socket == null) {
      return;
    }
    if (output != null) {
      output.writeLines(lines);
      output.finish();
    }
    closeSocket(socket);
  }

  /** Selects delimiter-free binary reads for one accepted socket. */
  @Override
  public void setConnectionBinary(long connectionId, boolean binary) {
    if (binary) {
      binaryConnections.put(connectionId, Boolean.TRUE);
    } else {
      binaryConnections.remove(connectionId);
    }
  }

  /** Applies the portable TCP keep-alive switch for one accepted socket. */
  @Override
  public void setConnectionKeepAlive(long connectionId, ConnectionBuiltins.KeepAliveOptions options) {
    Socket socket = connections.get(connectionId);
    if (socket == null) {
      return;
    }
    try {
      socket.setKeepAlive(options.enabled());
    } catch (SocketException ignored) {
      // The connection reader owns physical cleanup after a failed socket update.
    }
  }

  /** Returns the bytes this client has not taken yet. */
  @Override
  public long bufferedOutputLength(long connectionId) {
    ConnectionOutput output = outputs.get(connectionId);
    return output == null ? 0L : output.queuedBytes();
  }

  /** Closes the production server after a committed shutdown checkpoint. */
  @Override
  public void shutdown() {
    closeTransport()
        .ifPresent(
            failure -> {
              throw new UncheckedIOException("server shutdown failed", failure);
            });
  }

  /** Dispatches an external POSIX signal through the runtime's server-task machinery. */
  public void handleSignal(int signal) {
    if (signal == 2 || signal == 15) {
      gracefulShutdown();
    } else if (signal != 14 || !closePendingConnect()) {
      runtime.get().handleSignal(signal);
    }
  }

  /** Requests a final checkpoint, then waits for listener and executor termination. */
  public void gracefulShutdown() {
    boolean requested = false;
    if (!closed.get()) {
      runtime.get().requestGracefulShutdown();
      requested = true;
    }
    try {
      if (!closedLatch.await(30, TimeUnit.SECONDS)) {
        throw new IllegalStateException("graceful shutdown did not close the server");
      }
      if (requested) {
        runtime.get().close();
      }
      if (!runtime.get().awaitTermination(30, TimeUnit.SECONDS)) {
        throw new IllegalStateException("graceful shutdown did not terminate VM workers");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("graceful shutdown interrupted", interrupted);
    }
  }

  /** Aborts the process after the runtime has durably published its panic database. */
  @Override
  public void panic() {
    try {
      int dumpableResult =
          (int)
              NativeAbort.PRCTL.invokeExact(
                  NativeAbort.PR_SET_DUMPABLE, 0L, 0L, 0L, 0L);
      if (dumpableResult != 0) {
        Runtime.getRuntime().halt(134);
      }
      MemorySegment previous =
          (MemorySegment) NativeAbort.SIGNAL.invokeExact(NativeAbort.SIGABRT, MemorySegment.NULL);
      if (previous.equals(MemorySegment.ofAddress(-1))) {
        Runtime.getRuntime().halt(134);
      }
      int result = (int) NativeAbort.RAISE.invokeExact(NativeAbort.SIGABRT);
      Runtime.getRuntime().halt(result == 0 ? 134 : 135);
    } catch (Throwable failure) {
      Runtime.getRuntime().halt(134);
    }
  }

  private static final class NativeAbort {
    private static final int SIGABRT = 6;
    private static final int PR_SET_DUMPABLE = 4;

    @SuppressWarnings("restricted")
    private static final MethodHandle PRCTL =
        Linker.nativeLinker()
            .downcallHandle(
                Linker.nativeLinker().defaultLookup().findOrThrow("prctl"),
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_LONG,
                    ValueLayout.JAVA_LONG,
                    ValueLayout.JAVA_LONG,
                    ValueLayout.JAVA_LONG));

    @SuppressWarnings("restricted")
    private static final MethodHandle SIGNAL =
        Linker.nativeLinker()
            .downcallHandle(
                Linker.nativeLinker().defaultLookup().findOrThrow("signal"),
                FunctionDescriptor.of(
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS));

    @SuppressWarnings("restricted")
    private static final MethodHandle RAISE =
        Linker.nativeLinker()
            .downcallHandle(
                Linker.nativeLinker().defaultLookup().findOrThrow("raise"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

    private NativeAbort() {}
  }

  /** Closes the listener and every accepted socket. */
  @Override
  public synchronized void close() throws IOException {
    Optional<IOException> failure = closeTransport();
    runtime.get().close();
    if (failure.isPresent()) {
      throw failure.orElseThrow();
    }
  }

  private synchronized Optional<IOException> closeTransport() {
    if (!closed.compareAndSet(false, true)) {
      return Optional.empty();
    }
    closePendingConnect();

    IOException failure = null;
    for (Listener listener : listeners.values()) {
      try {
        listener.socket.close();
      } catch (IOException error) {
        if (failure == null) {
          failure = error;
        } else {
          failure.addSuppressed(error);
        }
      }
    }
    listeners.clear();
    outputs.values().forEach(ConnectionOutput::finish);
    for (Socket connection : connections.values()) {
      try {
        connection.close();
      } catch (IOException error) {
        if (failure == null) {
          failure = error;
        } else {
          failure.addSuppressed(error);
        }
      }
    }
    closedLatch.countDown();
    return Optional.ofNullable(failure);
  }

  private static void closeSocket(Socket socket) {
    try {
      socket.close();
    } catch (IOException ignored) {
      // The server is already closing; there is no remaining socket state to preserve.
    }
  }

  private record Listener(
      long order,
      ServerSocket socket,
      long handler,
      int description,
      boolean ipv6,
      boolean printMessages,
      String interfaceAddress) {
    private Listener {
      Objects.requireNonNull(socket, "socket");
      Objects.requireNonNull(interfaceAddress, "interfaceAddress");
    }
  }
}
