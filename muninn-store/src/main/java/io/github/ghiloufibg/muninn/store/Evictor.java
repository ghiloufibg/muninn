package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Keeps the keyspace within its memory limit. Exact LRU would need every read to reorder a linked
 * list of all keys. Instead each eviction samples a few keys, and the best candidates seen so far
 * stay in a small pool, which gets close to exact LRU at a fraction of the cost.
 */
public final class Evictor {

  public static final long UNLIMITED = 0;

  private static final int SAMPLES_PER_ROUND = 5;
  private static final int POOL_SIZE = 16;

  /** Lower ranks are evicted first: the oldest access, or the nearest expiry. */
  record Candidate(Db db, Bytes key, long rank) {}

  private final Keyspace keyspace;
  private final List<Candidate> pool = new ArrayList<>();
  private long maxBytes = UNLIMITED;
  private EvictionPolicy policy = EvictionPolicy.NOEVICTION;
  private int nextDatabase;

  public Evictor(final Keyspace keyspace) {
    this.keyspace = keyspace;
  }

  public void setMaxBytes(final long bytes) {
    maxBytes = bytes;
  }

  public long maxBytes() {
    return maxBytes;
  }

  public void setPolicy(final EvictionPolicy newPolicy) {
    policy = newPolicy;
    pool.clear();
  }

  public EvictionPolicy policy() {
    return policy;
  }

  /** Evicts until memory is within the limit. Returns false if it still is not. */
  public boolean makeRoom() {
    while (isOverLimit()) {
      final Optional<Candidate> victim =
          switch (policy) {
            case NOEVICTION -> Optional.empty();
            case ALLKEYS_RANDOM -> randomCandidate();
            case ALLKEYS_LRU, VOLATILE_TTL -> bestCandidate();
          };
      if (victim.isEmpty()) {
        return false;
      }
      victim.get().db.evict(victim.get().key);
    }
    return true;
  }

  private boolean isOverLimit() {
    return maxBytes != UNLIMITED && keyspace.usedBytes() > maxBytes;
  }

  private Optional<Candidate> randomCandidate() {
    final int databases = keyspace.databases().size();
    for (int i = 0; i < databases; i++) {
      final Db db = keyspace.db(nextDatabase);
      nextDatabase = (nextDatabase + 1) % databases;
      final Optional<Bytes> key = db.randomKey();
      if (key.isPresent()) {
        return key.map(chosen -> new Candidate(db, chosen, 0));
      }
    }
    return Optional.empty();
  }

  private Optional<Candidate> bestCandidate() {
    refillPool();
    while (!pool.isEmpty()) {
      final Candidate best = pool.removeFirst();
      // A key used, re-expired or removed since it was sampled is no longer a valid choice.
      if (best.db.evictionRank(best.key, policy).filter(rank -> rank == best.rank).isPresent()) {
        return Optional.of(best);
      }
    }
    // Every pooled key was stale. Fresh samples cannot be, so one more round settles it.
    refillPool();
    return pool.isEmpty() ? Optional.empty() : Optional.of(pool.removeFirst());
  }

  private void refillPool() {
    for (final Db db : keyspace.databases()) {
      for (int i = 0; i < SAMPLES_PER_ROUND; i++) {
        db.sampleForEviction(policy).ifPresent(this::offer);
      }
    }
  }

  private void offer(final Candidate candidate) {
    final boolean isWorse = pool.size() == POOL_SIZE && candidate.rank >= pool.getLast().rank;
    if (isWorse || pool.contains(candidate)) {
      return;
    }
    final int found =
        Collections.binarySearch(pool, candidate, Comparator.comparingLong(Candidate::rank));
    pool.add(found < 0 ? -(found + 1) : found, candidate);
    if (pool.size() > POOL_SIZE) {
      pool.removeLast();
    }
  }
}
