package world.mongoose.banteng.runtime;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.StringValue;

/**
 * One read_http() parse in progress on a connection: Toast's http_parsing_state and parser
 * callbacks (toaststunt src/tasks.cc:1458-1615) plus the rule that feeds each input line to the
 * parser and decides when the reading task resumes (tasks.cc:1693-1748). A null field is Toast's
 * TYPE_NONE.
 */
final class HttpRead implements HttpParser.Callbacks {
  private static final StringValue URI = StringValue.of("uri");
  private static final StringValue METHOD = StringValue.of("method");
  private static final StringValue HEADERS = StringValue.of("headers");
  private static final StringValue BODY = StringValue.of("body");
  private static final StringValue STATUS = StringValue.of("status");
  private static final StringValue ERROR = StringValue.of("error");
  private static final StringValue UPGRADE = StringValue.of("upgrade");

  private final HttpParser parser;
  private boolean done;
  private @Nullable StringValue uri;
  private @Nullable MapValue headers;
  private @Nullable StringValue headerField;
  private @Nullable StringValue headerValue;
  private @Nullable StringValue body;
  private @Nullable MooValue result;

  /** make_http_task: a fresh parser in request or response mode. */
  HttpRead(boolean request) {
    parser = new HttpParser(request ? HttpParser.HTTP_REQUEST : HttpParser.HTTP_RESPONSE);
  }

  /**
   * Feeds one input line (a MOO binary string) to the parser. Returns the value the reading task
   * resumes with once Toast would resume it, or empty while more input is needed.
   */
  Optional<MooValue> feed(StringValue input) {
    Optional<byte[]> raw = input.binaryBytes();
    boolean finished = false;
    if (raw.isEmpty()) {
      result = new IntegerValue(0);
      finished = true;
    } else {
      parser.execute(this, raw.orElseThrow());
      if (parser.errno() != HttpParser.HPE_OK) {
        result =
            resultMap()
                .with(
                    ERROR,
                    new ListValue(
                        List.of(
                            StringValue.of(HttpParser.errnoName(parser.errno())),
                            StringValue.of(HttpParser.errnoDescription(parser.errno())))));
        finished = true;
      } else if (parser.upgrade()) {
        result = resultMap().with(UPGRADE, new IntegerValue(1));
        finished = true;
      } else if (done) {
        finished = true;
      }
    }
    if (!finished) {
      return Optional.empty();
    }
    MooValue value = result;
    if (value == null) {
      throw new IllegalStateException("read_http completed without a result");
    }
    return Optional.of(value);
  }

  /**
   * The value the reading task gets when the connection closes: a response that ends with the
   * connection is complete then, and anything else is E_INVARG (tasks.cc run_ready_tasks).
   */
  BuiltinResult disconnected() {
    parser.execute(this, new byte[0]);
    MooValue value = result;
    return done && value != null
        ? BuiltinResult.value(value) : BuiltinResult.error(ErrorValue.E_INVARG);
  }

  /**
   * Toast inserts into state->result with mapinsert; a parse that fails before
   * on_message_begin (header overflow on leading blank lines) has no map yet, which this treats
   * as an empty map.
   */
  private MapValue resultMap() {
    return result instanceof MapValue map ? map : new MapValue(Map.of());
  }

  /** create_or_extend: appends raw bytes, binary-encoded, to a string under construction. */
  private static StringValue extend(@Nullable StringValue current, byte[] data, int offset, int length) {
    String added = StringValue.of(data, offset, offset + length).encodeBinary().text();
    return StringValue.of(current == null ? added : current.text() + added);
  }

  @Override
  public void onMessageBegin() {
    result = new MapValue(Map.of());
  }

  @Override
  public void onUrl(byte[] data, int offset, int length) {
    uri = extend(uri, data, offset, length);
  }

  /** maybe_complete_header. */
  private void maybeCompleteHeader() {
    MapValue currentHeaders = headers == null ? new MapValue(Map.of()) : headers;
    StringValue value = headerValue;
    StringValue field = headerField;
    if (value != null && field != null) {
      currentHeaders = currentHeaders.with(field, value);
      headerField = null;
      headerValue = null;
    }
    headers = currentHeaders;
  }

  @Override
  public void onHeaderField(byte[] data, int offset, int length) {
    maybeCompleteHeader();
    headerField = extend(headerField, data, offset, length);
  }

  @Override
  public void onHeaderValue(byte[] data, int offset, int length) {
    headerValue = extend(headerValue, data, offset, length);
  }

  @Override
  public void onHeadersComplete() {
    maybeCompleteHeader();
  }

  @Override
  public void onBody(byte[] data, int offset, int length) {
    body = extend(body, data, offset, length);
  }

  @Override
  public void onMessageComplete() {
    MapValue map = resultMap();
    if (parser.type() == HttpParser.HTTP_REQUEST) {
      map = map.with(METHOD, StringValue.of(parser.methodString()));
    } else {
      map = map.with(STATUS, new IntegerValue(parser.statusCode()));
    }
    StringValue currentUri = uri;
    if (currentUri != null) {
      map = map.with(URI, currentUri);
    }
    MapValue currentHeaders = headers;
    if (currentHeaders != null) {
      map = map.with(HEADERS, currentHeaders);
    }
    StringValue currentBody = body;
    if (currentBody != null) {
      map = map.with(BODY, currentBody);
    }
    result = map;
    done = true;
  }
}
