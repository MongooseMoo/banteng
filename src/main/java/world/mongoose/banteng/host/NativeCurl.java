package world.mongoose.banteng.host;

import java.io.ByteArrayOutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Bounded transfers through the host libcurl. */
@SuppressWarnings("restricted")
public final class NativeCurl {
  /** curl.cc CURL_RESPONSE_HEADER_LIMIT. */
  private static final long HEADER_LIMIT = 256 * 1024;
  private static final int FILESIZE_EXCEEDED = 63;

  private NativeCurl() {}

  /**
   * One validated transfer. {@code headers} are complete header lines, {@code maximumRedirects}
   * is negative to follow none, and {@code collectHeaders} keeps the response headers apart.
   */
  @SuppressWarnings("ArrayRecordComponent") // The arrays go straight to native memory.
  public record Request(
      String url, String method, List<byte[]> headers, byte @Nullable [] body, String userAgent,
      long timeout, long maximumBytes, long maximumRedirects, boolean includeHeaders,
      boolean collectHeaders) {}

  /** Native status, response, and whether the response hit its size limit. */
  @SuppressWarnings("ArrayRecordComponent") // Each result has one reader.
  public record Result(
      int status, String message, byte[] body, byte[] headers, long responseCode,
      String effectiveUrl, boolean overflowed) {}

  /** Performs a transfer with verified TLS and only HTTP, HTTPS and DICT protocols. */
  public static Result perform(Request request) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment handle = (MemorySegment) Api.INIT.invokeExact();
      if (handle.equals(MemorySegment.NULL)) {
        return new Result(
            -1, "Could not initialize curl handle", new byte[0], new byte[0], 0, "", false);
      }
      MemorySegment headerLines = MemorySegment.NULL;
      try {
        Sink body = new Sink(request.maximumBytes());
        Sink headers = new Sink(HEADER_LIMIT);
        pointerOption(handle, 10002, text(arena, request.url())); // CURLOPT_URL
        pointerOption(handle, 10318, text(arena, "http,https,dict")); // PROTOCOLS_STR
        pointerOption(handle, 20011, body.stub(arena)); // WRITEFUNCTION
        pointerOption(handle, 10018, text(arena, request.userAgent())); // USERAGENT
        pointerOption(handle, 10102, text(arena, "")); // ACCEPT_ENCODING
        longOption(handle, 13, request.timeout()); // TIMEOUT
        longOption(handle, 99, 1); // NOSIGNAL
        longOption(handle, 64, 1); // SSL_VERIFYPEER
        longOption(handle, 81, 2); // SSL_VERIFYHOST
        longOption(handle, 42, request.includeHeaders() ? 1 : 0); // HEADER
        if (request.collectHeaders()) {
          pointerOption(handle, 20079, headers.stub(arena)); // HEADERFUNCTION
        }
        for (byte[] line : request.headers()) {
          MemorySegment appended =
              (MemorySegment) Api.APPEND.invokeExact(headerLines, text(arena, line));
          if (appended.equals(MemorySegment.NULL)) {
            throw new IllegalStateException("libcurl could not store a request header");
          }
          headerLines = appended;
        }
        if (!headerLines.equals(MemorySegment.NULL)) {
          pointerOption(handle, 10023, headerLines); // HTTPHEADER
        }
        methodOptions(arena, handle, request);
        int status = (int) Api.PERFORM.invokeExact(handle);
        MemorySegment error = (MemorySegment) Api.ERROR.invokeExact(status);
        MemorySegment code = arena.allocate(ValueLayout.JAVA_LONG);
        MemorySegment url = arena.allocate(ValueLayout.ADDRESS);
        int codeStatus = (int) Api.GET_INFO.invokeExact(handle, 0x200002, code); // RESPONSE_CODE
        int urlStatus = (int) Api.GET_INFO.invokeExact(handle, 0x100001, url); // EFFECTIVE_URL
        MemorySegment effective =
            urlStatus == 0 ? url.get(ValueLayout.ADDRESS, 0) : MemorySegment.NULL;
        return new Result(
            status,
            error.reinterpret(Long.MAX_VALUE).getString(0),
            body.bytes.toByteArray(),
            headers.bytes.toByteArray(),
            codeStatus == 0 ? code.get(ValueLayout.JAVA_LONG, 0) : 0,
            effective.equals(MemorySegment.NULL)
                ? request.url()
                : effective.reinterpret(Long.MAX_VALUE).getString(0, StandardCharsets.ISO_8859_1),
            body.overflowed || headers.overflowed || status == FILESIZE_EXCEEDED);
      } finally {
        Api.CLEANUP.invokeExact(handle);
        Api.FREE_LIST.invokeExact(headerLines);
      }
    } catch (Error error) {
      throw error;
    } catch (Throwable failure) {
      throw new IllegalStateException("libcurl transfer failed", failure);
    }
  }

  private static void methodOptions(Arena arena, MemorySegment handle, Request request)
      throws Throwable {
    byte[] body = request.body();
    if (body != null) {
      // One spare byte: an empty body still needs an address.
      MemorySegment bytes = arena.allocate(body.length + 1L);
      MemorySegment.copy(body, 0, bytes, ValueLayout.JAVA_BYTE, 0, body.length);
      pointerOption(handle, 10015, bytes); // POSTFIELDS
      longOption(handle, 30120, body.length); // POSTFIELDSIZE_LARGE
    }
    switch (request.method()) {
      case "GET" -> { }
      case "HEAD" -> longOption(handle, 44, 1); // NOBODY
      case "POST" -> longOption(handle, 47, 1); // POST
      default -> pointerOption(handle, 10036, text(arena, request.method())); // CUSTOMREQUEST
    }
    if (request.maximumRedirects() >= 0) {
      longOption(handle, 52, 1); // FOLLOWLOCATION
      longOption(handle, 68, request.maximumRedirects()); // MAXREDIRS
      pointerOption(handle, 10319, text(arena, "http,https")); // REDIR_PROTOCOLS_STR
      if (body != null && !request.method().equals("POST")) {
        longOption(handle, 161, 7); // POSTREDIR, CURL_REDIR_POST_ALL
      }
    }
  }

  private static MemorySegment text(Arena arena, String value) {
    return arena.allocateFrom(value, StandardCharsets.ISO_8859_1);
  }

  private static MemorySegment text(Arena arena, byte[] value) {
    MemorySegment terminated = arena.allocate(value.length + 1L);
    MemorySegment.copy(value, 0, terminated, ValueLayout.JAVA_BYTE, 0, value.length);
    return terminated;
  }

  private static void pointerOption(MemorySegment handle, int option, MemorySegment value)
      throws Throwable {
    int status = (int) Api.SET_POINTER.invokeExact(handle, option, value);
    if (status != 0) throw new IllegalStateException("libcurl rejected option " + option);
  }

  private static void longOption(MemorySegment handle, int option, long value) throws Throwable {
    int status = (int) Api.SET_LONG.invokeExact(handle, option, value);
    if (status != 0) throw new IllegalStateException("libcurl rejected option " + option);
  }

  private static final class Sink {
    private final long maximum;
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private boolean overflowed;

    private Sink(long maximum) {
      this.maximum = maximum;
    }

    private MemorySegment stub(Arena arena) {
      return Linker.nativeLinker().upcallStub(Api.WRITE.bindTo(this),
          FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS,
              ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS), arena);
    }

    @SuppressWarnings("unused") // Native curl_write_callback entry point.
    private long write(MemorySegment data, long size, long count) {
      long available = maximum - bytes.size();
      if (size < 0 || count < 0 || (count > 0 && size > available / count)) {
        overflowed = true;
        return 0;
      }
      long length = size * count;
      bytes.writeBytes(data.reinterpret(length).toArray(ValueLayout.JAVA_BYTE));
      return length;
    }
  }

  private static final class Api {
    private static final SymbolLookup LIBRARY = library();
    private static final MethodHandle INIT = bind("curl_easy_init", FunctionDescriptor.of(ValueLayout.ADDRESS));
    private static final MethodHandle PERFORM = bind("curl_easy_perform",
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
    private static final MethodHandle CLEANUP = bind("curl_easy_cleanup",
        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
    private static final MethodHandle ERROR = bind("curl_easy_strerror",
        FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
    private static final MethodHandle SET_POINTER = Linker.nativeLinker().downcallHandle(
        LIBRARY.findOrThrow("curl_easy_setopt"), FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS), Linker.Option.firstVariadicArg(2));
    private static final MethodHandle SET_LONG = Linker.nativeLinker().downcallHandle(
        LIBRARY.findOrThrow("curl_easy_setopt"), FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG), Linker.Option.firstVariadicArg(2));
    private static final MethodHandle GET_INFO = Linker.nativeLinker().downcallHandle(
        LIBRARY.findOrThrow("curl_easy_getinfo"), FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS), Linker.Option.firstVariadicArg(2));
    private static final MethodHandle APPEND = bind("curl_slist_append",
        FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
    private static final MethodHandle FREE_LIST = bind("curl_slist_free_all",
        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
    private static final MethodHandle WRITE = writer();

    private static MethodHandle bind(String name, FunctionDescriptor descriptor) {
      return Linker.nativeLinker().downcallHandle(LIBRARY.findOrThrow(name), descriptor);
    }

    private static SymbolLookup library() {
      SymbolLookup symbols = SymbolLookup.libraryLookup("libcurl.so.4", Arena.global());
      try {
        int status = (int) Linker.nativeLinker().downcallHandle(symbols.findOrThrow("curl_global_init"),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)).invokeExact(3L);
        if (status != 0) throw new IllegalStateException("Cannot initialize libcurl");
        return symbols;
      } catch (Error error) {
        throw error;
      } catch (Throwable failure) {
        throw new IllegalStateException("libcurl initialization failed", failure);
      }
    }

    private static MethodHandle writer() {
      try {
        MethodHandle writer = MethodHandles.lookup().findVirtual(Sink.class, "write", MethodType.methodType(
            long.class, MemorySegment.class, long.class, long.class));
        // libcurl supplies a context pointer; this bound receiver already owns it.
        return MethodHandles.dropArguments(writer, 4, MemorySegment.class);
      } catch (NoSuchMethodException | IllegalAccessException failure) {
        throw new IllegalStateException("Cannot bind curl response writer", failure);
      }
    }
  }
}
