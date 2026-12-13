package com.minicache.server;

import com.minicache.command.CommandHandler;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * Plain blocking TCP server. One thread from a fixed pool serves each connected client.
 * When every thread is busy, new clients get an error and are disconnected.
 */
public class CacheServer implements Closeable {

    private static final Logger log = Logger.getLogger(CacheServer.class.getName());

    private final int port;
    private final CommandHandler handler;
    private final ThreadPoolExecutor pool;
    private ServerSocket serverSocket;
    private volatile boolean running;

    public CacheServer(int port, int maxClients, CommandHandler handler) {
        this.port = port;
        this.handler = handler;
        AtomicInteger counter = new AtomicInteger();
        this.pool = new ThreadPoolExecutor(maxClients, maxClients, 0L, TimeUnit.MILLISECONDS,
                new SynchronousQueue<>(), r -> {
            Thread t = new Thread(r, "client-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    /** Starts listening and returns the port in use (useful when port 0 was requested). */
    public int start() throws IOException {
        serverSocket = new ServerSocket(port);
        running = true;
        Thread acceptor = new Thread(this::acceptLoop, "acceptor");
        acceptor.setDaemon(true);
        acceptor.start();
        return serverSocket.getLocalPort();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = serverSocket.accept();
                try {
                    pool.execute(() -> serve(socket));
                } catch (RejectedExecutionException e) {
                    turnAway(socket);
                }
            } catch (IOException e) {
                if (running) {
                    log.warning("accept failed: " + e.getMessage());
                }
            }
        }
    }

    private void serve(Socket socket) {
        try (socket;
             BufferedReader in = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter out = new BufferedWriter(
                     new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {

            socket.setTcpNoDelay(true);
            String line;
            while ((line = in.readLine()) != null) {
                String reply = handler.execute(line);
                if (reply != null) {
                    out.write(reply);
                    out.write('\n');
                    out.flush();
                }
                if (line.trim().equalsIgnoreCase("QUIT")) {
                    break;
                }
            }
        } catch (IOException e) {
            // client went away, nothing to do
        }
    }

    private void turnAway(Socket socket) {
        try (socket) {
            socket.getOutputStream().write("-ERR max clients reached\n".getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // they are gone already
        }
    }

    @Override
    public void close() throws IOException {
        running = false;
        if (serverSocket != null) {
            serverSocket.close();
        }
        pool.shutdownNow();
    }
}
