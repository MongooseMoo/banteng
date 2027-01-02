package world.mongoose.banteng.runtime;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.FutureTask;

/**
 * The threads that run threaded builtins: Toast's background thread pool (background.cc), whose
 * size thread_pool() sets. Work past that size waits. A pool of no threads takes no work.
 */
final class HostPool implements AutoCloseable {
  @GuardedBy("this")
  private final ArrayDeque<FutureTask<?>> queued = new ArrayDeque<>();
  @GuardedBy("this")
  private final Set<FutureTask<?>> running = new HashSet<>();
  @GuardedBy("this")
  private int size;

  HostPool(int size) {
    this.size = size;
  }

  /** Returns false if the pool has no threads. Calls {@code starting} first if it has. */
  synchronized boolean execute(FutureTask<?> work, Runnable starting) {
    if (size == 0) {
      return false;
    }
    starting.run();
    queued.addLast(work);
    startQueued();
    return true;
  }

  synchronized void resize(int threads) {
    size = threads;
    startQueued();
  }

  @GuardedBy("this")
  private void startQueued() {
    while (running.size() < size && !queued.isEmpty()) {
      FutureTask<?> work = queued.removeFirst();
      running.add(work);
      Thread.ofPlatform().daemon().name("moo-host").start(() -> run(work));
    }
  }

  private void run(FutureTask<?> work) {
    try {
      work.run();
    } finally {
      synchronized (this) {
        running.remove(work);
        startQueued();
      }
    }
  }

  @Override
  public void close() {
    Set<FutureTask<?>> stopped;
    synchronized (this) {
      size = 0;
      queued.clear();
      stopped = Set.copyOf(running);
    }
    stopped.forEach(work -> work.cancel(true));
  }
}
