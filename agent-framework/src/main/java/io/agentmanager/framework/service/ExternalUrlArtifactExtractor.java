package io.agentmanager.framework.service;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentmanager.framework.util.ExternalUrlGuard;
import io.agentmanager.framework.util.FileNameBudget;

public final class ExternalUrlArtifactExtractor {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_DEPTH = 4;
    private static final int MAX_NODES = 64;
    private static final int MAX_CANDIDATES = 20;
    private static final Set<String> URL_KEYS = Set.of("download_url", "artifact_url", "file_url");

    public record Candidate(String fileName, String url, String mimeType, long size) {
    }

    private ExternalUrlArtifactExtractor() {
    }

    public static List<Candidate> extract(String rawResult, List<String> allowedPrefixes) {
        if (rawResult == null || rawResult.isBlank() || allowedPrefixes == null || allowedPrefixes.isEmpty()) {
            return List.of();
        }
        var root = parseJson(rawResult);
        if (root == null || (!root.isObject() && !root.isArray())) {
            return List.of();
        }
        if (hasErrorIndicator(root)) {
            return List.of();
        }
        var dedup = new LinkedHashMap<String, Candidate>();
        if (root.isObject() && root.has("_deliverables") && root.get("_deliverables").isArray()) {
            for (var item : root.get("_deliverables")) {
                if (dedup.size() >= MAX_CANDIDATES) {
                    break;
                }
                if (!item.isObject() || hasErrorIndicator(item)) {
                    continue;
                }
                var urlText = firstText(item, "url", "download_url");
                addCandidate(dedup, urlText, item, allowedPrefixes);
            }
            return new ArrayList<>(dedup.values());
        }
        var visited = new int[] { 0 };
        walk(root, 0, visited, dedup, allowedPrefixes);
        return new ArrayList<>(dedup.values());
    }

    private static boolean hasErrorIndicator(JsonNode node) {
        if (node == null || !node.isObject()) {
            return false;
        }
        if (node.has("error")) {
            var err = node.get("error");
            if (err != null && !err.isNull()) {
                if (err.isBoolean()) {
                    if (err.asBoolean()) {
                        return true;
                    }
                } else if (!err.isTextual() || !err.asText().isBlank()) {
                    return true;
                }
            }
        }
        return node.has("ok") && node.get("ok").isBoolean() && !node.get("ok").asBoolean();
    }

    private static void walk(JsonNode node, int depth, int[] visited,
                             LinkedHashMap<String, Candidate> dedup,
                             List<String> allowedPrefixes) {
        if (node == null || depth > MAX_DEPTH || visited[0] >= MAX_NODES || dedup.size() >= MAX_CANDIDATES || hasErrorIndicator(node)) {
            return;
        }
        visited[0]++;
        if (node.isObject()) {
            for (var key : URL_KEYS) {
                if (node.has(key) && node.get(key).isTextual()) {
                    addCandidate(dedup, node.get(key).asText(), node, allowedPrefixes);
                }
            }
            var fields = node.fields();
            while (fields.hasNext() && visited[0] < MAX_NODES) {
                var entry = fields.next();
                var child = entry.getValue();
                if (child.isObject() || child.isArray()) {
                    walk(child, depth + 1, visited, dedup, allowedPrefixes);
                }
            }
        } else if (node.isArray()) {
            for (var child : node) {
                if (visited[0] >= MAX_NODES) {
                    break;
                }
                if (child.isObject() || child.isArray()) {
                    walk(child, depth + 1, visited, dedup, allowedPrefixes);
                }
            }
        }
    }

    private static void addCandidate(LinkedHashMap<String, Candidate> dedup,
                                     String rawUrl,
                                     JsonNode context,
                                     List<String> allowedPrefixes) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return;
        }
        var normalized = ExternalUrlGuard.allowlisted(rawUrl.trim(), allowedPrefixes);
        if (normalized == null) {
            return;
        }
        var normalizedStr = normalized.toString();
        if (dedup.containsKey(normalizedStr)) {
            return;
        }
        var fileName = resolveFileName(context, normalized);
        var mime = firstText(context, "mime_type", "mimeType");
        if (mime == null || mime.isBlank()) {
            mime = guessMime(fileName);
        } else {
            mime = mime.trim();
        }
        long size = firstLong(context, "size", "file_size");
        dedup.put(normalizedStr, new Candidate(fileName, normalizedStr, mime, Math.max(0L, size)));
    }

    private static String resolveFileName(JsonNode context, URI normalizedUri) {
        var explicit = sanitizeDisplayName(firstText(context, "file_name", "filename", "name"));
        if (explicit != null) {
            return explicit;
        }
        var path = normalizedUri.getPath();
        if (path != null && !path.isBlank()) {
            var fromPath = sanitizeDisplayName(path);
            if (fromPath != null) {
                return fromPath;
            }
        }
        return "download";
    }

    private static JsonNode parseJson(String raw) {
        var trimmed = raw.trim();
        var node = tryParseTree(trimmed);
        if (node != null && node.isTextual()) {
            var inner = node.asText().trim();
            var innerNode = tryParseTree(inner);
            if (innerNode != null) {
                return innerNode;
            }
            return tryExtractBracketedJson(inner);
        }
        if (node != null) {
            return node;
        }
        return tryExtractBracketedJson(trimmed);
    }

    private static JsonNode tryParseTree(String text) {
        try {
            return JSON.readTree(text);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static JsonNode tryExtractBracketedJson(String text) {
        int objStart = text.indexOf('{');
        int objEnd = text.lastIndexOf('}');
        int arrStart = text.indexOf('[');
        int arrEnd = text.lastIndexOf(']');
        if (arrStart >= 0 && arrEnd > arrStart && (objStart < 0 || arrStart < objStart)) {
            var arrNode = tryParseTree(text.substring(arrStart, arrEnd + 1));
            if (arrNode != null) {
                return arrNode;
            }
        }
        if (objStart >= 0 && objEnd > objStart) {
            return tryParseTree(text.substring(objStart, objEnd + 1));
        }
        return null;
    }

    private static String firstText(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) {
            return null;
        }
        for (var key : keys) {
            if (node.has(key) && node.get(key).isTextual()) {
                var val = node.get(key).asText();
                if (!val.isBlank()) {
                    return val;
                }
            }
        }
        return null;
    }

    private static long firstLong(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) {
            return 0L;
        }
        for (var key : keys) {
            if (node.has(key) && node.get(key).isNumber()) {
                return node.get(key).asLong();
            }
        }
        return 0L;
    }

    public static String sanitizeDisplayName(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        var base = name.replace('\\', '/');
        while (base.endsWith("/") && base.length() > 1) {
            base = base.substring(0, base.length() - 1);
        }
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        base = base.replaceAll("[\\p{Cntrl}]", "_").trim();
        if (base.isBlank() || ".".equals(base) || "..".equals(base)) {
            return null;
        }
        return FileNameBudget.truncatePreservingExtension(base);
    }

    public static String guessMime(String path) {
        if (path == null) {
            return "application/octet-stream";
        }
        var lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (lower.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (lower.endsWith(".pptx")) return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".csv")) return "text/csv";
        if (lower.endsWith(".tsv")) return "text/tab-separated-values";
        if (lower.endsWith(".md") || lower.endsWith(".markdown")) return "text/markdown";
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".xml")) return "application/xml";
        if (lower.endsWith(".yaml") || lower.endsWith(".yml")) return "text/yaml";
        if (lower.endsWith(".py")) return "text/x-python";
        if (lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".jsx")) return "text/javascript";
        if (lower.endsWith(".ts") || lower.endsWith(".tsx")) return "text/typescript";
        if (lower.endsWith(".java")) return "text/x-java-source";
        if (lower.endsWith(".go")) return "text/x-go";
        if (lower.endsWith(".rs")) return "text/x-rust";
        if (lower.endsWith(".sh")) return "text/x-sh";
        if (lower.endsWith(".sql")) return "text/x-sql";
        if (lower.endsWith(".txt") || lower.endsWith(".log")) return "text/plain";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }
}
