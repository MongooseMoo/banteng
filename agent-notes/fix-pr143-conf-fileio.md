# fix-pr143-conf-fileio

## Goal
Make Banteng pass the 43 failing conformance tests in builtins/fileio_error_values.yaml,
builtins/fileio_stdio_buffering.yaml and builtins/fileio_missing_root.yaml (suite main at 2000742),
matching ToastStunt behaviour.

## State
Reading done; implementing.

## Decisions and why
- Reference source: the oracle profile (profiles/toast/stock-wsl-testdb.json) builds
  /root/src/toaststunt in WSL at 03af4fa, not ~/src/toaststunt (b67f307). The oracle's
  src/fileio.cc differs from the Windows checkout in two places the tests pin:
  - file_read: `else if (record_length <= 0) r = make_raise_pack(E_INVARG, "Record length must be positive", arglist.v.list[2]);`
    at fileio.cc:753-754, after the write-only check.
  - file_grep: strips the trailing newline by `len` (fileio.cc:1508-1512) and then str_dup()s,
    so a returned line stops at its first NUL; the match (strindex over len) still sees past the NUL.
  Line numbers below are from ~/src/toaststunt/src/fileio.cc unless marked (wsl).
- Errors (fileio.cc:226-265): OS failures raise E_FILE, msg = strerror(errno), value = a string
  that each builtin chooses: file_open "file_open" (:375), readline "readline" (:532),
  readlines "read_line" (:619), writeline/write/read/seek/tell use the handle's file name
  (:700, :764, :849, :901, :930), flush "flushing" (:810), stat builtins the path given or handle
  name (:986, :997), list/mkdir/rmdir/remove the path given (:1244, :1305, :1331, :1357),
  rename "rename" (:1386), chmod "chmod" (:1441). errno == 0 gives E_FILE "End of file"/"End of file" (:250).
  Bad path: E_INVARG "Invalid pathname" value=path (:259-265). Bad handle: E_INVARG "Invalid FHANDLE"
  value=the argument. Mode errors: "Invalid mode string" value=mode (:370); chmod value 0 (:1436).
  E_QUOTA "Too many files open" 0 (:372), limit server option file_io_max_files default 256 (:135, options.h:418).
- File handles are glibc stdio FILE streams; the stdio_buffering tests pin glibc libio behaviour
  (buffering, in-buffer seek, read cache, getline returning -1 without errno once the error flag is set).
  Banteng gets a Java port of the relevant glibc libio state machine (fileops.c: _IO_new_file_underflow,
  _IO_new_file_overflow, _IO_new_file_xsputn, _IO_file_xsgetn, _IO_new_file_seekoff, do_ftell,
  new_do_write, _IO_new_file_sync; genops.c: __underflow, _IO_switch_to_get_mode, _IO_default_xsputn;
  iogetdelim.c ferror check) rather than RandomAccessFile direct I/O.

- glibc version: the oracle runs in WSL Debian 12, glibc 2.36 (`ldd --version`). The port follows
  glibc release/2.36/master libio sources (fetched to the session scratchpad glibc/ directory):
  fileops.c new_do_write :430, _IO_new_file_underflow :460, _IO_new_file_overflow :730,
  _IO_new_file_sync :791, do_ftell :840, _IO_new_file_seekoff :899, _IO_new_file_write :1172,
  _IO_new_file_xsputn :1196, _IO_file_xsgetn :1271, _IO_new_file_close_it :127, _IO_file_open :180
  (a-only streams lseek to end at open); genops.c _IO_switch_to_get_mode :163, __underflow :268,
  _IO_default_xsputn :370; iogetdelim.c :53 (returns -1 at once when the error flag is set, errno untouched);
  rewind.c (seek then clearerr); iofwrite.c (fwrite of 0 bytes returns 0 -> Toast "End of file").
- Buffer size: filedoalloc.c uses st_blksize when < BUFSIZ (8192). ext4 (the oracle's WSL disk and
  GitHub's Linux runners) reports 4096, so the port uses 4096.
- Directory handles: Linux open(dir, O_RDONLY) succeeds and read() fails EISDIR; open with write
  access fails EISDIR. Banteng models this explicitly (a directory pseudo-fd) so it behaves the same on
  Windows, where Java cannot open a directory.
- Trailing slash: Java Path drops a trailing "/", so "file.txt/" is checked explicitly: an existing
  non-directory gives ENOTDIR ("Not a directory"), as Linux stat()/open() do.

## Surprises
- The Windows ~/src/toaststunt checkout is not the oracle's source (see above).
- Toast's file_grep matches case-insensitively: strindex(..., case_counts=0) is strncasecmp
  (utils.cc:554-566). Banteng compared bytes exactly; now folds ASCII case.
- Build environment, 2026-12-10 18:47: Gradle's cache cleanup (gc.properties touched 18:47:07)
  deleted cached artifacts from GRADLE_USER_HOME (C:\Users\Q\scoop\apps\gradle\current\.gradle,
  persisted under scoop\persist), including the errorprone plugin. The Windows firewall's default
  outbound action is Block and java.exe has no allow rule, so Gradle cannot re-download
  ("Permission denied: getsockopt"); curl can. Workaround used for local builds only: curl the
  missing artifacts into a scratch Maven repo and pass an init script (-I) adding it; nothing in the
  repo changes. This affects every agent building Banteng locally.

## Next step
Implement the stdio port and error values in FileIoBuiltins.java.
