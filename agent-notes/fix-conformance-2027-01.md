# Conformance 2027-01, freezes, then performance

Plan: "Bring this up to date with the latest conformance tests, make them all pass. pr that work. once it is merged, then work strictly on performance"

- [x] Replace the scheduler's ticket order with Toast's task queues and one turn at a time: `sched.sh`. Done when the nine scheduler files pass and no wedge.py scenario freezes. | Evidence: 11 of 926 failed in the first run, all freeze scenarios alive; the last failures were fixed after it.
- [x] Pass the unit tests of the reworked classes: `unit.sh banteng-conf-2027 'world.mongoose.banteng.runtime.*' 'world.mongoose.banteng.ArchitectureTest' 'world.mongoose.banteng.server.*'`. Done when none fails. | Evidence: 190 run, the one failure (buffered_output_length) fixed and its class rerun.
- [x] Merge the three group branches: `git merge fix/conformance-2027-01-builtins fix/conformance-2027-01-objects fix/conformance-2027-01-values`, one at a time. Done when each is merged and the code compiles. | Evidence: all three merged, including the last commits of values; the unit tests ran on the result.
- [x] Test client output and blocked clients: `unit.sh banteng-conf-2027 '*ConnectionOutputTest'`. Done when a client that stops reading delays nobody and is told what it lost. | Evidence: passes in the run of every unit test; one wait in the test itself was racy and is fixed.
- [x] Move the suite to its newest main and run all of it: `try.sh banteng-conf-2027 12`. Done when nothing fails. | Evidence: 16392 passed, 0 failed, 21 skipped (19 need the harness provider queued_tasks, 2 a non-root user); the profile leaves out 58 tests for 32-bit builds, ToastCore or builtins a stock Toast lacks.
- [x] Run CI's suite with `--profile toaststunt`: edit `.github/workflows/ci.yml`. Done when the conformance job passes on the PR. | Evidence: the MOO conformance suite job passed on the PR.
- [x] Run every unit test and check: `./gradlew check`. Done when it succeeds. | Evidence: check, fuzzTest, schedulerStress, jcstress and jmh succeeded on 4 processors, and the PR's static analysis and tests job passed.
- [x] Push and open the PR: `git push`, `gh pr create`. Done when CI is green and the merge queue has merged it. | Evidence: PR 144 merged through the queue with every check green.
- [ ] Measure Mongoose with `mbench.py banteng look 20` and fix what is slowest, step by step in `agent-notes/perf-task-slices.md`. Done when that note's PR has merged.
- [ ] Measure and fix performance on a new branch from master: JFR on the Mongoose database. Done when before and after numbers show the speedup.

## Goal
Q, 2027-01-01: "Bring this up to date with the latest conformance tests, make them all pass. pr that
work. once it is merged, then work strictly on performance -- this is unuseably slow, we can make it
vastly faster. consult Barn and toaststunt for ideas, read about Java optimization, fix bottlenecks."
Same day: "I think we have some weird deadlocks in our system definitely something to use your jvm
profiling magic on."

## State
- Baseline: suite main as of 2027-01-01, `--profile toaststunt`, Linux (WSL), Banteng master: 16350
  YAML tests selected. 615 failures were counted, but one shard ended early when jstack made its
  server panic, and vm/leaving_blocks (113) and vm/callback_endings (38) were not among them.
- The scheduler rework is committed here. The full run on it: 272 failures, all but two in the
  files of the three group branches; those two are fixed since.
- Three freezes were reproduced and fixed (every later command on every connection got no answer):
  1. `suspend(1.0e300)` and `suspend(9223372036854775807)` threw while publishing.
  2. A client that stops reading blocked the publishing thread in its socket write.
  3. Slow host work held the threads which run tasks. It has its own threads now (HostPool).

## Split
- This branch: scheduler, task order, limits, input queues, output queues, restart of reading tasks.
- fix/conformance-2027-01-objects: same-name properties, create slots, recycle owners.
- fix/conformance-2027-01-values: object_bytes, empty-map markers, verb_code names, task variables.
- fix/conformance-2027-01-builtins: pcre, argon2, curl, sqlite, distance, prepositions, WAIF recycle.

## Decisions and why
- TaskRegistry is Toast's tasks.cc: one queue per player or unlogged connection, the least used
  first, lines before background tasks, one waiting list by start time.
- The task whose turn it is runs once, directly. Before, every task ran first as an attempt without
  side effects, and time(), random(), suspending reads, forks and the like threw that away and ran
  it again. Only a spare thread runs likely next tasks early; its run counts if nothing it read has
  changed by its turn.
- Threaded builtins have their own threads, which thread_pool() sizes. MOO tasks never wait for them.
- Output follows Toast network.cc enqueue_output/push_output: writes never block a task; past
  max_queued_output the oldest lines are dropped and the client is told how many.
- Delays follow Toast tasks.cc double_to_start_tv: a delay past 64-bit seconds wraps to the minimum
  offset, so the task is ready at once.
- Boots take effect when the task stops, as in server.cc main_loop.
- A zero-delay wake no longer waits for a :recycle that reads. Asked of a real Toast server with the
  same commands: it does not wait. FinalizationControlTest said the opposite and was changed.

- A builtin whose verb raises or is aborted still finishes, with zero as the verb's answer and the
  verb's programmer as its own, calling no more verbs (execute.cc unwind_stack).
- recycle() of an anonymous object marks it and removes it after its :recycle ends, as Toast's
  FLAG_RECYCLED does; the verb sees a valid object.
- Every jump out of a block (break, continue, caught error, return) goes through Frame.leaveTo or
  Frame.runFinally, which drop the handlers, loops and finally states the target is not inside.
  Before, a loop left early was resumed by the next pass of the loop around it.
- An early run that finds garbage is run again at its turn: it cannot see what the task whose turn
  it is holds, so it once recycled an object a waiting fork still used.
- PCRE stops at Toast's match limit (10,000,000) and depth limit. java.util.regex remembers failed
  loop positions, which hides the limit, so patterns with a group get `(?!\1)` put in front.
- The suite's reference server is now MongooseMoo's ToastStunt 2.8.1 (branch with "distance() now
  returns E_INVARG when the lists differ in length"), not upstream's v2.8.1 tag: frandom() precision,
  64-bit SQLite integers, and read_http() returning a reply that ends with the connection.
- A killed task's host work runs on and its answer is dropped, as in Toast.

## Surprises
- queue_info()["hold_input"] is `usage` in the ToastStunt source in ~/src/toaststunt, but the Toast
  server the suite was recorded on reports the real option. Banteng reports the option.
- jstack/jcmd attach sends SIGQUIT when the attach listener is not running, and Banteng handles signal 3
  as a panic. Start servers with `-XX:+StartAttachListener` before dumping threads.
- A copied build folder keeps Gradle's configuration cache, whose absolute paths build the folder it
  was copied from.
- CI never got the `--profile toaststunt` switch Q approved 2026-11-28, so missing builtins still skip.

- Toast's `max_background_threads` option (E_QUOTA at the limit) is not in Banteng; no test asks for it.

## Next step
The first open step of the plan.
