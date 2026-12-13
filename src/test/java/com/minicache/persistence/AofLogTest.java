package com.minicache.persistence;

import com.minicache.command.CommandHandler;
import com.minicache.core.Store;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;

public class AofLogTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final AtomicLong time = new AtomicLong(9_000_000);

    // boots a store the same way Main does: open file, replay, then start logging
    private class Node implements AutoCloseable {
        final CommandHandler h;
        final AofLog aof;

        Node(Path file) throws IOException {
            Store store = new Store(1000, 4, time::get);
            h = new CommandHandler(store);
            aof = new AofLog(file);
            aof.replay(h::execute);
            store.attachAof(aof);
        }

        @Override
        public void close() throws IOException {
            aof.close();
        }
    }

    @Test
    public void dataSurvivesARestart() throws Exception {
        Path file = tmp.newFile("data.aof").toPath();
        try (Node n = new Node(file)) {
            n.h.execute("SET a 1");
            n.h.execute("SET b 2");
            n.h.execute("INCR a");
            n.h.execute("DEL b");
            n.h.execute("SET c hello");
        }
        try (Node n = new Node(file)) {
            assertEquals("$2", n.h.execute("GET a"));
            assertEquals("_", n.h.execute("GET b"));
            assertEquals("$hello", n.h.execute("GET c"));
        }
    }

    @Test
    public void ttlSurvivesARestartAndStillExpires() throws Exception {
        Path file = tmp.newFile("ttl.aof").toPath();
        try (Node n = new Node(file)) {
            n.h.execute("SET t v EX 100");
            n.h.execute("SET e v");
            n.h.execute("EXPIRE e 50");
        }
        time.addAndGet(30_000);
        try (Node n = new Node(file)) {
            assertEquals(":70", n.h.execute("TTL t"));       // deadline is absolute, not restarted
            assertEquals(":20", n.h.execute("TTL e"));
            time.addAndGet(100_000);
            assertEquals("_", n.h.execute("GET t"));
        }
    }

    @Test
    public void keysThatExpiredWhileDownStayGone() throws Exception {
        Path file = tmp.newFile("gone.aof").toPath();
        try (Node n = new Node(file)) {
            n.h.execute("SET k v EX 10");
            n.h.execute("SET n 5 EX 10");
            n.h.execute("INCR n");
        }
        time.addAndGet(20_000);
        try (Node n = new Node(file)) {
            assertEquals("_", n.h.execute("GET k"));
            assertEquals("_", n.h.execute("GET n"));
            assertEquals(":1", n.h.execute("INCR n"));       // starts fresh, old value not resurrected
        }
    }

    @Test
    public void flushAllIsRemembered() throws Exception {
        Path file = tmp.newFile("flush.aof").toPath();
        try (Node n = new Node(file)) {
            n.h.execute("SET a 1");
            n.h.execute("FLUSHALL");
            n.h.execute("SET b 2");
        }
        try (Node n = new Node(file)) {
            assertEquals("_", n.h.execute("GET a"));
            assertEquals("$2", n.h.execute("GET b"));
        }
    }

    @Test
    public void halfWrittenLastLineIsDropped() throws Exception {
        Path file = tmp.newFile("torn.aof").toPath();
        Files.writeString(file, "SET a 1\nSET b 2\nSET c 3");   // crashed in the middle of the last write

        try (Node n = new Node(file)) {
            assertEquals("$1", n.h.execute("GET a"));
            assertEquals("$2", n.h.execute("GET b"));
            assertEquals("_", n.h.execute("GET c"));
            n.h.execute("SET d 4");
        }
        try (Node n = new Node(file)) {
            assertEquals("$4", n.h.execute("GET d"));          // not glued onto the broken line
            assertEquals("_", n.h.execute("GET c"));
        }
    }

    @Test
    public void emptyFileIsFine() throws Exception {
        Path file = tmp.newFile("empty.aof").toPath();
        try (Node n = new Node(file)) {
            assertEquals(":0", n.h.execute("DBSIZE"));
        }
    }

    @Test
    public void rewriteShrinksTheFileAndKeepsTheData() throws Exception {
        Path file = tmp.newFile("rewrite.aof").toPath();
        try (Node n = new Node(file)) {
            for (int i = 0; i < 1000; i++) {
                n.h.execute("SET counter v" + i);
            }
            n.h.execute("SET keep me EX 500");
            n.h.execute("SET gone x");
            n.h.execute("DEL gone");
            assertEquals(1003, Files.readAllLines(file).size());

            assertEquals("+OK", n.h.execute("REWRITEAOF"));
            assertEquals(2, Files.readAllLines(file).size());

            n.h.execute("SET after rewrite");                  // logging must keep working
        }
        try (Node n = new Node(file)) {
            assertEquals("$v999", n.h.execute("GET counter"));
            assertEquals("$me", n.h.execute("GET keep"));
            assertEquals(":500", n.h.execute("TTL keep"));
            assertEquals("$rewrite", n.h.execute("GET after"));
            assertEquals("_", n.h.execute("GET gone"));
        }
    }
}
