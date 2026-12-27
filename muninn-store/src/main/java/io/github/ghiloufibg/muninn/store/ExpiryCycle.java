package io.github.ghiloufibg.muninn.store;

import java.time.Duration;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Reclaims expired keys nobody reads. It samples random keys with an expiry and keeps going while
 * more than a quarter of a sample has expired, so effort follows the amount of garbage.
 */
public final class ExpiryCycle {

  private static final int SAMPLE_SIZE = 20;
  private static final int REPEAT_THRESHOLD = SAMPLE_SIZE / 4;

  private final Keyspace keyspace;
  private final LongSupplier nanoTime;
  private int nextDatabase;

  public ExpiryCycle(final Keyspace keyspace, final LongSupplier nanoTime) {
    this.keyspace = keyspace;
    this.nanoTime = nanoTime;
  }

  /** Stops once the budget is spent, resuming with the same database next time. */
  public void run(final Duration budget) {
    final long deadline = nanoTime.getAsLong() + budget.toNanos();
    final List<Db> databases = keyspace.databases();
    for (int visited = 0; visited < databases.size(); visited++) {
      final Db db = databases.get(nextDatabase);
      int expired;
      do {
        if (nanoTime.getAsLong() - deadline >= 0) {
          return;
        }
        expired = db.expireSample(SAMPLE_SIZE);
      } while (expired > REPEAT_THRESHOLD);
      nextDatabase = (nextDatabase + 1) % databases.size();
    }
  }
}
