# Latest MOO conformance

## Goal

Make Banteng pass the latest MOO conformance tests under its existing managed CI profiles.

## State

PR #140 is open. The complete stock run reduced failures from 232 to 219, then 155, then 78. The fifth run passed all other jobs and reported 78 failures, 12,565 passes and 1,831 declared skips. Its stock failure skipped promotion. GitHub canceled the fourth conformance job when the fifth commit reached the PR.

The sixth batch covers input and Telnet buffer bounds, cached output capacity, separate try grammar forms, `is_member()`, PCRE2 counted quantifiers, the anonymous reference in a permanent object's `last_move`, and eleven verified integer-or-boolean builtin signatures. The existing Java assertions track the Toast diagnostics, ordering and call contracts. A clean Linux distribution build and Java test compilation both passed for this batch.

The sixth managed run completed with 50 failures and all four admission probes passed. Its Java report identified two fixtures that use the combined `except` and `finally` grammar. The fixtures now use nested statements and retain their disassembly and round-trip checks. The seventh batch reuses the computed-selector and checkpoint work from the original checkout, selecting only relevant changes. It fixes first-argument and first-splice quota checks, uses the existing formatters for verb-code float display and timeout traceback output, registers SQLite's regex function with the existing pattern translator, and reduces large string copies. The final focused test run passed. Hosted stock reported 32 failures, 12,986 passes, and 1,456 declared skips. Promotion was skipped after the stock failure. Hosted Java reported one architecture violation in the new unparser dependency.

The eighth batch supplies the float formatter from the verb builtin, accounts for decoded binary notification bytes and no-flush queue limits, keeps raw carriage returns in stored property names, preserves and reports pre-existing reserved definitions while blocking new definitions, and sets SQLite connection defaults for SQL text and function arguments. The complete patch passed a clean `installDist compileTestJava` and is on PR #140. The hosted architecture check passed. `WorldResultTest` rejected the added public boolean method in `WorldTxn`. Stock finished with 19 failures, 12,999 passes, and 1,456 declared skips. Promotion was skipped after the stock failure.

The ninth batch is on PR #140. It moves the pure reserved-name lookup to `WorldProperty`, accepts empty source when exporting a compiled queued fork, and preserves the VM's enclosing handler phase when exporting and importing suspended catch and except bodies. The empty-fork and catch-handler regressions reproduced the original failures and passed with the fixes. The empty-string comparison fast path made the exact shared argument-list setup pass within its three-second socket timeout in a focused diagnostic test. Hosted CI passed the four other jobs and reported 16 stock failures, 13,002 passes and 1,456 declared skips. All three checkpoint cases passed. Stock failure prevented promotion.

The tenth batch is on PR #140. It applies `boot_player()` through the scheduler's existing synchronous host path, advances past a non-debug list quota error, checks exhaustion before running any charged instruction, handles empty SQLite statements before JDBC registers a null statement pointer, and times out an active outbound connect when its socket timeout or `SIGALRM` fires. Before the fixes, focused tests reproduced the non-debug operand-stack underflow and the duplicate JDBC statement pointer. The complete batch passed `installDist compileTestJava` and the edited `MooVmTest`. Hosted stock reported 10 failures, 13,008 passes, and 1,456 declared skips. All four admission probes passed. Stock failure prevented promotion. Hosted Java found one stale scheduling assertion. The test-only correction for `boot_player()` passed its focused test.

The eleventh batch addresses the last ten stock failures. `PcreLookbehind` applies PCRE2 10.42's lookbehind rule before translation: each top-level branch must have a fixed length and nested groups must have equal-length branches. It rewrites a backreference to a fixed-length group inside a lookbehind as `(?:(?=\N)[\s\S]{L})`, because Java rejects every lookbehind backreference. The build now uses `sqlite-jdbc` 3.45.1.0, which bundles SQLite 3.45.1 as Toast links it. `sqlite_query` runs each statement found by a port of SQLite's `sqlite3_complete()` state machine. `sqlite_execute` binds NULL for text over `SQLITE_LIMIT_LENGTH`, as Toast's ignored `sqlite3_bind_text` failure leaves it. `set_property_info()` is new, following Toast's `bf_set_prop_info`. Its rename keeps descendant, anonymous, and WAIF values by renaming the slots in place.

## Decisions and why

- Link SQLite 3.45.1 through `sqlite-jdbc` 3.45.1.0 rather than emulating the length limit. SQLite 3.48.0 raised the `SQLITE_LIMIT_LENGTH` minimum from 1 to 30 (sqlite.org release log 3.48.0). GitHub lists no advisory for `sqlite-jdbc` 3.45.1.0; its only advisory covers versions below 3.41.2.2. The jar's SHA-1 matches Maven Central's published value.
- Split `sqlite_query` SQL with SQLite's own `complete.c` boundaries, because JDBC prepares only the first statement and exposes no unparsed tail.

- Use Banteng's existing managed stock Test.db with admission and the separate promotion run. Keep the suite expectations, profiles, and strict skip handling.
- Keep the original dirty checkout separate. Publish the fixes in PR #140 and leave it open.
- Use GitHub's `conformance-results` and `java-test-reports` artifacts for verification. Let each hosted run finish before pushing the next group.

## Surprises

- Suite main now includes a pinned ToastCore database submodule. The runner prepares that database before feature checks. Initializing the submodule and recognizing a system property inside an index allows the five ToastCore cases to receive their declared stock-profile skip.
- The verified Toast v17 activation writer passes a two-word location value to one integer slot. The slot read as the debug flag contains the location type. Keep the existing nonzero interpretation for older Banteng checkpoints. Live queued forks separately preserve their actual debug state in VM snapshots.
- The latest Java tests passed after aligning older assertions with verified boolean and map ordering, parser diagnostics, integer boundaries, and suspended-only `task_stack()` visibility.
- The seventh stock report still has checkpoint failures at `dump_database()`, PCRE lookbehind differences, SQLite execution and library limits, argument-list timeouts, database property metadata, and connection output mismatches.
- The seventh run's argument-list timeouts occur in shared fixture setup before the assertions. The exact setup reproduced the timeout during `#0.arglist_parent:build()`. A worker thread dump captured `StringValue.equals` decoding and Unicode-folding a large string while comparing it to the previous empty property value. The eighth hosted run executed the argument-list assertions and found two semantic failures. For the empty-fork fixture, the compiler produces a valid program with empty source, which the queued-task exporter previously rejected.
- `ErrorOps` sets the selected expression clause to `CATCH` and leaves its enclosing handler in `TRY`. The checkpoint codec now preserves that phase in catch fallbacks and except bodies.
- The pinned Toast dispatcher aborts on tick exhaustion for charged extended opcodes as well as ordinary opcodes. A different Toast checkout contained the old dispatch, so compare against the suite's pinned source.
- Banteng's outbound socket uses a blocking `Socket.connect` without the configured timeout, and queues `SIGALRM` behind the same authorized builtin. Pinned Toast installs a connect timer and raises `E_INVARG` with `Connection failure` for timeout.
- The reference build linked SQLite 3.45.1 and PCRE2 10.42. SQLite raised the minimum length limit from 1 to 30 in version 3.48. Banteng's bundled SQLite uses 30, which the ninth run confirmed. The stock assertions expect 1 and behavior below 30.

- Master's Gradle build fails on Windows at `:nativeSignals`, which compiles the POSIX `signals.c` on every host (since commit "Bridge external POSIX signals without replacing JVM fault behavior"). Build this branch in WSL. The separate Windows repair is on branch `fix/windows-launch`.
- `gradlew --write-verification-metadata` rewrites `gradle/verification-metadata.xml` with LF endings, but the committed file mixes CRLF and LF. Apply only the changed component entry to the committed bytes.
- `sqlite_query` and `sqlite_execute` failures with SQLite 3.45.1 under `sqlite-jdbc` were probed directly. Oversized `SELECT` text and column names give "string or blob too big" as Toast does.

## Next step

The eleventh batch is on PR #140. Focused WSL runs passed (PcreLookbehindTest 22, SqliteStatementsTest 3, BuiltinCatalogTest 104), and all hosted jobs except conformance passed. Hosted conformance fixed all ten targeted cases but suite main had added about 340 fixtures: 45 failures, 13,348 passes and 1,168 skips. The conformance job is a required check and merges go through a merge queue that reruns it.

The twelfth batch is split across four agents in worktrees branched from the eleventh batch: conf/errors (20 error-value cases), conf/props (12 property rename/delete and WAIF cases), conf/regex (5 PCRE comment-group and match() cases), conf/misc (8 atan, thread_pool, JSON, queued_tasks and time cases). Reports are in the session scratchpad's reports/ folder.

The four agents stalled after their WSL runs finished: they idled waiting for completion notices that never woke them. This session ran agent-guards hooks loaded before 0.1.26, whose idle-copy guard blocked the check-ins (0.1.26 allows one after 15 minutes). The agents were stopped. Their branches were reviewed against Toast source, two Error Prone test-compile errors were fixed (an inline format string, a subnormal literal spelled 1.0E-310), and all four were merged here and pushed. The props and regex branches passed their focused WSL runs (BuiltinCatalogTest, MooVmTest, WorldTxnTest, PcreLookbehindTest, ToastRegexServiceTest). The errors and misc branches are verified only by hosted CI.

Hosted Java tests on the merged batch found five failures, all corrected locally. `ArchitectureTest` requires WorldTxn's private `addPropertyFor`, so `addProperty` delegates to it again. Four tests encoded behavior Toast does not have. Toast's `add_property` and `add_verb` require `is_obj()`, which is `TYPE_OBJ == type` (structures.h:223), at both aecc51e and HEAD. Toast's canned Anon1.db and Anon2.db scripts therefore raise E_TYPE on their anonymous `add_verb` and `add_property` calls. Anon1 leaves a verbless pending root, and Anon2 never creates B. The persistence tests now assert that. The test of a locally defined anonymous property was removed, because Toast cannot create one. The finalizer blocked in `read()` no longer occupies a background thread, so `threads()` is empty.

1. Wait for the running hosted conformance job, fold its failures into the same push, then push and verify all jobs.
2. Merge PR #140, then rebase PR #141 and PR #142 onto master.
