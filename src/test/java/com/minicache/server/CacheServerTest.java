package com.minicache.server;

import com.minicache.command.CommandHandler;
import com.minicache.core.Store;
import org.junit.After;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class CacheServerTest {

    private CacheServer server;
    private int port;

    private void startServer(int maxClients) throws IOException {
        Store store = new Store(1000, 4);
        server = new CacheServer(0, maxClients, new CommandHandler(store));
        port = server.start();
    }

    @After
    public void tearDown() throws IOException {
        if (server != null) {
            server.close();
        }
    }

    private static class Client implements AutoCloseable {
        final Socket socket;
        final BufferedReader in;
        final BufferedWriter out;

        Client(int port) throws IOException {
            socket = new Socket("localhost", port);
            socket.setSoTimeout(5000);
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
        }

        String send(String command) throws IOException {
            out.write(command + "\n");
            out.flush();
            return in.readLine();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    @Test(timeout = 20_000)
    public void answersPingAndSetGet() throws Exception {
        startServer(10);
        try (Client c = new Client(port)) {
            assertEquals("+PONG", c.send("PING"));
            assertEquals("+OK", c.send("SET name adi"));
            assertEquals("$adi", c.send("GET name"));
            assertEquals("_", c.send("GET other"));
        }
    }

    @Test(timeout = 20_000)
    public void arrayRepliesSpanSeveralLines() throws Exception {
        startServer(10);
        try (Client c = new Client(port)) {
            c.send("SET a 1");
            c.send("SET b 2");
            assertEquals("*2", c.send("KEYS"));
            assertEquals("$a", c.in.readLine());
            assertEquals("$b", c.in.readLine());
        }
    }

    @Test(timeout = 20_000)
    public void clientsShareTheSameData() throws Exception {
        startServer(10);
        try (Client one = new Client(port); Client two = new Client(port)) {
            one.send("SET shared yes");
            assertEquals("$yes", two.send("GET shared"));
        }
    }

    @Test(timeout = 30_000)
    public void manyClientsIncrementingAtOnce() throws Exception {
        startServer(50);
        int clients = 10;
        int each = 500;
        List<Thread> threads = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();
        for (int i = 0; i < clients; i++) {
            Thread t = new Thread(() -> {
                try (Client c = new Client(port)) {
                    for (int j = 0; j < each; j++) {
                        c.send("INCR counter");
                    }
                } catch (Throwable e) {
                    synchronized (errors) {
                        errors.add(e);
                    }
                }
            });
            threads.add(t);
            t.start();
        }
        for (Thread t : threads) {
            t.join();
        }
        assertTrue("client failed: " + errors, errors.isEmpty());
        try (Client c = new Client(port)) {
            assertEquals("$" + (clients * each), c.send("GET counter"));
        }
    }

    @Test(timeout = 20_000)
    public void quitClosesTheConnection() throws Exception {
        startServer(10);
        try (Client c = new Client(port)) {
            assertEquals("+BYE", c.send("QUIT"));
            assertNull(c.in.readLine());
        }
    }

    @Test(timeout = 20_000)
    public void rejectsClientsBeyondTheLimitAndAcceptsAgainLater() throws Exception {
        startServer(1);
        Client first = new Client(port);
        assertEquals("+PONG", first.send("PING"));        // first client now holds the only thread

        try (Client second = new Client(port)) {
            assertEquals("-ERR max clients reached", second.in.readLine());
        }

        first.send("QUIT");
        first.close();

        // the worker thread needs a moment to be free again
        String reply = null;
        for (int attempt = 0; attempt < 40 && !"+PONG".equals(reply); attempt++) {
            try (Client third = new Client(port)) {
                reply = third.send("PING");
            }
            if (!"+PONG".equals(reply)) {
                Thread.sleep(50);
            }
        }
        assertEquals("+PONG", reply);
    }

    @Test(timeout = 20_000)
    public void survivesAClientThatDisconnectsAbruptly() throws Exception {
        startServer(10);
        Client rude = new Client(port);
        rude.out.write("SET half");        // no newline, then hang up
        rude.out.flush();
        rude.close();

        try (Client c = new Client(port)) {
            assertEquals("+PONG", c.send("PING"));
        }
    }
}
