package com.commerceos.platformops.internal.observability;

import com.commerceos.shared.observability.WorkerHeartbeatTracker;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Minimal internal-only HTTP health and Prometheus scrape endpoint for headless {@code worker}
 * runtimes ({@code web-application-type=none}). Never exposed on public ingress.
 */
@Component
@Profile("worker")
public class WorkerObservabilityServer implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(WorkerObservabilityServer.class);

    private final WorkerHeartbeatTracker heartbeatTracker;
    private final DataSource dataSource;
    private final PrometheusMeterRegistry prometheusRegistry;
    private final int port;
    private final long startupGraceSeconds;
    private final long staleThresholdSeconds;

    private volatile HttpServer server;
    private volatile boolean running;

    public WorkerObservabilityServer(
            WorkerHeartbeatTracker heartbeatTracker,
            DataSource dataSource,
            ObjectProvider<PrometheusMeterRegistry> prometheusRegistryProvider,
            @Value("${commerceos.worker.management-port:8082}") int port,
            @Value("${commerceos.worker.startup-grace-seconds:90}") long startupGraceSeconds,
            @Value("${commerceos.worker.stale-threshold-seconds:180}") long staleThresholdSeconds) {
        this.heartbeatTracker = Objects.requireNonNull(heartbeatTracker, "heartbeatTracker must not be null");
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
        this.prometheusRegistry =
                prometheusRegistryProvider == null ? null : prometheusRegistryProvider.getIfAvailable();
        this.port = port;
        this.startupGraceSeconds = startupGraceSeconds;
        this.staleThresholdSeconds = staleThresholdSeconds;
    }

    @Override
    public void start() {
        if (running || port <= 0) {
            return;
        }
        try {
            HttpServer httpServer = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
            httpServer.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            httpServer.createContext("/healthz", this::handleHealth);
            httpServer.createContext("/metrics", this::handleMetrics);
            httpServer.start();
            this.server = httpServer;
            this.running = true;
            LOG.info("Worker internal observability endpoint listening on port {}", port);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to start worker observability server on port " + port, ex);
        }
    }

    @Override
    public void stop() {
        HttpServer current = this.server;
        this.server = null;
        this.running = false;
        if (current != null) {
            current.stop(1);
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendText(exchange, 405, "text/plain; charset=utf-8", "Method Not Allowed");
            return;
        }
        boolean dbUp = probeDatabase();
        boolean loopHealthy = heartbeatTracker.isLoopHealthy("outbox", startupGraceSeconds, staleThresholdSeconds);
        boolean healthy = dbUp && loopHealthy;
        String status = !dbUp ? "DOWN" : (loopHealthy ? "UP" : "DEGRADED");
        String body = buildHealthJson(
                status, dbUp, loopHealthy, heartbeatTracker.uptimeSeconds(), heartbeatTracker.snapshot());
        sendText(exchange, healthy ? 200 : 503, "application/json; charset=utf-8", body);
    }

    private void handleMetrics(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendText(exchange, 405, "text/plain; charset=utf-8", "Method Not Allowed");
            return;
        }
        if (prometheusRegistry == null) {
            sendText(exchange, 503, "text/plain; charset=utf-8", "PrometheusMeterRegistry unavailable");
            return;
        }
        sendText(exchange, 200, "text/plain; version=0.0.4; charset=utf-8", prometheusRegistry.scrape());
    }

    private boolean probeDatabase() {
        try (Connection conn = dataSource.getConnection();
                Statement st = conn.createStatement()) {
            st.setQueryTimeout(3);
            st.execute("SELECT 1");
            return true;
        } catch (Exception ex) {
            LOG.warn("Worker health DB probe failed: {}", ex.getClass().getSimpleName());
            return false;
        }
    }

    static String buildHealthJson(
            String status, boolean dbUp, boolean loopHealthy, long uptimeSeconds, Map<String, Long> loops) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"status\":\"")
                .append(status)
                .append("\",\"dbUp\":")
                .append(dbUp)
                .append(",\"loopHealthy\":")
                .append(loopHealthy)
                .append(",\"uptimeSeconds\":")
                .append(uptimeSeconds)
                .append(",\"loops\":{");
        boolean first = true;
        for (Map.Entry<String, Long> entry : loops.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append('"').append(entry.getKey()).append("\":").append(entry.getValue());
        }
        sb.append("}}");
        return sb.toString();
    }

    private static void sendText(HttpExchange exchange, int status, String contentType, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
