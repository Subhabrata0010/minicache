package com.minicache.core;

import com.minicache.persistence.AofLog;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * The cache itself. Keys are spread over several shards by hash, and each shard has its
 * own lock, so threads working on different keys rarely wait for each other.
 */
public class Store implements Closeable {

    private final Shard[] shards;
    private final LongSupplier clock;
    private final long startedAt;
    private ScheduledExecutorService sweeper;
    private AofLog aof;

    // LRU is tracked per shard, so a shard with only a handful of slots would evict
    // keys just because of hash collisions. Small caches therefore use fewer shards.
    static final int MIN_KEYS_PER_SHARD = 64;

    /**
     * @param maxKeys    total capacity across all shards, 0 or less means unlimited
     * @param shardCount wanted number of shards (lowered if maxKeys is too small to share out)
     */
    public Store(int maxKeys, int shardCount, LongSupplier clock) {
        if (shardCount < 1) {
            throw new IllegalArgumentException("need at least one shard");
        }
        this.clock = clock;
        this.startedAt = clock.getAsLong();

        int count = shardCount;
        if (maxKeys > 0) {
            count = Math.max(1, Math.min(shardCount, maxKeys / MIN_KEYS_PER_SHARD));
        }
        shards = new Shard[count];
        for (int i = 0; i < count; i++) {
            // share the capacity out exactly, the first few shards take the remainder
            int capacity = maxKeys <= 0 ? Integer.MAX_VALUE : maxKeys / count + (i < maxKeys % count ? 1 : 0);
            shards[i] = new Shard(capacity, clock);
        }
    }

    public Store(int maxKeys, int shardCount) {
        this(maxKeys, shardCount, System::currentTimeMillis);
    }

    public long now() {
        return clock.getAsLong();
    }

    // ---------------------------------------------------------------- commands

    public String get(String key) {
        return shardFor(key).get(key);
    }

    public void set(String key, String value, long expiresAt) {
        shardFor(key).set(key, value, expiresAt);
    }

    public boolean delete(String key) {
        return shardFor(key).delete(key);
    }

    public boolean exists(String key) {
        return shardFor(key).exists(key);
    }

    public long incr(String key) {
        return shardFor(key).incr(key);
    }

    public boolean expireAt(String key, long timestampMillis) {
        return shardFor(key).expireAt(key, timestampMillis);
    }

    public long ttl(String key) {
        return shardFor(key).ttl(key);
    }

    public List<String> keys() {
        List<String> all = new ArrayList<>();
        for (Shard s : shards) {
            all.addAll(s.keys());
        }
        return all;
    }

    public int size() {
        int total = 0;
        for (Shard s : shards) {
            total += s.size();
        }
        return total;
    }

    public void flushAll() {
        lockAll();
        try {
            for (Shard s : shards) {
                s.clear();
            }
            if (aof != null) {
                aof.onWrite("FLUSHALL");
            }
        } finally {
            unlockAll();
        }
    }

    public Stats stats() {
        Stats total = Stats.ZERO;
        for (Shard s : shards) {
            total = total.plus(s.stats());
        }
        return total;
    }

    public int shardCount() {
        return shards.length;
    }

    public long uptimeSeconds() {
        return (clock.getAsLong() - startedAt) / 1000;
    }

    // ---------------------------------------------------------------- expiry and persistence

    /** Starts a background thread that removes expired keys even if nobody reads them. */
    public void startSweeper() {
        sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "expiry-sweeper");
            t.setDaemon(true);
            return t;
        });
        sweeper.scheduleWithFixedDelay(() -> {
            try {
                sweepAll();
            } catch (RuntimeException e) {
                System.err.println("sweeper error: " + e);
            }
        }, 100, 100, TimeUnit.MILLISECONDS);
    }

    public int sweepAll() {
        int removed = 0;
        for (Shard s : shards) {
            removed += s.sweep();
        }
        return removed;
    }

    /** Starts logging writes to the given file. Call this after replaying the old contents. */
    public void attachAof(AofLog aof) {
        this.aof = aof;
        for (Shard s : shards) {
            s.setListener(aof);
        }
    }

    /** Compacts the append-only file. All shards are paused while it runs. */
    public void rewriteAof() throws IOException {
        if (aof == null) {
            throw new IllegalStateException("persistence is not enabled");
        }
        lockAll();
        try {
            aof.rewrite(out -> {
                for (Shard s : shards) {
                    s.dump(out);
                }
            });
        } finally {
            unlockAll();
        }
    }

    @Override
    public void close() {
        if (sweeper != null) {
            sweeper.shutdownNow();
        }
    }

    // ---------------------------------------------------------------- internals

    private Shard shardFor(String key) {
        int h = key.hashCode();
        h ^= (h >>> 16);
        return shards[(h & 0x7fffffff) % shards.length];
    }

    // always taken in index order so two callers can never deadlock each other
    private void lockAll() {
        for (Shard s : shards) {
            s.lock();
        }
    }

    private void unlockAll() {
        for (int i = shards.length - 1; i >= 0; i--) {
            shards[i].unlock();
        }
    }
}
