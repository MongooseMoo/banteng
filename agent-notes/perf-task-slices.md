# Make Banteng fast on the Mongoose database

Plan: "once it is merged, then work strictly on performance -- this is unuseably slow, we can make it vastly faster. consult Barn and toaststunt for ideas, read about Java optimization, fix bottlenecks."

- [x] Stop the garbage scan and checkpoints from holding up tasks: `unit.sh banteng-perf`. Done when neither runs long on the scheduler thread in a Mongoose recording and every unit test passes. | Evidence: all garbage scans together took 0.5 s in the recording, checkpoints were written on the moo-checkpoint thread, and the whole unit test task succeeded.
- [x] Make verb calls, builtin calls and list and map writes cheaper: `opbench.py`. Done when a verb call is near ToastStunt and a map write no longer copies the map. | Evidence: a verb call takes 0.4 microseconds against ToastStunt's 0.3, and a write to a map of 1000 takes 0.7 against 8.8.
- [x] Check that first part whole: `try.sh banteng-perf 12`. Done when nothing fails. | Evidence: 16392 conformance tests passed, 0 failed, 21 skipped, the same skips as on master; `gradlew check` succeeded.
- [x] Merge that first part: `gh pr create`. Done when CI is green and it has merged. | Evidence: PR #145 is merged, with all six checks green.
- [x] Make property, list and builtin work cheaper: `opbench.py`. Done when a property write costs half of what it did after the first part and every unit test passes. | Evidence: a property write takes 392 ns against 1097 after the first part, and the whole unit test task succeeded.
- [x] Check that second part whole: `try.sh banteng-perf2 12`. Done when nothing fails. | Evidence: 16392 conformance tests passed, 0 failed, 21 skipped, the same skips as on master; `gradlew check` from a clean build folder succeeded.
- [x] Merge that second part: `gh pr create`. Done when CI is green and it has merged. | Evidence: PR #146 is merged, with all six checks green there and in the merge queue.
- [x] Load the database on several threads and keep the interpreter's top values, property reads and simple builtins in its small loop: `opbench.py`. Done when a property read and `length()` cost no more than Barn's and the server listens as soon as ToastStunt. | Evidence: a property read takes 180 ns against Barn's 252, `length()` 109 against 111, and the server listened after 9.5 s and 9.1 s against ToastStunt's 10.8 s.
- [x] Check that third part whole: `p3full.sh`. Done when nothing fails. | Evidence: `gradlew check` from a clean build folder succeeded; 16653 conformance tests passed, 0 failed, 21 skipped.
- [ ] Merge that third part: `gh pr create`. Done when CI is green and it has merged.
- [ ] Speed up the interpreter's basic operations: `opbench.py`. Done when each is near ToastStunt or Barn.
- [ ] Run every unit test and the whole conformance suite: `try.sh banteng-perf 12`. Done when nothing fails.
- [ ] Open the PR with before and after numbers: `gh pr create`. Done when CI is green and it has merged.

## Goal

Players on a large world should not wait for Banteng. The measure is the time to answer a guest's
`look` and an unknown command on the Mongoose checkpoint, compared with ToastStunt on the same
machine and the same file.

## State

Measured in WSL with no outside network, during the first minute or so after start. "Before" and
ToastStunt are one run; each part gives both of its two runs.

| | ToastStunt | Banteng before | First part | Second part |
| --- | --- | --- | --- | --- |
| look, median | 0.07 s | 0.29 s | 0.09 s, 0.09 s | 0.06 s, 0.09 s |
| look, worst | 1.9 s | 12.9 s | 2.8 s, 2.9 s | 2.3 s, 3.5 s |
| unknown command, median | 0.05 s | 0.09 s | 0.13 s, 0.07 s | 0.07 s, 0.05 s |
| unknown command, worst | 1.5 s | 12.6 s | 3.0 s, 4.5 s | 3.0 s, 2.9 s |
| greeting after start | 10.2 s | 23.5 s | 18.6 s, 17.9 s | 17.4 s, 17.0 s |

Basic operations, in nanoseconds per pass:

| | ToastStunt | Barn | Banteng before | First part | Second part |
| --- | --- | --- | --- | --- | --- |
| empty loop | 10 | 12 | 119 | 54 | 38 |
| add | 33 | 39 | 300 | 198 | 141 |
| property read | 134 | 252 | 533 | 297 | 281 |
| property write | 90 | 415 | 1347 | 1097 | 392 |
| verb call | 324 | 446 | 2436 | 425 | 418 |
| verb call with arguments | 581 | 1133 | 4027 | 889 | 844 |
| `length()` | 83 | 111 | 3146 | 308 | 268 |
| `respond_to()` | 338 | 329 | 4575 | 615 | 575 |
| append to a list of up to 100 | 300 | 187 | 1095 | 738 | 380 |
| set an element of a list of 100 | 482 | 649 | 2822 | 1080 | 446 |
| write to a map of 1000 | 8794 | 554 | 62044 | 737 | 657 |

## Decisions and why

- The collector carries forward the set of anonymous objects and WAIFs that nothing permanent holds,
  and updates it from the records each commit changed, instead of walking them all after every slice
  of every task. A random test compares it with a full trace.
- Each stopped task remembers which anonymous objects and WAIFs it refers to.
- Checkpoints are written by one thread of their own from an immutable snapshot, as ToastStunt forks
  a process. They are written in order. The one written at shutdown is waited for.

- The CPU time limit is checked against the clock first. A thread uses no more CPU time than passes
  on the clock, so the system call is needed only when the limit could have been reached.
  `seconds_left()` and `yin()` still read the CPU time.
- A verb call fills the fixed variable slots directly. Only a task's first verb keeps its variables
  by name, because the task is saved with them.
- `pass()` no longer hands the caller's own variables to the parent verb. A running ToastStunt gives
  `E_VARNF` there; two tests had recorded the old behaviour and now follow ToastStunt.
- Instructions carry their constant, tick cost and scatter pattern, and a loop over a map no longer
  searches for its place at every step.

- A value no larger than the smallest limit an owner can set never reads the limit option.
- A transaction remembers the objects it read last, and counts a cached verb lookup's reads once.

- A map write copies only the tree nodes beside its path and shares the rest. The entries in key
  order are made from the tree when something first asks for them. A NaN key has no order, so a map
  with one still copies itself.

## Surprises

- Mongoose needs `--promote-numbers=true`. Without it the world raises type errors and logs them,
  which spoils every measurement.
- The database starts two checkpoints within about 20 seconds of each other after starting.
- Some tasks of `#0:server_started` and `#9655:wake` run for 3 seconds on Banteng, the whole limit.
- Two reads of the thread CPU time made up most of the 3 microseconds of every builtin call.

- The long waits of the first two minutes are turns of `#0:server_started`, which pauses by ticks, not
  by time. Each turn is a fixed amount of work, so only a faster interpreter shortens it. Measured
  from 120 s after start on the first part, the worst look was 0.48 s and the median 0.07 s.
- The scheduler lets results out one at a time, in order, so a finished early run of `look` still
  waits for the turn in progress. ToastStunt makes it wait too.
- An ahead-of-time cache (`-XX:AOTCacheOutput`, trained on one Mongoose run) took 2.4 s off the load
  and 3.9 s off the greeting in one run.

- `ordinaryZeroDelayWakeRunsWhileAnAnonymousFinalizerReads` failed once in CI. Players take turns, so
  its reader could finish before the observer woke: 2759 of 4000 repeats failed on two processors on
  the first part too. It now waits for the observer, and 4000 of 4000 repeats pass.

The conformance suite's `main` gained six tests while the second part was being checked, and Banteng
failed them. The fix is in the second part's PR. As in ToastStunt's `server.cc` and `network.cc`,
`listen()` returns the description it was given (0 stays 0), `listeners()` lists that and `unlisten()`
takes it; an empty interface name is `E_QUOTA`; and a failed host lookup raises `E_INVARG` with
"getaddrinfo error" and the resolver's words. Banteng still ignores `listen()`'s `tls` option and
opens a plain listener, as it did before.

While that PR waited in the merge queue the suite gained 66 more files, written against ToastStunt
2.8.1, and 146 of their tests and later ones failed. About 100 were real differences; the rest were
tests run after one that had left a server option changed. What was fixed, in the second part's PR:

- Any programmer could set the name, owner and `r`, `w`, `f` and `a` flags of any permanent object.
  ToastStunt's rules now hold, and `$server_options.protect_NAME` counts for built-in properties.
- `sqlite_query()`, `sqlite_execute()` and `curl()` with threads off could run in an early run that
  was then thrown away and run again. They now wait for the task's turn.
- `max_background_threads` limits threaded builtins. A killed task's thread counts until it ends.
- `handle_lagging_task` takes the place of the error hook of the run it reports; the error hook is
  called only if it fails too. All three hooks keep the failed task's number and `task_local()`.
- A task out of ticks or seconds shows its player ToastStunt's whole traceback, not one line.
- Any stored text with a carriage return stopped every checkpoint, because the writer refused it, and
  the reader ended lines at one. Only a newline ends a line now, as in `db_io.cc`. Infinities and NaN
  read back too.
- A booted player's input queue stays connected until `user_disconnected` first stops.
- Login messages, intrinsic commands, connection options, change logging, damaged databases, exec's
  process table, crypt salts, JSON numbers, NaN signs, lookbehind errors, numbers cut to 32 bits,
  handle and sort order, and what `pass()` goes by all follow ToastStunt's source.

Still different, and in no test: the traceback line of code run by `eval()` shows programmer #-1 and
the source line, where ToastStunt shows the real programmer and counts one line to a statement;
`file_list()` is alphabetical; PCRE2's own text is given only for lookbehind errors; no TLS.

A newline in stored text still makes the checkpoint fail. The format has no way to write one:
ToastStunt writes it raw, so the rest of the text reads back as the next line.

A suite copy that fetches from a folder on this machine goes stale without a word. Fetch it from
GitHub, and compare its commit with GitHub's before believing a result.

## Second part, on `perf/property-writes`

- A stack frame keeps what `callers()` shows for it, an object indexes its verbs' names when it has
  six or more, and `properties()` keeps its list. These took a third of some long turns.
- Changed records are kept in `SharingMap`, which copies one path per change, instead of a hash
  table copied whole. The world's whole table is copied every 4096 changed objects, not every 128.
- `FastOps` runs the commonest instructions in one small loop, as Barn's dispatch does. It looks at
  the operands first and leaves anything unusual, every error included, untouched for `MooVm`.
- A list grown by appending shares its array with the list it grew from. Only one list can take the
  free place after its end; any other copies.
- Changing a property's value keeps the index of names, the list of defined names and the owners.
  The index mixes its hashes, because names that are numbers collided in Java's own table.
- A write keeps what the transaction remembers of the other objects it read. It forgets the WAIF
  property definitions only when names, parents or a colon-named value changed: a clear WAIF slot
  keeps a copy of the class's value.
- Each task segment in a recording says how many ticks it used. A long turn of
  `#0:server_started` uses 8 to 10 million, at 225 to 370 ns each.
- The parallel collector, compact object headers and a fixed heap were each tried for one run. None
  shortened the waits.

## Third part, on `perf/tick-cost`

- The permanent objects of a database are read by several threads, each from an object that starts in
  its own part of the file. What one read counts only if the objects before it end where it began.
  Damaged numbers are reported by reading that part again in order.
- `FastOps` holds the top two stack values, the ticks and loop positions in locals, and builds short
  lists itself. Hot methods were split to stay under HotSpot's 325 bytecodes for inlining.
- A check script that does not copy the sources first tests the last build and says nothing. Once it
  reported success for a merge that did not compile. It now copies them.

Mongoose, two alternating runs of each on a busy machine, ToastStunt once:

| | ToastStunt | Second part | Third part |
| --- | --- | --- | --- |
| listening after | 10.8 s | 15.2 s, 15.2 s | 9.5 s, 9.1 s |
| greeting after | 11.2 s | 18.8 s, 19.5 s | 12.6 s, 12.5 s |
| look, median | 0.07 s | 0.08 s, 0.07 s | 0.06 s, 0.07 s |
| look, worst | 1.4 s | 3.1 s, 3.1 s | 1.5 s, 2.8 s |
| unknown command, median | 0.04 s | 0.12 s, 0.07 s | 0.06 s, 0.06 s |
| unknown command, worst | 1.8 s | 5.6 s, 3.0 s | 3.2 s, 3.2 s |

Operations, in nanoseconds, best of three alternating runs, second part then third: add 101, 65;
`if` 96, 57; property read 261, 180; `$name` 159, 105; property write 398, 382; verb call 420, 403;
with arguments 931, 720; `length()` 271, 109; `typeof()` 281, 115; `valid()` 286, 227; list index
138, 92; list append 397, 320; `respond_to()` 639, 546; `suspend(0)` 24504, 25784.

- A builtin registered with `ofArguments` looks at nothing but its arguments and has no effects, so
  `FastOps` runs it itself. On an error, a wrong argument or a protected name it does nothing, and
  `MooVm` makes the call again whole.
- The suite's row for SIGPIPE compared the words of GNU's `yes`, which GitHub's Ubuntu 26.04 does not
  print. With Q's yes the row now has the shell signal itself (moo-conformance-tests PR #404).

## Next step

`respond_to()` and other builtins that look at objects, and adding, cost under twice what ToastStunt's
do. Then the memory Banteng uses (8 to 12 GB on Mongoose, ToastStunt 1.2 GB).
