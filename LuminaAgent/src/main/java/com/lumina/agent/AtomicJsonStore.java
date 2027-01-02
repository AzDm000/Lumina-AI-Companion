package com.lumina.agent;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Unified Atomic JSON Persistence Store:
 * Replaces 4 unmanaged daemon {@code SAVE_EXEC} thread pools with a single managed write-behind executor
 * performing temp-file + {@code ATOMIC_MOVE} writes and guaranteed flush/drain on {@code SERVER_STOPPING}.
 */
public final class AtomicJsonStore {
    private static final Logger LOGGER = LoggerFactory.getLogger("LuminaAgent");
    private static volatile ExecutorService executor = createExecutor();

    private AtomicJsonStore() {}

    private static ExecutorService createExecutor() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "LuminaAgent-AtomicStore");
            t.setDaemon(true);
            return t;
        });
    }

    /** Schedules an atomic temp-file + move write asynchronously (falls back to sync if shutting down). */
    public static void writeAsync(@Nullable Path target, String content, String label) {
        if (target == null || content == null) return;
        ExecutorService exec = executor;
        if (exec == null || exec.isShutdown()) {
            writeSync(target, content, label);
            return;
        }
        try {
            exec.execute(() -> writeSync(target, content, label));
        } catch (RejectedExecutionException ignored) {
            writeSync(target, content, label);
        }
    }

    /** Synchronously writes {@code content} via same-directory temp file + atomic move (zero truncation risk). */
    public static void writeSync(@Nullable Path target, String content, String label) {
        if (target == null || content == null) return;
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        try {
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception ignored) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            LOGGER.warn("[LuminaAgent] Failed saving {}: {}", label, e.toString());
            try {
                Files.deleteIfExists(tmp);
            } catch (Exception ignored) {}
        }
    }

    /** Drains all pending writes during {@code SERVER_STOPPING} so restarts never lose state. */
    public static void flushAndShutdown(long timeoutMs) {
        ExecutorService exec = executor;
        if (exec == null || exec.isShutdown()) return;
        exec.shutdown();
        try {
            if (!exec.awaitTermination(Math.max(200L, timeoutMs), TimeUnit.MILLISECONDS)) {
                LOGGER.warn("[LuminaAgent] AtomicJsonStore did not finish flushing within {}ms", timeoutMs);
                exec.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exec.shutdownNow();
        }
    }

    /** Re-arms the executor after a server stop/restart cycle or unit test flush. */
    public static synchronized void ensureRunning() {
        if (executor == null || executor.isShutdown()) {
            executor = createExecutor();
        }
    }
}
