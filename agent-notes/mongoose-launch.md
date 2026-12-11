# Mongoose launch on Banteng

## Goal
Q, 2026-11-28: run Mongoose on Banteng, see what breaks, explain why the
conformance suite did not catch missing builtins such as descendants(), confirm
connections on port 7777, and get it functional. Not included: commit, push, PR.

## State
Master build boots C:/Users/Q/code/barn/mongoose.db.new (459108444 bytes) and
listens on 127.0.0.1:7777 (checkpoint/log redirected to the session scratchpad,
Q's .db.new.new untouched). "welcome" prints the banner then a traceback:
#1584:bf_connected_players line 6 "Unknown built-in function", called from
#10:welcome line 45 and #0:do_login_command line 24.

Unknown builtins the database calls (parser warnings, count):
substitute 149, descendants 81, occupants 63, players 61, slice 54, parse_ast 40,
encode_base64 39, decode_base64 26, unparse_ast 17, exec 12, verb_ast 10,
coverage_stop 6, coverage_start 5, waif_owner_count 4, validate_string_lines 4,
renumber 3, validate_ast 2, read_http 1.
Sources: ~/src/toaststunt (objects.cc, list.cc, exec.cc ...) and ~/code/barn
(builtins/ast.go, objects_hierarchy.go, lists.go). coverage_start/stop exist in
neither reference; not implemented.

The earlier Mongoose session's slice implementation sits only in stash@{0}
(never merged). Its other repairs (dynamic catch selectors, invalidated WAIF,
Windows ftime) are on master.

Work split into four worktree subagents: objects, strings/lists, AST, host.
Strings/lists (substitute, encode/decode_base64, slice, validate_string_lines)
is applied uncommitted to the main checkout; report in
agent-notes/mongoose-string-list-builtins.md. Objects agent found that the
newly reachable suites (objects.yaml, object_hierarchy.yaml, verb_cache.yaml ...)
expose per-path parent-DAG walks (exponential in diamond depth) in verb lookup
and add_property; it is fixing them. Host agent: exec passes except a CRLF
Windows-fixture case. Objects group merged uncommitted into main checkout (report
agent-notes/mongoose-object-builtins.md). Open: object_hierarchy.yaml
next_recycled_object_returns_zero_when_none fails; Toast objects.cc:1300 scans
i_obj <= db_last_used_objid(), Banteng ObjectBuiltins.java:489 scans
objectId < maximum. Agent's edit was refused by permissions; put to Q.
All four groups merged uncommitted into main checkout; installDist passes;
only coverage_start/stop warnings remain. Run 2 (all merges): welcome banner,
guest login, look worked; welcome then hit E_INVARG and $logger:exception
failed at #33594:line line 6 = ctime(). Cause: Libc's static bindings need
clock_gettime/getrusage/localtime_r, absent from the Windows CRT, so every
ctime() was E_INVARG on Windows. Fixed: Windows branch in Libc.ctime using
java.time with the strftime format; numbersFamily test passes on Windows.
Run 3 (ctime fix): no output at all; connection thread parked in
PublicationScheduler.submitPublished join; timer tasks (#9655:wake) still run.
JFR: input tasks run but publish in ticket order behind ~300 restored
#9655:wake timer tasks at ~1 s each. 70% of samples: property write ->
WorldRecords.with -> revised -> collectPermanentRoots, a scan of every object
on each write that changes a collectible (anon/WAIF) property. Only reader is
FinalizationCollector.permanentReachability, once per changed graph token.
Fixed: roots computed lazily and memoized per revision; graph token still
renewed on every edge change. WorldRecordsTest 7/7, FinalizationCollectorTest 7/7.
Root scan fell from 89% to 7% of samples; still no output. Next profile: 36% in
uncached verb lookup (WorldHistory.java:109-112 bypasses the verb cache once a
transaction has any write) with matchesVerbName tokenizing/lowercasing and
allocating per verb; 23% FinalizationCollector.permanentReachability. Rewrote
matchesVerbName to compare bytes in place (StringValue.byteAt added), same rules.
Then welcome returned the full login prompt with no traceback (after 107 s of
startup backlog); guest login + look work. Confunc failed resolving a sound:
$sound_db (#6128) reads files/sqlite/sound.sqlite relative to the working
directory (BuiltinCatalog.java:69, SqliteBuiltins.java:119, as Toast). The
launcher ran from the banteng repo, so files/ was missing. Fixed
run-banteng-toastcore.bat: full database path, run from the database's
directory (C:/Users/Q/code/barn has files/). Test run uses a scratch copy of
barn/files so log.sqlite in barn is untouched. With files/: first welcome
after 201 s (startup backlog), no error.
Steady state after backlog: welcome 13.8 s, guest 47.9 s, look 7.7-11.7 s.
Profile: 35% uncached verb lookup. WorldHistory.findCallableVerb bypassed the
cache when base != current or the transaction had any write. Now: WorldTxn
flags writes that change parents/verb lists/object set (replaceObject and
replaceAnonymousObject compare verbs by reference and parents; anonymous
removal and replaceWorld always flag); WorldHistory keeps the revision of the
last invalidating or renumbering commit, and serves the cache to transactions
based at or after it without such writes. 603 world/vm/builtin/runtime tests:
only the Windows-host crypt and memory_usage tests fail.
Result: look still 7.4-8.7 s; first welcome after start 197 s. Profile now:
42% FinalizationCollector.queueUnreachableAnonymousObjects/permanentReachability
on each publication that changed the collectible graph (full traversal of
permanent roots), 17% verb lookup on paths outside the cache (respondTo,
verb(), resolveVerb). Barn also scans reachability (db/store/store_reachability.go).
Stopped here: making finalization incremental is a design choice put to Q.

## Decisions by Q (2026-11-28)
- Latency/finalization redesign: stop here (left for the performance work).
- next_recycled_object: applied Toast's `<=` bound (ObjectBuiltins.java:617)
  and the unit test now expects #5. Unit test passes; object_hierarchy.yaml
  74 passed, 1 failed = test_task_cpu_seconds (Windows: no POSIX named pipes).
- Stash entry ast-builtins-agent-a1cb2ef3-baseline dropped.

## Next step
Nothing committed (no commit/PR ordered). After suite PR #306 merges: Banteng
CI runs the managed suite with --profile toaststunt (Q approved the suite fix).
Known, not fixed: on Windows the conformance harness kills banteng.bat but the
java child survives, leaking servers across runs. Agent worktrees under
.claude/worktrees/agent-* still hold their (already merged) diffs.
Agents' notes live in their worktrees under
.claude/worktrees/agent-*/agent-notes/ (worktree isolation blocks main writes).

## Performance work and test pileup (Q, 2026-11-28)
Q: "Let's do the performance work and fix the test pileup". Not included:
commit, push, PR.

Pileup fixed (uncommitted, moo-conformance-tests): ManagedServer.stop
(src/moo_conformance/server.py:480) called Popen.terminate(), which on Windows
ends only cmd.exe running banteng.bat; its java child survived. Now on Windows
it runs `taskkill /PID <pid> /T /F` (tree kill), POSIX unchanged. Verified:
_tests/basic run without the fix left java PID 72056; with it, none left.

Performance, measured with scratchpad restart.sh + measure.sh <name> (JFR during
latency.py: welcome, guest, 5x look):
- JFR baseline: FinalizationScan full pass ~100 ms (96244 values, 48219
  WAIFs, 2073 anon), ~250 passes/min; most passes are full because each tick
  creates 20-60 WAIFs. CPU ~1.3 threads busy: not CPU-bound overall.
- Verb cache bypassed by WorldHistory.findCallableVerb's hasPendingWaifEdits
  gate (left from the earlier "any write" rule; WorldWaif has only properties)
  and by anon removal invalidating the whole cache (Toast clears on destroy
  because it keys by pointer; Banteng keys anon by never-reused identity).
  Done: gate removed; anon removal now VerbCache.forget(removed) only. Verb
  lookup fell out of the profile (26.7% -> ~3%). look still 7-10 s.
- WorldProperties.findByName: TreeMap(CASE_INSENSITIVE_ORDER) replaced by
  HashMap keyed by per-char toLowerCase(toUpperCase(c)) fold (same equality as
  equalsIgnoreCase). 603 tests: only Windows crypt/memory_usage fail.
- Latency is set by long timer-task segments (up to 4 s, 84% MOO execution;
  finalization 9% of them): publication is in ticket order, so look waits.
  In them: enforceListValueLimit ~14% (3 live $server_options reads per list
  append + full valueBytes walk; Toast walks too, execute.cc:1139, but reads
  options from its cache, refreshed only at startup/load_server_options).
- Long segments are #9655:wake (571 segs, 113 of 115 s in a 120 s startup
  window). Its MOO comment relies on Toast's in-place mutation of a uniquely
  referenced map. Profile inside is flat interpreter work.
- Edge diagnostic (temporary, removed): 4101 graph-changing writes / 90 s;
  3679 add one reference and remove none (3882 writes to #2478); ~55 remove.
  So added: WorldRecords.GraphVersion chain (changes per revision, depth cap
  1024), WorldSnapshot.collectibleEditsSince, FinalizationCollector caches
  reachability of up to 4 committed revisions and extends it over edits that
  only add references to permanent/reachable records (LayeredSet, no copy);
  any removal from such a record falls back to the full trace.
  removeAnonymousObjects now uses WorldRecords.updated (keeps the chain).
  603 unit tests: only Windows crypt/memory_usage fail. All 32 anonymous
  suites with feature.anonymous on: 708 passed; failures are Windows host
  tests plus 2 in language/anonymous_value_authority.yaml (E_TYPE), which also
  fail on committed master.
- First Mongoose run with it: welcome got no answer within 300 s, guest 120 s:
  worse. Probe: 510 extensions ok, ~300 fell back to full trace (twice per
  pass) because a permanent object (#2, #2478, #3815 ...) lost a reference.
- Replaced with exact removal handling: PermanentReachability now keeps
  referrer counts (permanent or reachable records referencing each node) and
  no container "traversed" set (it would go stale once nodes can die; marking
  now stops at reachable nodes). Extension: count edits, mark added refs, then
  trial deletion over the region reachable from removed-ref targets (node
  live iff referrers > in-region referrers, or reached from a live one), as
  Toast garbage.cc does for its candidate roots. Full trace only when the
  edit chain is missing. Test reusedReachabilityFindsWhatAFullTraceFinds...
  (300 random committed rounds, cycles/removals) passes; a mutant skipping
  the deletion step fails it. 606 unit tests: only crypt/memory_usage fail.
- Subagent fixed the 2 anonymous_value_authority failures (ArithmeticOps
  compare: same-type unordered pairs equal, execute.cc OP_LT..; properties()
  accepts ANON, property.cc bf_properties). Verified against Toast source,
  applied to main checkout; note agent-notes/anon-value-authority.md.
- 175-file run (anonymous/waif/recycle/gc suites, feature.anonymous on):
  28 failed, 2484 passed. Versus committed master on the same files: 21
  limits.yaml / limits_concat_catchable.yaml failures are not regressions:
  those files were skipped on master ("Requires builtin: substitute /
  encode_base64") and are exposed by the new builtins. suspended_debug_flag
  passed on two reruns (flake under load). Rest are Windows host failures.
  Subagent value-limits-fixer (worktree agent-a9bcf2b7f16eaa2ea, based on
  scratchpad main-uncommitted.patch committed as a local WIP baseline) is
  fixing the 21; note agent-notes/value-limits.md there.
- Full unit suite 809: 4 fail, all Windows: crypt, memory_usage, and 2
  OperationsCommandTest (bash/SIGTERM launch; also fail on master, "documented
  server exited 2").
- Mongoose with trial deletion: finalization 29% (was ~50%), scan p50 12 ms
  (was ~100). Remaining full traces (16%) come from the working-snapshot
  fallback: the objects map loses its chain (probe: ~1 per 5 s). Done:
  replaceWorld derives maps via WorldRecords.derived (identity diff), which
  did not remove it. Probe of WorldRecords.copyOf: no new chains after
  startup, so the loss was the GraphVersion depth cap (1024). Now the
  collector cuts history behind its oldest cached revision
  (WorldSnapshot.forgetCollectibleHistoryBefore) and the cap is 65536 as a
  safety bound. Result: no full traces; scan p50 10 ms, p90 14, max 33 ms;
  look 5.3-7.8 s.
- WorldRecords overlay now also holds new keys (insertion order, after the
  base) and removed base keys (tombstones); a full copy happens only past 128
  overlay entries, when the greatest object id is removed, or when a removed
  base key is put back. WorldRecordsTest covers order/size/containsKey.
  697 unit tests (world/vm/builtin/runtime/persistence): only crypt and
  memory_usage fail. Mongoose: look 4.3-6.6 s, first welcome ~197 s.
- Remaining profile: MOO execution ~69% (enforceListValueLimit ~11%, property
  reads ~10%), finalization ~19% (per-pass scan of all 48k WAIF keys for the
  unclaimed set).
- All TEMP-PROBE/TEMP-DIAG code removed (grep clean).
- definedVerbIndex no longer allocates an IdentityHashMap per call (== on
  the descriptor); WorldProperties fold has an ASCII fast path. look 4.9-6.4 s.
- value-limits-fixer finished: index-set and range-set (list limit for lists,
  map limit for maps, execute.cc:1241-1256, 2365, 2382), map literals per entry
  (execute.cc:1096-1114), decode_binary (list.cc:1535), and max_string_concat
  for strsub/tostr/toliteral/encode_binary/chr/value_hash/value_hmac
  (streams.cc:59-71). Its server+builtins runs: 51 -> 30 failed, nothing new.
  Verified execute.cc:1241-1256; applied to main checkout with
  ValueLimitsVmTest; note agent-notes/value-limits.md. Merged tree: 708 unit
  tests, only crypt/memory_usage fail; limits suites 69 passed.
- Running: full conformance suite on the merged tree (feature.anonymous on),
  output scratchpad/full-merged.txt.
- Surprise: no profile (Banteng stock.json, Toast stock-wsl-*) declares
  feature.anonymous and neither server lists features in server_version, so
  58 anonymous tests are skipped in CI. Q (2026-11-28): "Fix 'em with subagent
  as well" -> subagent anon-value-authority-fixer (worktree, note
  agent-notes/anon-value-authority.md) fixes the 2 failures.
Toast frees acyclic anon/WAIF garbage by refcount and
collects cycles in gc_collect only from the main loop when gc_roots_count >
GC_ROOTS_LIMIT, run_gc, or a checkpoint (server.cc:808). Banteng re-traces all
permanent roots on every publication whose collectible graph changed.

## Why conformance missed them
moo-conformance-tests test_conformance.py:329-331 skips a suite with
"Requires builtin: X" when the target lacks X; conditions.py:123 lists that
reason as a declared skip, so CI's --fail-on-unexpected-skip accepts it.
Every generated_builtins/<name>.yaml declares requires: builtins: [<name>],
so an absent builtin skips its own tests and CI stays green.

Q approved (2026-11-28) a PR closing this hole. Open suite PR #306 (feature
profiles; follow-up data PR rewrites requires in every YAML) changes the same
conditions.py/test_conformance.py machinery, so the fix waits for it: after #306
merges, Banteng CI runs the managed suite with --profile toaststunt, so every
test Toast can run is selected and a missing builtin fails.

## Next step
- Full conformance on the merged tree: 37 failed, 14243 passed; versus master
  no regressions (crypt on Windows, plus fork_timing and
  suspended_computed_codes flakes that also fail on master).
- The index-set limit check (Toast-correct) made ValueLimits.waifPropertyBytes
  45% of CPU; WAIF bodies now memoize their uncleared bytes when no slot holds
  a WAIF (WorldProperties.unclearedBytesWithoutWaifs). Tests pass; Mongoose
  latency after it not yet measured.
- Q (2026-11-29): "MERGE THE WORK RIGHT NOW". Opened banteng PR #143
  (perf/mongoose-runtime) and moo-conformance-tests PR #316
  (fix/windows-server-tree-kill). Next: CI green, then merge both.
- #143 first CI: PosixExecTest env test depended on env(1) output (now reads
  /proc/self/environ); checkpoint_io_failure_callback_context (newly run
  because exec exists) failed because Banteng's temporary was
  <checkpoint>.<pid>.tmp. Now Toast's dump_database naming
  (<checkpoint>.#<generation>#, previous generation removed, opened like
  fopen "w") and "Trying to dump database" / "Renaming temporary dump file"
  messages. Pushed. #316 failures were apt fetch "Connection failed" before
  any test; failed jobs re-run.
- 2026-12-10, Q: "Determine what needs doing to make 143 safe to merge, then
  do that." Required checks (ruleset: Workflow static analysis, Static
  analysis & tests, CodeQL job, Dependency review, MOO conformance suite)
  were green at the PR head; branch was 0 behind master. The failing check was
  code scanning: 5 new CodeQL alerts in PR lines (master has 66 open, none
  dismissed). Fixed in code: unnamed patterns for the unread `ignored`
  bindings (AstBuiltins FirstIndex/LastIndex, HostBuiltins ExecError);
  encode_base64 tail guard written as `position + 1 < length` (same
  condition, bound visible to range analysis); WorldWaif reads its slots
  through an instanceof-checked helper instead of casting the List. Local:
  192 covering tests, only the Windows crypt/memory_usage failures.
  Code fixes pushed to perf/mongoose-runtime; CI run 48686826214 started
  2026-12-11 01:02 UTC. This note entry is committed and goes up with the
  next push. Next: CI green and code scanning clear; if GitHub still reports
  BLOCKED with every required check green, read the ruleset's merge_queue
  rule (merge happens through the queue). No line-by-line review done.
- Run 48687484877 (head with the note commits): code scanning shows no open
  alerts. "Static analysis & tests" failed before compiling: Gradle got HTTP
  429 Too Many Requests from repo.maven.apache.org fetching
  org.openrewrite:rewrite-bom:8.89.0 (transient, not code). Next: rerun the
  failed job once the run completes, watch to green.
- Same run: MOO conformance suite 149 failed, 11378 passed. CI checks out
  moo-conformance-tests `main`, which gained tests since 2026-11-29 (most on
  2026-12-10, PR 334 merged 00:35 UTC Dec 11). Every one of the 149 names is
  absent from suite main as of 2026-11-29 08:51 (2884e542; lookup verified on
  basic/types.yaml, test added in 1e4556b). So none is a regression from this
  PR; master would meet the same tests. The check is required, so the fixes go
  on this branch. Groups: fileio (43), type-mismatch detail messages (~65),
  WAIF lifetime/restart (~20), strings/regex/JSON/misc (~20). Failure lines:
  session scratchpad fail-summaries.txt. Work split to four worktree agents
  branched from the PR head; I merge their branches here.
  Branches fix/pr143-conf-{fileio,types,waif,misc} in
  ../banteng-pr143-<group>; suite read-only at ../moo-suite-2000742.
  First check (15 min): all four progressing (types, waif, misc committed;
  misc JSON 4/4 done). waif's first commit touched range-set type errors,
  which types owns; told waif to drop that part and types to cover it.
- fileio done: 41/43 pass on Windows; chmod_errors_name_mode_path_or_chmod
  and blank_name_is_an_ordinary_missing_file are Windows-host only (agent
  probed the Linux Java exceptions in WSL). StdioFile ports glibc 2.36 stdio.
  Oracle Toast is /root/src/toaststunt in WSL at 03af4fa, not ~/src/toaststunt.
  The agent wrote CRLF (995/788 real CR bytes); converted back to LF on its
  branch (0 CR, same as the PR base). Check every agent branch for CR before
  merging with `git show HEAD:<f> | tr -cd '\r' | wc -c`: in Git Bash,
  `grep -c $'\r$'` counts every line even in LF files (ErrorOps: 282 lines,
  0 CR bytes), so it cannot detect CRLF.
- types done: all 65 pass locally, nothing newly failing; branch has 0 CR.
  ErrorOps.typeMismatch shared; LayoutCompiler slot order per parser.y;
  CNumberScan ports glibc strtoimax/strtod. Local-only failures it saw and
  left: server/startup_repair_broken2-5 (LambdaMooV5Reader.repairTopology
  "invalid hierarchy field types"; not in the CI failure list, so they pass
  on Linux CI), toastcore_interactive_lifecycle (fixture absent locally).
- waif done: 22/22 locally, 0 CR. WAIF slots reconcile lazily by propdef
  identity (WaifPropdefs, interned names), login survives boot_player in
  do_login_command, StringValue equality folds ASCII only (Toast strcasecmp).
- Merged fileio, types, waif into this branch. One conflict: IndexOps.setRange,
  where both branches added the same EOP_RANGESET type check; types also had
  rangeBoundsMismatch (covers anon map bounds via ErrorOps.unhashable), which
  made waif's lower bound checks duplicates. Resolved with the types file
  (waif changed nothing else in IndexOps).
- Merged build, the 15 suite files of those three groups: 366 passed, 3 failed
  (Windows-host: chmod_errors_name_mode_path_or_chmod,
  blank_name_is_an_ordinary_missing_file, mode_type_and_stat_strings; the last
  passes on Linux CI). Unit tests: 821, the same 4 Windows failures as the
  base (crypt, memory_usage, OperationsCommandTest x2). Script:
  scratchpad run-merged.sh.
- waif left a staged revert of its IndexOps edits (following my overlap
  message); committed it on its branch and re-merged keeping the types
  IndexOps, so the merge added only its note lines.
- misc done: 19/19 locally, 0 CR, merged cleanly. regexpr.c port for
  match/rmatch, PCRE groups numbered by Banteng, yajl JSON, fmod float %,
  verbcasecmp, parser adds Toast's trailing newline (errors at end of input
  report the next line), seconds_left rounds to 4 ms ticks (checked only on
  Windows; Linux CI decides).
- Fully merged build: all 27 files of the CI failure list, 894 passed,
  3 failed (the Windows-host fileio three). Unit tests 821, the same 4
  Windows failures. Next: push, watch CI (also reruns the 429 job).
- CI run 48700026117 on the merged head: all six checks pass (conformance
  suite included); mergeStateStatus CLEAN. Code scanning reported 11 new
  warnings/notes in agent code (check still green). Read each:
  WaifPropdefs ==/!= on Strings is deliberate (Toast compares name
  pointers); StdioFile:546 always-false test is glibc _IO_new_file_xsputn
  copied verbatim; CNumberScan, JsonCodec and PcreService:479/487 parse
  strings already checked to be well-formed numbers. Real one:
  PcreService.groupReference Integer.parseInt on an all-digit reference
  overflowed (\g{99999999999}), so NumberFormatException escaped pcre
  builtins. Fixed: more than 9 digits is a pattern error (E_INVARG, as other
  compile errors); PcreLookbehindTest.oversizedGroupReferenceIsAPatternError
  failed before the fix, passes after. Local Gradle: cache cleanup removed
  artifacts and the firewall blocks java.exe outbound; agents use the
  scratchpad local-m2.init.gradle.kts with --offline.
