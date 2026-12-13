package com.minicache.command;

import com.minicache.core.Store;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class CommandHandlerTest {

    private AtomicLong time;
    private CommandHandler h;

    @Before
    public void setUp() {
        time = new AtomicLong(5_000_000);
        h = new CommandHandler(new Store(100, 4, time::get));
    }

    @Test
    public void ping() {
        assertEquals("+PONG", h.execute("PING"));
    }

    @Test
    public void setThenGet() {
        assertEquals("+OK", h.execute("SET city kolkata"));
        assertEquals("$kolkata", h.execute("GET city"));
    }

    @Test
    public void missingKeyIsNil() {
        assertEquals("_", h.execute("GET nothing"));
    }

    @Test
    public void aValueOfMinusOneIsNotConfusedWithNil() {
        h.execute("SET n -1");
        assertEquals("$-1", h.execute("GET n"));
    }

    @Test
    public void commandsAreCaseInsensitiveAndIgnoreExtraSpaces() {
        assertEquals("+OK", h.execute("  set   a   1  "));
        assertEquals("$1", h.execute("GeT a"));
    }

    @Test
    public void blankLineGivesNoReply() {
        assertNull(h.execute(""));
        assertNull(h.execute("   "));
    }

    @Test
    public void setWithExpiry() {
        h.execute("SET k v EX 10");
        assertEquals(":10", h.execute("TTL k"));
        time.addAndGet(10_000);
        assertEquals("_", h.execute("GET k"));
        assertEquals(":-2", h.execute("TTL k"));
    }

    @Test
    public void badSetOptionsAreRejected() {
        assertEquals("-ERR syntax error", h.execute("SET k v FOO 5"));
        assertEquals("-ERR syntax error", h.execute("SET k v EX"));
        assertTrue(h.execute("SET k v EX 0").startsWith("-ERR invalid expire time"));
        assertTrue(h.execute("SET k v EX abc").startsWith("-ERR value is not an integer"));
        assertEquals("_", h.execute("GET k"));
    }

    @Test
    public void wrongNumberOfArguments() {
        assertTrue(h.execute("GET").startsWith("-ERR wrong number of arguments for 'GET'"));
        assertTrue(h.execute("SET onlykey").startsWith("-ERR wrong number of arguments for 'SET'"));
        assertTrue(h.execute("DEL").startsWith("-ERR wrong number of arguments"));
    }

    @Test
    public void unknownCommand() {
        assertEquals("-ERR unknown command 'HELLO'", h.execute("HELLO world"));
    }

    @Test
    public void incr() {
        assertEquals(":1", h.execute("INCR visits"));
        assertEquals(":2", h.execute("INCR visits"));
        h.execute("SET word text");
        assertEquals("-ERR value is not an integer or out of range", h.execute("INCR word"));
    }

    @Test
    public void delCountsRemovedKeys() {
        h.execute("SET a 1");
        h.execute("SET b 2");
        assertEquals(":2", h.execute("DEL a b missing"));
        assertEquals(":0", h.execute("EXISTS a"));
    }

    @Test
    public void exists() {
        h.execute("SET a 1");
        assertEquals(":1", h.execute("EXISTS a"));
        assertEquals(":0", h.execute("EXISTS b"));
    }

    @Test
    public void expireCommand() {
        h.execute("SET k v");
        assertEquals(":-1", h.execute("TTL k"));
        assertEquals(":1", h.execute("EXPIRE k 5"));
        assertEquals(":5", h.execute("TTL k"));
        assertEquals(":0", h.execute("EXPIRE nokey 5"));
    }

    @Test
    public void keysWithPattern() {
        h.execute("SET user:2 b");
        h.execute("SET user:1 a");
        h.execute("SET order:1 c");

        assertEquals("*2\n$user:1\n$user:2", h.execute("KEYS user:*"));
        assertEquals("*3\n$order:1\n$user:1\n$user:2", h.execute("KEYS"));
        assertEquals("*1\n$order:1", h.execute("KEYS order:?"));
        assertEquals("*0", h.execute("KEYS nomatch*"));
    }

    @Test
    public void dbsizeAndFlushall() {
        h.execute("SET a 1");
        h.execute("SET b 2");
        assertEquals(":2", h.execute("DBSIZE"));
        assertEquals("+OK", h.execute("FLUSHALL"));
        assertEquals(":0", h.execute("DBSIZE"));
    }

    @Test
    public void infoShowsCounters() {
        h.execute("SET a 1");
        h.execute("GET a");
        h.execute("GET b");
        String info = h.execute("INFO");
        assertTrue(info.startsWith("*8"));
        assertTrue(info.contains("$hits:1"));
        assertTrue(info.contains("$misses:1"));
        assertTrue(info.contains("$hit_rate:50.0%"));
    }

    @Test
    public void rewriteWithoutPersistenceIsAnError() {
        assertEquals("-ERR persistence is not enabled", h.execute("REWRITEAOF"));
    }

    @Test
    public void quit() {
        assertEquals("+BYE", h.execute("QUIT"));
    }
}
