package com.minicache.core;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class StoreTest {

    private AtomicLong time;
    private Store store;

    @Before
    public void setUp() {
        time = new AtomicLong(1_000_000);
        store = new Store(100, 1, time::get);
    }

    @Test
    public void setThenGet() {
        store.set("name", "adi", 0);
        assertEquals("adi", store.get("name"));
    }

    @Test
    public void missingKeyReturnsNull() {
        assertNull(store.get("nothing"));
    }

    @Test
    public void overwriteReplacesValue() {
        store.set("k", "one", 0);
        store.set("k", "two", 0);
        assertEquals("two", store.get("k"));
        assertEquals(1, store.size());
    }

    @Test
    public void deleteTellsIfKeyExisted() {
        store.set("k", "v", 0);
        assertTrue(store.delete("k"));
        assertFalse(store.delete("k"));
        assertNull(store.get("k"));
    }

    @Test
    public void evictsLeastRecentlyUsedKey() {
        Store small = new Store(3, 1, time::get);
        small.set("a", "1", 0);
        small.set("b", "2", 0);
        small.set("c", "3", 0);
        small.get("a");              // a is now the most recently used, b the oldest
        small.set("d", "4", 0);      // over capacity, b should go

        assertNull(small.get("b"));
        assertEquals("1", small.get("a"));
        assertEquals("3", small.get("c"));
        assertEquals("4", small.get("d"));
        assertEquals(1, small.stats().evictions());
        assertEquals(3, small.size());
    }

    @Test
    public void overwriteCountsAsUse() {
        Store small = new Store(2, 1, time::get);
        small.set("a", "1", 0);
        small.set("b", "2", 0);
        small.set("a", "updated", 0);
        small.set("c", "3", 0);      // b is the oldest now

        assertNull(small.get("b"));
        assertEquals("updated", small.get("a"));
    }

    @Test
    public void unlimitedWhenMaxKeysIsZero() {
        Store big = new Store(0, 4, time::get);
        for (int i = 0; i < 5000; i++) {
            big.set("k" + i, "v", 0);
        }
        assertEquals(5000, big.size());
        assertEquals(0, big.stats().evictions());
    }

    @Test
    public void totalCapacityIsExactAcrossShards() {
        Store sharded = new Store(1000, 7, time::get);      // 1000 does not divide evenly by 7
        for (int i = 0; i < 50_000; i++) {
            sharded.set("key" + i, "v", 0);
        }
        assertEquals(1000, sharded.size());
        assertEquals(49_000, sharded.stats().evictions());
    }

    @Test
    public void smallCachesUseFewerShards() {
        assertEquals(1, new Store(5, 16, time::get).shardCount());
        assertEquals(4, new Store(256, 16, time::get).shardCount());
        assertEquals(16, new Store(10_000, 16, time::get).shardCount());
        assertEquals(16, new Store(0, 16, time::get).shardCount());
    }

    @Test
    public void tinyCacheEvictsOnlyWhenFull() {
        Store tiny = new Store(5, 16, time::get);
        for (int i = 0; i < 5; i++) {
            tiny.set("k" + i, "v", 0);
        }
        assertEquals(5, tiny.size());
        assertEquals(0, tiny.stats().evictions());           // nothing lost before it is full
    }

    @Test
    public void keyExpiresAtItsDeadline() {
        store.set("k", "v", time.get() + 5000);
        time.addAndGet(4999);
        assertEquals("v", store.get("k"));
        time.addAndGet(1);
        assertNull(store.get("k"));
        assertEquals(1, store.stats().expired());
    }

    @Test
    public void sweepRemovesExpiredKeysNobodyReads() {
        store.set("temp", "v", time.get() + 1000);
        store.set("forever", "v", 0);
        time.addAndGet(1000);

        assertEquals(1, store.sweepAll());
        assertEquals(1, store.size());
        assertEquals("v", store.get("forever"));
    }

    @Test
    public void ttlReportsRemainingSeconds() {
        store.set("k", "v", time.get() + 10_000);
        assertEquals(10, store.ttl("k"));
        time.addAndGet(1500);
        assertEquals(9, store.ttl("k"));       // 8.5s left rounds up

        store.set("plain", "v", 0);
        assertEquals(-1, store.ttl("plain"));
        assertEquals(-2, store.ttl("missing"));
    }

    @Test
    public void extendingTtlIsNotCutShortByTheOldDeadline() {
        store.set("k", "v", time.get() + 1000);
        store.expireAt("k", time.get() + 5000);
        time.addAndGet(1500);

        assertEquals(0, store.sweepAll());     // the old queue item must be ignored
        assertEquals("v", store.get("k"));
    }

    @Test
    public void plainSetRemovesTheOldTtl() {
        store.set("k", "v", time.get() + 1000);
        store.set("k", "again", 0);
        time.addAndGet(5000);
        assertEquals("again", store.get("k"));
    }

    @Test
    public void expireAtInThePastDeletesTheKey() {
        store.set("k", "v", 0);
        assertTrue(store.expireAt("k", time.get() - 1));
        assertNull(store.get("k"));
        assertFalse(store.expireAt("missing", time.get() + 1000));
    }

    @Test
    public void incrStartsAtOneAndCounts() {
        assertEquals(1, store.incr("hits"));
        assertEquals(2, store.incr("hits"));
        assertEquals("2", store.get("hits"));
    }

    @Test
    public void incrOnTextFails() {
        store.set("name", "adi", 0);
        try {
            store.incr("name");
            fail("expected NumberFormatException");
        } catch (NumberFormatException expected) {
            assertEquals("adi", store.get("name"));   // value untouched
        }
    }

    @Test
    public void incrOverflowFails() {
        store.set("big", String.valueOf(Long.MAX_VALUE), 0);
        try {
            store.incr("big");
            fail("expected NumberFormatException");
        } catch (NumberFormatException expected) {
            // fine
        }
    }

    @Test
    public void incrKeepsTheTtl() {
        store.set("n", "5", time.get() + 10_000);
        store.incr("n");
        assertEquals(10, store.ttl("n"));
    }

    @Test
    public void keysSkipsExpiredOnes() {
        store.set("a", "1", time.get() + 100);
        store.set("b", "2", 0);
        time.addAndGet(200);
        assertEquals(List.of("b"), store.keys());
    }

    @Test
    public void hitsAndMissesAreCounted() {
        store.set("k", "v", 0);
        store.get("k");
        store.get("k");
        store.get("nope");
        Stats s = store.stats();
        assertEquals(2, s.hits());
        assertEquals(1, s.misses());
    }

    @Test
    public void flushAllEmptiesEverything() {
        Store many = new Store(0, 8, time::get);
        for (int i = 0; i < 100; i++) {
            many.set("k" + i, "v", time.get() + 1000);
        }
        many.flushAll();
        assertEquals(0, many.size());
        assertNull(many.get("k5"));
        many.set("k5", "back", 0);
        assertNotNull(many.get("k5"));
    }

    // ---------------------------------------------------------------- concurrency

    @Test(timeout = 30_000)
    public void concurrentIncrementsAreNotLost() throws Exception {
        Store shared = new Store(0, 16);
        int threads = 8;
        int perThread = 10_000;
        runInParallel(threads, () -> {
            for (int i = 0; i < perThread; i++) {
                shared.incr("counter");
            }
        });
        assertEquals(String.valueOf(threads * perThread), shared.get("counter"));
    }

    @Test(timeout = 30_000)
    public void concurrentMixedWorkStaysWithinCapacity() throws Exception {
        Store shared = new Store(100, 4);
        shared.startSweeper();
        try {
            runInParallel(8, () -> {
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                for (int i = 0; i < 20_000; i++) {
                    String key = "k" + rnd.nextInt(1000);
                    int op = rnd.nextInt(10);
                    if (op < 5) {
                        shared.get(key);
                    } else if (op < 8) {
                        shared.set(key, "v" + i, rnd.nextBoolean() ? System.currentTimeMillis() + 50 : 0);
                    } else if (op < 9) {
                        shared.delete(key);
                    } else {
                        shared.ttl(key);
                    }
                }
            });
            assertTrue("size was " + shared.size(), shared.size() <= 100);
        } finally {
            shared.close();
        }
    }

    private static void runInParallel(int threads, Runnable task) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> errors = new ArrayList<>();
        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> {
                try {
                    start.await();
                    task.run();
                } catch (Throwable e) {
                    synchronized (errors) {
                        errors.add(e);
                    }
                }
            });
            workers.add(t);
            t.start();
        }
        start.countDown();
        for (Thread t : workers) {
            t.join();
        }
        if (!errors.isEmpty()) {
            throw new AssertionError("a worker thread failed", errors.get(0));
        }
    }
}
