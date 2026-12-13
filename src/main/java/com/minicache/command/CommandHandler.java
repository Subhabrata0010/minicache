package com.minicache.command;

import com.minicache.core.Stats;
import com.minicache.core.Store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Turns one line of text into a store call and builds the reply.
 *
 * Reply format (first character tells the type):
 *   +text    simple status        -text   error
 *   :123     integer              $text   string value
 *   _        nil (key not found)  *N      array, followed by N lines
 */
public class CommandHandler {

    private final Store store;

    public CommandHandler(Store store) {
        this.store = store;
    }

    /** Returns the reply, or null if the line was empty. */
    public String execute(String line) {
        String trimmed = line.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String[] p = trimmed.split("\\s+");
        String cmd = p[0].toUpperCase();

        try {
            return switch (cmd) {
                case "PING" -> "+PONG";
                case "SET" -> set(p);
                case "GET" -> p.length != 2 ? wrongArgs(cmd) : bulk(store.get(p[1]));
                case "DEL" -> del(p);
                case "EXISTS" -> p.length != 2 ? wrongArgs(cmd) : integer(store.exists(p[1]) ? 1 : 0);
                case "INCR" -> p.length != 2 ? wrongArgs(cmd) : integer(store.incr(p[1]));
                case "EXPIRE" -> expire(p);
                case "PEXPIREAT" -> pexpireat(p);
                case "TTL" -> p.length != 2 ? wrongArgs(cmd) : integer(store.ttl(p[1]));
                case "KEYS" -> keys(p);
                case "DBSIZE" -> integer(store.size());
                case "FLUSHALL" -> flushAll();
                case "INFO" -> info();
                case "REWRITEAOF" -> rewriteAof();
                case "QUIT" -> "+BYE";
                default -> "-ERR unknown command '" + p[0] + "'";
            };
        } catch (NumberFormatException e) {
            return "-ERR value is not an integer or out of range";
        } catch (UncheckedIOException | IOException e) {
            return "-ERR persistence error: " + e.getMessage();
        } catch (IllegalStateException e) {
            return "-ERR " + e.getMessage();
        }
    }

    // SET key value [EX seconds] [PXAT epochMillis]
    private String set(String[] p) {
        if (p.length < 3) {
            return wrongArgs("SET");
        }
        long expiresAt = 0;
        for (int i = 3; i < p.length; i += 2) {
            if (i + 1 >= p.length) {
                return "-ERR syntax error";
            }
            String option = p[i].toUpperCase();
            long n = Long.parseLong(p[i + 1]);
            if (n <= 0) {
                return "-ERR invalid expire time in 'SET' command";
            }
            if (option.equals("EX")) {
                expiresAt = store.now() + n * 1000;
            } else if (option.equals("PXAT")) {
                expiresAt = n;
            } else {
                return "-ERR syntax error";
            }
        }
        store.set(p[1], p[2], expiresAt);
        return "+OK";
    }

    private String del(String[] p) {
        if (p.length < 2) {
            return wrongArgs("DEL");
        }
        int removed = 0;
        for (int i = 1; i < p.length; i++) {
            if (store.delete(p[i])) {
                removed++;
            }
        }
        return integer(removed);
    }

    private String expire(String[] p) {
        if (p.length != 3) {
            return wrongArgs("EXPIRE");
        }
        long seconds = Long.parseLong(p[2]);
        return integer(store.expireAt(p[1], store.now() + seconds * 1000) ? 1 : 0);
    }

    private String pexpireat(String[] p) {
        if (p.length != 3) {
            return wrongArgs("PEXPIREAT");
        }
        return integer(store.expireAt(p[1], Long.parseLong(p[2])) ? 1 : 0);
    }

    private String keys(String[] p) {
        Pattern pattern = globToRegex(p.length > 1 ? p[1] : "*");
        List<String> matched = new ArrayList<>();
        for (String key : store.keys()) {
            if (pattern.matcher(key).matches()) {
                matched.add(key);
            }
        }
        Collections.sort(matched);
        return array(matched);
    }

    private String flushAll() {
        store.flushAll();
        return "+OK";
    }

    private String rewriteAof() throws IOException {
        store.rewriteAof();
        return "+OK";
    }

    private String info() {
        Stats s = store.stats();
        long lookups = s.hits() + s.misses();
        String hitRate = lookups == 0 ? "n/a" : String.format("%.1f%%", 100.0 * s.hits() / lookups);
        return array(List.of(
                "keys:" + s.keys(),
                "shards:" + store.shardCount(),
                "hits:" + s.hits(),
                "misses:" + s.misses(),
                "hit_rate:" + hitRate,
                "evicted_keys:" + s.evictions(),
                "expired_keys:" + s.expired(),
                "uptime_seconds:" + store.uptimeSeconds()));
    }

    // ---------------------------------------------------------------- reply helpers

    private static String bulk(String value) {
        return value == null ? "_" : "$" + value;
    }

    private static String integer(long n) {
        return ":" + n;
    }

    private static String array(List<String> items) {
        StringBuilder sb = new StringBuilder("*").append(items.size());
        for (String item : items) {
            sb.append('\n').append('$').append(item);
        }
        return sb.toString();
    }

    private static String wrongArgs(String cmd) {
        return "-ERR wrong number of arguments for '" + cmd + "' command";
    }

    private static Pattern globToRegex(String glob) {
        StringBuilder re = new StringBuilder();
        for (char c : glob.toCharArray()) {
            if (c == '*') {
                re.append(".*");
            } else if (c == '?') {
                re.append('.');
            } else {
                re.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(re.toString());
    }
}
