// SPDX-License-Identifier: MIT
package puregero.multipaper.server;

import puregero.multipaper.mastermessagingprotocol.ChunkKey;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;

final class ChunkPlacement {
    private static final int LIMIT = 65536;
    private static final int FORMAT = 0x4d504801;

    private record Heat(double score, double visits, long time) {
        double history(long now) {
            return visits * Math.pow(0.5, (double) (now - time) / TimeUnit.DAYS.toNanos(1));
        }

        double at(long now) {
            double halfLives = (double) (now - time) / TimeUnit.MINUTES.toNanos(1);
            return score * Math.pow(0.5, halfLives);
        }
    }

    private final Map<String, Integer> tiers = new HashMap<>();
    private final LinkedHashMap<ChunkKey, Heat> samples = new LinkedHashMap<>();
    private final LongSupplier clock;

    ChunkPlacement(String config, LongSupplier clock) {
        this.clock = clock;
        if (config.isBlank()) return;
        for (String entry : config.split(",", -1)) {
            String[] pair = entry.trim().split("=", -1);
            if (pair.length != 2 || pair[0].isBlank() || !pair[1].trim().matches("[1-3]")
                    || tiers.putIfAbsent(pair[0].trim(), Integer.valueOf(pair[1].trim())) != null) {
                throw new IllegalArgumentException("Invalid multipaper.chunkTiers entry: " + entry);
            }
        }
    }

    synchronized void sample(ChunkKey key) {
        if (tiers.isEmpty()) return;
        long now = clock.getAsLong();
        Heat before = samples.remove(key);
        samples.put(key, before == null ? new Heat(1, 1, now)
                : new Heat(1 + before.at(now), 1 + before.history(now), now));
        if (samples.size() > LIMIT) samples.pollFirstEntry();
    }

    synchronized int activityTier(ChunkKey key) {
        double score = score(key);
        if (score >= 30) return 3;
        return score >= 5 ? 2 : 1;
    }

    synchronized double score(ChunkKey key) {
        Heat heat = samples.get(key);
        if (heat == null) return 0;
        long now = clock.getAsLong();
        return Math.max(heat.at(now), heat.history(now) / 60);
    }

    void startPersistence(Path file) throws IOException {
        if (!enabled()) return;
        if (Files.exists(file)) restore(file, System.currentTimeMillis());
        Runnable checkpoint = () -> {
            try {
                save(file, System.currentTimeMillis());
            } catch (IOException failure) {
                System.err.println("Cannot save chunk heat: " + failure);
            }
        };
        var executor = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().factory());
        executor.scheduleWithFixedDelay(checkpoint, 60, 60, TimeUnit.SECONDS);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            executor.shutdown();
            checkpoint.run();
        }, "chunk-heat-shutdown"));
    }

    private final Object checkpointLock = new Object();

    void save(Path file, long timestamp) throws IOException {
        synchronized (checkpointLock) {
            Map<ChunkKey, Heat> snapshot;
            long now;
            synchronized (this) {
                snapshot = new LinkedHashMap<>(samples);
                now = clock.getAsLong();
            }
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)))) {
                out.writeInt(FORMAT);
                out.writeLong(timestamp);
                out.writeInt(snapshot.size());
                for (var entry : snapshot.entrySet()) {
                    ChunkKey key = entry.getKey();
                    out.writeUTF(key.world);
                    out.writeInt(key.x);
                    out.writeInt(key.z);
                    out.writeDouble(entry.getValue().at(now));
                    out.writeDouble(entry.getValue().history(now));
                }
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    synchronized void restore(Path file, long timestamp) throws IOException {
        var loaded = new LinkedHashMap<ChunkKey, Heat>();
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != FORMAT) throw new IOException("Invalid chunk heat format");
            long saved = in.readLong();
            if (saved < 0) throw new IOException("Invalid checkpoint time");
            long elapsed = Math.clamp(timestamp - saved, 0L, TimeUnit.DAYS.toMillis(365));
            long time = clock.getAsLong() - TimeUnit.MILLISECONDS.toNanos(elapsed);
            int size = in.readInt();
            if (size < 0 || size > LIMIT) throw new IOException("Invalid chunk heat count");
            for (int i = 0; i < size; i++) {
                var key = new ChunkKey(in.readUTF(), in.readInt(), in.readInt());
                double score = in.readDouble();
                double visits = in.readDouble();
                if (!Double.isFinite(score) || !Double.isFinite(visits) || score < 0 || visits < 0
                        || loaded.put(key, new Heat(score, visits, time)) != null) {
                    throw new IOException("Invalid chunk heat record");
                }
            }
            if (in.read() != -1) throw new IOException("Trailing chunk heat data");
        }
        samples.clear();
        samples.putAll(loaded);
    }

    boolean enabled() {
        return !tiers.isEmpty();
    }

    static int penalty(double millis, double tps) {
        if (!Double.isFinite(tps) || tps < 16 || millis >= 50) return 30;
        if (tps < 18 || millis >= 42) return 15;
        return millis >= 35 ? 4 : 0;
    }

    private int cost(ServerConnection server, int target) {
        int tier = tiers.getOrDefault(server.getBungeeCordName(), 2);
        return 10 * Math.abs(tier - target) + server.loadPenalty();
    }

    ServerConnection preferredPeer(ChunkKey key, List<ServerConnection> queue, List<ServerConnection> subscribers) {
        int target = activityTier(key);
        ServerConnection owner = queue.getFirst();
        int best = cost(owner, target) - 4;
        ServerConnection choice = null;
        for (ServerConnection peer : queue) {
            if (peer == owner || !peer.canMigrate() || !subscribers.contains(peer)) continue;
            int cost = cost(peer, target);
            if (cost < best) {
                best = cost;
                choice = peer;
            }
        }
        return choice;
    }

    boolean shouldWait(ChunkKey key, ServerConnection requester) {
        if (!enabled() || ChunkSubscriptionManager.getOwner(key.world, key.x, key.z) != null) return false;
        int target = activityTier(key);
        int current = cost(requester, target);
        if (current == 0) return false;
        for (ServerConnection peer : ChunkSubscriptionManager.getSubscribers(key.world, key.x, key.z)) {
            if (peer != requester && peer.isOnline() && cost(peer, target) < current) {
                return true;
            }
        }
        return false;
    }

    void promote(ChunkKey key, List<ServerConnection> queued) {
        if (tiers.isEmpty() || queued.size() < 2) return;
        int target = activityTier(key);
        int bestDistance = Integer.MAX_VALUE;
        int bestIndex = 0;
        for (int i = 0; i < queued.size(); i++) {
            int distance = cost(queued.get(i), target);
            if (distance < bestDistance) {
                bestIndex = i;
                bestDistance = distance;
            }
        }
        if (bestIndex != 0) queued.add(0, queued.remove(bestIndex));
    }
}
