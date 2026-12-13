package com.minicache.core;

import com.minicache.persistence.WriteListener;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * One partition of the store. It owns a HashMap for O(1) lookup and a doubly linked list
 * that keeps entries ordered by recent use (head = most recent, tail = least recent).
 * Every operation takes the shard lock, so a shard is safe to use from many threads.
 */
public class Shard {

    private record Expiry(String key, long at) {}

    private final int capacity;
    private final LongSupplier clock;
    private final ReentrantLock lock = new ReentrantLock();

    private final Map<String, Entry> map = new HashMap<>();
    private final Entry head = new Entry(null, null);
    private final Entry tail = new Entry(null, null);

    // min-heap on expiry time so the sweeper only looks at keys that are actually due.
    // Old items are not removed when a TTL changes, they are just skipped when they come up.
    private final PriorityQueue<Expiry> expiryQueue =
            new PriorityQueue<>(Comparator.comparingLong(Expiry::at));

    private volatile WriteListener listener;

    private long hits;
    private long misses;
    private long evictions;
    private long expiredKeys;

    public Shard(int capacity, LongSupplier clock) {
        this.capacity = capacity;
        this.clock = clock;
        head.next = tail;
        tail.prev = head;
    }

    public void setListener(WriteListener listener) {
        this.listener = listener;
    }

    public void lock() {
        lock.lock();
    }

    public void unlock() {
        lock.unlock();
    }

    // ---------------------------------------------------------------- commands

    public String get(String key) {
        lock.lock();
        try {
            Entry e = live(key);
            if (e == null) {
                misses++;
                return null;
            }
            hits++;
            moveToFront(e);
            return e.value;
        } finally {
            lock.unlock();
        }
    }

    public void set(String key, String value, long expiresAt) {
        lock.lock();
        try {
            Entry e = live(key);
            if (e == null) {
                e = new Entry(key, value);
                map.put(key, e);
                addFront(e);
                if (map.size() > capacity) {
                    evictOne();
                }
            } else {
                e.value = value;
                moveToFront(e);
            }
            e.expiresAt = expiresAt;
            if (expiresAt != 0) {
                expiryQueue.add(new Expiry(key, expiresAt));
            }
            log(setLine(e));
        } finally {
            lock.unlock();
        }
    }

    public boolean delete(String key) {
        lock.lock();
        try {
            Entry e = live(key);
            if (e == null) {
                return false;
            }
            remove(e);
            log("DEL " + key);
            return true;
        } finally {
            lock.unlock();
        }
    }

    public boolean exists(String key) {
        lock.lock();
        try {
            return live(key) != null;
        } finally {
            lock.unlock();
        }
    }

    /** Adds one to an integer value (a missing key counts as 0). Keeps any existing TTL. */
    public long incr(String key) {
        lock.lock();
        try {
            Entry e = live(key);
            long next;
            if (e == null) {
                next = 1;
                e = new Entry(key, "1");
                map.put(key, e);
                addFront(e);
                if (map.size() > capacity) {
                    evictOne();
                }
            } else {
                try {
                    next = Math.addExact(Long.parseLong(e.value), 1);
                } catch (NumberFormatException | ArithmeticException ex) {
                    throw new NumberFormatException("value is not an integer or out of range");
                }
                e.value = Long.toString(next);
                moveToFront(e);
            }
            // logged as a plain SET so replaying it never depends on what the key held before
            log(setLine(e));
            return next;
        } finally {
            lock.unlock();
        }
    }

    public boolean expireAt(String key, long timestampMillis) {
        lock.lock();
        try {
            Entry e = live(key);
            if (e == null) {
                return false;
            }
            if (timestampMillis <= clock.getAsLong()) {
                remove(e);
            } else {
                e.expiresAt = timestampMillis;
                expiryQueue.add(new Expiry(key, timestampMillis));
            }
            log("PEXPIREAT " + key + " " + timestampMillis);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** Remaining seconds, -1 if the key has no TTL, -2 if it does not exist. */
    public long ttl(String key) {
        lock.lock();
        try {
            Entry e = live(key);
            if (e == null) {
                return -2;
            }
            if (e.expiresAt == 0) {
                return -1;
            }
            long remainingMs = e.expiresAt - clock.getAsLong();
            return (remainingMs + 999) / 1000;
        } finally {
            lock.unlock();
        }
    }

    public List<String> keys() {
        lock.lock();
        try {
            long now = clock.getAsLong();
            List<String> result = new ArrayList<>();
            for (Entry e : map.values()) {
                if (e.expiresAt == 0 || e.expiresAt > now) {
                    result.add(e.key);
                }
            }
            return result;
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try {
            return map.size();
        } finally {
            lock.unlock();
        }
    }

    public void clear() {
        lock.lock();
        try {
            map.clear();
            expiryQueue.clear();
            head.next = tail;
            tail.prev = head;
        } finally {
            lock.unlock();
        }
    }

    /** Removes keys whose TTL has passed. Called from the background sweeper thread. */
    public int sweep() {
        lock.lock();
        try {
            long now = clock.getAsLong();
            int removed = 0;
            // cap the work per run so one shard never blocks clients for long
            while (removed < 1000 && !expiryQueue.isEmpty() && expiryQueue.peek().at() <= now) {
                Expiry due = expiryQueue.poll();
                Entry e = map.get(due.key());
                if (e != null && e.expiresAt == due.at()) {
                    remove(e);
                    expiredKeys++;
                    removed++;
                }
            }
            return removed;
        } finally {
            lock.unlock();
        }
    }

    public Stats stats() {
        lock.lock();
        try {
            return new Stats(hits, misses, evictions, expiredKeys, map.size());
        } finally {
            lock.unlock();
        }
    }

    /** Writes SET commands that rebuild this shard, least recently used first. */
    public void dump(Consumer<String> out) {
        lock.lock();
        try {
            long now = clock.getAsLong();
            for (Entry e = tail.prev; e != head; e = e.prev) {
                if (e.expiresAt == 0 || e.expiresAt > now) {
                    out.accept(setLine(e));
                }
            }
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------- internals

    // returns the entry only if it exists and has not expired (expired ones are removed here)
    private Entry live(String key) {
        Entry e = map.get(key);
        if (e == null) {
            return null;
        }
        if (e.expiresAt != 0 && e.expiresAt <= clock.getAsLong()) {
            remove(e);
            expiredKeys++;
            return null;
        }
        return e;
    }

    private void remove(Entry e) {
        unlink(e);
        map.remove(e.key);
    }

    private void evictOne() {
        Entry last = tail.prev;
        if (last == head) {
            return;
        }
        remove(last);
        evictions++;
    }

    private void addFront(Entry e) {
        e.next = head.next;
        e.prev = head;
        head.next.prev = e;
        head.next = e;
    }

    private void unlink(Entry e) {
        e.prev.next = e.next;
        e.next.prev = e.prev;
    }

    private void moveToFront(Entry e) {
        unlink(e);
        addFront(e);
    }

    private static String setLine(Entry e) {
        String line = "SET " + e.key + " " + e.value;
        return e.expiresAt == 0 ? line : line + " PXAT " + e.expiresAt;
    }

    private void log(String line) {
        WriteListener l = listener;
        if (l != null) {
            l.onWrite(line);
        }
    }
}
