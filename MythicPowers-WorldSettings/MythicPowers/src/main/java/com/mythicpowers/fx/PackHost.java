package com.mythicpowers.fx;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * A tiny web server that hands out MythicPowers' sound pack and nothing else (sounds.pack-host: self, or auto when the
 * pack isn't on GitHub). Players' games download the pack from it when they join.
 */
final class PackHost implements AutoCloseable {

    private final HttpServer server;
    private final ExecutorService threads;

    PackHost(int port, Supplier<byte[]> pack) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        threads = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "MythicPowers sound pack");
            t.setDaemon(true);
            return t;
        });
        server.createContext("/", exchange -> answer(exchange, pack.get()));
        server.setExecutor(threads);
        server.start();
    }

    private static void answer(HttpExchange exchange, byte[] body) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            boolean head = "HEAD".equalsIgnoreCase(method);
            if (!head && !"GET".equalsIgnoreCase(method)) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            if (body == null || path == null || !path.startsWith("/MythicPowers-Resource-Pack") || !path.endsWith(".zip")) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/zip");
            if (head) {
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        } finally {
            exchange.close();
        }
    }

    @Override
    public void close() {
        server.stop(0);
        threads.shutdownNow();
    }
}
