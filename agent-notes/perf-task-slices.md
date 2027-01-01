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

Measured in WSL with no outside network, one run each, during the first minute or two after start:

| Server | look median | look worst | unknown command median | unknown command worst | greeting after start |
| --- | --- | --- | --- | --- | --- |
| ToastStunt | 0.07 s | 1.9 s | 0.05 s | 1.5 s | 10.2 s |
| Banteng before | 0.29 s | 12.9 s | 0.09 s | 12.6 s | 23.5 s |
| Banteng with this branch | 0.53 s | 3.6 s | 0.19 s | 3.8 s | 20.6 s |

The worst waits are much shorter. The medians are not better, and one run each cannot tell whether
they are worse: they include waits behind other tasks.

In the recording of this branch all garbage scans together took 0.5 s, and the checkpoint writer ran on its own thread.

Basic operations, in nanoseconds per pass (ToastStunt, Barn, Banteng): empty loop 10, 12, 119; verb
call 323, 463, 2436; `length()` 83, 113, 3146; property write 91, 445, 1347; 1000 writes to a map
11703, 670, 62044.

## Decisions and why

- The collector carries forward the set of anonymous objects and WAIFs that nothing permanent holds,
  and updates it from the records each commit changed, instead of walking them all after every slice
  of every task. A random test compares it with a full trace.
- Each stopped task remembers which anonymous objects and WAIFs it refers to.
- Checkpoints are written by one thread of their own from an immutable snapshot, as ToastStunt forks
  a process. They are written in order. The one written at shutdown is waited for.

## Surprises

- Mongoose needs `--promote-numbers=true`. Without it the world raises type errors and logs them,
  which spoils every measurement.
- The database starts two checkpoints within about 20 seconds of each other after starting.
- Some tasks of `#0:server_started` and `#9655:wake` run for 3 seconds on Banteng, the whole limit.
- A builtin call costs about 3 microseconds, far more than the other operations.

## Next step

Find what a builtin call spends its time on, then the loop and verb call.
