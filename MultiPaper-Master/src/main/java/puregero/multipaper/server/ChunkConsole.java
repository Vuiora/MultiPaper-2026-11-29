// SPDX-License-Identifier: MIT
package puregero.multipaper.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;
import puregero.multipaper.mastermessagingprotocol.ChunkKey;
import puregero.multipaper.mastermessagingprotocol.messages.masterbound.ConsolePositionMessage;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

final class ChunkConsole {
    private record Position(ServerConnection node, ConsolePositionMessage sample, long at) {}
    private record Transfer(ChunkKey key, String from, String to, long at, boolean done) {}
    private static final Map<UUID, Position> players = new ConcurrentHashMap<>();
    private static final LinkedHashMap<Long, Transfer> transfers = new LinkedHashMap<>();
    private static volatile boolean enabled;

    static void position(ServerConnection node, ConsolePositionMessage sample) {
        if (enabled) players.put(sample.id, new Position(node, sample, System.currentTimeMillis()));
    }

    static void migration(ChunkKey key, ServerConnection from, ServerConnection to, long id, boolean done) {
        if (!enabled) return;
        synchronized (transfers) {
            transfers.put(id, new Transfer(key, from.getBungeeCordName(), to.getBungeeCordName(),
                    System.currentTimeMillis(), done));
            if (transfers.size() > 100) transfers.pollFirstEntry();
        }
    }

    static void start() {
        int port = Integer.getInteger("multipaper.consolePort", 0);
        if (port == 0) return;
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 16);
            server.createContext("/", ChunkConsole::serve);
            server.setExecutor(Executors.newFixedThreadPool(2, Thread.ofPlatform().daemon().factory()));
            server.start();
            enabled = true;
            var cleanup = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().factory());
            cleanup.scheduleWithFixedDelay(() -> players.values().removeIf(p -> !current(p)),
                    5, 5, java.util.concurrent.TimeUnit.SECONDS);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
            System.out.println("MultiPaper console http://127.0.0.1:" + port + "/");
        } catch (IOException | IllegalArgumentException failure) {
            System.err.println("Cannot start MultiPaper console: " + failure);
        }
    }

    private static boolean current(Position p) {
        return System.currentTimeMillis() - p.at < 5000 && p.node.hasPlayer(p.sample.id)
                && ServerConnection.getConnections().contains(p.node);
    }

    private static void serve(HttpExchange exchange) throws IOException {
        try (exchange) {
            String host = exchange.getRequestHeaders().getFirst("Host");
            int port = exchange.getLocalAddress().getPort();
            if (!("127.0.0.1:" + port).equals(host) && !("localhost:" + port).equals(host)) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            if (!exchange.getRequestMethod().equals("GET")) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            String path = exchange.getRequestURI().getPath();
            byte[] bytes;
            String type;
            if (path.equals("/state")) {
                try {
                    bytes = state(exchange.getRequestURI().getRawQuery()).toString().getBytes(StandardCharsets.UTF_8);
                } catch (IllegalArgumentException invalid) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                type = "application/json";
            } else {
                type = switch (path) {
                    case "/" -> "text/html";
                    case "/app.js" -> "text/javascript";
                    case "/style.css" -> "text/css";
                    default -> null;
                };
                if (type == null) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                try (var input = ChunkConsole.class.getResourceAsStream("/console" + (path.equals("/") ? "/index.html" : path))) {
                    bytes = Objects.requireNonNull(input).readAllBytes();
                }
            }
            var headers = exchange.getResponseHeaders();
            headers.set("Content-Type", type + "; charset=utf-8");
            headers.set("Cache-Control", "no-store");
            headers.set("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; object-src 'none'");
            headers.set("X-Content-Type-Options", "nosniff");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    static JSONObject state(String query) {
        Map<String, String> args = new HashMap<>();
        if (query != null) {
            for (String part : query.split("&")) {
                String[] pair = part.split("=", 2);
                if (pair.length == 2) args.put(pair[0], URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
            }
        }
        long now = System.currentTimeMillis();
        var nodes = new JSONArray();
        for (var node : ServerConnection.getConnections()) {
            if (node.getBungeeCordName() == null) continue;
            nodes.put(new JSONObject().put("name", node.getBungeeCordName()).put("online", node.isOnline())
                    .put("tps", Double.isFinite(node.getTps()) ? node.getTps() : 0)
                    .put("mspt", node.tickMillis()).put("penalty", node.loadPenalty()));
        }
        var people = new JSONArray();
        var worlds = new TreeMap<String, ChunkKey>();
        for (Position position : players.values()) {
            if (!current(position)) continue;
            var p = position.sample;
            worlds.putIfAbsent(p.world, new ChunkKey(p.world, p.x >> 4, p.z >> 4));
            people.put(new JSONObject().put("name", p.name).put("world", p.world).put("x", p.x)
                    .put("y", p.y).put("z", p.z).put("node", position.node.getBungeeCordName()));
        }
        var events = new JSONArray();
        synchronized (transfers) {
            transfers.forEach((id, event) -> {
                var key = event.key;
                events.put(new JSONObject().put("id", id).put("world", key.world).put("x", key.x).put("z", key.z)
                        .put("from", event.from).put("to", event.to).put("at", event.at)
                        .put("status", event.done ? "done" : now - event.at > 10000 ? "expired" : "pending"));
                worlds.putIfAbsent(key.world, key);
            });
        }
        var keys = ChunkSubscriptionManager.ownedKeys();
        for (var key : keys) worlds.putIfAbsent(key.world, key);
        String world = args.getOrDefault("world", people.isEmpty() ?
                (worlds.isEmpty() ? "" : worlds.firstKey()) : people.getJSONObject(0).getString("world"));
        var center = worlds.getOrDefault(world, new ChunkKey(world, 0, 0));
        int x = Integer.parseInt(args.getOrDefault("x", String.valueOf(center.x)));
        int z = Integer.parseInt(args.getOrDefault("z", String.valueOf(center.z)));
        var chunks = new JSONArray();
        var placement = ChunkSubscriptionManager.placement;
        for (var key : keys) {
            if (!world.equals(key.world) || Math.abs((long) key.x - x) > 48 || Math.abs((long) key.z - z) > 48) continue;
            var owner = ChunkSubscriptionManager.getOwner(world, key.x, key.z);
            if (owner != null) chunks.put(new JSONArray().put(key.x).put(key.z)
                    .put(Math.round(placement.score(key) * 10) / 10.0).put(owner.getBungeeCordName()));
        }
        return new JSONObject().put("time", now).put("nodes", nodes).put("players", people)
                .put("events", events).put("worlds", new JSONArray(worlds.keySet())).put("world", world)
                .put("x", x).put("z", z).put("chunks", chunks).put("owned", keys.size()).put("heat", placement.enabled());
    }
}
