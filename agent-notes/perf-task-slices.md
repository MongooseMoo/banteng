# Make Banteng fast on the Mongoose database

Plan: "once it is merged, then work strictly on performance -- this is unuseably slow, we can make it vastly faster. consult Barn and toaststunt for ideas, read about Java optimization, fix bottlenecks."

- [x] Stop the garbage scan and checkpoints from holding up tasks: `unit.sh banteng-perf`. Done when neither runs long on the scheduler thread in a Mongoose recording and every unit test passes. | Evidence: all garbage scans together took 0.5 s in the recording, checkpoints were written on the moo-checkpoint thread, and the whole unit test task succeeded.
- [ ] Speed up the interpreter's basic operations: `opbench.py`. Done when each is near ToastStunt or Barn.
- [ ] Run every unit test and the whole conformance suite: `try.sh banteng-perf 12`. Done when nothing fails.
- [ ] Open the PR with before and after numbers: `gh pr create`. Done when CI is green and it has merged.

## Goal

Players on a large world should not wait for Banteng. The measure is the time to answer a guest's
`look` and an unknown command on the Mongoose checkpoint, compared with ToastStunt on the same
machine and the same file.

## State

Measured in WSL with no outside network, during the first minute or so after start. "Before" and
ToastStunt are one run; "this branch" gives both of its two runs.

| | ToastStunt | Banteng before | This branch |
| --- | --- | --- | --- |
| look, median | 0.07 s | 0.29 s | 0.09 s, 0.10 s |
| look, worst | 1.9 s | 12.9 s | 3.0 s, 2.9 s |
| unknown command, median | 0.05 s | 0.09 s | 0.05 s, 0.08 s |
| unknown command, worst | 1.5 s | 12.6 s | 3.3 s, 3.1 s |
| greeting after start | 10.2 s | 23.5 s | 17.1 s, 17.8 s |

Basic operations, in nanoseconds per pass:

| | ToastStunt | Barn | Banteng before | This branch |
| --- | --- | --- | --- | --- |
| empty loop | 10 | 13 | 119 | 57 |
| add | 33 | 40 | 300 | 161 |
| property read | 134 | 252 | 533 | 287 |
| property write | 87 | 431 | 1347 | 1130 |
| verb call | 323 | 458 | 2436 | 404 |
| verb call with arguments | 631 | 1126 | 4027 | 909 |
| `length()` | 82 | 112 | 3146 | 303 |
| `respond_to()` | 337 | 342 | 4575 | 648 |
| append to a list of up to 100 | 302 | 196 | 1095 | 613 |
| set an element of a list of 100 | 484 | 731 | 2822 | 1971 |
| write to a map of 1000 | 9068 | 643 | 62044 | 51013 |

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

## Surprises

- Mongoose needs `--promote-numbers=true`. Without it the world raises type errors and logs them,
  which spoils every measurement.
- The database starts two checkpoints within about 20 seconds of each other after starting.
- Some tasks of `#0:server_started` and `#9655:wake` run for 3 seconds on Banteng, the whole limit.
- Two reads of the thread CPU time made up most of the 3 microseconds of every builtin call.

## Next step

Maps and lists copy themselves on every write. Then the tasks that still run for 3 seconds, startup,
and the memory Banteng uses (9 to 10 GB here, ToastStunt 1.2 GB).
