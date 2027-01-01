package world.mongoose.banteng.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.StringValue;

/** read_http() parsing against Toast's http_parser and tasks.cc feed rule. */
final class HttpReadTest {
  private static Optional<MooValue> feedAll(boolean request, String... lines) {
    HttpRead http = new HttpRead(request);
    for (String line : lines) {
      Optional<MooValue> result = http.feed(StringValue.of(line));
      if (result.isPresent()) {
        return result;
      }
    }
    return Optional.empty();
  }

  private static MapValue map(MooValue value) {
    return (MapValue) value;
  }

  private static MooValue field(MooValue result, String key) {
    return map(result).get(StringValue.of(key)).orElseThrow();
  }

  private static String errorName(MooValue result) {
    return ((StringValue) ((ListValue) field(result, "error")).elements().getFirst()).text();
  }

  @Test
  void aResponseWithoutALengthEndsWithTheConnection() {
    HttpRead http = new HttpRead(false);
    assertEquals(Optional.empty(), http.feed(StringValue.of("HTTP/1.0 200 OK~0D~0A~0D~0Abody")));
    BuiltinResult.Value ended = (BuiltinResult.Value) http.disconnected();
    assertEquals(StringValue.of("body"), field(ended.value(), "body"));
    assertEquals(new IntegerValue(200), field(ended.value(), "status"));
  }

  @Test
  void aConnectionClosedInsideTheHeadersIsAnError() {
    HttpRead http = new HttpRead(false);
    assertEquals(Optional.empty(), http.feed(StringValue.of("HTTP/1.0 200 OK~0D~0A")));
    assertEquals(BuiltinResult.error(ErrorValue.E_INVARG), http.disconnected());
  }

  @Test
  void invalidBinaryInputReturnsZero() {
    assertEquals(Optional.of(new IntegerValue(0)), feedAll(true, "~ZZ~!!"));
  }

  @Test
  void reportsToastErrorNamesAndDescriptions() {
    MooValue result = feedAll(true, "foobar~0D~0A").orElseThrow();
    assertEquals(
        new ListValue(List.of(StringValue.of("INVALID_METHOD"), StringValue.of("invalid HTTP method"))),
        field(result, "error"));
    assertEquals("INVALID_PATH", errorName(feedAll(true, "GET /~FFbad HTTP/1.1~0D~0A").orElseThrow()));
    assertEquals(
        "INVALID_HEADER_TOKEN",
        errorName(feedAll(true, "GET /bad HTTP/1.1~0D~0A", "foo~00bar~0D~0A").orElseThrow()));
    assertEquals("INVALID_CONSTANT", errorName(feedAll(false, "foobar~0D~0A").orElseThrow()));
    assertEquals("INVALID_STATUS", errorName(feedAll(false, "HTTP/1.1 2~00~00 Yow~0D~0A").orElseThrow()));
    assertEquals(
        "INVALID_HEADER_TOKEN",
        errorName(feedAll(false, "HTTP/1.1 404 Not Found~0D~0A", "foo~FFbar~0D~0A").orElseThrow()));
  }

  @Test
  void parsesARequestDeliveredOneByteAtATime() {
    String[] pieces = {
      "G", "E", "T", " ", "/", "t", "e", "s", "t", " ", "H", "T", "T", "P", "/", "1", ".", "1",
      "~0D~0A", "h", "e", "a", "d", "e", "r", ":", " ", "t", "e", "s", "t", "~0D~0A", "~0D~0A"
    };
    MooValue result = feedAll(true, pieces).orElseThrow();
    assertEquals(StringValue.of("GET"), field(result, "method"));
    assertEquals(StringValue.of("/test"), field(result, "uri"));
    assertEquals(new MapValue(Map.of(StringValue.of("header"), StringValue.of("test"))), field(result, "headers"));
    assertTrue(map(result).get(StringValue.of("body")).isEmpty());
  }

  @Test
  void waitsUntilTheMessageCompletes() {
    HttpRead http = new HttpRead(true);
    assertEquals(Optional.empty(), http.feed(StringValue.of("GET / HTTP/1.1~0D~0A")));
    assertEquals(Optional.empty(), http.feed(StringValue.of("Host: x~0D~0A")));
    MooValue result = http.feed(StringValue.of("~0D~0A")).orElseThrow();
    assertEquals(new MapValue(Map.of(StringValue.of("Host"), StringValue.of("x"))), field(result, "headers"));
  }

  @Test
  void honorsContentLengthOnHttp10() {
    MooValue result =
        feedAll(true,
            "GET /x HTTP/1.0~0D~0A", "conTENT-Length: 5~0D~0A", "~0D~0A", "HELLO").orElseThrow();
    assertEquals(StringValue.of("HELLO"), field(result, "body"));
  }

  @Test
  void decodesChunkedBodies() {
    MooValue result =
        feedAll(false,
            "HTTP/1.1 200 OK~0D~0A",
            "Content-Type: text/plain~0D~0A",
            "Transfer-Encoding: chunked~0D~0A",
            "~0D~0A",
            "25  ~0D~0A",
            "This is the data in the first chunk~0D~0A",
            "~0D~0A",
            "1C~0D~0A",
            "and this is the second one~0D~0A",
            "~0D~0A",
            "0  ~0D~0A",
            "~0D~0A").orElseThrow();
    assertEquals(new IntegerValue(200), field(result, "status"));
    assertEquals(
        StringValue.of("This is the data in the first chunk~0D~0Aand this is the second one~0D~0A"),
        field(result, "body"));
  }

  @Test
  void unfoldsContinuationLines() {
    MooValue result =
        feedAll(true,
            "GET / HTTP/1.1~0D~0A",
            "Line1:   abc~0D~0A",
            "~09def~0D~0A",
            " ghi~0D~0A",
            "~09~09jkl~0D~0A",
            "  mno ~0D~0A",
            "~09 ~09qrs~0D~0A",
            "Line2: ~09 line2~09~0D~0A",
            "~0D~0A").orElseThrow();
    MooValue headers = field(result, "headers");
    assertEquals(StringValue.of("abcdefghijklmno qrs"), field(headers, "Line1"));
    assertEquals(StringValue.of("line2~09"), field(headers, "Line2"));
  }

  @Test
  void responseWithoutReasonPhrase() {
    MooValue result = feedAll(false, "HTTP/1.1 301~0D~0A~0D~0A").orElseThrow();
    assertEquals(new IntegerValue(301), field(result, "status"));
    assertEquals(new MapValue(Map.of()), field(result, "headers"));
  }

  @Test
  void upgradeRequestsResumeWithUpgradeFlag() {
    MooValue result =
        feedAll(true, "GET /ws HTTP/1.1~0D~0AUpgrade: websocket~0D~0A~0D~0A").orElseThrow();
    assertEquals(new IntegerValue(1), field(result, "upgrade"));
    assertEquals(StringValue.of("GET"), field(result, "method"));
  }

  @Test
  void rawLineEndingsFromABinarySocketParse() {
    MooValue result = feedAll(true, "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n").orElseThrow();
    assertEquals(StringValue.of("/"), field(result, "uri"));
  }
}
