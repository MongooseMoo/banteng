package world.mongoose.banteng.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

final class ConnectionOutputTest {
  @Test
  void aClientThatStopsReadingLosesItsOldestLinesAndIsToldHowMany() throws Exception {
    BlockedClient client = new BlockedClient();
    ConnectionOutput output = new ConnectionOutput(client, () -> 30);
    output.enqueue("first", true);
    client.awaitWrite();

    output.writeLines(List.of("line-1", "line-2", "line-3", "line-4", "line-5"));
    assertEquals(23, output.queuedBytes());

    client.read();
    // finish() does not wait for a client that has stalled until it takes bytes again.
    assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
      while (output.queuedBytes() != 0) {
        Thread.sleep(1);
      }
    });
    assertEquals(
        List.of("first", "",
            ">> Network buffer overflow: 3 lines of output to you have been lost <<",
            "line-4", "line-5", ""),
        List.of(client.text().split("\r\n", -1)));
  }

  @Test
  void writingToABlockedClientWaitsForItOnlyOnce() throws Exception {
    BlockedClient client = new BlockedClient();
    ConnectionOutput output = new ConnectionOutput(client, () -> 30);
    output.enqueue("first", true);
    client.awaitWrite();

    // Waiting 20 ms for each of these would take 200 seconds.
    assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
      for (int line = 0; line < 10_000; line++) {
        output.enqueue("line", true);
      }
      output.finish();
    });
    client.read();
  }

  @Test
  void aReadingClientGetsEveryLineEvenPastTheLimit() {
    ByteArrayOutputStream client = new ByteArrayOutputStream();
    ConnectionOutput output = new ConnectionOutput(client, () -> 30);
    StringBuilder expected = new StringBuilder();
    for (int line = 0; line < 500; line++) {
      output.enqueue("line " + line, true);
      expected.append("line ").append(line).append("\r\n");
    }
    output.enqueue("no end", false);
    output.finish();
    assertEquals(expected + "no end", client.toString(StandardCharsets.ISO_8859_1));
  }

  @Test
  void aLostConnectionDropsWhatWasQueued() {
    ConnectionOutput output = new ConnectionOutput(new OutputStream() {
      @Override
      public void write(int value) throws IOException {
        throw new IOException("closed");
      }
    }, () -> 30);
    output.enqueue("gone", true);
    output.finish();
    output.enqueue("later", true);
    assertEquals(0, output.queuedBytes());
  }

  /** Takes no bytes until {@link #read()}. */
  private static final class BlockedClient extends OutputStream {
    private final ByteArrayOutputStream received = new ByteArrayOutputStream();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch reading = new CountDownLatch(1);

    @Override
    public void write(int value) throws IOException {
      write(new byte[] {(byte) value}, 0, 1);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
      entered.countDown();
      try {
        reading.await();
      } catch (InterruptedException interrupt) {
        Thread.currentThread().interrupt();
        throw new IOException(interrupt);
      }
      received.write(bytes, offset, length);
    }

    void awaitWrite() throws InterruptedException {
      assertTrue(entered.await(5, TimeUnit.SECONDS));
    }

    void read() {
      reading.countDown();
    }

    String text() {
      return received.toString(StandardCharsets.ISO_8859_1);
    }
  }
}
