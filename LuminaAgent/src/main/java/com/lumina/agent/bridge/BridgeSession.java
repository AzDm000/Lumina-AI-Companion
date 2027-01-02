package com.lumina.agent.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedWriter;
import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;

/**
 * Per-client asynchronous NDJSON TCP session with bounded outbound queue and post-auth writer thread start
 * (prevents unauthenticated connection floods from spawning writer threads).
 */
public final class BridgeSession {
    private static final Gson GSON = new Gson();

    public final Socket socket;
    private final BufferedWriter out;
    private final BlockingQueue<String> sendQueue = new LinkedBlockingQueue<>(256);
    private final Consumer<BridgeSession> onClose;
    @Nullable private volatile Thread writerThread;
    public volatile boolean authed = false;
    public volatile boolean closed = false;

    public BridgeSession(Socket socket, BufferedWriter out, Consumer<BridgeSession> onClose) {
        this.socket = socket;
        this.out = out;
        this.onClose = onClose;
    }

    public synchronized void startWriterAfterAuth() {
        if (closed || writerThread != null) return;
        Thread t = new Thread(this::drainLoop, "LuminaAgent-BridgeWriter");
        t.setDaemon(true);
        writerThread = t;
        t.start();
    }

    private void drainLoop() {
        try {
            while (!closed && !socket.isClosed()) {
                String payload = sendQueue.take();
                out.write(payload);
                out.newLine();
                if (sendQueue.isEmpty()) {
                    out.flush();
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            closeQuietly();
        }
    }

    public void send(JsonObject obj) {
        if (closed || socket.isClosed()) return;
        if (!authed && !("auth_ok".equals(BridgeJson.getStr(obj, "type", "")))) return;
        String line = GSON.toJson(obj);
        if (!sendQueue.offer(line)) {
            sendQueue.poll(); // Drop oldest if Brain stalled
            sendQueue.offer(line);
        }
    }

    public void closeQuietly() {
        closed = true;
        onClose.accept(this);
        Thread t = writerThread;
        if (t != null) t.interrupt();
        try { socket.close(); } catch (IOException ignored) {}
    }
}
