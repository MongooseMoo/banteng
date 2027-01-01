# Conformance 2027-01, freezes, then performance

Plan: "Bring this up to date with the latest conformance tests, make them all pass. pr that work. once it is merged, then work strictly on performance"

- [x] Replace the scheduler's ticket order with Toast's task queues and one turn at a time: `sched.sh`. Done when the nine scheduler files pass and no wedge.py scenario freezes. | Evidence: 11 of 926 failed in the first run, all freeze scenarios alive; the last failures were fixed after it.
- [x] Pass the unit tests of the reworked classes: `unit.sh banteng-conf-2027 'world.mongoose.banteng.runtime.*' 'world.mongoose.banteng.ArchitectureTest' 'world.mongoose.banteng.server.*'`. Done when none fails. | Evidence: 190 run, the one failure (buffered_output_length) fixed and its class rerun.
- [ ] Merge the three group branches: `git merge fix/conformance-2027-01-builtins fix/conformance-2027-01-objects fix/conformance-2027-01-values`, one at a time. Done when each is merged and the code compiles.
- [ ] Test client output and blocked clients: `unit.sh banteng-conf-2027 '*ConnectionOutputTest'`. Done when a client that stops reading delays nobody and is told what it lost.
- [ ] Move the suite to its newest main and run all of it: `try.sh banteng-conf-2027 12`. Done when nothing fails.
- [ ] Run CI's suite with `--profile toaststunt`: edit `.github/workflows/ci.yml`. Done when the conformance job passes on the PR.
- [ ] Run every unit test and check: `./gradlew check`. Done when it succeeds.
- [ ] Push and open the PR: `git push`, `gh pr create`. Done when CI is green and the merge queue has merged it.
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

## Surprises
- queue_info()["hold_input"] is `usage` in the ToastStunt source in ~/src/toaststunt, but the Toast
  server the suite was recorded on reports the real option. Banteng reports the option.
- jstack/jcmd attach sends SIGQUIT when the attach listener is not running, and Banteng handles signal 3
  as a panic. Start servers with `-XX:+StartAttachListener` before dumping threads.
- A copied build folder keeps Gradle's configuration cache, whose absolute paths build the folder it
  was copied from.
- CI never got the `--profile toaststunt` switch Q approved 2026-11-28, so missing builtins still skip.

## Next step
The first open step of the plan.
