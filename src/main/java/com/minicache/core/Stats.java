package com.minicache.core;

public record Stats(long hits, long misses, long evictions, long expired, long keys) {

    public static final Stats ZERO = new Stats(0, 0, 0, 0, 0);

    public Stats plus(Stats o) {
        return new Stats(hits + o.hits, misses + o.misses, evictions + o.evictions,
                expired + o.expired, keys + o.keys);
    }
}
