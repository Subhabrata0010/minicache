package com.minicache.persistence;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Append-only file. Every write command is appended as one text line. On startup the
 * lines are replayed through the command handler to rebuild the data.
 */
public class AofLog implements WriteListener, Closeable {

    private final Path path;
    private FileOutputStream fileOut;
    private BufferedWriter writer;
    private ScheduledExecutorService syncer;

    public AofLog(Path path) throws IOException {
        this.path = path;
        dropIncompleteLastLine();
        open();
    }

    private void open() throws IOException {
        fileOut = new FileOutputStream(path.toFile(), true);
        writer = new BufferedWriter(new OutputStreamWriter(fileOut, StandardCharsets.UTF_8));
    }

    @Override
    public synchronized void onWrite(String commandLine) {
        try {
            writer.write(commandLine);
            writer.write('\n');
            writer.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Feeds every logged command to the sink, in the order it was written. */
    public void replay(Consumer<String> sink) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(Files.newInputStream(path), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isBlank()) {
                    sink.accept(line);
                }
            }
        }
    }

    /**
     * Replaces the log with a compact version that has one SET per live key.
     * The caller must make sure no writes happen while this runs.
     */
    public synchronized void rewrite(Consumer<Consumer<String>> producer) throws IOException {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        try (BufferedWriter out = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            producer.accept(line -> {
                try {
                    out.write(line);
                    out.write('\n');
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
        writer.close();
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            open();
        }
    }

    /** Forces the OS buffers to disk once a second (like Redis' "appendfsync everysec"). */
    public void startFsync() {
        syncer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "aof-fsync");
            t.setDaemon(true);
            return t;
        });
        syncer.scheduleWithFixedDelay(() -> {
            try {
                synchronized (this) {
                    fileOut.getFD().sync();
                }
            } catch (IOException ignored) {
                // stream closed during a rewrite or shutdown, the next tick will try again
            }
        }, 1, 1, TimeUnit.SECONDS);
    }

    @Override
    public synchronized void close() throws IOException {
        if (syncer != null) {
            syncer.shutdownNow();
        }
        writer.close();
    }

    // If the process died halfway through a write, the file can end with a partial line.
    // Cut it off, otherwise the next command would get glued onto it.
    private void dropIncompleteLastLine() throws IOException {
        if (!Files.exists(path) || Files.size(path) == 0) {
            return;
        }
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "rw")) {
            long pos = file.length() - 1;
            file.seek(pos);
            if (file.read() == '\n') {
                return;
            }
            while (pos >= 0) {
                file.seek(pos);
                if (file.read() == '\n') {
                    break;
                }
                pos--;
            }
            file.setLength(pos + 1);
        }
    }
}
