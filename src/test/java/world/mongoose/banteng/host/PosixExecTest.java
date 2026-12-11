package world.mongoose.banteng.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.jspecify.annotations.Nullable;

/** Linux exec children behave as ToastStunt's fork/execve/waitpid path (exec.cc). */
@EnabledOnOs(OS.LINUX)
final class PosixExecTest {
  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.ISO_8859_1);
  }

  private static List<byte[]> strings(String... values) {
    return Arrays.stream(values).map(PosixExecTest::bytes).toList();
  }

  private static PosixExec.Outcome run(String path, List<byte[]> argv, List<byte[]> envp, byte @Nullable [] input) {
    return PosixExec.run(bytes(path), argv, envp, input, pid -> {});
  }

  private static String text(byte[] value) {
    return new String(value, StandardCharsets.ISO_8859_1);
  }

  @Test
  void passesTheCallersArgvZero() {
    PosixExec.Exited exited = assertInstanceOf(PosixExec.Exited.class,
        run("/bin/cat", strings("test_io", "/proc/self/cmdline"), strings("PATH=/bin:/usr/bin"), null));
    assertEquals("test_io\0/proc/self/cmdline\0", text(exited.stdout()));
  }

  @Test
  void reportsWexitstatusIncludingZeroForSignalledChildren() {
    PosixExec.Exited exited = assertInstanceOf(PosixExec.Exited.class,
        run("/bin/sh", strings("sh", "-c", "exit 7"), strings(), null));
    assertEquals(7, exited.code());
    PosixExec.Exited killed = assertInstanceOf(PosixExec.Exited.class,
        run("/bin/sh", strings("sh", "-c", "kill -9 $$"), strings(), null));
    assertEquals(0, killed.code());
  }

  @Test
  void passesEnvironmentEntriesUnchanged() {
    PosixExec.Exited exited = assertInstanceOf(PosixExec.Exited.class,
        run("/bin/cat", strings("cat", "/proc/self/environ"),
            strings("PATH=/bin:/usr/bin", "NO_EQUALS_SIGN", "A=1"), null));
    // The kernel's copy of the child's environment, independent of how env(1) prints entries.
    assertEquals("PATH=/bin:/usr/bin\0NO_EQUALS_SIGN\0A=1\0", text(exited.stdout()));
  }

  @Test
  void completesWhenTheChildExitsEvenIfADescendantHoldsTheOutput() {
    long start = System.nanoTime();
    PosixExec.Exited exited = assertInstanceOf(PosixExec.Exited.class,
        run("/bin/sh", strings("sh", "-c", "/bin/sleep 5 & printf done"), strings(), null));
    assertEquals("done", text(exited.stdout()));
    assertTrue(System.nanoTime() - start < 4_000_000_000L, "waited for the background sleep");
  }

  @Test
  void writesStdinAndCollectsBothStreams() {
    PosixExec.Exited exited = assertInstanceOf(PosixExec.Exited.class,
        run("/bin/sh", strings("sh", "-c", "read -r line; printf '%s' \"$line\"; printf '%s' \"$line\" >&2"),
            strings(), bytes("Hello, world!")));
    assertEquals("Hello, world!", text(exited.stdout()));
    assertEquals("Hello, world!", text(exited.stderr()));
  }

  @Test
  void reportsExecveFailuresWithStrerrorText() {
    assertEquals(new PosixExec.ExecFailed("No such file or directory"),
        run("/nonexistent/banteng-exec-test", strings("x"), strings(), null));
  }

  @Test
  void stdinLargerThanThePipeIsAnExecError() {
    byte[] input = new byte[1 << 20];
    Arrays.fill(input, (byte) 'x');
    assertInstanceOf(PosixExec.ExecError.class,
        run("/bin/sh", strings("sh", "-c", "/bin/sleep 1"), strings(), input));
  }
}
