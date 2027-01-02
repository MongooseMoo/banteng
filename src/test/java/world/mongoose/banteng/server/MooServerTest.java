package world.mongoose.banteng.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import world.mongoose.banteng.persistence.LambdaMooV17Codec;
import world.mongoose.banteng.persistence.LambdaMooV4Reader;
import world.mongoose.banteng.builtin.ConnectionRegistryAccess;
import world.mongoose.banteng.runtime.MooRuntime;
import world.mongoose.banteng.runtime.SchedulerTestHarness;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.world.WorldTxn;

final class MooServerTest {
  private static final Path TEST_DATABASE =
      Path.of("..", "moo-conformance-tests", "src", "moo_conformance", "_db", "Test.db");
  private static final String CONNECTION_PREFIX = "-=!-^-!=-";
  private static final String CONNECTION_SUFFIX = "-=!-v-!=-";

  @Test
  void runtimeRegistryIsSeparateFromServerSocketConnections() throws Exception {
    assertEquals(
        ConnectionRegistryAccess.class,
        MooRuntime.class.getDeclaredField("publishedConnectionRegistry").getType());
    assertEquals(Map.class, MooServer.class.getDeclaredField("connections").getType());
  }

  @Test
  void listeningOnAnyPortIsKnownByTheNumberAskedFor(@TempDir Path temporaryDirectory) throws Exception {
    try (MooServer server = anyServer(temporaryDirectory)) {
      assertEquals(0, server.listen(0, 0, false, false, Optional.empty()));
      assertTrue(server.unlisten(0, false));
      assertFalse(server.unlisten(0, false));
    }
  }

  @Test
  void hostsThatCannotBeLookedUpSayWhy(@TempDir Path temporaryDirectory) throws Exception {
    try (MooServer server = anyServer(temporaryDirectory)) {
      assertEquals("Name or service not known", assertThrows(UnknownHostException.class,
          () -> server.listen(0, 0, false, false, Optional.of(""))).getMessage());
      for (boolean ipv6 : List.of(false, true)) {
        String host = ipv6 ? "127.0.0.1" : "::1";
        assertEquals("Address family for hostname not supported",
            assertThrows(UnknownHostException.class,
                () -> server.openNetworkConnection(host, 80, ipv6, 0, 1, (id, handler, info) -> {}))
                .getMessage());
      }
      assertEquals("Name or service not known", assertThrows(UnknownHostException.class,
          () -> server.openNetworkConnection("", 80, false, 0, 1, (id, handler, info) -> {}))
          .getMessage());
    }
  }

  private static MooServer anyServer(Path temporaryDirectory) throws Exception {
    return SchedulerTestHarness.server(
        new LambdaMooV4Reader(new LambdaMooV17Codec()).read(TEST_DATABASE).world(),
        Optional.empty(), temporaryDirectory.resolve("Test.db.new"), List.of(), List.of());
  }

  @Test
  void servesTheFirstManagedRowOverRealSockets(@TempDir Path temporaryDirectory) throws Exception {
    Path checkpoint = temporaryDirectory.resolve("Test.db.new");
    MooServer first =
        SchedulerTestHarness.server(new LambdaMooV4Reader(new LambdaMooV17Codec()).read(TEST_DATABASE).world(), Optional.of(TEST_DATABASE), checkpoint, List.of(), List.of());
    Thread firstServing = Thread.startVirtualThread(first::serve);
    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), first.port());
        BufferedReader input =
            new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StringValue.charset()));
        BufferedWriter output =
            new BufferedWriter(
                new OutputStreamWriter(socket.getOutputStream(), StringValue.charset()))) {
      socket.setSoTimeout((int) Duration.ofSeconds(5).toMillis());
      writeLine(output, "connect Wizard");
      assertEquals("*** Connected ***", input.readLine());
      writeLine(output, "; return 6 * 7;");
      assertEquals(
          List.of(CONNECTION_PREFIX, "{1, 42}", CONNECTION_SUFFIX), readLines(input, 3));
      writeLine(output, "; return db_disk_size();");
      assertEquals(
          List.of(
              CONNECTION_PREFIX,
              "{1, " + Files.size(TEST_DATABASE) + "}",
              CONNECTION_SUFFIX),
          readLines(input, 3));
      writeLine(
          output,
          "; info = connection_info(player); return {info[\"source_ip\"], info[\"source_port\"], info[\"destination_ip\"], info[\"destination_port\"], info[\"protocol\"], info[\"outbound\"], info[\"TLS\"][\"active\"]};");
      assertEquals(
          List.of(
              CONNECTION_PREFIX,
              "{1, {\"127.0.0.1\", "
                  + first.port()
                  + ", \"127.0.0.1\", "
                  + socket.getLocalPort()
                  + ", \"IPv4\", 0, 0}}",
              CONNECTION_SUFFIX),
          readLines(input, 3));
      writeLine(output, "; return dump_database();");
      assertEquals(
          List.of(CONNECTION_PREFIX, "{1, 0}", CONNECTION_SUFFIX), readLines(input, 3));
      // The reply to dump_database() comes before the file is written, as from Toast.
      assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
        while (!Files.exists(checkpoint)) {
          Thread.sleep(10);
        }
      });
      writeLine(output, "; return db_disk_size();");
      List<String> size = readLines(input, 3);
      assertEquals(
          List.of(
              CONNECTION_PREFIX, "{1, " + Files.size(checkpoint) + "}", CONNECTION_SUFFIX),
          size);
    } finally {
      first.close();
      firstServing.join(Duration.ofSeconds(5));
      assertFalse(firstServing.isAlive());
    }

    WorldTxn restored = new LambdaMooV17Codec().read(checkpoint).world();
    MooServer restarted =
        SchedulerTestHarness.server(restored, Optional.empty(), temporaryDirectory.resolve("Test.db.next"), List.of(), List.of());
    Thread restartedServing = Thread.startVirtualThread(restarted::serve);
    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), restarted.port());
        BufferedReader input =
            new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StringValue.charset()));
        BufferedWriter output =
            new BufferedWriter(
                new OutputStreamWriter(socket.getOutputStream(), StringValue.charset()))) {
      socket.setSoTimeout((int) Duration.ofSeconds(5).toMillis());
      writeLine(output, "connect Wizard");
      assertEquals("*** Connected ***", input.readLine());
      writeLine(output, "; return 40 + 2;");
      assertEquals(
          List.of(CONNECTION_PREFIX, "{1, 42}", CONNECTION_SUFFIX), readLines(input, 3));
    } finally {
      restarted.close();
      restartedServing.join(Duration.ofSeconds(5));
      assertFalse(restartedServing.isAlive());
    }
  }

  @Test
  void filtersUtf8InputBeforeEvaluatingStringsWithoutChangingConstructedBytes(
      @TempDir Path temporaryDirectory) throws Exception {
    MooServer server =
        SchedulerTestHarness.server(new LambdaMooV4Reader(new LambdaMooV17Codec()).read(TEST_DATABASE).world(), Optional.empty(), temporaryDirectory.resolve("Test.db.new"), List.of(), List.of());
    Thread serving = Thread.startVirtualThread(server::serve);
    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port());
        BufferedReader input =
            new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StringValue.charset()));
        BufferedWriter output =
            new BufferedWriter(
                new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
      socket.setSoTimeout((int) Duration.ofSeconds(5).toMillis());
      writeLine(output, "connect Wizard");
      assertEquals("*** Connected ***", input.readLine());

      // The conformance producer sends UTF-8 literal bytes through a normal socket.
      // Pinned Toast filters them before parsing; chr-built bytes remain real MOO strings.
      writeLine(output, """
          ; return {"A" == "a", length("À"), length("à"), "À" == "à", \
          (chr(195)+chr(128)) == (chr(195)+chr(160)), length(chr(195)+chr(128))};\
          """);
      assertEquals(
          List.of(CONNECTION_PREFIX, "{1, {1, 0, 0, 1, 0, 2}}", CONNECTION_SUFFIX),
          readLines(input, 3));
    } finally {
      server.close();
      serving.join(Duration.ofSeconds(5));
      assertFalse(serving.isAlive());
    }
  }

  @Test
  void noFlushNotifyQueuesExactBytesUntilTheNextFlushingWrite(@TempDir Path temporaryDirectory)
      throws Exception {
    MooServer server =
        SchedulerTestHarness.server(new LambdaMooV4Reader(new LambdaMooV17Codec()).read(TEST_DATABASE).world(), Optional.empty(), temporaryDirectory.resolve("Test.db.new"), List.of(), List.of());
    Thread serving = Thread.startVirtualThread(server::serve);
    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port());
        BufferedReader input =
            new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StringValue.charset()));
        BufferedWriter output =
            new BufferedWriter(
                new OutputStreamWriter(socket.getOutputStream(), StringValue.charset()))) {
      socket.setSoTimeout((int) Duration.ofSeconds(5).toMillis());
      writeLine(output, "connect Wizard");
      assertEquals("*** Connected ***", input.readLine());

      writeLine(
          output,
          "; before = buffered_output_length(player); notify(player, \"queued\", 1, 1); after = buffered_output_length(player); return {before, after};");
      assertEquals(
          List.of("queued" + CONNECTION_PREFIX, "{1, {0, 6}}", CONNECTION_SUFFIX),
          readLines(input, 3));

      writeLine(output, "; return buffered_output_length(player);");
      assertEquals(
          List.of(CONNECTION_PREFIX, "{1, 0}", CONNECTION_SUFFIX), readLines(input, 3));
    } finally {
      server.close();
      serving.join(Duration.ofSeconds(5));
      assertFalse(serving.isAlive());
    }
  }

  @Test
  void erasesTakesOutTelnetCommandsAndDropsAnUnfinishedLine(@TempDir Path temporaryDirectory)
      throws Exception {
    MooServer server =
        SchedulerTestHarness.server(new LambdaMooV4Reader(new LambdaMooV17Codec()).read(TEST_DATABASE).world(), Optional.empty(), temporaryDirectory.resolve("Test.db.new"), List.of(), List.of());
    Thread serving = Thread.startVirtualThread(server::serve);
    try {
      try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port());
          BufferedReader input =
              new BufferedReader(
                  new InputStreamReader(socket.getInputStream(), StringValue.charset()));
          BufferedWriter output =
              new BufferedWriter(
                  new OutputStreamWriter(socket.getOutputStream(), StringValue.charset()))) {
        socket.setSoTimeout((int) Duration.ofSeconds(5).toMillis());
        writeLine(output, "connect Wizard");
        assertEquals("*** Connected ***", input.readLine());

        // Backspace and delete each erase one character.
        writeLine(output, "; return 19\b\u007f42;");
        assertEquals(
            List.of(CONNECTION_PREFIX, "{1, 42}", CONNECTION_SUFFIX), readLines(input, 3));

        // IAC WILL 1, then IAC SB 24 1 IAC SE, inside a line.
        writeLine(output, "; return 4\u00ff\u00fb\u00012\u00ff\u00fa\u0018\u0001\u00ff\u00f0;");
        assertEquals(
            List.of(CONNECTION_PREFIX, "{1, 42}", CONNECTION_SUFFIX), readLines(input, 3));

        output.write("; add_property(#0, \"unfinished_line\", 1, {player, \"r\"});");
        output.flush();
        socket.shutdownOutput();
        assertEquals(null, input.readLine());
      }
      try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port());
          BufferedReader input =
              new BufferedReader(
                  new InputStreamReader(socket.getInputStream(), StringValue.charset()));
          BufferedWriter output =
              new BufferedWriter(
                  new OutputStreamWriter(socket.getOutputStream(), StringValue.charset()))) {
        socket.setSoTimeout((int) Duration.ofSeconds(5).toMillis());
        writeLine(output, "connect Wizard");
        assertEquals("*** Connected ***", input.readLine());
        writeLine(output, "; return \"unfinished_line\" in properties(#0);");
        assertEquals(
            List.of(CONNECTION_PREFIX, "{1, 0}", CONNECTION_SUFFIX), readLines(input, 3));
      }
    } finally {
      server.close();
      serving.join(Duration.ofSeconds(5));
      assertFalse(serving.isAlive());
    }
  }

  private static void writeLine(BufferedWriter output, String line) throws Exception {
    output.write(line);
    output.write("\r\n");
    output.flush();
  }

  private static List<String> readLines(BufferedReader input, int count) throws Exception {
    List<String> lines = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      lines.add(input.readLine());
    }
    return List.copyOf(lines);
  }
}
