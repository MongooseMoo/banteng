package world.mongoose.banteng.builtin.family;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import world.mongoose.banteng.builtin.BuiltinCall;
import world.mongoose.banteng.builtin.BuiltinHosts;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.world.WorldTxn;

/** curl() against a local server, following Toast curl.cc bf_curl. */
final class CurlBuiltinTest {
  private HttpServer server;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/echo", exchange -> {
      String body = exchange.getRequestMethod() + " "
          + exchange.getRequestHeaders().getFirst("Content-Type") + " "
          + exchange.getRequestHeaders().getFirst("X-Test") + " "
          + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1);
      exchange.getResponseHeaders().add("X-Twice", "one");
      exchange.getResponseHeaders().add("X-Twice", "two");
      respond(exchange, 201, body);
    });
    server.createContext("/json", exchange -> respond(exchange, 200, "{\"a\":[1,2]}"));
    server.createContext("/moved", exchange -> {
      exchange.getResponseHeaders().add("Location", "/json");
      respond(exchange, 302, "moved");
    });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  @Test
  void sendsTheRequestTheOptionsDescribe() {
    assertEquals(text("GET null null "), value(curl("/echo")));
    assertEquals(text("POST application/x-www-form-urlencoded null a=1"),
        value(curl("/echo", option("body", text("a=1")))));
    assertEquals(text("PUT application/json yes [1,2]"), value(curl("/echo",
        option("method", text("put")),
        option("json", new ListValue(List.of(new IntegerValue(1), new IntegerValue(2)))),
        option("headers", new MapValue(Map.of(text("X-Test"), text("yes")))))));
  }

  @Test
  void fullReportsStatusHeadersBodyAndUrl() {
    MapValue full = (MapValue) value(curl("/echo", option("full", new IntegerValue(1))));
    assertEquals(new IntegerValue(201), full.get(text("status")).orElseThrow());
    assertEquals(text("GET null null "), full.get(text("body")).orElseThrow());
    assertEquals(text(url("/echo")), full.get(text("url")).orElseThrow());
    assertEquals(new ListValue(List.of(text("one"), text("two"))),
        ((MapValue) full.get(text("headers")).orElseThrow()).get(text("X-Twice")).orElseThrow());
  }

  @Test
  void followsRedirectsOnlyWhenAskedAndParsesJson() {
    assertEquals(text("moved"), value(curl("/moved")));
    assertEquals(
        new MapValue(Map.of(text("a"),
            new ListValue(List.of(new IntegerValue(1), new IntegerValue(2))))),
        value(curl("/moved", option("follow_redirects", new IntegerValue(1)),
            option("parse", new IntegerValue(1)))));
  }

  @Test
  void headReturnsNoBodyAndMaxSizeIsAQuotaError() {
    assertEquals(text(""), value(curl("/json", option("method", text("HEAD")))));
    assertEquals(
        new MapValue(Map.of(text("error"), ErrorValue.E_QUOTA,
            text("message"), text("Response exceeded the maximum allowed size"))),
        value(curl("/json", option("max_size", new IntegerValue(3)))));
  }

  @ParameterizedTest
  @ValueSource(strings = {"a\nb", "a\rb"})
  void refusesAHeaderValueThatWouldStartAnotherLine(String injected) {
    assertEquals(
        BuiltinResult.raised(ErrorValue.E_INVARG, text("Invalid header value"), text("X-Test")),
        curl("/echo", option("headers", new MapValue(Map.of(text("X-Test"), text(injected))))));
  }

  @Test
  void keepsOnlyTheFinalResponsesHeaders() {
    String raw = "HTTP/1.1 302 Found\r\nLocation: /x\r\n\r\nHTTP/1.1 200 OK\r\nA:  b \r\n\r\n";
    assertEquals(new MapValue(Map.of(text("A"), text("b"))),
        CurlBuiltin.responseHeaders(raw.getBytes(StandardCharsets.ISO_8859_1)));
  }

  private BuiltinResult curl(String path, Option... options) {
    MapValue given = new MapValue(Map.of());
    for (Option option : options) given = given.with(text(option.name()), option.value());
    List<MooValue> arguments =
        options.length == 0 ? List.of(text(url(path))) : List.of(text(url(path)), given);
    try (WorldTxn world = new WorldTxn(List.of(), List.of()).begin()) {
      return CurlBuiltin.call(new BuiltinCall(arguments, world, 0, new IntegerValue(0), 1, 1_000, 5,
          new ObjectValue(-1), 0, lineNumbers -> new ListValue(List.of()), false,
          (connection, queued) -> queued, BuiltinHosts.builder().build()));
    }
  }

  private String url(String path) {
    return "http://127.0.0.1:" + server.getAddress().getPort() + path;
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.ISO_8859_1);
    boolean head = exchange.getRequestMethod().equals("HEAD");
    exchange.sendResponseHeaders(status, head ? -1 : bytes.length);
    if (!head) exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  private static MooValue value(BuiltinResult result) {
    return ((BuiltinResult.Value) result).value();
  }

  private record Option(String name, MooValue value) {}

  private static Option option(String name, MooValue value) {
    return new Option(name, value);
  }

  private static StringValue text(String value) {
    return StringValue.of(value);
  }
}
