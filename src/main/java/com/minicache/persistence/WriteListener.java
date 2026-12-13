package com.minicache.persistence;

// called by a shard (while it holds its lock) every time a write command changes the data
public interface WriteListener {
    void onWrite(String commandLine);
}
