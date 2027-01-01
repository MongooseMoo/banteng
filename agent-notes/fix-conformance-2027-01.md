# Conformance 2027-01, freezes, then performance

## Goal
Q, 2027-01-01: "Bring this up to date with the latest conformance tests, make them all pass. pr that
work. once it is merged, then work strictly on performance -- this is unuseably slow, we can make it
vastly faster. consult Barn and toaststunt for ideas, read about Java optimization, fix bottlenecks."
Same day: "I think we have some weird deadlocks in our system definitely something to use your jvm
profiling magic on."

## State
- Baseline: suite main as of 2027-01-01, `--profile toaststunt`, Linux (WSL), Banteng master:
  16350 YAML tests selected, 615 failed. Three of those runs' last results are invalid: jstack sent
  signal 3 to one live server at 12:42:17 and Banteng panicked (see Surprises).
- Reproduced freezes (every later command on every connection gets no answer):
  1. `suspend(1.0e300)` and `suspend(9223372036854775807)`: Math.addExact in
     PublicationScheduler.publishSuspension throws on the draining thread, publicationDraining stays
     true, nothing publishes again.
  2. A client that stops reading: the draining thread blocks in the socket write
     (MooServer.ConnectionOutput).
  `fork (1.0e300)` loses the task without an error; the server survives.
- Most slow tests are not freezes: they poll about 5 s for a result that never comes (wrong order).

## Split
- This branch: scheduler, task order, limits, input queues, output queues, restart of reading tasks.
- fix/conformance-2027-01-objects: same-name properties, create slots, recycle owners.
- fix/conformance-2027-01-values: object_bytes, empty-map markers, verb_code names, task variables.
- fix/conformance-2027-01-builtins: pcre, argon2, curl, sqlite, distance, prepositions, WAIF recycle.

## Decisions and why
- Output follows Toast network.cc enqueue_output/push_output: writes never block a task; past
  max_queued_output the oldest lines are dropped and the client is told how many.
- Delays follow Toast tasks.cc double_to_start_tv: a delay past 64-bit seconds wraps to the minimum
  offset, so the task is ready at once.

## Surprises
- jstack/jcmd attach sends SIGQUIT when the attach listener is not running, and Banteng handles signal 3
  as a panic. Start servers with `-XX:+StartAttachListener` before dumping threads.
- CI never got the `--profile toaststunt` switch Q approved 2026-11-28, so missing builtins still skip.

## Next step
Fix the scheduler and output queue here, merge the three group branches, run everything, open the PR.
