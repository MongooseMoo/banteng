package world.mongoose.banteng.builtin.family;
import java.util.Optional;
import world.mongoose.banteng.builtin.ArgType;
import world.mongoose.banteng.builtin.BuiltinCall;
import world.mongoose.banteng.builtin.BuiltinRegistrar;
import world.mongoose.banteng.builtin.BuiltinPermissionRule;
import world.mongoose.banteng.builtin.BuiltinResult;
import world.mongoose.banteng.builtin.BuiltinSpec;
import world.mongoose.banteng.builtin.CallShape;
import world.mongoose.banteng.builtin.ConfinedFileRoot;


import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import world.mongoose.banteng.builtin.family.StdioFile.ErrnoException;
import world.mongoose.banteng.value.MooValue;
import world.mongoose.banteng.value.MooValue.ErrorValue;
import world.mongoose.banteng.value.MooValue.IntegerValue;
import world.mongoose.banteng.value.MooValue.ListValue;
import world.mongoose.banteng.value.MooValue.ObjectValue;
import world.mongoose.banteng.value.MooValue.StringValue;
import world.mongoose.banteng.world.WorldTxn;
import org.jspecify.annotations.Nullable;

/**
 * Catalog-scoped owner of Toast-compatible transient file handles (ToastStunt src/fileio.cc).
 * Handles are {@link StdioFile} streams, so buffering, end-of-file and error values match the
 * glibc stdio streams Toast uses.
 */
public final class FileIoBuiltins {
  private static final Set<ArgType> ANY = Set.of(ArgType.ANY);
  private static final Set<ArgType> INTEGER = Set.of(ArgType.INTEGER);
  private static final Set<ArgType> STRING = Set.of(ArgType.STRING);
  public void register(List<BuiltinSpec> entries) {
    BuiltinRegistrar registrar = new BuiltinRegistrar(entries);
    registrar.builtin("file_handles", List.of(new CallShape(List.of(), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> handles());
    registrar.builtin("file_open", List.of(new CallShape(List.of(STRING, STRING), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(this::open);
    registrar.builtin("file_close", List.of(new CallShape(List.of(INTEGER), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> close(call.arguments()));
    registrar.builtin("file_name", List.of(new CallShape(List.of(INTEGER), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> name(call.arguments()));
    registrar.builtin("file_openmode", List.of(new CallShape(List.of(INTEGER), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> openMode(call.arguments()));
    registrar.builtin("file_readline", List.of(new CallShape(List.of(INTEGER), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> readLine(call.arguments()));
    // fileio.cc:595-600 checks the line range before the caller, so the wizard check is inside.
    registrar.builtin("file_readlines", List.of(new CallShape(List.of(INTEGER, INTEGER, INTEGER), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.ANY).irrevocable().implementation(this::readLines);
    registrar.builtin("file_writeline", List.of(new CallShape(List.of(INTEGER, STRING), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> writeLine(call.arguments()));
    registrar.builtin("file_grep", List.of(new CallShape(List.of(INTEGER, STRING), List.of(Set.of(ArgType.FLAG)), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> grep(call.arguments()));
    registrar.builtin("file_read", List.of(new CallShape(List.of(INTEGER, INTEGER), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> read(call.arguments()));
    registrar.builtin("file_write", List.of(new CallShape(List.of(INTEGER, STRING), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> write(call.arguments()));
    registrar.builtin("file_flush", List.of(new CallShape(List.of(INTEGER), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> flush(call.arguments()));
    registrar.builtin("file_seek", List.of(new CallShape(List.of(INTEGER, INTEGER, STRING), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> seek(call.arguments()));
    registrar.builtin("file_tell", List.of(new CallShape(List.of(INTEGER), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> tell(call.arguments()));
    registrar.builtin("file_eof", List.of(new CallShape(List.of(INTEGER), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> eof(call.arguments()));
    registrar.builtin("file_count_lines", List.of(new CallShape(List.of(INTEGER), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> countLines(call.arguments()));
    registrar.builtin("file_list", List.of(new CallShape(List.of(STRING), List.of(ANY), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> list(call.arguments()));
    registrar.builtin("file_mkdir", List.of(new CallShape(List.of(STRING), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> mkdir(call.arguments()));
    registrar.builtin("file_rmdir", List.of(new CallShape(List.of(STRING), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> rmdir(call.arguments()));
    registrar.builtin("file_remove", List.of(new CallShape(List.of(STRING), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> remove(call.arguments()));
    registrar.builtin("file_rename", List.of(new CallShape(List.of(STRING, STRING), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> rename(call.arguments()));
    registrar.builtin("file_chmod", List.of(new CallShape(List.of(STRING, STRING), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> chmod(call.arguments()));
    registrar.builtin("file_size", List.of(new CallShape(List.of(ANY), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> statField(call.arguments(), info -> new IntegerValue(info.size)));
    registrar.builtin("file_mode", List.of(new CallShape(List.of(ANY), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> statField(call.arguments(), info -> StringValue.of(info.mode())));
    registrar.builtin("file_type", List.of(new CallShape(List.of(ANY), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> statField(call.arguments(), info -> StringValue.of(info.type)));
    registrar.builtin("file_last_access", List.of(new CallShape(List.of(ANY), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> statField(call.arguments(), info -> new IntegerValue(info.access)));
    registrar.builtin("file_last_modify", List.of(new CallShape(List.of(ANY), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> statField(call.arguments(), info -> new IntegerValue(info.modify)));
    registrar.builtin("file_last_change", List.of(new CallShape(List.of(ANY), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> statField(call.arguments(), info -> new IntegerValue(info.change)));
    registrar.builtin("file_stat", List.of(new CallShape(List.of(ANY), List.of(), Optional.empty()))).permission(BuiltinPermissionRule.WIZARD_ONLY).irrevocable().implementation(call -> statField(call.arguments(), FileIoBuiltins::statList));
  }

  /** options.h:418 FILE_IO_MAX_FILES. */
  private static final int DEFAULT_MAX_FILES = 256;
  /** options.h:417 FILE_IO_BUFFER_LENGTH: file_read's chunk size. */
  private static final int READ_CHUNK = 4096;
  private static final IntegerValue ZERO = new IntegerValue(0);

  private final Map<Long, Handle> handles = new LinkedHashMap<>();
  private final ConfinedFileRoot root;
  private final StdioFile.Errno errno = new StdioFile.Errno();
  private long nextHandle = 1;

  public FileIoBuiltins(ConfinedFileRoot root) {
    this.root = root;
  }

  /** bf_file_open (fileio.cc:350). */
  private synchronized BuiltinResult open(BuiltinCall call) {
    List<MooValue> arguments = call.arguments();
    String name = text(arguments.get(0));
    errno.message = null;
    Path path = resolve(name);
    if (path == null) {
      return invalidPathname(name);
    }
    Mode mode = Mode.parse(text(arguments.get(1)));
    if (mode == null) {
      return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Invalid mode string"), arguments.get(1));
    }
    long id = allocateHandle();
    if (Integer.toUnsignedLong(maxFiles(call.world())) <= handles.size()) {
      return BuiltinResult.raised(ErrorValue.E_QUOTA, StringValue.of("Too many files open"), ZERO);
    }
    handles.put(id, new Handle(name, path, mode, null));
    nextHandle++;
    try {
      handles.put(id, new Handle(name, path, mode, fopen(path, name.endsWith("/"), mode)));
      return BuiltinResult.value(new IntegerValue(id));
    } catch (IOException failure) {
      destroy(id);
      errno.message = StdioFile.strerror(failure);
      return raiseErrno("file_open");
    }
  }

  /** fopen(3) with the mode string file_modestr_to_mode (fileio.cc:172) builds. */
  private StdioFile fopen(Path path, boolean directoryOnly, Mode mode) throws IOException {
    boolean writes = mode.write;
    boolean creates = mode.operation != 'r';
    if (Files.isDirectory(path)) {
      if (writes) {
        throw new ErrnoException("Is a directory");
      }
      return new StdioFile(new StdioFile.DirectoryDescriptor(), errno, false, true, false);
    }
    if (directoryOnly) {
      if (Files.exists(path)) {
        throw new ErrnoException("Not a directory");
      }
      if (creates) {
        throw new ErrnoException("Is a directory");
      }
    }
    Set<OpenOption> options = new java.util.HashSet<>();
    if (mode.read) {
      options.add(StandardOpenOption.READ);
    }
    if (writes) {
      options.add(StandardOpenOption.WRITE);
    }
    if (creates) {
      options.add(StandardOpenOption.CREATE);
    }
    if (mode.operation == 'w') {
      options.add(StandardOpenOption.TRUNCATE_EXISTING);
    }
    FileChannel channel = FileChannel.open(path, options);
    boolean appending = mode.operation == 'a';
    StdioFile.Descriptor descriptor =
        new StdioFile.ChannelDescriptor(channel, appending, Files.isRegularFile(path));
    if (appending && !mode.read) {
      descriptor.seek(0, StdioFile.SEEK_END);
    }
    return new StdioFile(descriptor, errno, !mode.read, !writes, appending);
  }

  /** bf_file_close (fileio.cc:389). */
  private synchronized BuiltinResult close(List<MooValue> arguments) {
    errno.message = null;
    Handle handle = handle(arguments.get(0));
    if (handle == null) {
      return invalidHandle(arguments.get(0));
    }
    handle.file().fclose();
    destroy(integer(arguments.get(0)));
    return BuiltinResult.value(ZERO);
  }

  private synchronized BuiltinResult name(List<MooValue> arguments) {
    Handle handle = handle(arguments.get(0));
    return handle == null ? invalidHandle(arguments.get(0)) : string(handle.name);
  }

  /** bf_file_openmode (fileio.cc:436) rebuilds the string from the mode bits. */
  private synchronized BuiltinResult openMode(List<MooValue> arguments) {
    Handle handle = handle(arguments.get(0));
    if (handle == null) {
      return invalidHandle(arguments.get(0));
    }
    Mode mode = handle.mode;
    String text =
        (mode.read ? "r" : "w") + "+" + (mode.binary ? "b" : "t") + (mode.flush ? "f" : "n");
    return string(text);
  }

  /** bf_file_readline (fileio.cc:512). */
  private synchronized BuiltinResult readLine(List<MooValue> arguments) {
    errno.message = null;
    Handle handle = handle(arguments.get(0));
    if (handle == null) {
      return invalidHandle(arguments.get(0));
    }
    if (!handle.mode.read) {
      return writeOnly(arguments.get(0));
    }
    byte[] line = handle.file().getline();
    if (line == null) {
      return raiseErrno("readline");
    }
    return BuiltinResult.value(inFilter(handle, line));
  }

  /** bf_file_readlines (fileio.cc:579). */
  private synchronized BuiltinResult readLines(BuiltinCall call) {
    List<MooValue> arguments = call.arguments();
    errno.message = null;
    long begin = integer(arguments.get(1));
    long end = integer(arguments.get(2));
    if (begin < 1 || begin > end) {
      return BuiltinResult.error(ErrorValue.E_INVARG);
    }
    if (!call.world().isWizard(call.programmer())) {
      return BuiltinResult.error(ErrorValue.E_PERM);
    }
    Handle handle = handle(arguments.get(0));
    if (handle == null) {
      return invalidHandle(arguments.get(0));
    }
    if (!handle.mode.read) {
      return writeOnly(arguments.get(0));
    }
    StdioFile file = handle.file();
    file.rewind();
    begin--;
    long current = 0;
    byte[] line = null;
    while (current != begin && (line = file.getline()) != null) {
      current++;
    }
    long beginLocation = 0;
    if ((begin != 0 && line == null) || (beginLocation = file.ftell()) == -1) {
      return raiseErrno("read_line");
    }
    List<MooValue> lines = new ArrayList<>();
    while (current != end && (line = file.getline()) != null) {
      lines.add(inFilter(handle, line));
      current++;
    }
    if (file.fseek(beginLocation, StdioFile.SEEK_SET) != 0) {
      return raiseErrno("seeking");
    }
    return BuiltinResult.value(new ListValue(lines));
  }

  /** bf_file_writeline (fileio.cc:676). */
  private synchronized BuiltinResult writeLine(List<MooValue> arguments) {
    errno.message = null;
    Handle handle = handle(arguments.get(0));
    if (handle == null) {
      return invalidHandle(arguments.get(0));
    }
    if (!handle.mode.write) {
      return readOnly(arguments.get(0));
    }
    byte[] raw = outFilter(handle, (StringValue) arguments.get(1));
    if (raw == null) {
      return invalidBinary(arguments.get(0));
    }
    StdioFile file = handle.file();
    if (file.fputs(untilNul(raw)) == -1 || file.fputc('\n') != '\n') {
      return raiseErrno(handle.name);
    }
    if (handle.mode.flush) {
      file.fflush();
    }
    return BuiltinResult.value(ZERO);
  }

  /** bf_file_read (fileio.cc:721; the record-length check is oracle fileio.cc:753-754). */
  private synchronized BuiltinResult read(List<MooValue> arguments) {
    errno.message = null;
    long recordLength = integer(arguments.get(1));
    Handle handle = handle(arguments.get(0));
    if (handle == null) {
      return invalidHandle(arguments.get(0));
    }
    if (!handle.mode.read) {
      return writeOnly(arguments.get(0));
    }
    if (recordLength <= 0) {
      return BuiltinResult.raised(
          ErrorValue.E_INVARG, StringValue.of("Record length must be positive"), arguments.get(1));
    }
    int readLength = (int) Math.min(recordLength, READ_CHUNK);
    byte[] buffer = new byte[READ_CHUNK];
    ByteArrayOutputStream result = new ByteArrayOutputStream();
    long length = 0;
    StdioFile file = handle.file();
    while (true) {
      int count = file.fread(buffer, (int) Math.min(readLength, recordLength - length));
      if (count == 0 && length == 0) {
        return raiseErrno(handle.name);
      }
      result.writeBytes(filterBytes(handle, java.util.Arrays.copyOf(buffer, count)));
      if (count != 0 && (length += count) < recordLength) {
        continue;
      }
      return BuiltinResult.value(StringValue.of(result.toByteArray()));
    }
  }

  /** bf_file_write (fileio.cc:824). */
  private synchronized BuiltinResult write(List<MooValue> arguments) {
    errno.message = null;
    Handle handle = handle(arguments.get(0));
    if (handle == null) {
      return invalidHandle(arguments.get(0));
    }
    if (!handle.mode.write) {
      return readOnly(arguments.get(0));
    }
    byte[] raw = outFilter(handle, (StringValue) arguments.get(1));
    if (raw == null) {
      return invalidBinary(arguments.get(0));
    }
    StdioFile file = handle.file();
    long written = file.fwrite(raw);
    if (written == 0) {
      return raiseErrno(handle.name);
    }
    if (handle.mode.flush) {
      file.fflush();
    }
    return BuiltinResult.value(new IntegerValue(written));
  }

  /** bf_file_flush (fileio.cc:796). */
  private synchronized BuiltinResult flush(List<MooValue> arguments) {
    errno.message = null;
    Handle handle = handle(arguments.get(0));
    if (handle == null) {
      return invalidHandle(arguments.get(0));
    }
    return handle.file().fflush() != 0 ? raiseErrno("flushing") : BuiltinResult.value(ZERO);
  }

  /** bf_file_seek (fileio.cc:873). */
  private synchronized BuiltinResult seek(List<MooValue> arguments) {
    errno.message = null;
    String whence = text(arguments.get(2)).toUpperCase(Locale.ROOT);
    int direction =
        switch (whence) {
          case "SEEK_SET" -> StdioFile.SEEK_SET;
          case "SEEK_CUR" -> StdioFile.SEEK_CUR;
          case "SEEK_END" -> StdioFile.SEEK_END;
          default -> -1;
        };
    Handle handle = handle(arguments.get(0));
    if (handle == null) {
      return invalidHandle(arguments.get(0));
    }
    if (direction < 0) {
      return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Invalid whence"), ZERO);
    }
    if (handle.file().fseek(integer(arguments.get(1)), direction) != 0) {
      return raiseErrno(handle.name);
    }
    return BuiltinResult.value(ZERO);
  }

  /** bf_file_tell (fileio.cc:914). */
  private synchronized BuiltinResult tell(List<MooValue> arguments) {
    errno.message = null;
    Handle handle = handle(arguments.get(0));
    if (handle == null) {
      return invalidHandle(arguments.get(0));
    }
    long position = handle.file().ftell();
    return position < 0 ? raiseErrno(handle.name) : BuiltinResult.value(new IntegerValue(position));
  }

  /** bf_file_eof (fileio.cc:943). */
  private synchronized BuiltinResult eof(List<MooValue> arguments) {
    Handle handle = handle(arguments.get(0));
    return handle == null
        ? invalidHandle(arguments.get(0))
        : BuiltinResult.value(new IntegerValue(handle.file().feof() ? 1 : 0));
  }

  /** bf_file_count_lines (fileio.cc:1533). */
  private synchronized BuiltinResult countLines(List<MooValue> arguments) {
    Handle handle = handle(arguments.get(0));
    if (handle == null) {
      return invalidHandle(arguments.get(0));
    }
    if (!handle.mode.read) {
      return writeOnly(arguments.get(0));
    }
    StdioFile file = handle.file();
    file.rewind();
    long count = 0;
    while (file.getline() != null) {
      count++;
    }
    return BuiltinResult.value(new IntegerValue(count));
  }

  /**
   * bf_file_grep (oracle fileio.cc): a matching line is returned without its newline and up to its
   * first NUL byte (str_dup), unfiltered.
   */
  private synchronized BuiltinResult grep(List<MooValue> arguments) {
    Handle handle = handle(arguments.get(0));
    if (handle == null) {
      return invalidHandle(arguments.get(0));
    }
    if (!handle.mode.read) {
      return writeOnly(arguments.get(0));
    }
    byte[] needle = untilNul(((StringValue) arguments.get(1)).bytes());
    boolean all = arguments.size() == 3 && arguments.get(2).isTruthy();
    List<MooValue> matches = new ArrayList<>();
    StdioFile file = handle.file();
    file.rewind();
    long lineNumber = 0;
    byte[] line;
    while ((line = file.getline()) != null) {
      lineNumber++;
      if (line.length > 0 && contains(line, needle)) {
        byte[] text = line[line.length - 1] == '\n' ? java.util.Arrays.copyOf(line, line.length - 1) : line;
        matches.add(new ListValue(List.of(StringValue.of(untilNul(text)), new IntegerValue(lineNumber))));
        if (!all) {
          break;
        }
      }
    }
    return BuiltinResult.value(new ListValue(matches));
  }

  private synchronized BuiltinResult handles() {
    return BuiltinResult.value(
        new ListValue(
            handles.keySet().stream()
                .sorted()
                .map(IntegerValue::new)
                .map(MooValue.class::cast)
                .toList()));
  }

  /** bf_file_list (fileio.cc:1219). */
  private synchronized BuiltinResult list(List<MooValue> arguments) {
    String name = text(arguments.get(0));
    Path path = resolve(name);
    if (path == null) {
      return invalidPathname(name);
    }
    boolean detailed = arguments.size() == 2 && arguments.get(1).isTruthy();
    try {
      requireDirectoryIfSlashed(path, name);
      List<Path> paths = new ArrayList<>();
      try (DirectoryStream<Path> stream = Files.newDirectoryStream(path)) {
        for (Path entry : stream) {
          paths.add(entry);
        }
      }
      paths.sort(Comparator.comparing(entry -> entry.getFileName().toString()));
      List<MooValue> values = new ArrayList<>();
      for (Path entry : paths) {
        String filename = entry.getFileName().toString();
        if (detailed) {
          FileInfo info = stat(entry);
          values.add(
              new ListValue(
                  List.of(
                      StringValue.of(filename),
                      StringValue.of(info.type),
                      StringValue.of(info.mode()),
                      new IntegerValue(info.size))));
        } else {
          values.add(StringValue.of(filename));
        }
      }
      return BuiltinResult.value(new ListValue(values));
    } catch (IOException failure) {
      return osError(failure, name);
    }
  }

  /** bf_file_mkdir (fileio.cc:1293). */
  private synchronized BuiltinResult mkdir(List<MooValue> arguments) {
    String name = text(arguments.get(0));
    Path path = resolve(name);
    if (path == null) {
      return invalidPathname(name);
    }
    try {
      Files.createDirectory(path);
      return BuiltinResult.value(ZERO);
    } catch (IOException failure) {
      return osError(failure, name);
    }
  }

  /** bf_file_rmdir (fileio.cc:1319): rmdir(2). */
  private synchronized BuiltinResult rmdir(List<MooValue> arguments) {
    String name = text(arguments.get(0));
    Path path = resolve(name);
    if (path == null) {
      return invalidPathname(name);
    }
    try {
      BasicFileAttributes attributes =
          Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (!attributes.isDirectory()) {
        throw new ErrnoException("Not a directory");
      }
      Files.delete(path);
      return BuiltinResult.value(ZERO);
    } catch (IOException failure) {
      return osError(failure, name);
    }
  }

  /** bf_file_remove (fileio.cc:1345): remove(3) unlinks a file or removes a directory. */
  private synchronized BuiltinResult remove(List<MooValue> arguments) {
    String name = text(arguments.get(0));
    Path path = resolve(name);
    if (path == null) {
      return invalidPathname(name);
    }
    try {
      requireDirectoryIfSlashed(path, name);
      Files.delete(path);
      return BuiltinResult.value(ZERO);
    } catch (IOException failure) {
      return osError(failure, name);
    }
  }

  /**
   * bf_file_rename (fileio.cc:1370). An invalid source resolves to str_dup(NULL), the empty string,
   * so rename(2) fails with ENOENT; the destination is still checked first.
   */
  private synchronized BuiltinResult rename(List<MooValue> arguments) {
    Path from = resolve(text(arguments.get(0)));
    String toName = text(arguments.get(1));
    Path to = resolve(toName);
    if (to == null) {
      return invalidPathname(toName);
    }
    try {
      if (from == null) {
        throw new NoSuchFileException("");
      }
      Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
      return BuiltinResult.value(ZERO);
    } catch (IOException failure) {
      return osError(failure, "rename");
    }
  }

  /** bf_file_chmod (fileio.cc:1425): the mode string is checked before the path. */
  private synchronized BuiltinResult chmod(List<MooValue> arguments) {
    String mode = text(arguments.get(1));
    if (!mode.matches("[0-7]{3}")) {
      return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Invalid mode string"), ZERO);
    }
    String name = text(arguments.get(0));
    Path path = resolve(name);
    if (path == null) {
      return invalidPathname(name);
    }
    try {
      Files.setPosixFilePermissions(path, permissions(Integer.parseInt(mode, 8)));
      return BuiltinResult.value(ZERO);
    } catch (IOException failure) {
      return osError(failure, "chmod");
    } catch (UnsupportedOperationException failure) {
      return fileError("Operation not supported", "chmod");
    }
  }

  /** file_stat (fileio.cc:973) followed by one builtin's view of the stat buffer. */
  private synchronized BuiltinResult statField(
      List<MooValue> arguments, StatView field) {
    MooValue spec = arguments.get(0);
    String name;
    Path path;
    if (spec instanceof StringValue string) {
      name = string.text();
      path = resolve(name);
      if (path == null) {
        return invalidPathname(name);
      }
    } else {
      Handle handle = handle(spec);
      if (handle == null) {
        return invalidHandle(spec);
      }
      name = handle.name;
      path = handle.path;
    }
    try {
      requireDirectoryIfSlashed(path, name);
      return BuiltinResult.value(field.apply(stat(path)));
    } catch (IOException failure) {
      return osError(failure, name);
    }
  }

  private static MooValue statList(FileInfo info) throws IOException {
    return new ListValue(
        List.of(
            new IntegerValue(info.size),
            StringValue.of(info.type),
            StringValue.of(info.mode()),
            StringValue.of(""),
            StringValue.of(""),
            new IntegerValue(info.access),
            new IntegerValue(info.modify),
            new IntegerValue(info.change)));
  }

  /** stat(2), which follows symbolic links; file_type_string (fileio.cc:1006). */
  private static FileInfo stat(Path path) throws IOException {
    try {
      Map<String, Object> unix = Files.readAttributes(path, "unix:mode,size,lastAccessTime,lastModifiedTime,ctime");
      int mode = (Integer) attribute(unix, "mode");
      String type =
          switch (mode & 0170000) {
            case 0100000 -> "reg";
            case 0040000 -> "dir";
            case 0010000 -> "fifo";
            case 0060000 -> "block";
            case 0140000 -> "socket";
            default -> "unknown";
          };
      return new FileInfo(
          (Long) attribute(unix, "size"),
          type,
          String.format(Locale.ROOT, "%03o", mode & 0777),
          seconds((FileTime) attribute(unix, "lastAccessTime")),
          seconds((FileTime) attribute(unix, "lastModifiedTime")),
          seconds((FileTime) attribute(unix, "ctime")));
    } catch (UnsupportedOperationException notUnix) {
      BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
      String type =
          attributes.isRegularFile() ? "reg" : attributes.isDirectory() ? "dir" : "unknown";
      String permissions;
      try {
        permissions = modeString(Files.getPosixFilePermissions(path));
      } catch (UnsupportedOperationException notPosix) {
        permissions = windowsMode(path, attributes);
      }
      return new FileInfo(
          attributes.size(),
          type,
          permissions,
          seconds(attributes.lastAccessTime()),
          seconds(attributes.lastModifiedTime()),
          seconds(attributes.lastModifiedTime()));
    }
  }

  /**
   * The permission bits the Microsoft C runtime's _stat reports: read always, write unless the file
   * is read-only, execute for directories and .exe/.com/.bat/.cmd files, user bits copied to group
   * and other. Null when the host has no DOS attributes either.
   */
  private static @Nullable String windowsMode(Path path, BasicFileAttributes attributes)
      throws IOException {
    boolean readOnly;
    try {
      readOnly = Files.readAttributes(path, java.nio.file.attribute.DosFileAttributes.class).isReadOnly();
    } catch (UnsupportedOperationException noDos) {
      return null;
    }
    Path fileName = path.getFileName();
    String name = fileName == null ? "" : fileName.toString().toLowerCase(Locale.ROOT);
    boolean executable =
        attributes.isDirectory()
            || name.endsWith(".exe")
            || name.endsWith(".com")
            || name.endsWith(".bat")
            || name.endsWith(".cmd");
    int user = 4 | (readOnly ? 0 : 2) | (executable ? 1 : 0);
    return String.format(Locale.ROOT, "%d%d%d", user, user, user);
  }

  private static Object attribute(Map<String, Object> attributes, String name) {
    return java.util.Objects.requireNonNull(attributes.get(name), name);
  }

  /** A name ending in "/" names a directory: an existing non-directory fails ENOTDIR. */
  private static void requireDirectoryIfSlashed(Path path, String name) throws IOException {
    if (name.endsWith("/") && Files.exists(path) && !Files.isDirectory(path)) {
      throw new ErrnoException("Not a directory");
    }
  }

  /**
   * file_resolve_path (fileio.cc:318). A name the host cannot represent as a path (on Windows, for
   * example a trailing space) is treated as an invalid pathname.
   */
  private @Nullable Path resolve(String name) {
    try {
      return root.resolve(name);
    } catch (java.nio.file.InvalidPathException unrepresentable) {
      return null;
    }
  }

  /** server_int_option("file_io_max_files", FILE_IO_MAX_FILES) (fileio.cc:135; server.cc:1421). */
  private static int maxFiles(WorldTxn world) {
    MooValue options = world.readObjectProperty(0, "server_options").orElse(null);
    if (options instanceof ObjectValue object
        && world.readObjectProperty(object.value(), "file_io_max_files").orElse(null)
            instanceof IntegerValue configured) {
      return (int) configured.value();
    }
    return DEFAULT_MAX_FILES;
  }

  /** file_allocate_next_handle (fileio.cc:125). */
  private long allocateHandle() {
    while (handles.containsKey(nextHandle)) {
      nextHandle++;
    }
    return nextHandle;
  }

  /** file_handle_destroy (fileio.cc:117). */
  private void destroy(long id) {
    handles.remove(id);
    if (handles.isEmpty()) {
      nextHandle = 1;
    }
  }

  private @Nullable Handle handle(MooValue value) {
    if (!(value instanceof IntegerValue integer)) {
      return null;
    }
    Handle handle = handles.get(integer.value());
    return handle != null && handle.file != null ? handle : null;
  }

  private static byte[] untilNul(byte[] bytes) {
    for (int index = 0; index < bytes.length; index++) {
      if (bytes[index] == 0) {
        return java.util.Arrays.copyOf(bytes, index);
      }
    }
    return bytes;
  }

  /** The handle type's out_filter: clean_to_raw_bytes (strlen) or binary_to_raw_bytes (utils.cc:673, :708). */
  private static byte @Nullable [] outFilter(Handle handle, StringValue value) {
    byte[] bytes = untilNul(value.bytes());
    return handle.mode.binary ? decodeBinary(bytes) : bytes;
  }

  private static MooValue inFilter(Handle handle, byte[] raw) {
    return StringValue.of(filterBytes(handle, raw));
  }

  /** The handle type's in_filter: raw_bytes_to_clean or raw_bytes_to_binary (utils.cc:660, :695). */
  private static byte[] filterBytes(Handle handle, byte[] raw) {
    return handle.mode.binary ? encodeBinary(raw) : clean(raw);
  }

  private static byte[] clean(byte[] raw) {
    ByteArrayOutputStream output = new ByteArrayOutputStream(raw.length);
    for (byte current : raw) {
      int value = Byte.toUnsignedInt(current);
      if ((value >= 0x21 && value <= 0x7e) || value == ' ') {
        output.write(value);
      }
    }
    return output.toByteArray();
  }

  private static byte[] encodeBinary(byte[] raw) {
    ByteArrayOutputStream output = new ByteArrayOutputStream(raw.length);
    for (byte current : raw) {
      int value = Byte.toUnsignedInt(current);
      if (value != '~' && ((value >= 0x21 && value <= 0x7e) || value == ' ')) {
        output.write(value);
      } else {
        output.write('~');
        output.write(Character.toUpperCase(Character.forDigit(value >>> 4, 16)));
        output.write(Character.toUpperCase(Character.forDigit(value & 0x0f, 16)));
      }
    }
    return output.toByteArray();
  }

  private static byte @Nullable [] decodeBinary(byte[] encoded) {
    ByteArrayOutputStream output = new ByteArrayOutputStream(encoded.length);
    for (int index = 0; index < encoded.length; index++) {
      int value = Byte.toUnsignedInt(encoded[index]);
      if (value != '~') {
        output.write(value);
        continue;
      }
      if (index + 2 >= encoded.length) {
        return null;
      }
      int high = hexDigit(encoded[++index]);
      int low = hexDigit(encoded[++index]);
      if (high < 0 || low < 0) {
        return null;
      }
      output.write(high << 4 | low);
    }
    return output.toByteArray();
  }

  private static int hexDigit(byte value) {
    int c = Character.toUpperCase(Byte.toUnsignedInt(value));
    if (c >= '0' && c <= '9') {
      return c - '0';
    }
    return c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
  }

  /** strindex(..., case_counts = 0) (utils.cc:554): strncasecmp in the C locale. */
  private static boolean contains(byte[] haystack, byte[] needle) {
    if (needle.length == 0) {
      return true;
    }
    for (int start = 0; start <= haystack.length - needle.length; start++) {
      boolean found = true;
      for (int offset = 0; offset < needle.length; offset++) {
        if (lower(haystack[start + offset]) != lower(needle[offset])) {
          found = false;
          break;
        }
      }
      if (found) {
        return true;
      }
    }
    return false;
  }

  private static int lower(byte value) {
    int c = Byte.toUnsignedInt(value);
    return c >= 'A' && c <= 'Z' ? c + ('a' - 'A') : c;
  }

  private static Set<PosixFilePermission> permissions(int mode) {
    Set<PosixFilePermission> result = EnumSet.noneOf(PosixFilePermission.class);
    addPermissions(result, mode >> 6 & 7, PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
    addPermissions(result, mode >> 3 & 7, PosixFilePermission.GROUP_READ,
        PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE);
    addPermissions(result, mode & 7, PosixFilePermission.OTHERS_READ,
        PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE);
    return result;
  }

  private static void addPermissions(
      Set<PosixFilePermission> target,
      int bits,
      PosixFilePermission read,
      PosixFilePermission write,
      PosixFilePermission execute) {
    if ((bits & 4) != 0) target.add(read);
    if ((bits & 2) != 0) target.add(write);
    if ((bits & 1) != 0) target.add(execute);
  }

  private static String modeString(Set<PosixFilePermission> permissions) {
    int mode = 0;
    if (permissions.contains(PosixFilePermission.OWNER_READ)) mode |= 0400;
    if (permissions.contains(PosixFilePermission.OWNER_WRITE)) mode |= 0200;
    if (permissions.contains(PosixFilePermission.OWNER_EXECUTE)) mode |= 0100;
    if (permissions.contains(PosixFilePermission.GROUP_READ)) mode |= 0040;
    if (permissions.contains(PosixFilePermission.GROUP_WRITE)) mode |= 0020;
    if (permissions.contains(PosixFilePermission.GROUP_EXECUTE)) mode |= 0010;
    if (permissions.contains(PosixFilePermission.OTHERS_READ)) mode |= 0004;
    if (permissions.contains(PosixFilePermission.OTHERS_WRITE)) mode |= 0002;
    if (permissions.contains(PosixFilePermission.OTHERS_EXECUTE)) mode |= 0001;
    return String.format(Locale.ROOT, "%03o", mode);
  }

  private static long seconds(FileTime time) {
    return time.toMillis() / 1_000;
  }

  private static long integer(MooValue value) {
    return ((IntegerValue) value).value();
  }

  private static String text(MooValue value) {
    return ((StringValue) value).text();
  }

  private static BuiltinResult string(String value) {
    return BuiltinResult.value(StringValue.of(value));
  }

  /** file_raise_errno (fileio.cc:243): errno 0 is "End of file". */
  private BuiltinResult raiseErrno(String value) {
    String message = errno.message;
    return message == null ? fileError("End of file", "End of file") : fileError(message, value);
  }

  private static BuiltinResult osError(IOException failure, String value) {
    return fileError(StdioFile.strerror(failure), value);
  }

  /** file_make_error (fileio.cc:227). */
  private static BuiltinResult fileError(String message, String value) {
    return BuiltinResult.raised(ErrorValue.E_FILE, StringValue.of(message), StringValue.of(value));
  }

  /** file_raise_notokfilename (fileio.cc:259). */
  private static BuiltinResult invalidPathname(String name) {
    return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Invalid pathname"), StringValue.of(name));
  }

  private static BuiltinResult invalidHandle(MooValue handle) {
    return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Invalid FHANDLE"), handle);
  }

  private static BuiltinResult writeOnly(MooValue handle) {
    return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("File is open write-only"), handle);
  }

  private static BuiltinResult readOnly(MooValue handle) {
    return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("File is open read-only"), handle);
  }

  private static BuiltinResult invalidBinary(MooValue handle) {
    return BuiltinResult.raised(ErrorValue.E_INVARG, StringValue.of("Invalid binary string"), handle);
  }

  /** A stat buffer; the permission bits are null on a host without POSIX permissions. */
  private record FileInfo(
      long size, String type, @Nullable String permissions, long access, long modify, long change) {
    String mode() throws IOException {
      if (permissions == null) {
        throw new ErrnoException("Operation not supported");
      }
      return permissions;
    }
  }

  /** One builtin's view of a stat buffer. */
  @FunctionalInterface
  private interface StatView {
    MooValue apply(FileInfo info) throws IOException;
  }

  /** One file_table entry (fileio.cc:59); the stream is null only while fopen runs. */
  private record Handle(String name, Path path, Mode mode, @Nullable StdioFile file) {
    @Override
    public StdioFile file() {
      return java.util.Objects.requireNonNull(file, "file");
    }
  }

  /** file_modestr_to_mode (fileio.cc:172). */
  private record Mode(char operation, boolean read, boolean write, boolean binary, boolean flush) {
    private static @Nullable Mode parse(String source) {
      if (source.length() != 4) {
        return null;
      }
      char operation = source.charAt(0);
      char plus = source.charAt(1);
      char type = source.charAt(2);
      char flushing = source.charAt(3);
      if ((operation != 'r' && operation != 'w' && operation != 'a')
          || (plus != '+' && plus != '-')
          || (type != 't' && type != 'b')
          || (flushing != 'f' && flushing != 'n')) {
        return null;
      }
      return new Mode(
          operation,
          operation == 'r' || plus == '+',
          operation != 'r' || plus == '+',
          type == 'b',
          flushing == 'f');
    }
  }
}
