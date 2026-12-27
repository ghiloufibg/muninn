package io.github.ghiloufibg.muninn.server;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The single thread that owns all mutable state. Tasks run one at a time in arrival order. After
 * each batch the engine releases the replies it produced.
 */
final class ExecutionLoop {

  private static final Logger LOG = LoggerFactory.getLogger(ExecutionLoop.class);
  private static final int MAX_BATCH = 256;

  private final BlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
  private final CommandEngine engine;
  private final Thread thread;
  private boolean running = true;

  ExecutionLoop(final CommandEngine engine) {
    this.engine = engine;
    this.thread = Thread.ofPlatform().name("muninn-execution").unstarted(this::run);
  }

  void start() {
    thread.start();
  }

  void submit(final Runnable task) {
    queue.add(task);
  }

  /** Finishes the tasks already queued, then stops. */
  void stop() {
    submit(() -> running = false);
    try {
      thread.join();
    } catch (final InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private void run() {
    final List<Runnable> batch = new ArrayList<>(MAX_BATCH);
    while (running) {
      try {
        batch.add(queue.take());
      } catch (final InterruptedException _) {
        // Only stop() ends this thread, so that queued writes are never dropped.
        continue;
      }
      queue.drainTo(batch, MAX_BATCH - 1);
      batch.forEach(ExecutionLoop::runSafely);
      batch.clear();
      runSafely(engine::endBatch);
    }
    runSafely(engine::close);
  }

  private static void runSafely(final Runnable task) {
    try {
      task.run();
    } catch (final RuntimeException failure) {
      LOG.error("Unexpected failure on the execution thread", failure);
    }
  }
}
