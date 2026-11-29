package world.mongoose.banteng.app;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.Optional;
import java.util.function.IntConsumer;

/** Dispatches POSIX signals or Windows JVM shutdown through the server lifecycle. */
final class ProcessSignals implements AutoCloseable {
  private record NativeBridge(MethodHandle next, MethodHandle stop) {}

  private final Optional<NativeBridge> bridge;
  private Optional<Thread> dispatcher = Optional.empty();

  @SuppressWarnings("restricted")
  ProcessSignals() throws IOException {
    if (System.getProperty("os.name").startsWith("Windows")) {
      bridge = Optional.empty();
      return;
    }
    Path library = Files.createTempFile("banteng-signals-", ".so");
    SymbolLookup symbols;
    try {
      try (InputStream resource = Objects.requireNonNull(
          ProcessSignals.class.getResourceAsStream("/libbanteng-signals.so"),
          "native signal bridge is missing from the distribution")) {
        Files.copy(resource, library, StandardCopyOption.REPLACE_EXISTING);
      }
      // Native handlers can still be in flight after restoration. Keep code mapped
      // until process exit; deleting the pathname does not unmap the loaded library.
      symbols = SymbolLookup.libraryLookup(library, Arena.global());
    } finally {
      Files.deleteIfExists(library);
    }
    Linker linker = Linker.nativeLinker();
    FunctionDescriptor signature = FunctionDescriptor.of(ValueLayout.JAVA_INT);
    MethodHandle install = linker.downcallHandle(symbols.findOrThrow("banteng_signals_install"), signature);
    bridge = Optional.of(new NativeBridge(
        linker.downcallHandle(symbols.findOrThrow("banteng_signals_next"), signature),
        linker.downcallHandle(symbols.findOrThrow("banteng_signals_stop"), signature)));
    int result = invoke(install);
    if (result != 0) throw new IOException("cannot install process signals: errno " + -result);
  }

  void dispatch(IntConsumer action) {
    if (bridge.isEmpty()) {
      Thread hook = Thread.ofPlatform().name("banteng-shutdown").unstarted(() -> action.accept(15));
      Runtime.getRuntime().addShutdownHook(hook);
      dispatcher = Optional.of(hook);
      return;
    }
    MethodHandle next = bridge.orElseThrow().next();
    dispatcher = Optional.of(Thread.ofPlatform().daemon().name("banteng-signals").start(() -> {
      while (true) {
        int signal = invoke(next);
        if (signal == 0) return;
        if (signal < 0) throw new IllegalStateException("signal pipe read failed: errno " + -signal);
        action.accept(signal);
      }
    }));
  }

  private static int invoke(MethodHandle operation) {
    try {
      return (int) operation.invokeExact();
    } catch (Throwable failure) {
      throw new IllegalStateException("native signal operation failed", failure);
    }
  }

  void awaitShutdown() throws InterruptedException {
    if (bridge.isEmpty() && dispatcher.isPresent()) {
      dispatcher.orElseThrow().join();
    }
  }

  @Override
  public void close() {
    if (bridge.isEmpty()) {
      dispatcher.ifPresent(hook -> {
        try {
          Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException shuttingDown) {
          // The JVM already owns the hook and waits for its graceful shutdown.
        }
      });
      return;
    }
    int result = invoke(bridge.orElseThrow().stop());
    if (result != 0) throw new IllegalStateException("cannot restore process signals: errno " + -result);
    try {
      if (dispatcher.isPresent()) dispatcher.orElseThrow().join();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("signal dispatcher shutdown interrupted", interrupted);
    }
  }
}
