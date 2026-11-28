# Windows batch launch repair

Correction: the earlier diagnosis of a separate ToastCore database/quota problem
was wrong. ToastStunt's enabled configuration disables obsolete ownership quotas;
Banteng's unconditional enforcement was the compatibility defect. That defect
is now repaired and the actual connection hook completes in the Windows probe.

## Goal
Fix the Windows failure reached through run-banteng-toastcore.bat.

## State
Windows startup, login and shutdown repairs are complete locally. The corrected
existing quota test passed. The final Windows probe logged in as wizard, emitted
MCP negotiation and The First Room, executed look successfully, and confirmed
$wiz.ownership_quota remains zero while its anonymous connection session exists.
Ordinary shutdown wrote a temporary checkpoint and exited zero with no server
exception. Earlier probes verified Ctrl+C checkpointing with an active TCP client
and reloading that checkpoint. Ctrl+C itself returns exit one through the console.

The original failures were unconditional POSIX bridge compilation/loading and
parsing $string_utils inside an index as a bare last-index dollar. The launcher
also needed direct execution outside Gradle and teardown ordering repairs.

ToastCore's #118:new connection hook exposed Banteng's unconditional obsolete
ownership-quota enforcement. Verified both local and configured WSL ToastStunt
src/include/options.h leave OWNERSHIP_QUOTA undefined; quota.cc then returns
success without reading or writing ownership_quota. Removed the unconditional
create/recreate quota checks and their helper, about 23 lines. Corrected the
existing quota test to require successful allocation with zero quota and unchanged
properties for ordinary, delegated and wizard owners. No new flag or data repair.

## Decisions and why
Smallest change: build/package the POSIX bridge only on non-Windows hosts and
let ProcessSignals register a JVM shutdown hook on Windows. That hook calls the
existing server signal-15 path, which requests the final checkpoint and closes
the listener and workers. Roughly 40 changed lines in the existing two owners;
no Windows native library or alternate server lifecycle.

The smallest parser repair is to consume the dollar and distinguish a following
identifier from a bare last-index dollar before applying the index-context rule.
Reuse parseSystemProperty with the consumed dollar token. About ten lines.
ToastStunt src/parser.y explicitly accepts both '$' tID and bare '$' expressions;
the former has no index-context restriction. The real failing producer is
ToastCore #4:25 (@set*prop), line 19. No database edits or syntax workaround.

Primary source: build.gradle.kts nativeSignals/processResources;
ProcessSignals constructor, dispatch and close; Banteng.call;
MooServer.handleSignal and gracefulShutdown. Java 25 Runtime documentation says
shutdown hooks run on OS shutdown events and cannot be removed once shutdown
has begun: https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/lang/Runtime.html

## Surprises
The Java command on PATH is Java 17, but the batch file correctly reaches
compilation through Gradle's Java 25 toolchain. Java selection was not the
reproduced failure. Existing untracked task files were present before this work.

## Next step
Q asked on 2026-11-28 why Banteng no longer runs on Windows. The repair was
uncommitted in the primary checkout. Branch fix/windows-launch now carries only
its hunks from master: build.gradle.kts, run-banteng-toastcore.bat, Banteng,
ProcessSignals, Libc, ObjectBuiltins, PublicationScheduler, the MooParser dollar
hunks (not the computed error-list hunk, which belongs to PR #140), and the
quota hunks of BuiltinCatalogTest. Next: verify gradlew.bat installDist and
BuiltinCatalogTest on Windows, then open its PR and get hosted CI green.
Final verification used the launcher's build, Java-home read and installed
batch command, with temporary checkpoint paths to preserve toastcore.db.new.
The existing checkpoint still has its original observed length and timestamp.
No broad local CI or new tests/guards. Corrected the shared source-reading rule
in C:/Users/Q/.codex/AGENTS.md before this repair: disabled conditional code is
not target behavior or an intended protection to preserve.

## Windows interaction and shutdown probe
The repaired parser loads ToastCore. TCP interaction returned the welcome banner
and Connected after connect wizard. The login hook #118:new line 5 then raises
E_QUOTA on create(this, owner, 1). Live evaluation returned {$wiz,
$wiz.ownership_quota, player} as {#57, 0, #2}. ObjectBuiltins.create and
ToastStunt objects.cc/quota.cc enforce zero ownership quota; ToastStunt's default
src/include/options.h leaves OWNERSHIP_QUOTA undefined. No policy or database
change made. Asked Q whether database-repair investigation belongs in scope.

Ctrl+C during gradlew run exited the process without the temporary checkpoint.
The launcher now builds installDist, then runs its generated batch directly.
Gradle records the resolved Java 25 home for this local launcher, because PATH
has Java 17. This adds about twenty lines to the existing build/batch owners;
the server runs outside the Gradle process and retains its shutdown hook.
The first direct Windows Ctrl+C wrote a temporary checkpoint but exposed a
resource-order race: server.serve returns when shutdown closes the transport,
then Banteng.call closes the scheduler before the hook's shutdown request future
completes. The hook received publication scheduler is closed. Banteng now awaits
the Windows hook before resource closure; an unstarted hook returns immediately
on ordinary database-driven shutdown. POSIX dispatch has no new join here.

The first installDist action captured its Gradle script object and failed
configuration-cache serialization. Capturing the provider as a task-local value
fixed it; installDist completed with configuration cache stored.
These intermediate failures were repaired and superseded by the final probes.

Ordinary wizard ;shutdown() exited zero and wrote its checkpoint, but exposed
a socket-finally callback submitting CLOSE after scheduler shutdown. The
scheduler already completes late STARTUP/TIMEOUT lifecycle requests without
admitting executor work. CLOSE now uses the same terminal completion, including
a close already admitted when shutdown cancels pending ingress. Live requests
before shutdown still use the original transactional disconnect path. Primary
source: MooServer.handleConnection finally; MooRuntime.closeConnection;
PublicationScheduler.submitPublished/close. ToastStunt server.cc exits main_loop
before network_shutdown and db_shutdown; no new disconnect MOO work is run then.

## Final verification
- gradlew.bat --no-daemon installDist: succeeded with configuration cache reused.
- cmd set /p JAVA_HOME from build/launcher-java-home.txt, then installed banteng.bat
  using the original ToastCore database and temporary banteng-windows-clean.db:
  welcome banner received; Ctrl+C logged SHUTDOWN/CHECKPOINTING; connected client
  received the shutdown message and EOF. No server exception.
- Loaded banteng-windows-clean.db as the input, connected wizard, evaluated
  shutdown(), and wrote banteng-windows-reloaded.db. Exit zero; no server exception.
- Existing toastcore.db.new remains 2878537 bytes, timestamp September 17.

## Corrected quota behavior verification
- gradlew.bat --no-daemon :test --tests
  world.mongoose.banteng.builtin.BuiltinCatalogTest.createLeavesObsoleteOwnershipQuotaPropertiesUnchanged:
  succeeded, production and test source frozen throughout compilation.
- Installed Windows launch using the original ToastCore database and temporary
  banteng-windows-quota.db output: connect wizard completed without a traceback;
  MCP negotiation and The First Room appeared. look returned the room normally.
- Live {$wiz.ownership_quota, typeof(player.out_of_band_session)} returned {0,12};
  the unchanged zero property no longer blocks the connection hook's create call.
- Wizard shutdown() returned zero, wrote its temporary checkpoint, and the process
  exited zero without a server exception. Server is stopped. Original ToastCore
  input/checkpoint were not rewritten by these probes.
