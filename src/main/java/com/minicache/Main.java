package com.minicache;

import com.minicache.command.CommandHandler;
import com.minicache.core.Store;
import com.minicache.persistence.AofLog;
import com.minicache.server.CacheServer;

import java.nio.file.Path;

public class Main {

    private static final String USAGE = """
            Usage: java -jar minicache.jar [options]
              --port <n>        TCP port to listen on          (default 6380)
              --max-keys <n>    max keys before LRU eviction   (default 10000, 0 = unlimited)
              --shards <n>      number of lock shards          (default 16)
              --threads <n>     max simultaneous clients       (default 100)
              --aof <file>      append-only file for persistence (default minicache.aof)
              --no-aof          run without persistence
            """;

    public static void main(String[] args) throws Exception {
        int port = 6380;
        int maxKeys = 10_000;
        int shards = 16;
        int threads = 100;
        String aofFile = "minicache.aof";

        try {
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--port" -> port = Integer.parseInt(args[++i]);
                    case "--max-keys" -> maxKeys = Integer.parseInt(args[++i]);
                    case "--shards" -> shards = Integer.parseInt(args[++i]);
                    case "--threads" -> threads = Integer.parseInt(args[++i]);
                    case "--aof" -> aofFile = args[++i];
                    case "--no-aof" -> aofFile = null;
                    default -> throw new IllegalArgumentException("unknown option " + args[i]);
                }
            }
        } catch (RuntimeException e) {
            System.err.println(e.getMessage() == null ? "bad arguments" : e.getMessage());
            System.err.print(USAGE);
            System.exit(1);
        }

        Store store = new Store(maxKeys, shards);
        CommandHandler handler = new CommandHandler(store);

        AofLog aof = null;
        if (aofFile != null) {
            aof = new AofLog(Path.of(aofFile));
            long start = System.currentTimeMillis();
            int[] count = {0};
            aof.replay(line -> {
                handler.execute(line);
                count[0]++;
            });
            // only start logging after the replay, otherwise we would log the replay itself
            store.attachAof(aof);
            aof.startFsync();
            System.out.printf("Replayed %d commands from %s in %d ms%n",
                    count[0], aofFile, System.currentTimeMillis() - start);
        }

        store.startSweeper();
        CacheServer server = new CacheServer(port, threads, handler);
        int actualPort = server.start();
        System.out.printf("MiniCache listening on port %d (max-keys=%d, shards=%d, persistence=%s)%n",
                actualPort, maxKeys, shards, aofFile == null ? "off" : aofFile);

        AofLog finalAof = aof;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                server.close();
                store.close();
                if (finalAof != null) {
                    finalAof.close();
                }
                System.out.println("MiniCache stopped");
            } catch (Exception e) {
                System.err.println("error while stopping: " + e);
            }
        }));

        Thread.currentThread().join();
    }
}
