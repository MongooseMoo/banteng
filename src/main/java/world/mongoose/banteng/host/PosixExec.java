package world.mongoose.banteng.host;

import java.io.ByteArrayOutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.List;
import java.util.function.LongConsumer;
import org.jspecify.annotations.Nullable;

/**
 * Linux child processes for exec() with ToastStunt's observable behaviour (toaststunt
 * src/exec.cc): the caller's argv and envp reach the child unchanged, stdin is written to a
 * non-blocking pipe, the exit code is WEXITSTATUS of the raw wait status, and the result is taken
 * when the child exits, reading only the output already buffered at that moment.
 */
@SuppressWarnings("restricted")
public final class PosixExec {
  private PosixExec() {}

  /** One exec() outcome. */
  public sealed interface Outcome {}

  /** The child exited; {@code code} is WEXITSTATUS, output is the raw bytes read. */
  public static final class Exited implements Outcome {
    private final int code;
    private final byte[] stdout;
    private final byte[] stderr;

    Exited(int code, byte[] stdout, byte[] stderr) {
      this.code = code;
      this.stdout = stdout;
      this.stderr = stderr;
    }

    public int code() {
      return code;
    }

    public byte[] stdout() {
      return stdout.clone();
    }

    public byte[] stderr() {
      return stderr.clone();
    }
  }

  /** posix_spawn reported the child's execve failure with this strerror() text. */
  public record ExecFailed(String reason) implements Outcome {}

  /** Toast's E_EXEC cases: creating the child failed, or writing its stdin failed. */
  public record ExecError() implements Outcome {}

  private static final int O_NONBLOCK = 04000;
  private static final int O_CLOEXEC = 02000000;
  private static final int F_GETFL = 3;
  private static final int F_SETFL = 4;
  private static final short POLLIN = 0x1;
  private static final int EAGAIN = 11;
  private static final int ENOMEM = 12;
  private static final long SYS_PIDFD_OPEN = 434;
  private static final int WNOHANG = 1;
  private static final int SIGPIPE = 13;
  private static final MemorySegment SIG_IGN = MemorySegment.ofAddress(1);
  /** glibc's posix_spawn_file_actions_t is 80 bytes; this leaves room. */
  private static final long FILE_ACTIONS_BYTES = 256;

  private record Api(
      MethodHandle pipe2,
      MethodHandle close,
      MethodHandle read,
      MethodHandle write,
      MethodHandle fcntlGet,
      MethodHandle fcntlSet,
      MethodHandle poll,
      MethodHandle waitpid,
      MethodHandle pidfdOpen,
      MethodHandle actionsInit,
      MethodHandle actionsDestroy,
      MethodHandle addDup2,
      MethodHandle spawn,
      MethodHandle strerror) {}

  private static final class Library {
    private static final Api API = load();

    static {
      ignoreBrokenPipes();
    }

    /** Child programs start with SIGPIPE ignored, as Toast's do (network.cc network_initialize). */
    private static void ignoreBrokenPipes() {
      Linker linker = Linker.nativeLinker();
      MethodHandle signal = linker.downcallHandle(
          linker.defaultLookup().findOrThrow("signal"),
          FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
      try {
        MemorySegment _ = (MemorySegment) signal.invokeExact(SIGPIPE, SIG_IGN);
      } catch (Error error) {
        throw error;
      } catch (Throwable failure) {
        throw new NativeCallException("signal", failure);
      }
    }

    private static Api load() {
      Linker linker = Linker.nativeLinker();
      SymbolLookup libc = linker.defaultLookup();
      ValueLayout.OfInt i = ValueLayout.JAVA_INT;
      ValueLayout.OfLong l = ValueLayout.JAVA_LONG;
      var p = ValueLayout.ADDRESS;
      return new Api(
          linker.downcallHandle(libc.findOrThrow("pipe2"), FunctionDescriptor.of(i, p, i)),
          linker.downcallHandle(libc.findOrThrow("close"), FunctionDescriptor.of(i, i)),
          linker.downcallHandle(libc.findOrThrow("read"), FunctionDescriptor.of(l, i, p, l)),
          linker.downcallHandle(libc.findOrThrow("write"), FunctionDescriptor.of(l, i, p, l)),
          linker.downcallHandle(libc.findOrThrow("fcntl"), FunctionDescriptor.of(i, i, i)),
          linker.downcallHandle(libc.findOrThrow("fcntl"), FunctionDescriptor.of(i, i, i, i),
              Linker.Option.firstVariadicArg(2)),
          linker.downcallHandle(libc.findOrThrow("poll"), FunctionDescriptor.of(i, p, l, i)),
          linker.downcallHandle(libc.findOrThrow("waitpid"), FunctionDescriptor.of(i, i, p, i)),
          linker.downcallHandle(libc.findOrThrow("syscall"), FunctionDescriptor.of(l, l, i, i),
              Linker.Option.firstVariadicArg(1)),
          linker.downcallHandle(libc.findOrThrow("posix_spawn_file_actions_init"),
              FunctionDescriptor.of(i, p)),
          linker.downcallHandle(libc.findOrThrow("posix_spawn_file_actions_destroy"),
              FunctionDescriptor.of(i, p)),
          linker.downcallHandle(libc.findOrThrow("posix_spawn_file_actions_adddup2"),
              FunctionDescriptor.of(i, p, i, i)),
          linker.downcallHandle(libc.findOrThrow("posix_spawn"),
              FunctionDescriptor.of(i, p, p, p, p, p, p)),
          linker.downcallHandle(libc.findOrThrow("strerror"), FunctionDescriptor.of(p, i)));
    }
  }

  /**
   * Runs {@code path} with exactly {@code argv} and {@code envp} (Latin-1 bytes, as MOO strings
   * are) and waits for it to exit. {@code started} receives the child's pid. A null {@code input}
   * leaves stdin empty, as Toast does when exec() has no second argument.
   */
  public static Outcome run(
      byte[] path, List<byte[]> argv, List<byte[]> envp, byte @Nullable [] input, LongConsumer started) {
    Api api = Library.API;
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment stdinPipe = arena.allocate(ValueLayout.JAVA_INT, 2);
      MemorySegment stdoutPipe = arena.allocate(ValueLayout.JAVA_INT, 2);
      MemorySegment stderrPipe = arena.allocate(ValueLayout.JAVA_INT, 2);
      if ((int) api.pipe2().invokeExact(stdinPipe, O_CLOEXEC) < 0) {
        return new ExecError();
      }
      if ((int) api.pipe2().invokeExact(stdoutPipe, O_CLOEXEC) < 0) {
        closeBoth(api, stdinPipe);
        return new ExecError();
      }
      if ((int) api.pipe2().invokeExact(stderrPipe, O_CLOEXEC) < 0) {
        closeBoth(api, stdinPipe);
        closeBoth(api, stdoutPipe);
        return new ExecError();
      }
      int inRead = stdinPipe.getAtIndex(ValueLayout.JAVA_INT, 0);
      int inWrite = stdinPipe.getAtIndex(ValueLayout.JAVA_INT, 1);
      int outRead = stdoutPipe.getAtIndex(ValueLayout.JAVA_INT, 0);
      int outWrite = stdoutPipe.getAtIndex(ValueLayout.JAVA_INT, 1);
      int errRead = stderrPipe.getAtIndex(ValueLayout.JAVA_INT, 0);
      int errWrite = stderrPipe.getAtIndex(ValueLayout.JAVA_INT, 1);

      MemorySegment actions = arena.allocate(FILE_ACTIONS_BYTES, 16);
      int status = (int) api.actionsInit().invokeExact(actions);
      if (status != 0) {
        closeAll(api, inRead, inWrite, outRead, outWrite, errRead, errWrite);
        return new ExecError();
      }
      MemorySegment pid = arena.allocate(ValueLayout.JAVA_INT);
      int spawned;
      try {
        // The child's dup2 targets drop O_CLOEXEC; every pipe original closes at execve.
        int _ = (int) api.addDup2().invokeExact(actions, inRead, 0);
        int _ = (int) api.addDup2().invokeExact(actions, outWrite, 1);
        int _ = (int) api.addDup2().invokeExact(actions, errWrite, 2);
        spawned = (int) api.spawn().invokeExact(
            pid, cString(arena, path), actions, MemorySegment.NULL,
            cStringArray(arena, argv), cStringArray(arena, envp));
      } finally {
        int _ = (int) api.actionsDestroy().invokeExact(actions);
      }
      closeAll(api, inRead, outWrite, errWrite);
      if (spawned != 0) {
        closeAll(api, inWrite, outRead, errRead);
        if (spawned == EAGAIN || spawned == ENOMEM) {
          return new ExecError();
        }
        MemorySegment text = (MemorySegment) api.strerror().invokeExact(spawned);
        return new ExecFailed(text.reinterpret(Long.MAX_VALUE).getString(0));
      }
      int child = pid.get(ValueLayout.JAVA_INT, 0);
      started.accept(child);

      setNonBlocking(api, inWrite);
      setNonBlocking(api, outRead);
      setNonBlocking(api, errRead);

      if (input != null) {
        MemorySegment bytes = arena.allocate(Math.max(1, input.length));
        MemorySegment.copy(input, 0, bytes, ValueLayout.JAVA_BYTE, 0, input.length);
        long offset = 0;
        while (offset < input.length) {
          long count = (long) api.write().invokeExact(inWrite, bytes.asSlice(offset), (long) input.length - offset);
          if (count < 0) {
            closeAll(api, inWrite, outRead, errRead);
            reapLater(child);
            return new ExecError();
          }
          offset += count;
        }
      }
      closeAll(api, inWrite);

      int pidfd = (int) (long) api.pidfdOpen().invokeExact(SYS_PIDFD_OPEN, child, 0);
      ByteArrayOutputStream stdout = new ByteArrayOutputStream();
      ByteArrayOutputStream stderr = new ByteArrayOutputStream();
      MemorySegment buffer = arena.allocate(1000);
      MemorySegment waitStatus = arena.allocate(ValueLayout.JAVA_INT);
      MemorySegment fds = arena.allocate(8L * 3, 4);
      int outFd = outRead;
      int errFd = errRead;
      while (true) {
        fds.set(ValueLayout.JAVA_INT, 0, outFd);
        fds.set(ValueLayout.JAVA_SHORT, 4, POLLIN);
        fds.set(ValueLayout.JAVA_SHORT, 6, (short) 0);
        fds.set(ValueLayout.JAVA_INT, 8, errFd);
        fds.set(ValueLayout.JAVA_SHORT, 12, POLLIN);
        fds.set(ValueLayout.JAVA_SHORT, 14, (short) 0);
        fds.set(ValueLayout.JAVA_INT, 16, pidfd);
        fds.set(ValueLayout.JAVA_SHORT, 20, POLLIN);
        fds.set(ValueLayout.JAVA_SHORT, 22, (short) 0);
        // Without a pidfd (kernels before 5.3) the exit is checked every 50 ms.
        int ready = (int) api.poll().invokeExact(fds, 3L, pidfd < 0 ? 50 : -1);
        if (ready < 0) {
          continue;
        }
        if (fds.get(ValueLayout.JAVA_SHORT, 6) != 0 && !drain(api, outFd, buffer, stdout)) {
          outFd = -1;
        }
        if (fds.get(ValueLayout.JAVA_SHORT, 14) != 0 && !drain(api, errFd, buffer, stderr)) {
          errFd = -1;
        }
        if (pidfd >= 0 && fds.get(ValueLayout.JAVA_SHORT, 22) == 0) {
          continue;
        }
        int reaped = (int) api.waitpid().invokeExact(child, waitStatus, WNOHANG);
        if (reaped == child) {
          break;
        }
      }
      // deal_with_child_exit: whatever is already buffered, then the result.
      if (outFd >= 0) {
        drain(api, outFd, buffer, stdout);
      }
      if (errFd >= 0) {
        drain(api, errFd, buffer, stderr);
      }
      closeAll(api, outRead, errRead);
      if (pidfd >= 0) {
        closeAll(api, pidfd);
      }
      int raw = waitStatus.get(ValueLayout.JAVA_INT, 0);
      return new Exited((raw >> 8) & 0xff, stdout.toByteArray(), stderr.toByteArray());
    } catch (Error error) {
      throw error;
    } catch (Throwable failure) {
      throw new NativeCallException("exec", failure);
    }
  }

  /** Reads until the pipe is empty; returns false at end of file. */
  private static boolean drain(Api api, int fd, MemorySegment buffer, ByteArrayOutputStream sink)
      throws Throwable {
    while (true) {
      long count = (long) api.read().invokeExact(fd, buffer, buffer.byteSize());
      if (count > 0) {
        sink.write(buffer.asSlice(0, count).toArray(ValueLayout.JAVA_BYTE), 0, (int) count);
      } else {
        return count != 0;
      }
    }
  }

  /** Toast's SIGCHLD handler reaps a child whose exec() already failed. */
  private static void reapLater(int child) {
    Thread.ofPlatform().daemon().name("moo-exec-reap-" + child).start(() -> {
      try (Arena arena = Arena.ofConfined()) {
        int _ = (int) Library.API.waitpid().invokeExact(child, arena.allocate(ValueLayout.JAVA_INT), 0);
      } catch (Throwable failure) {
        // Nothing waits on this child; a failed reap leaves only a zombie entry.
      }
    });
  }

  private static void setNonBlocking(Api api, int fd) throws Throwable {
    int flags = (int) api.fcntlGet().invokeExact(fd, F_GETFL);
    if (flags >= 0) {
      int _ = (int) api.fcntlSet().invokeExact(fd, F_SETFL, flags | O_NONBLOCK);
    }
  }

  private static void closeBoth(Api api, MemorySegment pipe) throws Throwable {
    closeAll(api, pipe.getAtIndex(ValueLayout.JAVA_INT, 0), pipe.getAtIndex(ValueLayout.JAVA_INT, 1));
  }

  private static void closeAll(Api api, int... fds) throws Throwable {
    for (int fd : fds) {
      int _ = (int) api.close().invokeExact(fd);
    }
  }

  private static MemorySegment cString(Arena arena, byte[] bytes) {
    MemorySegment segment = arena.allocate(bytes.length + 1L);
    MemorySegment.copy(bytes, 0, segment, ValueLayout.JAVA_BYTE, 0, bytes.length);
    segment.set(ValueLayout.JAVA_BYTE, bytes.length, (byte) 0);
    return segment;
  }

  private static MemorySegment cStringArray(Arena arena, List<byte[]> strings) {
    MemorySegment array = arena.allocate(ValueLayout.ADDRESS, strings.size() + 1L);
    for (int index = 0; index < strings.size(); index++) {
      array.setAtIndex(ValueLayout.ADDRESS, index, cString(arena, strings.get(index)));
    }
    array.setAtIndex(ValueLayout.ADDRESS, strings.size(), MemorySegment.NULL);
    return array;
  }
}
