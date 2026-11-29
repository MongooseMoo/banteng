package world.mongoose.banteng.runtime;

/**
 * Port of the Joyent http_parser 1.0 that ToastStunt vendors (toaststunt src/http_parser.c and
 * src/include/http_parser.h), compiled as Toast builds it: HTTP_PARSER_STRICT=1 and assertions
 * disabled. read_http() results, error names and descriptions come from this state machine, so
 * the port keeps its states, tables and control flow, including the C tables' zero-filled upper
 * halves (bytes 0x80-0xFF are not tokens, not URL characters and read as hex digit 0).
 */
final class HttpParser {
  /** Parser kinds (enum http_parser_type). */
  static final int HTTP_REQUEST = 0;
  static final int HTTP_RESPONSE = 1;
  static final int HTTP_BOTH = 2;

  /** Parsing callbacks (struct http_parser_settings); Toast's callbacks never fail. */
  interface Callbacks {
    void onMessageBegin();

    void onUrl(byte[] data, int offset, int length);

    void onHeaderField(byte[] data, int offset, int length);

    void onHeaderValue(byte[] data, int offset, int length);

    void onHeadersComplete();

    void onBody(byte[] data, int offset, int length);

    void onMessageComplete();
  }

  private static final int HTTP_MAX_HEADER_SIZE = 80 * 1024;

  // enum http_method
  private static final int HTTP_DELETE = 0;
  private static final int HTTP_GET = 1;
  private static final int HTTP_HEAD = 2;
  private static final int HTTP_POST = 3;
  private static final int HTTP_PUT = 4;
  private static final int HTTP_CONNECT = 5;
  private static final int HTTP_OPTIONS = 6;
  private static final int HTTP_TRACE = 7;
  private static final int HTTP_COPY = 8;
  private static final int HTTP_LOCK = 9;
  private static final int HTTP_MKCOL = 10;
  private static final int HTTP_MOVE = 11;
  private static final int HTTP_PROPFIND = 12;
  private static final int HTTP_PROPPATCH = 13;
  private static final int HTTP_UNLOCK = 14;
  private static final int HTTP_REPORT = 15;
  private static final int HTTP_MKACTIVITY = 16;
  private static final int HTTP_CHECKOUT = 17;
  private static final int HTTP_MERGE = 18;
  private static final int HTTP_MSEARCH = 19;
  private static final int HTTP_NOTIFY = 20;
  private static final int HTTP_SUBSCRIBE = 21;
  private static final int HTTP_UNSUBSCRIBE = 22;
  private static final int HTTP_PATCH = 23;

  private static final String[] METHOD_STRINGS = {
    "DELETE", "GET", "HEAD", "POST", "PUT", "CONNECT", "OPTIONS", "TRACE", "COPY", "LOCK",
    "MKCOL", "MOVE", "PROPFIND", "PROPPATCH", "UNLOCK", "REPORT", "MKACTIVITY", "CHECKOUT",
    "MERGE", "M-SEARCH", "NOTIFY", "SUBSCRIBE", "UNSUBSCRIBE", "PATCH"
  };

  // enum flags
  private static final int F_CHUNKED = 1 << 0;
  private static final int F_CONNECTION_KEEP_ALIVE = 1 << 1;
  private static final int F_CONNECTION_CLOSE = 1 << 2;
  private static final int F_TRAILING = 1 << 3;
  private static final int F_UPGRADE = 1 << 4;
  private static final int F_SKIPBODY = 1 << 5;

  // enum http_errno, in HTTP_ERRNO_MAP order.
  static final int HPE_OK = 0;
  private static final int HPE_INVALID_EOF_STATE = 11;
  private static final int HPE_HEADER_OVERFLOW = 12;
  private static final int HPE_CLOSED_CONNECTION = 13;
  private static final int HPE_INVALID_VERSION = 14;
  private static final int HPE_INVALID_STATUS = 15;
  private static final int HPE_INVALID_METHOD = 16;
  private static final int HPE_INVALID_URL = 17;
  private static final int HPE_INVALID_HOST = 18;
  private static final int HPE_INVALID_PORT = 19;
  private static final int HPE_INVALID_PATH = 20;
  private static final int HPE_INVALID_QUERY_STRING = 21;
  private static final int HPE_INVALID_FRAGMENT = 22;
  private static final int HPE_LF_EXPECTED = 23;
  private static final int HPE_INVALID_HEADER_TOKEN = 24;
  private static final int HPE_INVALID_CONTENT_LENGTH = 25;
  private static final int HPE_INVALID_CHUNK_SIZE = 26;
  private static final int HPE_INVALID_CONSTANT = 27;
  private static final int HPE_INVALID_INTERNAL_STATE = 28;
  private static final int HPE_STRICT = 29;
  private static final int HPE_UNKNOWN = 30;

  private static final String[][] ERRNO_TABLE = {
    {"OK", "success"},
    {"CB_message_begin", "the on_message_begin callback failed"},
    {"CB_path", "the on_path callback failed"},
    {"CB_query_string", "the on_query_string callback failed"},
    {"CB_url", "the on_url callback failed"},
    {"CB_fragment", "the on_fragment callback failed"},
    {"CB_header_field", "the on_header_field callback failed"},
    {"CB_header_value", "the on_header_value callback failed"},
    {"CB_headers_complete", "the on_headers_complete callback failed"},
    {"CB_body", "the on_body callback failed"},
    {"CB_message_complete", "the on_message_complete callback failed"},
    {"INVALID_EOF_STATE", "stream ended at an unexpected time"},
    {"HEADER_OVERFLOW", "too many header bytes seen; overflow detected"},
    {"CLOSED_CONNECTION", "data received after completed connection: close message"},
    {"INVALID_VERSION", "invalid HTTP version"},
    {"INVALID_STATUS", "invalid HTTP status code"},
    {"INVALID_METHOD", "invalid HTTP method"},
    {"INVALID_URL", "invalid URL"},
    {"INVALID_HOST", "invalid host"},
    {"INVALID_PORT", "invalid port"},
    {"INVALID_PATH", "invalid path"},
    {"INVALID_QUERY_STRING", "invalid query string"},
    {"INVALID_FRAGMENT", "invalid fragment"},
    {"LF_EXPECTED", "LF character expected"},
    {"INVALID_HEADER_TOKEN", "invalid character in header"},
    {"INVALID_CONTENT_LENGTH", "invalid character in content-length header"},
    {"INVALID_CHUNK_SIZE", "invalid character in chunk size header"},
    {"INVALID_CONSTANT", "invalid constant string"},
    {"INVALID_INTERNAL_STATE", "encountered unexpected internal state"},
    {"STRICT", "strict mode assertion failed"},
    {"UNKNOWN", "an unknown error occurred"}
  };

  // enum state
  private static final int S_DEAD = 1;
  private static final int S_START_REQ_OR_RES = 2;
  private static final int S_RES_OR_RESP_H = 3;
  private static final int S_START_RES = 4;
  private static final int S_RES_H = 5;
  private static final int S_RES_HT = 6;
  private static final int S_RES_HTT = 7;
  private static final int S_RES_HTTP = 8;
  private static final int S_RES_FIRST_HTTP_MAJOR = 9;
  private static final int S_RES_HTTP_MAJOR = 10;
  private static final int S_RES_FIRST_HTTP_MINOR = 11;
  private static final int S_RES_HTTP_MINOR = 12;
  private static final int S_RES_FIRST_STATUS_CODE = 13;
  private static final int S_RES_STATUS_CODE = 14;
  private static final int S_RES_STATUS = 15;
  private static final int S_RES_LINE_ALMOST_DONE = 16;
  private static final int S_START_REQ = 17;
  private static final int S_REQ_METHOD = 18;
  private static final int S_REQ_SPACES_BEFORE_URL = 19;
  private static final int S_REQ_SCHEMA = 20;
  private static final int S_REQ_SCHEMA_SLASH = 21;
  private static final int S_REQ_SCHEMA_SLASH_SLASH = 22;
  private static final int S_REQ_HOST = 23;
  private static final int S_REQ_PORT = 24;
  private static final int S_REQ_PATH = 25;
  private static final int S_REQ_QUERY_STRING_START = 26;
  private static final int S_REQ_QUERY_STRING = 27;
  private static final int S_REQ_FRAGMENT_START = 28;
  private static final int S_REQ_FRAGMENT = 29;
  private static final int S_REQ_HTTP_START = 30;
  private static final int S_REQ_HTTP_H = 31;
  private static final int S_REQ_HTTP_HT = 32;
  private static final int S_REQ_HTTP_HTT = 33;
  private static final int S_REQ_HTTP_HTTP = 34;
  private static final int S_REQ_FIRST_HTTP_MAJOR = 35;
  private static final int S_REQ_HTTP_MAJOR = 36;
  private static final int S_REQ_FIRST_HTTP_MINOR = 37;
  private static final int S_REQ_HTTP_MINOR = 38;
  private static final int S_REQ_LINE_ALMOST_DONE = 39;
  private static final int S_HEADER_FIELD_START = 40;
  private static final int S_HEADER_FIELD = 41;
  private static final int S_HEADER_VALUE_START = 42;
  private static final int S_HEADER_VALUE = 43;
  private static final int S_HEADER_VALUE_LWS = 44;
  private static final int S_HEADER_ALMOST_DONE = 45;
  private static final int S_CHUNK_SIZE_START = 46;
  private static final int S_CHUNK_SIZE = 47;
  private static final int S_CHUNK_PARAMETERS = 48;
  private static final int S_CHUNK_SIZE_ALMOST_DONE = 49;
  private static final int S_HEADERS_ALMOST_DONE = 50;
  private static final int S_CHUNK_DATA = 51;
  private static final int S_CHUNK_DATA_ALMOST_DONE = 52;
  private static final int S_CHUNK_DATA_DONE = 53;
  private static final int S_BODY_IDENTITY = 54;
  private static final int S_BODY_IDENTITY_EOF = 55;
  /** The C label start_req_method_assign inside case s_start_req; never stored. */
  private static final int START_REQ_METHOD_ASSIGN = 100;

  // enum header_states
  private static final int H_GENERAL = 0;
  private static final int H_C = 1;
  private static final int H_CO = 2;
  private static final int H_CON = 3;
  private static final int H_MATCHING_CONNECTION = 4;
  private static final int H_MATCHING_PROXY_CONNECTION = 5;
  private static final int H_MATCHING_CONTENT_LENGTH = 6;
  private static final int H_MATCHING_TRANSFER_ENCODING = 7;
  private static final int H_MATCHING_UPGRADE = 8;
  private static final int H_CONNECTION = 9;
  private static final int H_CONTENT_LENGTH = 10;
  private static final int H_TRANSFER_ENCODING = 11;
  private static final int H_UPGRADE = 12;
  private static final int H_MATCHING_TRANSFER_ENCODING_CHUNKED = 13;
  private static final int H_MATCHING_CONNECTION_KEEP_ALIVE = 14;
  private static final int H_MATCHING_CONNECTION_CLOSE = 15;
  private static final int H_TRANSFER_ENCODING_CHUNKED = 16;
  private static final int H_CONNECTION_KEEP_ALIVE = 17;
  private static final int H_CONNECTION_CLOSE = 18;

  private static final String PROXY_CONNECTION = "proxy-connection";
  private static final String CONNECTION = "connection";
  private static final String CONTENT_LENGTH = "content-length";
  private static final String TRANSFER_ENCODING = "transfer-encoding";
  private static final String UPGRADE = "upgrade";
  private static final String CHUNKED = "chunked";
  private static final String KEEP_ALIVE = "keep-alive";
  private static final String CLOSE = "close";

  private static final int CR = '\r';
  private static final int LF = '\n';

  /** RFC 2616 tokens, lowercased (http_parser.c tokens[]); entries 128-255 are zero. */
  private static final int[] TOKENS = new int[256];

  /** URL characters (http_parser.c normal_url_char[]); entries 128-255 are zero. */
  private static final boolean[] NORMAL_URL_CHAR = new boolean[256];

  /** Hex digit values (http_parser.c unhex[]); entries 128-255 are zero, not -1. */
  private static final int[] UNHEX = new int[256];

  static {
    for (int c = 0; c < 128; c++) {
      UNHEX[c] = -1;
    }
    for (int c = '0'; c <= '9'; c++) {
      UNHEX[c] = c - '0';
    }
    for (int c = 'a'; c <= 'f'; c++) {
      UNHEX[c] = c - 'a' + 10;
      UNHEX[c - 'a' + 'A'] = c - 'a' + 10;
    }
    String tokenSymbols = " !\"#$%&'*+-.^_`|}~";
    for (int i = 0; i < tokenSymbols.length(); i++) {
      TOKENS[tokenSymbols.charAt(i)] = tokenSymbols.charAt(i);
    }
    // The C table maps '/' to itself.
    TOKENS['/'] = '/';
    for (int c = '0'; c <= '9'; c++) {
      TOKENS[c] = c;
    }
    for (int c = 'a'; c <= 'z'; c++) {
      TOKENS[c] = c;
      TOKENS[c - 'a' + 'A'] = c;
    }
    for (int c = 33; c < 127; c++) {
      NORMAL_URL_CHAR[c] = c != '#' && c != '?';
    }
  }

  private int type;
  private int flags;
  private int state;
  private int headerState;
  private int index;
  private long nread;
  private long contentLength;
  private int httpMajor;
  private int httpMinor;
  private int statusCode;
  private int method;
  private int httpErrno;
  private boolean upgrade;

  /** http_parser_init. */
  HttpParser(int type) {
    this.type = type;
    state = type == HTTP_REQUEST ? S_START_REQ : (type == HTTP_RESPONSE ? S_START_RES : S_START_REQ_OR_RES);
    nread = 0;
    upgrade = false;
    flags = 0;
    method = 0;
    httpErrno = HPE_OK;
  }

  int type() {
    return type;
  }

  int errno() {
    return httpErrno;
  }

  boolean upgrade() {
    return upgrade;
  }

  int statusCode() {
    return statusCode;
  }

  String methodString() {
    return METHOD_STRINGS[method];
  }

  static String errnoName(int errno) {
    return ERRNO_TABLE[errno][0];
  }

  static String errnoDescription(int errno) {
    return ERRNO_TABLE[errno][1];
  }

  private static int lower(int c) {
    return (c | 0x20) & 0xff;
  }

  private static boolean isAlpha(int c) {
    return lower(c) >= 'a' && lower(c) <= 'z';
  }

  private static boolean isNum(int c) {
    return c >= '0' && c <= '9';
  }

  private static boolean isAlphanum(int c) {
    return isAlpha(c) || isNum(c);
  }

  private static boolean isHostChar(int c) {
    return isAlphanum(c) || c == '.' || c == '-';
  }

  /** Reads {@code text[index]} as a NUL-terminated C string does. */
  private static int at(String text, long index) {
    return index < text.length() ? text.charAt((int) index) : 0;
  }

  private int startState() {
    return type == HTTP_REQUEST ? S_START_REQ : S_START_RES;
  }

  private int newMessage() {
    return shouldKeepAlive() ? startState() : S_DEAD;
  }

  /** http_should_keep_alive. */
  boolean shouldKeepAlive() {
    if (httpMajor > 0 && httpMinor > 0) {
      return (flags & F_CONNECTION_CLOSE) == 0;
    }
    return (flags & F_CONNECTION_KEEP_ALIVE) != 0;
  }

  /** http_parser_execute over {@code data}; the statement switch mirrors the C state machine. */
  @SuppressWarnings("StatementSwitchToExpressionSwitch")
  void execute(Callbacks settings, byte[] data) {
    int len = data.length;
    if (httpErrno != HPE_OK) {
      return;
    }
    int currentState = state;
    int currentHeaderState = headerState;
    long currentIndex = index;
    long currentNread = nread;

    if (len == 0) {
      switch (currentState) {
        case S_BODY_IDENTITY_EOF -> settings.onMessageComplete();
        case S_DEAD, S_START_REQ_OR_RES, S_START_RES, S_START_REQ -> { }
        default -> httpErrno = HPE_INVALID_EOF_STATE;
      }
      return;
    }

    int headerFieldMark = -1;
    int headerValueMark = -1;
    int urlMark = -1;
    if (currentState == S_HEADER_FIELD) {
      headerFieldMark = 0;
    }
    if (currentState == S_HEADER_VALUE) {
      headerValueMark = 0;
    }
    if (currentState == S_REQ_PATH
        || currentState == S_REQ_SCHEMA
        || currentState == S_REQ_SCHEMA_SLASH
        || currentState == S_REQ_SCHEMA_SLASH_SLASH
        || currentState == S_REQ_PORT
        || currentState == S_REQ_QUERY_STRING_START
        || currentState == S_REQ_QUERY_STRING
        || currentState == S_REQ_HOST
        || currentState == S_REQ_FRAGMENT_START
        || currentState == S_REQ_FRAGMENT) {
      urlMark = 0;
    }

    int p;
    boolean failed = false;
    parse:
    for (p = 0; p != len; p++) {
      int ch = Byte.toUnsignedInt(data[p]);

      if (currentState <= S_HEADERS_ALMOST_DONE) {
        ++currentNread;
        if (currentNread > HTTP_MAX_HEADER_SIZE) {
          httpErrno = HPE_HEADER_OVERFLOW;
          failed = true;
          break;
        }
      }

      boolean redo;
      do {
        redo = false;
        switch (currentState) {
          case S_DEAD:
            httpErrno = HPE_CLOSED_CONNECTION;
            failed = true;
            break parse;

          case S_START_REQ_OR_RES:
            if (ch == CR || ch == LF) {
              break;
            }
            flags = 0;
            contentLength = -1;
            settings.onMessageBegin();
            if (ch == 'H') {
              currentState = S_RES_OR_RESP_H;
            } else {
              type = HTTP_REQUEST;
              currentState = START_REQ_METHOD_ASSIGN;
              redo = true;
            }
            break;

          case S_RES_OR_RESP_H:
            if (ch == 'T') {
              type = HTTP_RESPONSE;
              currentState = S_RES_HT;
            } else {
              if (ch != 'E') {
                httpErrno = HPE_INVALID_CONSTANT;
                failed = true;
                break parse;
              }
              type = HTTP_REQUEST;
              method = HTTP_HEAD;
              currentIndex = 2;
              currentState = S_REQ_METHOD;
            }
            break;

          case S_START_RES:
            flags = 0;
            contentLength = -1;
            settings.onMessageBegin();
            if (ch == 'H') {
              currentState = S_RES_H;
            } else if (ch != CR && ch != LF) {
              httpErrno = HPE_INVALID_CONSTANT;
              failed = true;
              break parse;
            }
            break;

          case S_RES_H:
            if (ch != 'T') {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            currentState = S_RES_HT;
            break;

          case S_RES_HT:
            if (ch != 'T') {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            currentState = S_RES_HTT;
            break;

          case S_RES_HTT:
            if (ch != 'P') {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            currentState = S_RES_HTTP;
            break;

          case S_RES_HTTP:
            if (ch != '/') {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            currentState = S_RES_FIRST_HTTP_MAJOR;
            break;

          case S_RES_FIRST_HTTP_MAJOR:
            if (ch < '1' || ch > '9') {
              httpErrno = HPE_INVALID_VERSION;
              failed = true;
              break parse;
            }
            httpMajor = ch - '0';
            currentState = S_RES_HTTP_MAJOR;
            break;

          case S_RES_HTTP_MAJOR:
            if (ch == '.') {
              currentState = S_RES_FIRST_HTTP_MINOR;
              break;
            }
            if (!isNum(ch)) {
              httpErrno = HPE_INVALID_VERSION;
              failed = true;
              break parse;
            }
            httpMajor = httpMajor * 10 + ch - '0';
            if (httpMajor > 999) {
              httpErrno = HPE_INVALID_VERSION;
              failed = true;
              break parse;
            }
            break;

          case S_RES_FIRST_HTTP_MINOR:
            if (!isNum(ch)) {
              httpErrno = HPE_INVALID_VERSION;
              failed = true;
              break parse;
            }
            httpMinor = ch - '0';
            currentState = S_RES_HTTP_MINOR;
            break;

          case S_RES_HTTP_MINOR:
            if (ch == ' ') {
              currentState = S_RES_FIRST_STATUS_CODE;
              break;
            }
            if (!isNum(ch)) {
              httpErrno = HPE_INVALID_VERSION;
              failed = true;
              break parse;
            }
            httpMinor = httpMinor * 10 + ch - '0';
            if (httpMinor > 999) {
              httpErrno = HPE_INVALID_VERSION;
              failed = true;
              break parse;
            }
            break;

          case S_RES_FIRST_STATUS_CODE:
            if (!isNum(ch)) {
              if (ch == ' ') {
                break;
              }
              httpErrno = HPE_INVALID_STATUS;
              failed = true;
              break parse;
            }
            statusCode = ch - '0';
            currentState = S_RES_STATUS_CODE;
            break;

          case S_RES_STATUS_CODE:
            if (!isNum(ch)) {
              if (ch == ' ') {
                currentState = S_RES_STATUS;
              } else if (ch == CR) {
                currentState = S_RES_LINE_ALMOST_DONE;
              } else if (ch == LF) {
                currentState = S_HEADER_FIELD_START;
              } else {
                httpErrno = HPE_INVALID_STATUS;
                failed = true;
                break parse;
              }
              break;
            }
            statusCode = statusCode * 10 + ch - '0';
            if (statusCode > 999) {
              httpErrno = HPE_INVALID_STATUS;
              failed = true;
              break parse;
            }
            break;

          case S_RES_STATUS:
            if (ch == CR) {
              currentState = S_RES_LINE_ALMOST_DONE;
            } else if (ch == LF) {
              currentState = S_HEADER_FIELD_START;
            }
            break;

          case S_RES_LINE_ALMOST_DONE:
            if (ch != LF) {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            currentState = S_HEADER_FIELD_START;
            break;

          case S_START_REQ:
            if (ch == CR || ch == LF) {
              break;
            }
            flags = 0;
            contentLength = -1;
            settings.onMessageBegin();
            if (!isAlpha(ch)) {
              httpErrno = HPE_INVALID_METHOD;
              failed = true;
              break parse;
            }
            currentState = START_REQ_METHOD_ASSIGN;
            redo = true;
            break;

          case START_REQ_METHOD_ASSIGN:
            method = 0;
            currentIndex = 1;
            switch (ch) {
              case 'C' -> method = HTTP_CONNECT;
              case 'D' -> method = HTTP_DELETE;
              case 'G' -> method = HTTP_GET;
              case 'H' -> method = HTTP_HEAD;
              case 'L' -> method = HTTP_LOCK;
              case 'M' -> method = HTTP_MKCOL;
              case 'N' -> method = HTTP_NOTIFY;
              case 'O' -> method = HTTP_OPTIONS;
              case 'P' -> method = HTTP_POST;
              case 'R' -> method = HTTP_REPORT;
              case 'S' -> method = HTTP_SUBSCRIBE;
              case 'T' -> method = HTTP_TRACE;
              case 'U' -> method = HTTP_UNLOCK;
              default -> {
                httpErrno = HPE_INVALID_METHOD;
                failed = true;
              }
            }
            if (failed) {
              break parse;
            }
            currentState = S_REQ_METHOD;
            break;

          case S_REQ_METHOD: {
            if (ch == 0) {
              httpErrno = HPE_INVALID_METHOD;
              failed = true;
              break parse;
            }
            String matcher = METHOD_STRINGS[method];
            if (ch == ' ' && at(matcher, currentIndex) == 0) {
              currentState = S_REQ_SPACES_BEFORE_URL;
            } else if (ch == at(matcher, currentIndex)) {
              // nada
            } else if (method == HTTP_CONNECT) {
              if (currentIndex == 1 && ch == 'H') {
                method = HTTP_CHECKOUT;
              } else if (currentIndex == 2 && ch == 'P') {
                method = HTTP_COPY;
              } else {
                failed = true;
                break parse;
              }
            } else if (method == HTTP_MKCOL) {
              if (currentIndex == 1 && ch == 'O') {
                method = HTTP_MOVE;
              } else if (currentIndex == 1 && ch == 'E') {
                method = HTTP_MERGE;
              } else if (currentIndex == 1 && ch == '-') {
                method = HTTP_MSEARCH;
              } else if (currentIndex == 2 && ch == 'A') {
                method = HTTP_MKACTIVITY;
              } else {
                failed = true;
                break parse;
              }
            } else if (currentIndex == 1 && method == HTTP_POST) {
              if (ch == 'R') {
                method = HTTP_PROPFIND;
              } else if (ch == 'U') {
                method = HTTP_PUT;
              } else if (ch == 'A') {
                method = HTTP_PATCH;
              } else {
                failed = true;
                break parse;
              }
            } else if (currentIndex == 2 && method == HTTP_UNLOCK && ch == 'S') {
              method = HTTP_UNSUBSCRIBE;
            } else if (currentIndex == 4 && method == HTTP_PROPFIND && ch == 'P') {
              method = HTTP_PROPPATCH;
            } else {
              httpErrno = HPE_INVALID_METHOD;
              failed = true;
              break parse;
            }
            ++currentIndex;
            break;
          }

          case S_REQ_SPACES_BEFORE_URL:
            if (ch == ' ') {
              break;
            }
            if (ch == '/' || ch == '*') {
              urlMark = p;
              currentState = S_REQ_PATH;
              break;
            }
            if (isAlpha(ch) || (method == HTTP_CONNECT && isNum(ch))) {
              urlMark = p;
              currentState = method == HTTP_CONNECT ? S_REQ_HOST : S_REQ_SCHEMA;
              break;
            }
            httpErrno = HPE_INVALID_URL;
            failed = true;
            break parse;

          case S_REQ_SCHEMA:
            if (isAlpha(ch)) {
              break;
            }
            if (ch == ':') {
              currentState = S_REQ_SCHEMA_SLASH;
              break;
            }
            httpErrno = HPE_INVALID_URL;
            failed = true;
            break parse;

          case S_REQ_SCHEMA_SLASH:
            if (ch != '/') {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            currentState = S_REQ_SCHEMA_SLASH_SLASH;
            break;

          case S_REQ_SCHEMA_SLASH_SLASH:
            if (ch != '/') {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            currentState = S_REQ_HOST;
            break;

          case S_REQ_HOST:
            if (isHostChar(ch)) {
              break;
            }
            if (ch == ':') {
              currentState = S_REQ_PORT;
            } else if (ch == '/') {
              currentState = S_REQ_PATH;
            } else if (ch == ' ') {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              currentState = S_REQ_HTTP_START;
            } else if (ch == '?') {
              currentState = S_REQ_QUERY_STRING_START;
            } else {
              httpErrno = HPE_INVALID_HOST;
              failed = true;
              break parse;
            }
            break;

          case S_REQ_PORT:
            if (isNum(ch)) {
              break;
            }
            if (ch == '/') {
              currentState = S_REQ_PATH;
            } else if (ch == ' ') {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              currentState = S_REQ_HTTP_START;
            } else if (ch == '?') {
              currentState = S_REQ_QUERY_STRING_START;
            } else {
              httpErrno = HPE_INVALID_PORT;
              failed = true;
              break parse;
            }
            break;

          case S_REQ_PATH:
            if (NORMAL_URL_CHAR[ch]) {
              break;
            }
            if (ch == ' ') {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              currentState = S_REQ_HTTP_START;
            } else if (ch == CR) {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              httpMajor = 0;
              httpMinor = 9;
              currentState = S_REQ_LINE_ALMOST_DONE;
            } else if (ch == LF) {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              httpMajor = 0;
              httpMinor = 9;
              currentState = S_HEADER_FIELD_START;
            } else if (ch == '?') {
              currentState = S_REQ_QUERY_STRING_START;
            } else if (ch == '#') {
              currentState = S_REQ_FRAGMENT_START;
            } else {
              httpErrno = HPE_INVALID_PATH;
              failed = true;
              break parse;
            }
            break;

          case S_REQ_QUERY_STRING_START:
            if (NORMAL_URL_CHAR[ch]) {
              currentState = S_REQ_QUERY_STRING;
              break;
            }
            if (ch == '?') {
              break;
            } else if (ch == ' ') {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              currentState = S_REQ_HTTP_START;
            } else if (ch == CR) {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              httpMajor = 0;
              httpMinor = 9;
              currentState = S_REQ_LINE_ALMOST_DONE;
            } else if (ch == LF) {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              httpMajor = 0;
              httpMinor = 9;
              currentState = S_HEADER_FIELD_START;
            } else if (ch == '#') {
              currentState = S_REQ_FRAGMENT_START;
            } else {
              httpErrno = HPE_INVALID_QUERY_STRING;
              failed = true;
              break parse;
            }
            break;

          case S_REQ_QUERY_STRING:
            if (NORMAL_URL_CHAR[ch]) {
              break;
            }
            if (ch == '?') {
              break;
            } else if (ch == ' ') {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              currentState = S_REQ_HTTP_START;
            } else if (ch == CR) {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              httpMajor = 0;
              httpMinor = 9;
              currentState = S_REQ_LINE_ALMOST_DONE;
            } else if (ch == LF) {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              httpMajor = 0;
              httpMinor = 9;
              currentState = S_HEADER_FIELD_START;
            } else if (ch == '#') {
              currentState = S_REQ_FRAGMENT_START;
            } else {
              httpErrno = HPE_INVALID_QUERY_STRING;
              failed = true;
              break parse;
            }
            break;

          case S_REQ_FRAGMENT_START:
            if (NORMAL_URL_CHAR[ch]) {
              currentState = S_REQ_FRAGMENT;
              break;
            }
            if (ch == ' ') {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              currentState = S_REQ_HTTP_START;
            } else if (ch == CR) {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              httpMajor = 0;
              httpMinor = 9;
              currentState = S_REQ_LINE_ALMOST_DONE;
            } else if (ch == LF) {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              httpMajor = 0;
              httpMinor = 9;
              currentState = S_HEADER_FIELD_START;
            } else if (ch == '?') {
              currentState = S_REQ_FRAGMENT;
            } else if (ch == '#') {
              break;
            } else {
              httpErrno = HPE_INVALID_FRAGMENT;
              failed = true;
              break parse;
            }
            break;

          case S_REQ_FRAGMENT:
            if (NORMAL_URL_CHAR[ch]) {
              break;
            }
            if (ch == ' ') {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              currentState = S_REQ_HTTP_START;
            } else if (ch == CR) {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              httpMajor = 0;
              httpMinor = 9;
              currentState = S_REQ_LINE_ALMOST_DONE;
            } else if (ch == LF) {
              urlMark = flush(settings::onUrl, data, urlMark, p);
              httpMajor = 0;
              httpMinor = 9;
              currentState = S_HEADER_FIELD_START;
            } else if (ch == '?' || ch == '#') {
              break;
            } else {
              httpErrno = HPE_INVALID_FRAGMENT;
              failed = true;
              break parse;
            }
            break;

          case S_REQ_HTTP_START:
            if (ch == 'H') {
              currentState = S_REQ_HTTP_H;
            } else if (ch != ' ') {
              httpErrno = HPE_INVALID_CONSTANT;
              failed = true;
              break parse;
            }
            break;

          case S_REQ_HTTP_H:
            if (ch != 'T') {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            currentState = S_REQ_HTTP_HT;
            break;

          case S_REQ_HTTP_HT:
            if (ch != 'T') {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            currentState = S_REQ_HTTP_HTT;
            break;

          case S_REQ_HTTP_HTT:
            if (ch != 'P') {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            currentState = S_REQ_HTTP_HTTP;
            break;

          case S_REQ_HTTP_HTTP:
            if (ch != '/') {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            currentState = S_REQ_FIRST_HTTP_MAJOR;
            break;

          case S_REQ_FIRST_HTTP_MAJOR:
            if (ch < '1' || ch > '9') {
              httpErrno = HPE_INVALID_VERSION;
              failed = true;
              break parse;
            }
            httpMajor = ch - '0';
            currentState = S_REQ_HTTP_MAJOR;
            break;

          case S_REQ_HTTP_MAJOR:
            if (ch == '.') {
              currentState = S_REQ_FIRST_HTTP_MINOR;
              break;
            }
            if (!isNum(ch)) {
              httpErrno = HPE_INVALID_VERSION;
              failed = true;
              break parse;
            }
            httpMajor = httpMajor * 10 + ch - '0';
            if (httpMajor > 999) {
              httpErrno = HPE_INVALID_VERSION;
              failed = true;
              break parse;
            }
            break;

          case S_REQ_FIRST_HTTP_MINOR:
            if (!isNum(ch)) {
              httpErrno = HPE_INVALID_VERSION;
              failed = true;
              break parse;
            }
            httpMinor = ch - '0';
            currentState = S_REQ_HTTP_MINOR;
            break;

          case S_REQ_HTTP_MINOR:
            if (ch == CR) {
              currentState = S_REQ_LINE_ALMOST_DONE;
              break;
            }
            if (ch == LF) {
              currentState = S_HEADER_FIELD_START;
              break;
            }
            if (!isNum(ch)) {
              httpErrno = HPE_INVALID_VERSION;
              failed = true;
              break parse;
            }
            httpMinor = httpMinor * 10 + ch - '0';
            if (httpMinor > 999) {
              httpErrno = HPE_INVALID_VERSION;
              failed = true;
              break parse;
            }
            break;

          case S_REQ_LINE_ALMOST_DONE:
            if (ch != LF) {
              httpErrno = HPE_LF_EXPECTED;
              failed = true;
              break parse;
            }
            currentState = S_HEADER_FIELD_START;
            break;

          case S_HEADER_FIELD_START: {
            if (ch == CR) {
              currentState = S_HEADERS_ALMOST_DONE;
              break;
            }
            if (ch == LF) {
              currentState = S_HEADERS_ALMOST_DONE;
              redo = true;
              break;
            }
            int c = TOKENS[ch];
            if (c == 0) {
              httpErrno = HPE_INVALID_HEADER_TOKEN;
              failed = true;
              break parse;
            }
            headerFieldMark = p;
            currentIndex = 0;
            currentState = S_HEADER_FIELD;
            currentHeaderState =
                switch (c) {
                  case 'c' -> H_C;
                  case 'p' -> H_MATCHING_PROXY_CONNECTION;
                  case 't' -> H_MATCHING_TRANSFER_ENCODING;
                  case 'u' -> H_MATCHING_UPGRADE;
                  default -> H_GENERAL;
                };
            break;
          }

          case S_HEADER_FIELD: {
            int c = TOKENS[ch];
            if (c != 0) {
              switch (currentHeaderState) {
                case H_GENERAL -> { }
                case H_C -> {
                  currentIndex++;
                  currentHeaderState = c == 'o' ? H_CO : H_GENERAL;
                }
                case H_CO -> {
                  currentIndex++;
                  currentHeaderState = c == 'n' ? H_CON : H_GENERAL;
                }
                case H_CON -> {
                  currentIndex++;
                  currentHeaderState =
                      c == 'n' ? H_MATCHING_CONNECTION
                          : c == 't' ? H_MATCHING_CONTENT_LENGTH : H_GENERAL;
                }
                case H_MATCHING_CONNECTION -> {
                  currentIndex++;
                  currentHeaderState = match(CONNECTION, currentIndex, c, currentHeaderState, H_CONNECTION);
                }
                case H_MATCHING_PROXY_CONNECTION -> {
                  currentIndex++;
                  currentHeaderState =
                      match(PROXY_CONNECTION, currentIndex, c, currentHeaderState, H_CONNECTION);
                }
                case H_MATCHING_CONTENT_LENGTH -> {
                  currentIndex++;
                  currentHeaderState =
                      match(CONTENT_LENGTH, currentIndex, c, currentHeaderState, H_CONTENT_LENGTH);
                }
                case H_MATCHING_TRANSFER_ENCODING -> {
                  currentIndex++;
                  currentHeaderState =
                      match(TRANSFER_ENCODING, currentIndex, c, currentHeaderState, H_TRANSFER_ENCODING);
                }
                case H_MATCHING_UPGRADE -> {
                  currentIndex++;
                  currentHeaderState = match(UPGRADE, currentIndex, c, currentHeaderState, H_UPGRADE);
                }
                case H_CONNECTION, H_CONTENT_LENGTH, H_TRANSFER_ENCODING, H_UPGRADE -> {
                  if (ch != ' ') {
                    currentHeaderState = H_GENERAL;
                  }
                }
                default -> { }
              }
              break;
            }
            if (ch == ':') {
              headerFieldMark = flush(settings::onHeaderField, data, headerFieldMark, p);
              currentState = S_HEADER_VALUE_START;
              break;
            }
            if (ch == CR) {
              currentState = S_HEADER_ALMOST_DONE;
              headerFieldMark = flush(settings::onHeaderField, data, headerFieldMark, p);
              break;
            }
            if (ch == LF) {
              headerFieldMark = flush(settings::onHeaderField, data, headerFieldMark, p);
              currentState = S_HEADER_FIELD_START;
              break;
            }
            httpErrno = HPE_INVALID_HEADER_TOKEN;
            failed = true;
            break parse;
          }

          case S_HEADER_VALUE_START: {
            if (ch == ' ' || ch == '\t') {
              break;
            }
            headerValueMark = p;
            currentState = S_HEADER_VALUE;
            currentIndex = 0;
            if (ch == CR) {
              headerValueMark = flush(settings::onHeaderValue, data, headerValueMark, p);
              currentHeaderState = H_GENERAL;
              currentState = S_HEADER_ALMOST_DONE;
              break;
            }
            if (ch == LF) {
              headerValueMark = flush(settings::onHeaderValue, data, headerValueMark, p);
              currentState = S_HEADER_FIELD_START;
              break;
            }
            int c = lower(ch);
            switch (currentHeaderState) {
              case H_UPGRADE -> {
                flags |= F_UPGRADE;
                currentHeaderState = H_GENERAL;
              }
              case H_TRANSFER_ENCODING ->
                  currentHeaderState = c == 'c' ? H_MATCHING_TRANSFER_ENCODING_CHUNKED : H_GENERAL;
              case H_CONTENT_LENGTH -> {
                if (!isNum(ch)) {
                  httpErrno = HPE_INVALID_CONTENT_LENGTH;
                  failed = true;
                } else {
                  contentLength = (long) (ch - '0');
                }
              }
              case H_CONNECTION ->
                  currentHeaderState =
                      c == 'k' ? H_MATCHING_CONNECTION_KEEP_ALIVE
                          : c == 'c' ? H_MATCHING_CONNECTION_CLOSE : H_GENERAL;
              default -> currentHeaderState = H_GENERAL;
            }
            if (failed) {
              break parse;
            }
            break;
          }

          case S_HEADER_VALUE: {
            if (ch == CR) {
              headerValueMark = flush(settings::onHeaderValue, data, headerValueMark, p);
              currentState = S_HEADER_ALMOST_DONE;
              break;
            }
            if (ch == LF) {
              headerValueMark = flush(settings::onHeaderValue, data, headerValueMark, p);
              currentState = S_HEADER_ALMOST_DONE;
              redo = true;
              break;
            }
            int c = lower(ch);
            switch (currentHeaderState) {
              case H_GENERAL, H_CONNECTION, H_TRANSFER_ENCODING -> { }
              case H_CONTENT_LENGTH -> {
                if (ch != ' ') {
                  if (!isNum(ch)) {
                    httpErrno = HPE_INVALID_CONTENT_LENGTH;
                    failed = true;
                  } else {
                    contentLength = contentLength * 10 + ch - '0';
                  }
                }
              }
              case H_MATCHING_TRANSFER_ENCODING_CHUNKED -> {
                currentIndex++;
                currentHeaderState =
                    match(CHUNKED, currentIndex, c, currentHeaderState, H_TRANSFER_ENCODING_CHUNKED);
              }
              case H_MATCHING_CONNECTION_KEEP_ALIVE -> {
                currentIndex++;
                currentHeaderState =
                    match(KEEP_ALIVE, currentIndex, c, currentHeaderState, H_CONNECTION_KEEP_ALIVE);
              }
              case H_MATCHING_CONNECTION_CLOSE -> {
                currentIndex++;
                currentHeaderState =
                    match(CLOSE, currentIndex, c, currentHeaderState, H_CONNECTION_CLOSE);
              }
              case H_TRANSFER_ENCODING_CHUNKED, H_CONNECTION_KEEP_ALIVE, H_CONNECTION_CLOSE -> {
                if (ch != ' ') {
                  currentHeaderState = H_GENERAL;
                }
              }
              default -> {
                currentState = S_HEADER_VALUE;
                currentHeaderState = H_GENERAL;
              }
            }
            if (failed) {
              break parse;
            }
            break;
          }

          case S_HEADER_ALMOST_DONE:
            if (ch != LF) {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            currentState = S_HEADER_VALUE_LWS;
            switch (currentHeaderState) {
              case H_CONNECTION_KEEP_ALIVE -> flags |= F_CONNECTION_KEEP_ALIVE;
              case H_CONNECTION_CLOSE -> flags |= F_CONNECTION_CLOSE;
              case H_TRANSFER_ENCODING_CHUNKED -> flags |= F_CHUNKED;
              default -> { }
            }
            break;

          case S_HEADER_VALUE_LWS:
            if (ch == ' ' || ch == '\t') {
              currentState = S_HEADER_VALUE_START;
            } else {
              currentState = S_HEADER_FIELD_START;
              redo = true;
            }
            break;

          case S_HEADERS_ALMOST_DONE:
            if (ch != LF) {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            if ((flags & F_TRAILING) != 0) {
              settings.onMessageComplete();
              currentState = newMessage();
              break;
            }
            currentNread = 0;
            if ((flags & F_UPGRADE) != 0 || method == HTTP_CONNECT) {
              upgrade = true;
            }
            // Toast's on_headers_complete returns 0, so F_SKIPBODY is never set here.
            settings.onHeadersComplete();
            if (upgrade) {
              settings.onMessageComplete();
              return;
            }
            if ((flags & F_SKIPBODY) != 0) {
              settings.onMessageComplete();
              currentState = newMessage();
            } else if ((flags & F_CHUNKED) != 0) {
              currentState = S_CHUNK_SIZE_START;
            } else if (contentLength == 0) {
              settings.onMessageComplete();
              currentState = newMessage();
            } else if (contentLength > 0) {
              currentState = S_BODY_IDENTITY;
            } else if (type == HTTP_REQUEST || shouldKeepAlive()) {
              settings.onMessageComplete();
              currentState = newMessage();
            } else {
              currentState = S_BODY_IDENTITY_EOF;
            }
            break;

          case S_BODY_IDENTITY: {
            long toRead = Math.min(len - p, contentLength);
            if (toRead > 0) {
              settings.onBody(data, p, (int) toRead);
              p += (int) toRead - 1;
              contentLength -= toRead;
              if (contentLength == 0) {
                settings.onMessageComplete();
                currentState = newMessage();
              }
            }
            break;
          }

          case S_BODY_IDENTITY_EOF: {
            int toRead = len - p;
            if (toRead > 0) {
              settings.onBody(data, p, toRead);
              p += toRead - 1;
            }
            break;
          }

          case S_CHUNK_SIZE_START: {
            int unhexValue = UNHEX[ch];
            if (unhexValue == -1) {
              httpErrno = HPE_INVALID_CHUNK_SIZE;
              failed = true;
              break parse;
            }
            contentLength = unhexValue;
            currentState = S_CHUNK_SIZE;
            break;
          }

          case S_CHUNK_SIZE: {
            if (ch == CR) {
              currentState = S_CHUNK_SIZE_ALMOST_DONE;
              break;
            }
            int unhexValue = UNHEX[ch];
            if (unhexValue == -1) {
              if (ch == ';' || ch == ' ') {
                currentState = S_CHUNK_PARAMETERS;
                break;
              }
              httpErrno = HPE_INVALID_CHUNK_SIZE;
              failed = true;
              break parse;
            }
            contentLength = contentLength * 16 + unhexValue;
            break;
          }

          case S_CHUNK_PARAMETERS:
            if (ch == CR) {
              currentState = S_CHUNK_SIZE_ALMOST_DONE;
            }
            break;

          case S_CHUNK_SIZE_ALMOST_DONE:
            if (ch != LF) {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            currentNread = 0;
            if (contentLength == 0) {
              flags |= F_TRAILING;
              currentState = S_HEADER_FIELD_START;
            } else {
              currentState = S_CHUNK_DATA;
            }
            break;

          case S_CHUNK_DATA: {
            long toRead = Math.min(len - p, contentLength);
            if (toRead > 0) {
              settings.onBody(data, p, (int) toRead);
              p += (int) toRead - 1;
            }
            if (toRead == contentLength) {
              currentState = S_CHUNK_DATA_ALMOST_DONE;
            }
            contentLength -= toRead;
            break;
          }

          case S_CHUNK_DATA_ALMOST_DONE:
            if (ch != CR) {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            currentState = S_CHUNK_DATA_DONE;
            break;

          case S_CHUNK_DATA_DONE:
            if (ch != LF) {
              httpErrno = HPE_STRICT;
              failed = true;
              break parse;
            }
            currentState = S_CHUNK_SIZE_START;
            break;

          default:
            httpErrno = HPE_INVALID_INTERNAL_STATE;
            failed = true;
            break parse;
        }
      } while (redo);
    }

    if (failed) {
      if (httpErrno == HPE_OK) {
        httpErrno = HPE_UNKNOWN;
      }
      return;
    }

    flush(settings::onHeaderField, data, headerFieldMark, p);
    flush(settings::onHeaderValue, data, headerValueMark, p);
    flush(settings::onUrl, data, urlMark, p);

    state = currentState;
    headerState = currentHeaderState;
    index = (int) (currentIndex & 0xff);
    nread = currentNread & 0xffffffffL;
  }

  /** The {@code index > sizeof(X)-1 || c != X[index]} matcher shared by header states. */
  private static int match(String text, long index, int c, int matching, int matched) {
    if (index > text.length() || c != at(text, index)) {
      return H_GENERAL;
    }
    if (index == text.length() - 1) {
      return matched;
    }
    return matching;
  }

  @FunctionalInterface
  private interface DataCallback {
    void accept(byte[] data, int offset, int length);
  }

  /** The CALLBACK(FOR) macro: reports a marked span, then clears the mark. */
  private static int flush(DataCallback callback, byte[] data, int mark, int p) {
    if (mark >= 0) {
      callback.accept(data, mark, p - mark);
    }
    return -1;
  }
}
