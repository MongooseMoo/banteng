package world.mongoose.banteng.builtin.family;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/**
 * A buffered stream with the observable behaviour of a glibc 2.36 stdio {@code FILE}, the stream
 * type behind every ToastStunt file handle (fileio.cc fopen/getline/fread/fwrite/fseek). Each
 * method ports the libio function named in its comment; field names follow libio's FILE pointers,
 * held as indices into {@link #buf}.
 */
final class StdioFile {
  /** filedoalloc.c: st_blksize when below BUFSIZ; ext4 reports 4096. */
  static final int BUFFER_SIZE = 4096;

  static final int SEEK_SET = 0;
  static final int SEEK_CUR = 1;
  static final int SEEK_END = 2;

  private static final int EOF = -1;
  private static final long POS_BAD = -1;

  /** The C library's errno, as its strerror() text; null is errno 0. */
  static final class Errno {
    @Nullable String message;
  }

  /** An OS-level failure with its strerror() text. */
  static final class ErrnoException extends IOException {
    private static final long serialVersionUID = 1L;
    private final String strerror;

    ErrnoException(String strerror) {
      super(strerror);
      this.strerror = strerror;
    }
  }

  /** The strerror() text Linux gives for the errno behind a Java file-system failure. */
  static String strerror(IOException failure) {
    if (failure instanceof ErrnoException errno) {
      return errno.strerror;
    }
    if (failure instanceof NoSuchFileException) {
      return "No such file or directory";
    }
    if (failure instanceof FileAlreadyExistsException) {
      return "File exists";
    }
    if (failure instanceof DirectoryNotEmptyException) {
      return "Directory not empty";
    }
    if (failure instanceof NotDirectoryException) {
      return "Not a directory";
    }
    if (failure instanceof AccessDeniedException) {
      return "Permission denied";
    }
    if (failure instanceof AtomicMoveNotSupportedException) {
      return "Invalid cross-device link";
    }
    if (failure instanceof FileSystemException system && system.getReason() != null) {
      return system.getReason();
    }
    return "Input/output error";
  }

  /** The file descriptor under the stream: read(2), write(2), lseek(2), fstat(2), close(2). */
  interface Descriptor {
    /** Returns the count read, zero at end of file. */
    int read(byte[] target, int offset, int length) throws IOException;

    void write(byte[] source, int offset, int length) throws IOException;

    long seek(long offset, int whence) throws IOException;

    boolean regular();

    long size() throws IOException;

    void close() throws IOException;
  }

  /** A regular file; O_APPEND moves to the end before each write. */
  static final class ChannelDescriptor implements Descriptor {
    private final FileChannel channel;
    private final boolean append;
    private final boolean regular;

    ChannelDescriptor(FileChannel channel, boolean append, boolean regular) {
      this.channel = channel;
      this.append = append;
      this.regular = regular;
    }

    @Override
    public int read(byte[] target, int offset, int length) throws IOException {
      int count = channel.read(ByteBuffer.wrap(target, offset, length));
      return Math.max(count, 0);
    }

    @Override
    public void write(byte[] source, int offset, int length) throws IOException {
      if (append) {
        channel.position(channel.size());
      }
      ByteBuffer data = ByteBuffer.wrap(source, offset, length);
      while (data.hasRemaining()) {
        channel.write(data);
      }
    }

    @Override
    public long seek(long offset, int whence) throws IOException {
      long base = whence == SEEK_SET ? 0 : whence == SEEK_CUR ? channel.position() : channel.size();
      long target;
      try {
        target = Math.addExact(base, offset);
      } catch (ArithmeticException overflow) {
        throw new ErrnoException("Value too large for defined data type");
      }
      if (target < 0) {
        throw new ErrnoException("Invalid argument");
      }
      channel.position(target);
      return target;
    }

    @Override
    public boolean regular() {
      return regular;
    }

    @Override
    public long size() throws IOException {
      return channel.size();
    }

    @Override
    public void close() throws IOException {
      channel.close();
    }
  }

  /** A directory opened read-only: Linux allows the open, and read(2) fails with EISDIR. */
  static final class DirectoryDescriptor implements Descriptor {
    private long position;

    @Override
    public int read(byte[] target, int offset, int length) throws IOException {
      throw new ErrnoException("Is a directory");
    }

    @Override
    public void write(byte[] source, int offset, int length) throws IOException {
      throw new ErrnoException("Bad file descriptor");
    }

    @Override
    public long seek(long offset, int whence) throws IOException {
      long base = whence == SEEK_SET ? 0 : whence == SEEK_CUR ? position : -1;
      if (base < 0 || offset < -base) {
        throw new ErrnoException("Invalid argument");
      }
      position = base + offset;
      return position;
    }

    @Override
    public boolean regular() {
      return false;
    }

    @Override
    public long size() {
      return 0;
    }

    @Override
    public void close() {}
  }

  private final Descriptor fd;
  private final Errno errno;
  private final boolean noReads;
  private final boolean noWrites;
  private final boolean appending;
  private boolean putting;
  private boolean eofSeen;
  private boolean errSeen;
  private final byte[] buf = new byte[BUFFER_SIZE];
  private boolean allocated;
  private int readBase;
  private int readPtr;
  private int readEnd;
  private int writeBase;
  private int writePtr;
  private int writeEnd;
  private long offset = POS_BAD;

  /**
   * Wraps an open descriptor with fopen()'s mode flags. An "a" stream without "+" has already been
   * positioned at the end by _IO_file_open (fileops.c:195-204); the caller does that seek.
   */
  StdioFile(Descriptor fd, Errno errno, boolean noReads, boolean noWrites, boolean appending) {
    this.fd = fd;
    this.errno = errno;
    this.noReads = noReads;
    this.noWrites = noWrites;
    this.appending = appending;
  }

  // ---- public stdio surface -------------------------------------------------------------

  /** getline(3) (iogetdelim.c): the line with its delimiter, or null for -1. */
  byte @Nullable [] getline() {
    if (errSeen) {
      return null;
    }
    int len = readEnd - readPtr;
    if (len <= 0) {
      if (underflow() == EOF) {
        return null;
      }
      len = readEnd - readPtr;
    }
    ByteArrayOutputStream line = new ByteArrayOutputStream();
    while (true) {
      int newline = -1;
      for (int index = readPtr; index < readPtr + len; index++) {
        if (buf[index] == '\n') {
          newline = index;
          break;
        }
      }
      if (newline >= 0) {
        len = newline - readPtr + 1;
      }
      line.write(buf, readPtr, len);
      readPtr += len;
      if (newline >= 0 || underflow() == EOF) {
        break;
      }
      len = readEnd - readPtr;
    }
    return line.toByteArray();
  }

  /** fputs(3) (iofputs.c) of bytes the caller has already cut at strlen(). */
  int fputs(byte[] text) {
    return xsputn(text, 0, text.length) == text.length ? 1 : EOF;
  }

  /** fputc(3) via _IO_putc_unlocked. */
  int fputc(int ch) {
    if (writePtr >= writeEnd) {
      return overflow(ch & 0xff);
    }
    buf[writePtr++] = (byte) ch;
    return ch & 0xff;
  }

  /** fwrite(data, 1, length, fp) (iofwrite.c). */
  long fwrite(byte[] data) {
    if (data.length == 0) {
      return 0;
    }
    long written = xsputn(data, 0, data.length);
    return written == data.length || written == EOF ? data.length : written;
  }

  /** fread(target, 1, length, fp) (iofread.c). */
  int fread(byte[] target, int length) {
    if (length == 0) {
      return 0;
    }
    return xsgetn(target, length);
  }

  /** fflush(3) (iofflush.c). */
  int fflush() {
    return sync() != 0 ? EOF : 0;
  }

  /** fseek(3): _IO_fseek. */
  int fseek(long position, int whence) {
    return seekoff(position, whence) == POS_BAD ? EOF : 0;
  }

  /** ftell(3) (ioftell.c). */
  long ftell() {
    long position = doFtell();
    if (position == POS_BAD) {
      if (errno.message == null) {
        errno.message = "Input/output error";
      }
      return -1;
    }
    return position;
  }

  /** rewind(3) (rewind.c). */
  void rewind() {
    seekoff(0, SEEK_SET);
    eofSeen = false;
    errSeen = false;
  }

  /** feof(3). */
  boolean feof() {
    return eofSeen;
  }

  /** fclose(3): _IO_new_file_close_it (fileops.c:127). */
  int fclose() {
    int writeStatus = !noWrites && putting ? doFlush() : 0;
    int closeStatus = 0;
    try {
      fd.close();
    } catch (IOException failure) {
      errno.message = strerror(failure);
      closeStatus = EOF;
    }
    allocated = false;
    return closeStatus != 0 ? closeStatus : writeStatus;
  }

  // ---- system calls ----------------------------------------------------------------------

  private int sysRead(byte[] target, int targetOffset, int length) {
    try {
      return fd.read(target, targetOffset, length);
    } catch (IOException failure) {
      errno.message = strerror(failure);
      return EOF;
    }
  }

  private long sysSeek(long position, int whence) {
    try {
      return fd.seek(position, whence);
    } catch (IOException failure) {
      errno.message = strerror(failure);
      return POS_BAD;
    }
  }

  /** _IO_new_file_write (fileops.c:1172). */
  private long sysWrite(byte[] data, int dataOffset, int length) {
    int written = length;
    try {
      fd.write(data, dataOffset, length);
    } catch (IOException failure) {
      errno.message = strerror(failure);
      errSeen = true;
      written = 0;
    }
    if (offset >= 0) {
      offset += written;
    }
    return written;
  }

  // ---- libio internals -------------------------------------------------------------------

  private void doallocbuf() {
    if (!allocated) {
      allocated = true;
    }
  }

  private void setg(int base, int ptr, int end) {
    readBase = base;
    readPtr = ptr;
    readEnd = end;
  }

  private void setp(int base, int end) {
    writeBase = base;
    writePtr = base;
    writeEnd = end;
  }

  /** new_do_write (fileops.c:430). */
  private long newDoWrite(byte[] data, int dataOffset, int toDo) {
    if (appending) {
      offset = POS_BAD;
    } else if (readEnd != writeBase) {
      long newPosition = sysSeek(writeBase - readEnd, SEEK_CUR);
      if (newPosition == POS_BAD) {
        return 0;
      }
      offset = newPosition;
    }
    long count = sysWrite(data, dataOffset, toDo);
    setg(0, 0, 0);
    writeBase = 0;
    writePtr = 0;
    writeEnd = BUFFER_SIZE;
    return count;
  }

  /** _IO_new_do_write over the buffer's own bytes. */
  private int doWrite(int from, int toDo) {
    if (toDo == 0) {
      return 0;
    }
    byte[] pending = Arrays.copyOfRange(buf, from, from + toDo);
    return newDoWrite(pending, 0, toDo) == toDo ? 0 : EOF;
  }

  private int doFlush() {
    return doWrite(writeBase, writePtr - writeBase);
  }

  /** _IO_new_file_underflow (fileops.c:460). */
  private int fileUnderflow() {
    if (eofSeen) {
      return EOF;
    }
    if (noReads) {
      errSeen = true;
      errno.message = "Bad file descriptor";
      return EOF;
    }
    if (readPtr < readEnd) {
      return buf[readPtr] & 0xff;
    }
    doallocbuf();
    switchToGetMode();
    setg(0, 0, 0);
    writeBase = 0;
    writePtr = 0;
    writeEnd = 0;
    int count = sysRead(buf, 0, BUFFER_SIZE);
    if (count <= 0) {
      if (count == 0) {
        eofSeen = true;
      } else {
        errSeen = true;
        count = 0;
      }
    }
    readEnd += count;
    if (count == 0) {
      offset = POS_BAD;
      return EOF;
    }
    if (offset != POS_BAD) {
      offset += count;
    }
    return buf[readPtr] & 0xff;
  }

  /** __underflow (genops.c:268). */
  private int underflow() {
    if (putting && switchToGetMode() == EOF) {
      return EOF;
    }
    if (readPtr < readEnd) {
      return buf[readPtr] & 0xff;
    }
    return fileUnderflow();
  }

  /** _IO_switch_to_get_mode (genops.c:163). */
  private int switchToGetMode() {
    if (writePtr > writeBase && overflow(EOF) == EOF) {
      return EOF;
    }
    readBase = 0;
    if (writePtr > readEnd) {
      readEnd = writePtr;
    }
    readPtr = writePtr;
    writeBase = readPtr;
    writePtr = readPtr;
    writeEnd = readPtr;
    putting = false;
    return 0;
  }

  /** _IO_new_file_overflow (fileops.c:730); the stream is fully buffered. */
  private int overflow(int ch) {
    if (noWrites) {
      errSeen = true;
      errno.message = "Bad file descriptor";
      return EOF;
    }
    if (!putting || !allocated) {
      if (!allocated) {
        doallocbuf();
        setg(0, 0, 0);
      }
      if (readPtr == BUFFER_SIZE) {
        readEnd = 0;
        readPtr = 0;
      }
      writePtr = readPtr;
      writeBase = writePtr;
      writeEnd = BUFFER_SIZE;
      readBase = readEnd;
      readPtr = readEnd;
      putting = true;
    }
    if (ch == EOF) {
      return doWrite(writeBase, writePtr - writeBase);
    }
    if (writePtr == BUFFER_SIZE && doFlush() == EOF) {
      return EOF;
    }
    buf[writePtr++] = (byte) ch;
    return ch;
  }

  /** _IO_new_file_xsputn (fileops.c:1196); returns EOF (-1) where libio returns (size_t) EOF. */
  private long xsputn(byte[] data, int dataOffset, int n) {
    if (n <= 0) {
      return 0;
    }
    int s = dataOffset;
    int toDo = n;
    int count = writeEnd > writePtr ? writeEnd - writePtr : 0;
    if (count > 0) {
      if (count > toDo) {
        count = toDo;
      }
      System.arraycopy(data, s, buf, writePtr, count);
      writePtr += count;
      s += count;
      toDo -= count;
    }
    if (toDo > 0) {
      if (overflow(EOF) == EOF) {
        return toDo == 0 ? EOF : (long) n - toDo;
      }
      int doWrite = toDo - toDo % BUFFER_SIZE;
      if (doWrite > 0) {
        long written = newDoWrite(data, s, doWrite);
        toDo -= (int) written;
        if (written < doWrite) {
          return (long) n - toDo;
        }
      }
      if (toDo > 0) {
        toDo -= defaultXsputn(data, s + doWrite, toDo);
      }
    }
    return (long) n - toDo;
  }

  /** _IO_default_xsputn (genops.c:370). */
  private int defaultXsputn(byte[] data, int dataOffset, int n) {
    int s = dataOffset;
    int more = n;
    if (more <= 0) {
      return 0;
    }
    while (true) {
      if (writePtr < writeEnd) {
        int count = Math.min(writeEnd - writePtr, more);
        System.arraycopy(data, s, buf, writePtr, count);
        writePtr += count;
        s += count;
        more -= count;
      }
      if (more == 0 || overflow(data[s++] & 0xff) == EOF) {
        break;
      }
      more--;
    }
    return n - more;
  }

  /** _IO_file_xsgetn (fileops.c:1271). */
  private int xsgetn(byte[] target, int n) {
    int want = n;
    int s = 0;
    doallocbuf();
    while (want > 0) {
      int have = readEnd - readPtr;
      if (want <= have) {
        System.arraycopy(buf, readPtr, target, s, want);
        readPtr += want;
        want = 0;
      } else {
        if (have > 0) {
          System.arraycopy(buf, readPtr, target, s, have);
          s += have;
          want -= have;
          readPtr += have;
        }
        if (want < BUFFER_SIZE) {
          if (underflow() == EOF) {
            break;
          }
          continue;
        }
        setg(0, 0, 0);
        setp(0, 0);
        int count = want - want % BUFFER_SIZE;
        count = sysRead(target, s, count);
        if (count <= 0) {
          if (count == 0) {
            eofSeen = true;
          } else {
            errSeen = true;
          }
          break;
        }
        s += count;
        want -= count;
        if (offset != POS_BAD) {
          offset += count;
        }
      }
    }
    return n - want;
  }

  /** _IO_new_file_sync (fileops.c:791). */
  private int sync() {
    if (writePtr > writeBase && doFlush() != 0) {
      return EOF;
    }
    int retval = 0;
    int delta = readPtr - readEnd;
    if (delta != 0) {
      long newPosition = sysSeek(delta, SEEK_CUR);
      if (newPosition != POS_BAD) {
        readEnd = readPtr;
      } else {
        retval = EOF;
      }
    }
    if (retval != EOF) {
      offset = POS_BAD;
    }
    return retval;
  }

  /** do_ftell (fileops.c:840). */
  private long doFtell() {
    long result;
    long adjust = 0;
    if (allocated) {
      boolean unflushedWrites = writePtr > writeBase;
      if (unflushedWrites && appending) {
        result = sysSeek(0, SEEK_END);
        if (result == POS_BAD) {
          return POS_BAD;
        }
        offset = result;
      }
      if (!unflushedWrites) {
        adjust -= readEnd - readPtr;
      } else if (appending) {
        adjust += writePtr - writeBase;
      } else {
        adjust += writePtr - readEnd;
      }
    }
    result = offset != POS_BAD ? offset : sysSeek(0, SEEK_CUR);
    if (result == POS_BAD) {
      return POS_BAD;
    }
    result += adjust;
    if (result < 0) {
      errno.message = "Invalid argument";
      return POS_BAD;
    }
    return result;
  }

  /** _IO_new_file_seekoff (fileops.c:899) with mode != 0. */
  private long seekoff(long position, int whence) {
    long target = position;
    int dir = whence;
    boolean mustBeExact = readBase == readEnd && writeBase == writePtr;
    boolean wasWriting = writePtr > writeBase || putting;
    if (wasWriting && switchToGetMode() != 0) {
      return POS_BAD;
    }
    if (!allocated) {
      doallocbuf();
      setp(0, 0);
      setg(0, 0, 0);
    }
    boolean dumb = false;
    switch (dir) {
      case SEEK_CUR -> {
        target -= readEnd - readPtr;
        if (offset == POS_BAD) {
          dumb = true;
        } else {
          target += offset;
          if (target < 0) {
            errno.message = "Invalid argument";
            return POS_BAD;
          }
          dir = SEEK_SET;
        }
      }
      case SEEK_END -> {
        long size = -1;
        if (fd.regular()) {
          try {
            size = fd.size();
          } catch (IOException failure) {
            size = -1;
          }
        }
        if (size >= 0) {
          target += size;
          dir = SEEK_SET;
        } else {
          dumb = true;
        }
      }
      default -> {}
    }
    if (!dumb) {
      if (offset != POS_BAD) {
        long startOffset = offset - readEnd;
        if (target >= startOffset && target < offset) {
          setg(0, (int) (target - startOffset), readEnd);
          setp(0, 0);
          eofSeen = false;
          if (offset >= 0) {
            sysSeek(offset, SEEK_SET);
          }
          return target;
        }
      }
      if (!noReads) {
        long newOffset = target & ~((long) BUFFER_SIZE - 1);
        long delta = target - newOffset;
        if (delta > BUFFER_SIZE) {
          newOffset = target;
          delta = 0;
        }
        long result = sysSeek(newOffset, SEEK_SET);
        if (result < 0) {
          return POS_BAD;
        }
        int count;
        if (delta == 0) {
          count = 0;
        } else {
          count = sysRead(buf, 0, mustBeExact ? (int) delta : BUFFER_SIZE);
          if (count < delta) {
            target = count == EOF ? delta : delta - count;
            dir = SEEK_CUR;
            return dumbSeek(target, dir);
          }
        }
        setg(0, (int) delta, count);
        setp(0, 0);
        offset = result + count;
        eofSeen = false;
        return target;
      }
    }
    return dumbSeek(target, dir);
  }

  private long dumbSeek(long target, int dir) {
    long result = sysSeek(target, dir);
    if (result != POS_BAD) {
      eofSeen = false;
      offset = result;
      setg(0, 0, 0);
      setp(0, 0);
    }
    return result;
  }
}
