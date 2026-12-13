package com.minicache.core;

// one cached item, also a node of the doubly linked list used for LRU ordering
class Entry {
    final String key;
    String value;
    long expiresAt;   // epoch millis, 0 means the key never expires
    Entry prev;
    Entry next;

    Entry(String key, String value) {
        this.key = key;
        this.value = value;
    }
}
