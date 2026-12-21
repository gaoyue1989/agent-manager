package io.agentmanager.framework.connector;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConnectorCatalogClientTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String startServer(AtomicInteger hits, AtomicReference<String> seenIfNoneMatch,
                               String etag, int status, String body, CountDownLatch gate) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/buddy/connectors/jira/versions/1.2.0", exchange -> {
            hits.incrementAndGet();
            if (seenIfNoneMatch != null) {
                seenIfNoneMatch.set(exchange.getRequestHeaders().getFirst("If-None-Match"));
            }
            if (gate != null) {
                try {
                    gate.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (etag != null) {
                exchange.getResponseHeaders().add("ETag", etag);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static String okBody() {
        return """
            {
              "connectorKey": "jira",
              "version": "1.2.0",
              "checksum": "sha-jira",
              "definition": {
                "mcpServers": [
                  {
                    "key": "jira",
                    "transport": "streamableHttp",
                    "url": "https://mcp.example.test/jira",
                    "headers": {"Authorization": "Bearer ${token}"},
                    "permissions": {"read_only": false, "tools": {"create_issue": "ask"}},
                    "direct_return": ["show_card"]
                  }
                ]
              },
              "credentials": {"token": "secret-token"}
            }
            """;
    }

    @Test
    void fetchParsesDefinitionAndCaches() throws Exception {
        var hits = new AtomicInteger();
        var baseUrl = startServer(hits, null, "\"etag-1\"", 200, okBody(), null);
        var client = new ConnectorCatalogClient(true, baseUrl, "internal-secret",
            Duration.ofSeconds(2), Duration.ofMinutes(5));
        var spec = new ConnectorSpec("jira", "1.2.0");

        var material = client.fetch(spec);
        assertNotNull(material);
        assertEquals("jira__v1-2-0", material.definition().serverName());
        assertEquals("sha-jira", material.definition().checksum());
        assertEquals("secret-token", material.credentials().get("token"));
        assertEquals("ask", material.definition().servers().get(0).toolPermissions().get("create_issue"));
        assertTrue(material.definition().servers().get(0).directReturn().contains("show_card"));
        assertFalse(material.toString().contains("secret-token"));

        client.fetch(spec);
        assertEquals(1, hits.get());
    }

    @Test
    void expiryShouldRevalidateWithIfNoneMatchAndAccept304() throws Exception {
        var hits = new AtomicInteger();
        var seenIfNoneMatch = new AtomicReference<String>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/buddy/connectors/jira/versions/1.2.0", exchange -> {
            int n = hits.incrementAndGet();
            seenIfNoneMatch.set(exchange.getRequestHeaders().getFirst("If-None-Match"));
            if (n > 1 && "\"etag-1\"".equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                exchange.sendResponseHeaders(304, -1);
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().add("ETag", "\"etag-1\"");
            byte[] bytes = okBody().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        var client = new ConnectorCatalogClient(true,
            "http://127.0.0.1:" + server.getAddress().getPort(), "token", Duration.ofSeconds(2), Duration.ZERO);
        var spec = new ConnectorSpec("jira", "1.2.0");
        var first = client.fetch(spec);
        var second = client.fetch(spec);
        assertEquals(first.definition().checksum(), second.definition().checksum());
        assertEquals("\"etag-1\"", seenIfNoneMatch.get());
        assertEquals(2, hits.get());
    }

    @Test
    void concurrentFetchIsSingleFlight() throws Exception {
        var hits = new AtomicInteger();
        var gate = new CountDownLatch(1);
        var baseUrl = startServer(hits, null, "\"etag-1\"", 200, okBody(), gate);
        var client = new ConnectorCatalogClient(true, baseUrl, "token", Duration.ofSeconds(2), Duration.ofMinutes(5));
        var spec = new ConnectorSpec("jira", "1.2.0");
        var pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<ConnectorMaterial>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> client.fetch(spec)));
            }
            Thread.sleep(100);
            gate.countDown();
            for (var future : futures) {
                assertEquals("sha-jira", future.get(5, TimeUnit.SECONDS).definition().checksum());
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, hits.get());
    }

    @Test
    void failuresMapToStableCodesAndMissingCredentialIsRejected() throws Exception {
        var hits = new AtomicInteger();
        var url404 = startServer(hits, null, null, 404, "{}", null);
        var notFound = new ConnectorCatalogClient(true, url404, "token", Duration.ofSeconds(2), Duration.ofMinutes(1));
        var ex404 = assertThrows(ConnectorException.class, () -> notFound.fetch(new ConnectorSpec("jira", "1.2.0")));
        assertEquals("connector_not_found", ex404.code());
        tearDown();

        var url500 = startServer(hits, null, null, 500, "{}", null);
        var unavailable = new ConnectorCatalogClient(true, url500, "token", Duration.ofSeconds(2), Duration.ofMinutes(1));
        var ex500 = assertThrows(ConnectorException.class, () -> unavailable.fetch(new ConnectorSpec("jira", "1.2.0")));
        assertEquals("connector_unavailable", ex500.code());
        tearDown();

        var badBody = okBody().replace("\"credentials\": {\"token\": \"secret-token\"}", "\"credentials\": {}");
        var urlBad = startServer(hits, null, null, 200, badBody, null);
        var rejected = new ConnectorCatalogClient(true, urlBad, "token", Duration.ofSeconds(2), Duration.ofMinutes(1));
        var exBad = assertThrows(ConnectorException.class, () -> rejected.fetch(new ConnectorSpec("jira", "1.2.0")));
        assertEquals("connector_rejected", exBad.code());
        assertFalse(exBad.getMessage().contains("secret-token"));

        var disabled = new ConnectorCatalogClient(false, urlBad, "token", Duration.ofSeconds(2), Duration.ofMinutes(1));
        var exDisabled = assertThrows(ConnectorException.class, () -> disabled.fetch(new ConnectorSpec("jira", "1.2.0")));
        assertEquals("connector_registry_disabled", exDisabled.code());
    }
}
