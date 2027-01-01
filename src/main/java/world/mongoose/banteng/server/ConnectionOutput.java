package world.mongoose.banteng.server;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import world.mongoose.banteng.value.MooValue.StringValue;

/**
 * One connection's queue of output lines, written by its own thread so that no task ever waits for
 * a client to read.
 *
 * <p>This is Toast's nhandle output queue (network.cc enqueue_output, push_output): once the queue
 * holds more than {@code max_queued_output} bytes the oldest lines are dropped, and the client is
 * told how many before it gets the next line.
 */
final class ConnectionOutput {
  private static final byte[] END_OF_LINE = {'\r', '\n'};
  private static final int WRITE_BYTES = 16 * 1_024;

  /**
   * How long a full queue may wait for a socket that is still taking bytes. Toast finds out from a
   * non-blocking write; a blocking socket shows it by making no progress.
   */
  private static final long PROGRESS_NANOS = TimeUnit.MILLISECONDS.toNanos(20);

  private final OutputStream stream;
  private final LongSupplier capacity;

  @GuardedBy("this")
  private final ArrayDeque<byte[]> lines = new ArrayDeque<>();

  @GuardedBy("this")
  private long queuedBytes;

  @GuardedBy("this")
  private int droppedLines;

  @GuardedBy("this")
  private long writes;

  /** The socket made no progress for a whole wait; do not wait for it again until it does. */
  @GuardedBy("this")
  private boolean stalled;

  @GuardedBy("this")
  private boolean writing;

  @GuardedBy("this")
  private boolean failed;

  ConnectionOutput(OutputStream stream, LongSupplier capacity) {
    this.stream = Objects.requireNonNull(stream, "stream");
    this.capacity = Objects.requireNonNull(capacity, "capacity");
  }

  /** Queues whole lines. */
  void writeLines(List<String> added) {
    for (String line : added) {
      enqueue(line, true);
    }
  }

  /** Queues one line, or the bytes alone when {@code endOfLine} is false. */
  synchronized void enqueue(String line, boolean endOfLine) {
    if (failed) {
      return;
    }
    byte[] text = line.getBytes(StringValue.charset());
    byte[] block = text;
    if (endOfLine) {
      block = java.util.Arrays.copyOf(text, text.length + END_OF_LINE.length);
      System.arraycopy(END_OF_LINE, 0, block, text.length, END_OF_LINE.length);
    }
    if (queuedBytes != 0 && queuedBytes + block.length > capacity.getAsLong()) {
      awaitRoom(block.length);
      while (queuedBytes + block.length > capacity.getAsLong() && !lines.isEmpty()) {
        queuedBytes -= lines.removeFirst().length;
        droppedLines++;
      }
    }
    lines.addLast(block);
    queuedBytes += block.length;
    if (!writing) {
      writing = true;
      Thread.ofVirtual().name("moo-output").start(this::drain);
    }
  }

  /** Bytes accepted for this client and not yet handed to its socket. */
  synchronized long queuedBytes() {
    return queuedBytes;
  }

  /** Waits until everything is written, or the client stops taking bytes. */
  synchronized void finish() {
    while (writing && !failed && !stalled) {
      awaitProgress();
    }
  }

  @GuardedBy("this")
  private void awaitRoom(int length) {
    while (!stalled && !failed && queuedBytes != 0
        && queuedBytes + length > capacity.getAsLong()) {
      awaitProgress();
    }
  }

  @GuardedBy("this")
  private void awaitProgress() {
    long seen = writes;
    long deadline = System.nanoTime() + PROGRESS_NANOS;
    boolean interrupted = false;
    while (writes == seen && writing && !failed) {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) {
        stalled = true;
        break;
      }
      try {
        TimeUnit.NANOSECONDS.timedWait(this, remaining);
      } catch (InterruptedException interrupt) {
        interrupted = true;
        stalled = true;
        break;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private void drain() {
    byte[] buffer = new byte[WRITE_BYTES];
    while (true) {
      byte[] source;
      int length;
      int counted;
      synchronized (this) {
        if (lines.isEmpty() && droppedLines == 0) {
          writing = false;
          notifyAll();
          return;
        }
        if (droppedLines > 0) {
          source = overflowNotice(droppedLines);
          length = source.length;
          counted = 0;
          droppedLines = 0;
        } else {
          byte[] first = lines.removeFirst();
          length = first.length;
          source = first;
          if (length < WRITE_BYTES) {
            System.arraycopy(first, 0, buffer, 0, length);
            source = buffer;
            while (!lines.isEmpty() && length + lines.getFirst().length <= WRITE_BYTES) {
              byte[] next = lines.removeFirst();
              System.arraycopy(next, 0, buffer, length, next.length);
              length += next.length;
            }
          }
          counted = length;
        }
      }
      if (!writeBlock(source, length, counted)) {
        return;
      }
    }
  }

  /** Writes in pieces, so that a slow client and a stuck one look different to a waiter. */
  private boolean writeBlock(byte[] source, int length, int counted) {
    int written = 0;
    while (written < length) {
      int piece = Math.min(WRITE_BYTES, length - written);
      try {
        stream.write(source, written, piece);
      } catch (IOException gone) {
        // The connection reader sees the same closed socket and owns its cleanup.
        synchronized (this) {
          failed = true;
          writing = false;
          lines.clear();
          queuedBytes = 0;
          notifyAll();
        }
        return false;
      }
      written += piece;
      synchronized (this) {
        if (counted > 0) {
          queuedBytes -= piece;
        }
        writes++;
        stalled = false;
        notifyAll();
      }
    }
    return true;
  }

  private static byte[] overflowNotice(int lines) {
    return ("\r\n>> Network buffer overflow: " + lines + (lines == 1 ? " line" : " lines")
        + " of output to you " + (lines == 1 ? "has" : "have") + " been lost <<\r\n")
        .getBytes(StandardCharsets.ISO_8859_1);
  }
}
