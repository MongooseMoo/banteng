package world.mongoose.banteng.builtin.family;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import world.mongoose.banteng.builtin.BuiltinCall;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.host.NativeCurl;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.BooleanValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.MapValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.world.WorldTxn;

/**
 * curl(url [, options map]) and the legacy curl(url [, include_headers [, timeout]]), following
 * ToastStunt curl.cc bf_curl. Everything that reads the world happens before the transfer starts.
 */
final class CurlBuiltin {
  /** options.h CURL_MAX_RESPONSE_BYTES and curl.cc CURL_RESPONSE_BYTES_CEILING. */
  private static final long DEFAULT_RESPONSE_BYTES = 10 * 1024 * 1024;
  private static final long RESPONSE_BYTES_CEILING = 256 * 1024 * 1024;
  /** options.h CURL_MAX_REDIRECTS and CURL_MAX_REDIRECTS_LIMIT. */
  private static final long DEFAULT_REDIRECTS = 5;
  private static final long REDIRECTS_LIMIT = 20;
  /** The size of curl_request.method, including its terminator. */
  private static final int METHOD_CAPACITY = 9;
  private static final Set<String> METHODS =
      Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
  private static final Set<String> BODILESS_METHODS = Set.of("GET", "HEAD", "OPTIONS");
  private static final IntegerValue ZERO = new IntegerValue(0);

  private final long maximumTimeout;
  private final int jsonMaximumDepth;
  private final List<byte[]> headers = new ArrayList<>();
  private @Nullable String method;
  private byte @Nullable [] body;
  private boolean bodyGiven;
  private boolean jsonGiven;
  private boolean contentTypeGiven;
  private String userAgent = "Banteng/0.1.0";
  private long timeout;
  private long maximumBytes;
  private long maximumRedirects = -1;
  private boolean includeHeaders;
  private boolean parse;
  private boolean full;

  private CurlBuiltin(WorldTxn world) {
    maximumTimeout = Math.max(1, HostBuiltins.serverIntegerOption(world, "curl_max_timeout", 300));
    timeout = Math.clamp(
        HostBuiltins.serverIntegerOption(world, "curl_timeout", 60), 1, maximumTimeout);
    long configuredBytes =
        HostBuiltins.serverIntegerOption(world, "curl_max_response_bytes", DEFAULT_RESPONSE_BYTES);
    maximumBytes = configuredBytes < 1
        ? DEFAULT_RESPONSE_BYTES : Math.min(configuredBytes, RESPONSE_BYTES_CEILING);
    jsonMaximumDepth = JsonBuiltins.maxParseDepth(world);
  }

  static BuiltinResult call(BuiltinCall call) {
    List<MooValue> arguments = call.arguments();
    CurlBuiltin request = new CurlBuiltin(call.world());
    try {
      if (arguments.size() > 1 && arguments.get(1) instanceof MapValue options) {
        request.readOptions(options, arguments.size() > 2);
      } else {
        request.readLegacyArguments(arguments);
      }
    } catch (InvalidOption invalid) {
      return BuiltinResult.raised(
          ErrorValue.E_INVARG, StringValue.of(invalid.message), invalid.value);
    }
    String url = ((StringValue) arguments.getFirst()).text();
    return call.threadMode()
        ? BuiltinResult.hostWork(() -> request.transfer(url))
        : request.transfer(url);
  }

  private void readLegacyArguments(List<MooValue> arguments) throws InvalidOption {
    includeHeaders = arguments.size() > 1 && arguments.get(1).isTruthy();
    if (arguments.size() > 2) {
      timeout = ((IntegerValue) arguments.get(2)).value();
      if (timeout < 1 || timeout > maximumTimeout) {
        throw new InvalidOption(
            "Timeout must be between 1 and $server_options.curl_max_timeout seconds",
            new IntegerValue(timeout));
      }
    }
  }

  private void readOptions(MapValue options, boolean timeoutArgument) throws InvalidOption {
    if (timeoutArgument) {
      throw new InvalidOption("The timeout argument cannot be combined with an options map; "
          + "use the \"timeout\" option");
    }
    for (Map.Entry<MooValue, MooValue> option : options.entries().entrySet()) {
      readOption(option.getKey(), option.getValue());
    }
    if (bodyGiven && jsonGiven) {
      throw new InvalidOption("\"body\" and \"json\" cannot both be given");
    }
    if (body != null) {
      if (method == null) {
        method = "POST";
      } else if (BODILESS_METHODS.contains(method)) {
        throw new InvalidOption(
            "This request method does not accept a body", StringValue.of(method));
      }
    }
    if (jsonGiven && !contentTypeGiven) {
      addHeader("Content-Type", "application/json");
    }
    if (includeHeaders && (full || parse)) {
      throw new InvalidOption(
          "\"include_headers\" cannot be combined with \"full\" or \"parse\"");
    }
  }

  /** curl.cc parse_one_option. */
  private void readOption(MooValue key, MooValue value) throws InvalidOption {
    if (!(key instanceof StringValue name)) {
      throw new InvalidOption("Option names must be strings");
    }
    switch (name.text().toLowerCase(Locale.ROOT)) {
      case "method" -> readMethod(value);
      case "body" -> {
        if (!(value instanceof StringValue text)) {
          throw new InvalidOption("\"body\" must be a (binary) string");
        }
        body = text.binaryBytes().orElseThrow(
            () -> new InvalidOption("\"body\" is an invalid binary string"));
        bodyGiven = true;
      }
      case "json" -> {
        try {
          body = JsonCodec.generate(value, JsonCodec.Mode.COMMON_SUBSET, false).bytes();
        } catch (IllegalArgumentException unrepresentable) {
          throw new InvalidOption("\"json\" value cannot be represented as JSON");
        }
        jsonGiven = true;
      }
      case "headers" -> readHeaders(value);
      case "timeout" -> {
        if (!(value instanceof IntegerValue seconds)) {
          throw new InvalidOption("\"timeout\" must be an integer");
        }
        if (seconds.value() < 1 || seconds.value() > maximumTimeout) {
          throw new InvalidOption(
              "\"timeout\" must be between 1 and $server_options.curl_max_timeout seconds",
              seconds);
        }
        timeout = seconds.value();
      }
      case "max_size" -> {
        if (!(value instanceof IntegerValue size) || size.value() < 1) {
          throw new InvalidOption("\"max_size\" must be a positive integer");
        }
        maximumBytes = Math.min(maximumBytes, size.value());
      }
      case "follow_redirects" -> {
        long count = switch (value) {
          case IntegerValue integer -> integer.value();
          case BooleanValue bool -> bool.value() ? 1 : 0;
          default -> throw new InvalidOption(
              "\"follow_redirects\" must be an integer or boolean");
        };
        if (count < 0 || count > REDIRECTS_LIMIT) {
          throw new InvalidOption(
              "\"follow_redirects\" is out of range", new IntegerValue(count));
        }
        maximumRedirects = count == 0 ? -1 : count == 1 ? DEFAULT_REDIRECTS : count;
      }
      case "parse" -> parse = value.isTruthy();
      case "full" -> full = value.isTruthy();
      case "include_headers" -> includeHeaders = value.isTruthy();
      case "user_agent" -> {
        if (!(value instanceof StringValue agent) || !validHeaderValue(agent.text())) {
          throw new InvalidOption("\"user_agent\" must be a plain string");
        }
        userAgent = agent.text();
      }
      default -> throw new InvalidOption("Unknown curl option", name);
    }
  }

  private void readMethod(MooValue value) throws InvalidOption {
    if (!(value instanceof StringValue requested)) {
      throw new InvalidOption("\"method\" must be a string");
    }
    String name = requested.text().toUpperCase(Locale.ROOT);
    if (name.length() >= METHOD_CAPACITY || !METHODS.contains(name)) {
      throw new InvalidOption("Unsupported request method", requested);
    }
    method = name;
  }

  /** curl.cc parse_one_header. */
  private void readHeaders(MooValue value) throws InvalidOption {
    if (!(value instanceof MapValue map)) {
      throw new InvalidOption("\"headers\" must be a map");
    }
    for (Map.Entry<MooValue, MooValue> header : map.entries().entrySet()) {
      if (!(header.getKey() instanceof StringValue name)) {
        throw new InvalidOption("Header names must be strings");
      }
      switch (header.getValue()) {
        case StringValue text -> addHeader(name.text(), text.text());
        case ListValue values -> {
          for (MooValue element : values.elements()) {
            if (!(element instanceof StringValue text)) {
              throw new InvalidOption("Header values must be strings", name);
            }
            addHeader(name.text(), text.text());
          }
        }
        default -> throw new InvalidOption(
            "Header values must be strings or lists of strings", name);
      }
    }
  }

  private void addHeader(String name, String value) throws InvalidOption {
    if (!validHeaderName(name)) {
      throw new InvalidOption("Invalid header name", StringValue.of(name));
    }
    if (!validHeaderValue(value)) {
      throw new InvalidOption("Invalid header value", StringValue.of(name));
    }
    // libcurl sends an empty-valued header only when the line ends in a semicolon.
    String line = value.isEmpty() ? name + ";" : name + ": " + value;
    headers.add(line.getBytes(StringValue.charset()));
    contentTypeGiven |= name.equalsIgnoreCase("Content-Type");
  }

  /** RFC 7230 token characters. */
  private static boolean validHeaderName(String name) {
    return !name.isEmpty() && name.chars().allMatch(c ->
        (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
            || "!#$%&'*+-.^_`|~".indexOf(c) >= 0);
  }

  /** No control character except a tab, so a value cannot start another header line. */
  private static boolean validHeaderValue(String value) {
    return value.chars().allMatch(c -> c == '\t' || (c >= 0x20 && c != 0x7f));
  }

  /** curl.cc curl_thread_callback; runs without access to the world. */
  private BuiltinResult transfer(String url) {
    final NativeCurl.Result result;
    try {
      result = NativeCurl.perform(new NativeCurl.Request(
          url, method == null ? "GET" : method, headers, body, userAgent, timeout, maximumBytes,
          maximumRedirects, includeHeaders, full));
    } catch (IllegalStateException | LinkageError failure) {
      return error(ErrorValue.E_INVARG, "Could not perform curl transfer");
    }
    if (result.status() != 0) {
      return result.overflowed()
          ? error(ErrorValue.E_QUOTA, "Response exceeded the maximum allowed size")
          : error(result.status() == -1 ? ErrorValue.E_QUOTA : ErrorValue.E_INVARG,
              result.message());
    }
    MooValue received;
    if (parse) {
      try {
        received = JsonCodec.parseStrict(
            StringValue.of(result.body()), JsonCodec.Mode.COMMON_SUBSET, jsonMaximumDepth);
      } catch (IllegalArgumentException invalid) {
        return error(ErrorValue.E_INVARG, "Response body is not valid JSON");
      }
    } else {
      received = StringValue.of(result.body()).encodeBinary();
    }
    if (!full) {
      return BuiltinResult.value(received);
    }
    return BuiltinResult.value(new MapValue(Map.of())
        .with(StringValue.of("status"), new IntegerValue(result.responseCode()))
        .with(StringValue.of("headers"), responseHeaders(result.headers()))
        .with(StringValue.of("body"), received)
        .with(StringValue.of("url"), StringValue.of(result.effectiveUrl())));
  }

  /**
   * curl.cc parse_response_headers: the final response's headers, a repeated name collecting its
   * values in a list.
   */
  static MapValue responseHeaders(byte[] raw) {
    MapValue headers = new MapValue(Map.of());
    for (String received : new String(raw, StandardCharsets.ISO_8859_1).split("\n", -1)) {
      String line =
          received.endsWith("\r") ? received.substring(0, received.length() - 1) : received;
      if (line.regionMatches(true, 0, "HTTP/", 0, 5)) {
        // A status line: what came before was an interim response or a redirect.
        headers = new MapValue(Map.of());
        continue;
      }
      int colon = line.indexOf(':');
      if (colon < 0) {
        continue;
      }
      int start = colon + 1;
      int end = line.length();
      while (start < end && isBlank(line.charAt(start))) {
        start++;
      }
      while (end > start && isBlank(line.charAt(end - 1))) {
        end--;
      }
      StringValue name = StringValue.of(line.substring(0, colon)).encodeBinary();
      StringValue value = StringValue.of(line.substring(start, end)).encodeBinary();
      MooValue existing = headers.get(name).orElse(null);
      headers = headers.with(name, switch (existing) {
        case null -> value;
        case ListValue values -> values.append(value);
        default -> new ListValue(List.of(existing, value));
      });
    }
    return headers;
  }

  private static boolean isBlank(char character) {
    return character == ' ' || character == '\t';
  }

  private static BuiltinResult error(ErrorValue error, String message) {
    return BuiltinResult.value(new MapValue(Map.of(
        StringValue.of("error"), error, StringValue.of("message"), StringValue.of(message))));
  }

  /** The message and value of the E_INVARG a bad argument raises. */
  private static final class InvalidOption extends Exception {
    private static final long serialVersionUID = 1L;
    private final String message;
    private final transient MooValue value;

    InvalidOption(String message) {
      this(message, ZERO);
    }

    InvalidOption(String message, MooValue value) {
      super(message, null, false, false);
      this.message = message;
      this.value = value;
    }
  }
}
