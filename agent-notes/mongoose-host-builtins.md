# Mongoose host builtins: exec and read_http

Worktree: C:/Users/Q/code/banteng/.claude/worktrees/agent-afba73750ed898eec
(The brief named the main-checkout path; the harness confines this agent to the worktree, so the note lives at agent-notes/mongoose-host-builtins.md in the worktree.)

## Goal
Implement exec and read_http in Banteng to match ToastStunt, so mongoose.db.new can call them.

## Findings

### Reference (ToastStunt, C:/Users/Q/src/toaststunt/src)
- exec: exec.cc:356-500 bf_exec, :288-354 exec_waiter_suspender, :539-575 deal_with_child_exit (result {code, stdout, stderr} via raw_bytes_to_binary), registration exec.cc:584 `register_function("exec", 1, 3, bf_exec, TYPE_LIST, TYPE_STR, TYPE_LIST)`. Exit code is WEXITSTATUS (server.cc:428-445). Executables dir: options.h:402 EXEC_SUBDIR "executables/", options.h:403 EXEC_MAX_PROCESSES 256. exec.cc is in CMakeLists.txt:226 (compiled in).
- exec check order: list elements all strings else E_INVARG; empty list E_INVARG; cmd "" or starts with "/" or starts ".." or contains "/." or "./" -> raise(E_INVARG, "Invalid path", 0); env elements non-string -> E_INVARG; stdin not valid binary string or contains ~00 -> E_INVARG; then non-wizard -> E_PERM; stat fails -> raise(E_INVARG,"Does not exist",0); not regular file -> raise(E_INVARG,"Is not a file",0). Child env = "PATH=/bin:/usr/bin" + caller env entries. Process table full -> E_QUOTA; fork fail or stdin write fail -> E_EXEC (raised at suspend time).
- read_http: execute.cc:3636-3673 bf_read_http, registration execute.cc:3799 `register_function("read_http", 1, 2, bf_read_http, TYPE_STR, TYPE_OBJ)`. Mode compared case-insensitively ("request"/"response") else E_INVARG; permissions identical to read(). Suspension: tasks.cc:1385-1422 make_http_task (E_INVARG if no tqueue, already reading, or out of input). Parsing: tasks.cc:1458-1615 callbacks, tasks.cc:1693-1748 per-input feed into joyent http_parser; result map keys method|status, uri, headers, body; "error" -> {errno name, description}; "upgrade" -> 1; invalid binary input -> 0; disconnect while waiting -> E_INVARG (tasks.cc:1656-1670).
- Barn (C:/Users/Q/code/barn/builtins/system.go:148, network.go) diverges from Toast (exec string form, E_TYPE for non-string elements, hand-written HTTP parser); not used as reference.
- HTTP parser: Toast vendors joyent http_parser 1.0 (http_parser.c, 1776 lines, include/http_parser.h; HTTP_PARSER_STRICT=1, HTTP_MAX_HEADER_SIZE 80*1024). read_http's error names/descriptions, header folding, chunked decoding, upgrade and the "second message in the same input chunk overwrites result" behaviour all come from this state machine plus the tasks.cc callbacks, so the port is a literal translation of http_parser.c and tasks.cc:1458-1615.
- Line-mode input (non-binary connection) is fed to the parser exactly as the input line string (no CR/LF re-added), via binary_to_raw_bytes; an invalid binary string yields result 0 (tasks.cc:1696-1709).
### Banteng side (survey)
- read() suspension: ConnectionBuiltins.java:55 registers read; runtime/ConnectionIo.java read() returns BuiltinResult.hostWork(new ReadWait(...)) waiting on a CompletableFuture registered via AttemptContext.readRegistrations -> ConnectionIo.registerReads -> pendingReads; input delivered by MooRuntime.java:1663 deliverPendingRead. PublicationScheduler.java:1106 parks ReadWait off the thread pool.
- Host-work tasks: PublicationScheduler.java:1106 runs ReadWait on a virtual thread (not the bounded pool); other HostWork goes to the pool (E_QUOTA when backgroundWorkers == 0). TaskRegistry.registerHost lists reading tasks like Toast list_for_reading_task and other host work as "waiting on thread N". Toast lists exec tasks through exec_waiter_enumerator with status string = the full cmd path ("executables/<cmd>") and no variables (tasks.cc:2474-2486 listing_closure), kill permission = progr_of_cur_verb (tasks.cc:2662-2676). Toast does NOT kill the child process on kill_task: it marks TWS_KILL and keeps draining/reaping (exec.cc:137-162, 568-571).
- Banteng binary socket input (server/MooServer.java:171-176) passes raw Latin-1 text to receiveLine, while Toast (network.cc:547-548) passes raw_bytes_to_binary(buffer). Checked below whether this affects read_http.
- Toast binary socket input decision: Toast encodes binary input with raw_bytes_to_binary (network.cc:547-548). Banteng's MooServer passes raw Latin-1 text; read_http decodes input with binary_to_raw_bytes semantics, so raw input containing '~' would decode wrongly. Fixing MooServer to encode binary input (it is on read_http's input path).
- Disconnect while read()/read_http() pending: Toast resumes the reader with E_INVARG (tasks.cc:1656-1670); Banteng's pendingReads never completes on close. Fixing in ConnectionIo/MooRuntime.publishAttempt (shared by read and read_http).
- BuiltinCatalogTest.REACHABLE_NAMES must gain "exec" and "read_http".
- Toast release build (profiles/toast/stock-wsl-testdb.json: build-release) compiles http_parser asserts out (NDEBUG), so the port omits them.
- Conformance exec fixtures: moo-conformance-tests/src/moo_conformance/_exec_fixtures (POSIX sh scripts plus .bat twins), installed by server.py:706-724 into <server cwd>/executables. Barn resolves PATHEXT siblings on Windows (barn/builtins/system.go:342-366) and rewrites CRLF to LF (system.go:431-436); Toast has no Windows exec at all.
- Windows host adaptation chosen (not Toast behaviour, Toast has no Windows build of exec.cc): Toast's exact-name validation unchanged; at launch on Windows a PATHEXT sibling (<name>.COM/.EXE/.BAT/.CMD) is preferred when present, and the child's PATH entry is %SystemRoot%\System32;%SystemRoot% plus SystemRoot instead of /bin:/usr/bin. Output bytes are not rewritten (no CRLF->LF), so the .bat fixture with echo returns ~0D~0A on Windows.

## Design (as built)
- runtime/HttpParser.java: literal port of Toast http_parser.c 1.0 (strict mode, asserts compiled out like the release build). C tables keep their 128 initialised entries; bytes >= 0x80 read 0 from tokens/normal_url_char/unhex exactly as the zero-filled C arrays do.
- runtime/HttpRead.java: port of tasks.cc:1458-1615 callbacks plus the per-input feed rule of tasks.cc:1693-1748.
- ConnectionIo: read_http shares read()'s registration/pending-read path; a pending read optionally carries an HttpRead, and delivered input is fed to it, completing only when Toast would resume.
- exec: HostBuiltins.exec validates synchronously in Toast's order, then returns host work typed HostBuiltins.ExecWait; PublicationScheduler parks ExecWait on a virtual thread (like ReadWait, not the bounded pool) and TaskRegistry lists it with Toast's external-queue status string (the command path) and no variables.
- Code written: runtime/HttpParser.java, runtime/HttpRead.java, ConnectionIo (readHttp, PendingRead, failReadsWithoutConnection), MooRuntime (ReadRegistration.http, readHttp host, failReads call), BuiltinHosts.readHttp, ConnectionBuiltins read_http, HostBuiltins exec/ExecWait, BuiltinCatalog registerExec, PublicationScheduler ExecWait parking, TaskRegistry.registerExternal, MooServer binary encoding, BuiltinCatalogTest names.

## Results
- Unit tests (this Windows host, `./gradlew :test --tests ...`): HttpReadTest 10/10 pass, ExecBuiltinTest 5/5 pass, BuiltinCatalogTest 103/107 pass. The 4 failures are cryptPreservesTheStockUnixVectorAndUnsupportedPrefixMarker, missingCryptLibraryDoesNotDisableLibcBuiltins, memoryUsageExposesToastStatmShapeToEveryProgrammer, numbersFamilyMatchesPinnedContractsAndSemantics: they fail on crypt / memory_usage / ctime, which call libc or /proc and get no value on Windows. I changed none of those builtins. Not re-run on Linux here, and not compared against an unmodified checkout (the brief allows gradle only in this worktree).
- profiles/banteng/stock.json: added "feature.exec_support": true. The suite's exec_support probe (moo-conformance-tests targets.py:245) runs only for toaststunt/lambdamoo/moor targets; other targets read the feature from the profile (test_conformance.py _has_feature), so without this key CI skips every exec test gated on exec_support.
- Local conformance runs use scratch copies of profiles/banteng/stock.json and profiles/toast/stock-wsl-testdb.json with fixture_path set to the Windows Test.db and runtime_os "windows" (the profile gate compares top-level keys between oracle and target).
- Conformance on this Windows host (build/install/banteng/bin/banteng.bat, scratch profiles plus feature.tasks/feature.forking in the scratch target profile only). Raw pytest counts per file; each run also includes 2 harness items (capability admission pass, test_task_cpu_seconds: 1 pass, 1 skip "Requires POSIX named pipes"):
  - generated_builtins/exec.yaml: 8 passed, 1 skipped
  - generated_builtins/read_http.yaml: 7 passed, 1 skipped
  - builtins/exec_call_shapes.yaml: 3 passed, 1 skipped
  - builtins/read_http_call_shapes.yaml: 3 passed, 1 skipped
  - builtins/http.yaml: 30 passed, 1 skipped
  - server/prelogin_http.yaml: 3 passed, 1 skipped
  - server/exec_recent_regressions.yaml: 4 passed, 1 skipped
  - server/exec.yaml: 20 passed, 1 failed, 1 skipped. Failure: exec_with_sleep_works expected [0, "1~0A2~0A3~0A", ""], got [0, "1~0D~0A2~0D~0A3~0D~0A", ""], because the Windows fixture test_with_sleep.bat uses echo, which writes CRLF. Toast returns the child's bytes unchanged (exec.cc:178-198, 555-564), so Banteng does not rewrite them; the POSIX fixture (printf '1\n'...) produces the expected value.
  - server/signals_children.yaml: 2 passed, 5 skipped (4 cases need config posix_signals, a POSIX host).
- Conformance on Linux (WSL, Java /opt/java/25, oracle profile profiles/toast/stock-wsl-testdb.json unchanged, scratch target profile = repo stock.json + feature.tasks/forking). Distribution: copy of this worktree's build/install/banteng with libbanteng-signals.so compiled in WSL from src/main/c/signals.c using the build.gradle.kts:41-49 cc flags and added to the jar (the Windows build omits the Linux bridge; ProcessSignals.java:34 requires it). Java classes identical to the Windows run. Raw counts (harness items included, nothing skipped):
  - server/exec.yaml: 22 passed (exec_with_sleep_works passes with the POSIX fixture)
  - server/signals_children.yaml: 7 passed
  - server/exec_recent_regressions.yaml: 5 passed
  - builtins/exec_call_shapes.yaml: 4 passed
  - generated_builtins/exec.yaml: 9 passed
  - builtins/http.yaml: 31 passed
  - server/prelogin_http.yaml: 4 passed
  - builtins/read_http_call_shapes.yaml: 4 passed
  - generated_builtins/read_http.yaml: 8 passed
- Full Banteng unit suite (`./gradlew :test`, Windows): 777 tests, 115 failed. 111 fail with NoSuchFileException for ../moo-conformance-tests/... (tests hardcode the CI sibling checkout path relative to the project dir, e.g. OperationsCommandTest.java:26, FinalizationControlTest.java:30; the worktree has no such sibling). The other 4 are the libc/proc BuiltinCatalogTest cases above. A junction to supply the sibling was refused by the permission system, so those 111 unit tests (they include MooRuntimeTest/MooServerTest/PublicationSchedulerTest) did NOT run here: UNVERIFIED. Coverage for the shared paths I changed (read(), binary input, close handling) comes from the conformance files below instead.

## Unverified / known divergences
- exec: argv[0] is the absolute launch path, not the MOO-supplied command name (Java ProcessBuilder cannot set argv[0]).
- exec: a child killed by a signal reports Java's 128+signal; Toast reports WEXITSTATUS (0) for signalled children.
- exec: stdin is written blocking; Toast writes non-blocking and raises E_EXEC when input exceeds the pipe buffer before the child reads it.
- exec: output is collected to EOF; if the child leaves a descendant holding stdout/stderr open, Banteng waits for that descendant, while Toast returns what is buffered at child exit.
- exec: environment entries without '=' or with an empty name are dropped (ProcessBuilder cannot represent them); Toast passes them to execve.
- exec: a launch failure returns {255, "", "execve: <reason>~0A"}, modelled on Toast's child perror("execve") + exit(-1); the reason text comes from the Java IOException message and may differ from glibc strerror wording.
- exec: no --exec-dir option; the directory is fixed at "executables/" (Toast default EXEC_SUBDIR), like Banteng's fixed "files" root.
- Windows: PATHEXT sibling launch, System32 PATH and backslash/drive-letter path rejection are host adaptations, not Toast behaviour (Toast has no Windows exec).
- read_http: a parse that errors before on_message_begin (80K of leading CR/LF) gets an empty map plus "error"; in Toast mapinsert on TYPE_NONE is undefined.

## Regression check of shared paths (Linux/WSL, same distribution and profiles)
0 failures. builtins/read.yaml 9 passed; builtins/read_call_shapes.yaml 10 passed; generated_builtins/read.yaml 6 passed; builtins/network_matrix.yaml 7 passed, 2 skipped (incompatible with OUTBOUND_NETWORK); builtins/output_byte_accounting.yaml 7 passed; builtins/queued_tasks_waiting_variables.yaml 4 passed; builtins/task_management.yaml 109 passed, 3 skipped (needs builtin finished_tasks); audit/divergence_input_lifecycle_decompile.yaml 7 passed; audit/task_scheduling_toast_oracle.yaml 3 passed, 33 skipped (feature fork not in profile); audit/gap_followups_toast_oracle.yaml 20 passed; server/proxy_delayed_prelude.yaml 5 passed; builtins/server_admin.yaml 138 passed.

## State
Done, uncommitted in the worktree. Not done (not in the brief): commit, push, PR, full conformance suite, and the 111 unit tests that need the sibling ../moo-conformance-tests checkout (see above).

## Round 2: Linux Toast-exact exec (orchestrator request)
Plan: on Linux, exec runs through libc via FFM (new host/PosixExec.java) instead of ProcessBuilder; Windows/other hosts keep ProcessBuilder.
1. argv: posix_spawn with argv[0] = the MOO-supplied command string, path "executables/<cmd>" relative to cwd (exec.cc:387, 418-420, 459-462, 245).
2. exit code: raw waitpid status, code = WEXITSTATUS = (status >> 8) & 0xff, so a signalled child reports 0 (server.cc:426-428).
3. stdin: pipe set O_NONBLOCK and written with write(); any write failure (EAGAIN when the pipe is full, EPIPE; SIGPIPE ignored by the JVM as Toast does at network.cc:1286) -> E_EXEC, slot freed, child left running and reaped (exec.cc:320-329, 342-353).
4. completion: poll on stdout, stderr and a pidfd (pidfd_open, syscall 434); when the child exits, reap it, read what is buffered non-blocking, and resume, not waiting for pipe EOF (exec.cc:539-566 deal_with_child_exit, stdout_readable/stderr_readable :178-198).
5. envp: entries passed byte-for-byte to posix_spawn, so entries without '=' reach the child as execve gives them (exec.cc:465-475).
6. launch failure: posix_spawn reports the child's exec errno; the result is {255, "", "execve: " + strerror(errno) + "\n"} using libc strerror, the same text perror("execve") prints, and exit(-1) -> 255 (exec.cc:245-247). posix_spawn errors EAGAIN/ENOMEM are treated as the fork failing -> E_EXEC (exec.cc:221-224, 308-311).
Scheduler: ExecWait now runs on a platform thread because the native poll would pin a virtual thread's carrier.

### Round 2 as built
- New host/PosixExec.java (libc via FFM: pipe2(O_CLOEXEC), posix_spawn with dup2 file actions onto fds 0/1/2, fcntl O_NONBLOCK, write, poll over stdout/stderr/pidfd, waitpid WNOHANG, strerror). If pidfd_open fails (kernels before 5.3) the exit is checked every 50 ms instead.
- HostBuiltins.exec on Linux: argv = the MOO command list byte-for-byte (argv[0] = "test_io", not the path); envp = "PATH=/bin:/usr/bin" + caller entries byte-for-byte. runPosix maps outcomes: Exited -> {WEXITSTATUS, stdout, stderr}; ExecFailed -> {255, "", "execve: <strerror>~0A"}; ExecError -> E_EXEC. The process-table slot is freed when the child exits or the stdin write fails. Windows and other hosts keep the ProcessBuilder path unchanged.
- PublicationScheduler: ExecWait runs on a daemon platform thread.
- New test host/PosixExecTest.java (@EnabledOnOs(LINUX)): argv[0] via /proc/self/cmdline; exit 7; kill -9 -> 0; env entry without '=' reaches env(1); completion while a background sleep holds stdout (< 4 s); stdin/stdout/stderr round trip; execve ENOENT text "No such file or directory"; 1 MiB stdin -> E_EXEC.
- This supersedes the Linux items in "Unverified / known divergences" above (argv[0], signal exit code, blocking stdin, waiting for EOF, entries without '=', launch-failure wording). The Windows items there still apply.

### Round 2 results
- Unit tests on Linux (WSL, Java 25; JUnit launcher run from a scratch harness against this worktree's compiled classes and the distribution's libs, since gradle runs only on the Windows side of this worktree): PosixExecTest 7/7, ExecBuiltinTest 5/5, HttpReadTest 10/10 (22 run, 0 failed).
- Unit tests on Windows (`./gradlew :test --tests ...`): ExecBuiltinTest 5/5, HttpReadTest 10/10, PosixExecTest 7 skipped (Linux only).
- Conformance on Linux (WSL, rebuilt distribution + Linux signal bridge as before): server/exec.yaml 22 passed; server/signals_children.yaml 7 passed; server/exec_recent_regressions.yaml 5 passed; builtins/exec_call_shapes.yaml 4 passed; generated_builtins/exec.yaml 9 passed.
- Conformance on Windows: server/exec.yaml 20 passed, 1 failed, 1 skipped (exec_with_sleep_works, the CRLF .bat fixture, as before).

### Remaining Linux differences after round 2
- posix_spawn returns EAGAIN/ENOMEM both when creating the child fails (Toast: fork fails, E_EXEC) and, rarely, when execve itself fails with them (Toast: child prints "execve: ..." and exits 255). Banteng treats both as E_EXEC.
- On launch failure Toast still logs "EXEC: <cmd> (<pid>) ..." because its fork succeeded; Banteng has no child pid then and logs nothing.
- strerror text follows the JVM process locale; under an English or C locale it matches Toast's perror text.
- Pipes are created close-on-exec, so concurrent exec children don't inherit each other's pipe ends, while Toast's fork does pass them on. A child can tell only by listing its open fds.
