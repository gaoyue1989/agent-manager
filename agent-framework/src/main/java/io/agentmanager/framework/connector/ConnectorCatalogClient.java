package io.agentmanager.framework.connector;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

public class ConnectorCatalogClient {

    private static final Logger log = LoggerFactory.getLogger(ConnectorCatalogClient.class);

    private final boolean enabled;
    private final String baseUrl;
    private final String internalToken;
    private final Duration timeout;
    private final Duration cacheTtl;
    private final HttpClient httpClient;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<ConnectorMaterial>> inflight = new ConcurrentHashMap<>();

    private record Cached(ConnectorMaterial material, String etag, Instant fetchedAt) {
    }

    public ConnectorCatalogClient(
            boolean enabled,
            String baseUrl,
            String internalToken,
            Duration timeout,
            Duration cacheTtl) {
        this.enabled = enabled;
        this.baseUrl = baseUrl == null ? "" : baseUrl.strip();
        this.internalToken = internalToken == null ? "" : internalToken;
        this.timeout = timeout == null || timeout.isNegative() || timeout.isZero() ? Duration.ofSeconds(5) : timeout;
        this.cacheTtl = cacheTtl == null || cacheTtl.isNegative() ? Duration.ofMinutes(5) : cacheTtl;
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(this.timeout)
            .build();
    }

    public boolean enabled() {
        return enabled;
    }

    public ConnectorMaterial fetch(ConnectorSpec spec) {
        if (!enabled) {
            throw new ConnectorException("connector_registry_disabled", "连接器注册中心未启用");
        }
        if (spec == null) {
            throw new ConnectorException("invalid_connectors", "连接器不能为空");
        }
        var key = spec.connectorKey() + ":" + spec.version();
        var cached = cache.get(key);
        if (cached != null && Duration.between(cached.fetchedAt(), Instant.now()).compareTo(cacheTtl) < 0) {
            return cached.material();
        }
        var leader = new CompletableFuture<ConnectorMaterial>();
        var existing = inflight.putIfAbsent(key, leader);
        if (existing != null) {
            return await(existing);
        }
        try {
            var material = fetchRemote(spec, cached);
            leader.complete(material);
            return material;
        } catch (RuntimeException e) {
            leader.completeExceptionally(e);
            throw e;
        } catch (Exception e) {
            var wrapped = new ConnectorException("connector_unavailable", "连接器服务暂不可用", e);
            leader.completeExceptionally(wrapped);
            throw wrapped;
        } finally {
            inflight.remove(key, leader);
        }
    }

    private ConnectorMaterial await(CompletableFuture<ConnectorMaterial> future) {
        try {
            return future.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof ConnectorException ce) {
                throw ce;
            }
            throw new ConnectorException("connector_unavailable", "连接器服务暂不可用");
        }
    }

    private ConnectorMaterial fetchRemote(ConnectorSpec spec, Cached cached) {
        if (baseUrl.isBlank()) {
            throw new ConnectorException("connector_unavailable", "连接器服务地址未配置");
        }
        var url = trimTrailingSlash(baseUrl)
            + "/internal/buddy/connectors/"
            + encodeSegment(spec.connectorKey())
            + "/versions/"
            + encodeSegment(spec.version());
        long started = System.currentTimeMillis();
        var builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .GET()
            .header("Accept", "application/json");
        if (!internalToken.isBlank()) {
            builder.header("X-Buddy-Internal-Token", internalToken);
        }
        if (cached != null && cached.etag() != null && !cached.etag().isBlank()) {
            builder.header("If-None-Match", cached.etag());
        }
        HttpResponse<String> response;
        try {
            response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConnectorException("connector_unavailable", "连接器服务暂不可用", e);
        } catch (IOException e) {
            log.warn("[connector] fetch failed: {}@{} reason={}", spec.connectorKey(), spec.version(),
                e.getClass().getSimpleName());
            throw new ConnectorException("connector_unavailable", "连接器服务暂不可用", e);
        }
        long elapsed = System.currentTimeMillis() - started;
        int status = response.statusCode();
        if (status == 304) {
            if (cached == null) {
                throw new ConnectorException("connector_rejected", "连接器解析失败: 意外的 304 响应");
            }
            var etag = response.headers().firstValue("ETag").orElse(cached.etag());
            log.info("[connector] cached: {}@{} status=304 elapsedMs={}", spec.connectorKey(), spec.version(), elapsed);
            cache.put(spec.connectorKey() + ":" + spec.version(),
                new Cached(cached.material(), etag, Instant.now()));
            return cached.material();
        }
        if (status == 404) {
            throw new ConnectorException("connector_not_found",
                "连接器不存在: " + spec.connectorKey() + "@" + spec.version());
        }
        if (status == 401 || status == 403) {
            throw new ConnectorException("connector_rejected", "连接器解析失败: 内部鉴权失败");
        }
        if (status >= 400 && status < 500) {
            throw new ConnectorException("connector_rejected", "连接器解析失败: HTTP " + status);
        }
        if (status < 200 || status >= 300) {
            log.warn("[connector] fetch failed: {}@{} status={}", spec.connectorKey(), spec.version(), status);
            throw new ConnectorException("connector_unavailable", "连接器服务暂不可用");
        }
        String etag = response.headers().firstValue("ETag").orElse(null);
        try {
            var node = mapper.readTree(response.body());
            var material = ConnectorDefinitionParser.parse(node, spec, etag);
            cache.put(spec.connectorKey() + ":" + spec.version(),
                new Cached(material, etag, Instant.now()));
            log.info("[connector] fetched: {}@{} elapsedMs={} checksum={}",
                spec.connectorKey(), spec.version(), elapsed, material.definition().checksum());
            return material;
        } catch (ConnectorException e) {
            throw e;
        } catch (Exception e) {
            throw new ConnectorException("connector_rejected", "连接器解析失败: 响应格式不合法");
        }
    }

    private static String trimTrailingSlash(String value) {
        var result = value;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private static String encodeSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
