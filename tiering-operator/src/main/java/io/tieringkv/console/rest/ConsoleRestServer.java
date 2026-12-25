package io.tieringkv.console.rest;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.tieringkv.console.ConsoleApi;
import io.tieringkv.saas.ClusterTenant;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** 控制台 REST 服务（ADR-0139 + v6.5.2 P1-32 + v7.3.3 M5-P2-10）：默认仅绑回环、鉴权先于有界读 body。 */
public final class ConsoleRestServer implements AutoCloseable {

    static final int MAX_REQUEST_BODY_BYTES = 64 * 1024;

    private final HttpServer server;
    private final ExecutorService executor;

    public ConsoleRestServer(int port, ConsoleApi api)
            throws IOException {
        this(port, api, null);
    }

    /** 可观测性收口（ADR-0344）：可选 Prometheus 文本提供者，默认仅绑定 127.0.0.1 防未加密通配监听。 */
    public ConsoleRestServer(int port, ConsoleApi api,
                             Supplier<String> prometheusProvider)
            throws IOException {
        this("127.0.0.1", port, api, prometheusProvider);
    }

    public ConsoleRestServer(String bindHost, int port, ConsoleApi api,
                             Supplier<String> prometheusProvider)
            throws IOException {
        String effectiveHost = (bindHost == null || bindHost.isBlank()) ? "127.0.0.1" : bindHost.trim();
        this.server = HttpServer.create(new InetSocketAddress(effectiveHost, port), 0);
        AtomicInteger threadSeq = new AtomicInteger(1);
        this.executor = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "console-rest-" + threadSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        server.createContext("/tenants", exchange ->
                handleTenants(exchange, api));
        server.createContext("/metrics", exchange ->
                handleMetrics(exchange, api));
        server.createContext("/metrics/prometheus", exchange ->
                handlePrometheus(exchange, api, prometheusProvider));
        server.createContext("/alerts", exchange ->
                handleAlerts(exchange, api));
        server.setExecutor(executor);
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private static void handleTenants(HttpExchange exchange,
                                      ConsoleApi api) {
        try {
            String token = token(exchange);
            if ("GET".equals(exchange.getRequestMethod())) {
                respond(exchange, 200, api.listTenants(token).toString());
            } else if ("POST".equals(exchange.getRequestMethod())) {
                // v7.3.3 M5-P2-10：先校验令牌权限，再有界读取请求体，严禁未认证读无界 body 导致 OOM
                api.listTenants(token);
                byte[] rawBody = readBoundedBody(exchange, MAX_REQUEST_BODY_BYTES);
                if (rawBody == null) {
                    respond(exchange, 413, "payload too large");
                    return;
                }
                String body = new String(rawBody, StandardCharsets.UTF_8);
                String tenantId = body.replaceAll("\\D", "");
                api.createTenant(token, new ClusterTenant(
                        "t" + tenantId, "c" + tenantId, 3, 100));
                respond(exchange, 201, "created");
            } else {
                respond(exchange, 405, "method not allowed");
            }
        } catch (Exception e) {
            respond(exchange, 403, "forbidden");
        }
    }

    private static byte[] readBoundedBody(HttpExchange exchange, int maxBytes) throws IOException {
        String contentLength = exchange.getRequestHeaders().getFirst("Content-Length");
        if (contentLength != null && !contentLength.isBlank()) {
            try {
                if (Long.parseLong(contentLength.trim()) > maxBytes) {
                    return null;
                }
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        byte[] probe = exchange.getRequestBody().readNBytes(maxBytes + 1);
        if (probe.length > maxBytes) {
            return null;
        }
        return probe;
    }

    private static void handleMetrics(HttpExchange exchange,
                                      ConsoleApi api) {
        try {
            respond(exchange, 200, api.metrics(token(exchange))
                    .toString());
        } catch (Exception e) {
            respond(exchange, 403, "forbidden");
        }
    }

    private static void handlePrometheus(HttpExchange exchange,
                                         ConsoleApi api,
                                         Supplier<String> provider) {
        try {
            api.metrics(token(exchange)); // 鉴权：无 token 抛异常 → 403
            String text = provider == null ? "" : provider.get();
            exchange.getResponseHeaders().set(
                    "Content-Type", "text/plain; version=0.0.4");
            respond(exchange, 200, text);
        } catch (Exception e) {
            respond(exchange, 403, "forbidden");
        }
    }

    private static void handleAlerts(HttpExchange exchange,
                                     ConsoleApi api) {
        try {
            respond(exchange, 200, api.alerts(token(exchange)).toString());
        } catch (Exception e) {
            respond(exchange, 403, "forbidden");
        }
    }

    private static String token(HttpExchange exchange) {
        String header = exchange.getRequestHeaders()
                .getFirst("Authorization");
        return header == null ? "" : header.replace("Bearer ", "");
    }

    private static void respond(HttpExchange exchange, int status,
                                String body) {
        try {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        } catch (IOException ignored) {
            exchange.close();
        }
    }

    boolean isExecutorShutdown() {
        return executor.isShutdown();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
