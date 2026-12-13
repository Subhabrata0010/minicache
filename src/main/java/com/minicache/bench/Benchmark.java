package com.minicache.bench;

import com.minicache.command.CommandHandler;
import com.minicache.core.Store;
import com.minicache.persistence.AofLog;
import com.minicache.server.CacheServer;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Run with: java -cp target/classes com.minicache.bench.Benchmark
 * Part 1 measures the store directly (no network) with 1 shard vs many shards.
 * Part 2 measures the whole server over TCP, with and without the append-only file.
 */
public class Benchmark {

    private static final int KEY_SPACE = 10_000;

    public static void main(String[] args) throws Exception {
        int cores = Runtime.getRuntime().availableProcessors();
        System.out.println("CPU cores: " + cores);
        System.out.println();

        System.out.println("Part 1: store only, " + cores * 2 + " threads, 80% GET / 20% SET");
        storeRun(1, cores * 2, 200_000);              // warm up the JIT, result ignored
        System.out.printf("  %-10s %15s%n", "shards", "ops/sec");
        for (int shards : new int[]{1, 4, 16}) {
            System.out.printf("  %-10d %,15.0f%n", shards, storeRun(shards, cores * 2, 1_000_000));
        }

        System.out.println();
        System.out.println("Part 2: full server over TCP, 20 clients, 80% GET / 20% SET");
        System.out.printf("  %-18s %15s %15s%n", "mode", "ops/sec", "avg latency");
        tcpRun("no persistence", false, 20, 20_000);  // warm up
        tcpRun("no persistence", false, 20, 20_000);
        tcpRun("AOF enabled", true, 20, 20_000);
    }

    private static double storeRun(int shards, int threads, int opsPerThread) throws Exception {
        Store store = new Store(100_000, shards);
        for (int i = 0; i < KEY_SPACE; i++) {
            store.set("key" + i, "value" + i, 0);
        }
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            Thread w = new Thread(() -> {
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                ready.countDown();
                await(go);
                for (int i = 0; i < opsPerThread; i++) {
                    String key = "key" + rnd.nextInt(KEY_SPACE);
                    if (rnd.nextInt(100) < 80) {
                        store.get(key);
                    } else {
                        store.set(key, "v" + i, 0);
                    }
                }
            });
            workers.add(w);
            w.start();
        }
        ready.await();
        long start = System.nanoTime();
        go.countDown();
        for (Thread w : workers) {
            w.join();
        }
        double seconds = (System.nanoTime() - start) / 1e9;
        return (double) threads * opsPerThread / seconds;
    }

    private static void tcpRun(String label, boolean withAof, int clients, int opsPerClient) throws Exception {
        Store store = new Store(100_000, 16);
        CommandHandler handler = new CommandHandler(store);
        Path aofPath = null;
        AofLog aof = null;
        if (withAof) {
            aofPath = Files.createTempFile("bench", ".aof");
            aof = new AofLog(aofPath);
            store.attachAof(aof);
        }
        store.startSweeper();
        CacheServer server = new CacheServer(0, clients + 5, handler);
        int port = server.start();

        AtomicLong totalNanos = new AtomicLong();
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> workers = new ArrayList<>();
        for (int c = 0; c < clients; c++) {
            Thread w = new Thread(() -> {
                try (Socket s = new Socket("localhost", port);
                     BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                     BufferedWriter out = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8))) {
                    s.setTcpNoDelay(true);
                    ThreadLocalRandom rnd = ThreadLocalRandom.current();
                    await(go);
                    long spent = 0;
                    for (int i = 0; i < opsPerClient; i++) {
                        String key = "key" + rnd.nextInt(KEY_SPACE);
                        String cmd = rnd.nextInt(100) < 80 ? "GET " + key : "SET " + key + " v" + i;
                        long t0 = System.nanoTime();
                        out.write(cmd);
                        out.write('\n');
                        out.flush();
                        in.readLine();
                        spent += System.nanoTime() - t0;
                    }
                    totalNanos.addAndGet(spent);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
            workers.add(w);
            w.start();
        }
        Thread.sleep(300);   // let every client connect first
        long start = System.nanoTime();
        go.countDown();
        for (Thread w : workers) {
            w.join();
        }
        double seconds = (System.nanoTime() - start) / 1e9;
        long totalOps = (long) clients * opsPerClient;
        double avgMicros = totalNanos.get() / 1000.0 / totalOps;
        System.out.printf("  %-18s %,15.0f %12.0f us%n", label, totalOps / seconds, avgMicros);

        server.close();
        store.close();
        if (aof != null) {
            aof.close();
            Files.deleteIfExists(aofPath);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
