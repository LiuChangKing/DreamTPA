package com.liuchangking.dreamtpa.transport;

import com.google.gson.Gson;
import com.liuchangking.dreamengine.service.RedisManager;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPubSub;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** v2 deliberately does not consume the legacy unaffiliated/untimed channel. */
public final class TpaTransport implements AutoCloseable {
    private static final String CHANNEL = "dream:tpa:v2";
    private static final Gson JSON = new Gson();
    private final Consumer<TpaPacket> receive;
    private final Consumer<Boolean> connection;
    private final ThreadPoolExecutor writer;
    private final Thread reader;
    private volatile boolean running = true;
    private volatile boolean connected;
    private volatile JedisPubSub subscription;
    private volatile Jedis readerConnection;

    public TpaTransport(Consumer<TpaPacket> receive, Consumer<Boolean> connection) {
        this.receive = receive; this.connection = connection;
        writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(128), task -> {
            Thread t = new Thread(task, "DreamTPA-Publisher"); t.setDaemon(true); return t;
        }, new ThreadPoolExecutor.AbortPolicy());
        reader = new Thread(this::subscribe, "DreamTPA-Subscriber"); reader.setDaemon(true);
    }
    public void start() { reader.start(); }
    public boolean connected() { return running && connected; }
    public CompletableFuture<Boolean> publish(TpaPacket packet) {
        if (!connected()) return CompletableFuture.completedFuture(false);
        try { return CompletableFuture.supplyAsync(() -> {
            if (!connected()) return false;
            try (Jedis jedis = RedisManager.getPool().getResource()) {
                return jedis.publish(CHANNEL, JSON.toJson(packet)) > 0;
            } catch (RuntimeException e) { return false; }
        }, writer); } catch (RejectedExecutionException e) { return CompletableFuture.completedFuture(false); }
    }
    private void subscribe() {
        int failures = 0;
        while (running) {
            try (Jedis jedis = RedisManager.getPool().getResource()) {
                readerConnection = jedis;
                subscription = new JedisPubSub() {
                    @Override public void onSubscribe(String channel, int count) {
                        connected = true; connection.accept(true);
                    }
                    @Override public void onMessage(String channel, String json) {
                        if (!running || json == null || json.length() > 8192) return;
                        try {
                            TpaPacket packet = JSON.fromJson(json, TpaPacket.class);
                            if (packet != null && packet.valid(System.currentTimeMillis())) receive.accept(packet);
                        } catch (RuntimeException ignored) { }
                    }
                };
                if (running) jedis.subscribe(subscription, CHANNEL);
            } catch (RuntimeException ignored) {
                // Readiness is revoked below; the retry loop is bounded by plugin lifetime.
            } finally {
                connected = false; subscription = null; readerConnection = null;
                connection.accept(false);
            }
            if (running) try { Thread.sleep(Math.min(10_000L, 500L << Math.min(5, failures++))); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
    }
    @Override public void close() {
        running = false; connected = false;
        // Closing the subscriber is done off the game thread; broken sockets must not hold disable hostage.
        Jedis active = readerConnection;
        if (active != null) {
            Thread closer = new Thread(() -> { try { active.disconnect(); } catch (RuntimeException ignored) { } }, "DreamTPA-Close");
            closer.setDaemon(true); closer.start();
        }
        reader.interrupt(); writer.shutdownNow();
    }
}
