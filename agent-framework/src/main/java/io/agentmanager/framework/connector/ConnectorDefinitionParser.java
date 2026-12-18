package io.agentmanager.framework.connector;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentmanager.framework.mcp.UserHeaderRule;

final class ConnectorDefinitionParser {

    private static final Pattern KEY_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}]+)}");

    private ConnectorDefinitionParser() {
    }

    static ConnectorMaterial parse(JsonNode root, ConnectorSpec requested, String etag) {
        if (root == null || !root.isObject()) {
            throw rejected("响应不是 JSON 对象");
        }
        var responseKey = text(root, "connectorKey", "connector_key");
        if (responseKey != null && !responseKey.equals(requested.connectorKey())) {
            throw rejected("connectorKey 不匹配");
        }
        var responseVersion = text(root, "version");
        if (responseVersion != null && !responseVersion.equals(requested.version())) {
            throw rejected("version 不匹配");
        }
        var definitionNode = root.get("definition");
        if (definitionNode == null || !definitionNode.isObject()) {
            throw rejected("缺少 definition");
        }
        var credentials = parseCredentials(root.get("credentials"));
        var checksum = text(root, "checksum");
        if (checksum == null || checksum.isBlank()) {
            checksum = etag != null && !etag.isBlank() ? etag.replace("\"", "") : sha256(definitionNode.toString());
        }
        var serversNode = definitionNode.get("mcpServers");
        if (serversNode == null || !serversNode.isArray() || serversNode.isEmpty()) {
            throw rejected("definition.mcpServers 必须为非空数组");
        }
        var servers = new ArrayList<ConnectorMcpServerSpec>(serversNode.size());
        for (var serverNode : serversNode) {
            servers.add(parseServer(serverNode, requested.connectorKey(), credentials));
        }
        var definition = new ConnectorDefinition(requested.connectorKey(), requested.version(), checksum, List.copyOf(servers));
        return new ConnectorMaterial(definition, credentials);
    }

    private static Map<String, String> parseCredentials(JsonNode node) {
        if (node == null || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw rejected("credentials 必须为对象");
        }
        var credentials = new LinkedHashMap<String, String>();
        var fields = node.fields();
        while (fields.hasNext()) {
            var entry = fields.next();
            if (!entry.getValue().isTextual()) {
                throw rejected("凭证值必须为字符串: " + entry.getKey());
            }
            credentials.put(entry.getKey(), entry.getValue().asText());
        }
        return credentials;
    }

    private static ConnectorMcpServerSpec parseServer(JsonNode node, String defaultKey, Map<String, String> credentials) {
        if (node == null || !node.isObject()) {
            throw rejected("mcpServers 条目必须为对象");
        }
        var key = text(node, "key");
        if (key == null || key.isBlank()) {
            key = defaultKey;
        }
        if (!KEY_PATTERN.matcher(key).matches()) {
            throw rejected("mcpServers.key 不合法: " + key);
        }
        var transport = normalizeTransport(text(node, "transport"));
        var url = text(node, "url");
        validateUrl(url, transport);
        var headers = parseStringMap(node.get("headers"), "headers");
        for (var value : headers.values()) {
            validatePlaceholders(value, credentials);
        }
        var auth = parseAuth(node.get("auth"), credentials);
        boolean readOnly = false;
        var permissions = new LinkedHashMap<String, String>();
        var permissionsNode = node.get("permissions");
        if (permissionsNode != null && !permissionsNode.isNull()) {
            if (!permissionsNode.isObject()) {
                throw rejected("permissions 必须为对象");
            }
            var ro = permissionsNode.get("read_only");
            if (ro == null) {
                ro = permissionsNode.get("readOnly");
            }
            if (ro != null && !ro.isNull()) {
                if (!ro.isBoolean()) {
                    throw rejected("permissions.read_only 必须为布尔值");
                }
                readOnly = ro.asBoolean();
            }
            var toolsNode = permissionsNode.get("tools");
            if (toolsNode != null && !toolsNode.isNull()) {
                if (!toolsNode.isObject()) {
                    throw rejected("permissions.tools 必须为对象");
                }
                var it = toolsNode.fields();
                while (it.hasNext()) {
                    var e = it.next();
                    var behavior = e.getValue().asText("").trim().toLowerCase(Locale.ROOT);
                    if (!Set.of("allow", "ask", "deny").contains(behavior)) {
                        throw rejected("permissions.tools 非法行为: " + e.getKey());
                    }
                    permissions.put(e.getKey(), behavior);
                }
            }
        }
        Set<String> enabledTools = null;
        var enabled = new LinkedHashSet<String>();
        var disabled = new LinkedHashSet<String>();
        var toolsNode = node.get("tools");
        if (toolsNode != null && !toolsNode.isNull()) {
            if (toolsNode.isArray()) {
                addNames(toolsNode, enabled, "tools");
                enabledTools = Set.copyOf(enabled);
            } else if (toolsNode.isObject()) {
                if (toolsNode.has("include")) {
                    addNames(toolsNode.get("include"), enabled, "tools.include");
                    enabledTools = Set.copyOf(enabled);
                } else if (toolsNode.has("enabled")) {
                    addNames(toolsNode.get("enabled"), enabled, "tools.enabled");
                    enabledTools = Set.copyOf(enabled);
                }
                if (toolsNode.has("exclude")) {
                    addNames(toolsNode.get("exclude"), disabled, "tools.exclude");
                }
                if (toolsNode.has("disabled")) {
                    addNames(toolsNode.get("disabled"), disabled, "tools.disabled");
                }
                var boolFields = toolsNode.fields();
                while (boolFields.hasNext()) {
                    var e = boolFields.next();
                    if (e.getValue().isBoolean()) {
                        if (e.getValue().asBoolean()) {
                            enabled.add(e.getKey());
                            enabledTools = Set.copyOf(enabled);
                        } else {
                            disabled.add(e.getKey());
                        }
                    }
                }
            } else {
                throw rejected("tools 必须为数组或对象");
            }
        }
        addNames(node.get("enabledTools"), enabled, "enabledTools");
        addNames(node.get("enabled_tools"), enabled, "enabled_tools");
        if (node.has("enabledTools") || node.has("enabled_tools")) {
            enabledTools = Set.copyOf(enabled);
        }
        addNames(node.get("disabledTools"), disabled, "disabledTools");
        addNames(node.get("disabled_tools"), disabled, "disabled_tools");
        var direct = new LinkedHashSet<String>();
        addNames(node.get("direct_return"), direct, "direct_return");
        addNames(node.get("directReturn"), direct, "directReturn");
        var userHeaders = parseUserHeaders(node.get("userHeaders"));
        return new ConnectorMcpServerSpec(
            key,
            transport,
            url,
            Map.copyOf(headers),
            auth,
            readOnly,
            Map.copyOf(permissions),
            enabledTools,
            Set.copyOf(disabled),
            Set.copyOf(direct),
            userHeaders);
    }

    private static ConnectorMcpServerSpec.AuthSpec parseAuth(JsonNode node, Map<String, String> credentials) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw rejected("auth 必须为对象");
        }
        var type = text(node, "type");
        type = type == null || type.isBlank() ? "bearer" : type.trim().toLowerCase(Locale.ROOT);
        var credentialKey = text(node, "credentialKey", "credential_key");
        if (credentialKey == null || credentialKey.isBlank()) {
            credentialKey = "token";
        }
        if (!credentials.containsKey(credentialKey)) {
            throw rejected("缺少凭证: " + credentialKey);
        }
        if ("bearer".equals(type)) {
            var prefix = text(node, "prefix");
            return new ConnectorMcpServerSpec.AuthSpec("bearer", credentialKey, "Authorization",
                prefix == null ? "Bearer " : prefix);
        }
        if ("header".equals(type)) {
            var headerName = text(node, "headerName", "header", "name");
            if (headerName == null || headerName.isBlank()) {
                throw rejected("auth.headerName 不能为空");
            }
            var prefix = text(node, "prefix");
            return new ConnectorMcpServerSpec.AuthSpec("header", credentialKey, headerName, prefix == null ? "" : prefix);
        }
        throw rejected("不支持的 auth.type: " + type);
    }

    private static UserHeaderRule parseUserHeaders(JsonNode node) {
        if (node == null || node.isNull()) {
            return UserHeaderRule.EMPTY;
        }
        if (!node.isObject()) {
            throw rejected("userHeaders 必须为对象");
        }
        var headers = parseStringMap(node.get("headers"), "userHeaders.headers");
        var arguments = parseStringMap(node.get("arguments"), "userHeaders.arguments");
        boolean denyOnMissing = true;
        var onMissing = text(node, "on-missing", "onMissing");
        if (onMissing != null && !onMissing.isBlank()) {
            denyOnMissing = !"passthrough".equalsIgnoreCase(onMissing.trim());
        }
        boolean redact = false;
        var redactNode = node.get("redact-trace-arguments");
        if (redactNode == null) {
            redactNode = node.get("redactTraceArguments");
        }
        if (redactNode != null && !redactNode.isNull()) {
            if (!redactNode.isBoolean()) {
                throw rejected("userHeaders.redact-trace-arguments 必须为布尔值");
            }
            redact = redactNode.asBoolean();
        }
        if (headers.isEmpty() && arguments.isEmpty()) {
            return UserHeaderRule.EMPTY;
        }
        return new UserHeaderRule(Map.copyOf(headers), Map.copyOf(arguments), denyOnMissing, redact);
    }

    private static Map<String, String> parseStringMap(JsonNode node, String field) {
        if (node == null || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw rejected(field + " 必须为对象");
        }
        var result = new LinkedHashMap<String, String>();
        var it = node.fields();
        while (it.hasNext()) {
            var e = it.next();
            if (!e.getValue().isTextual()) {
                throw rejected(field + " 值必须为字符串: " + e.getKey());
            }
            result.put(e.getKey(), e.getValue().asText());
        }
        return result;
    }

    private static void addNames(JsonNode node, Set<String> target, String field) {
        if (node == null || node.isNull()) {
            return;
        }
        if (!node.isArray()) {
            throw rejected(field + " 必须为数组");
        }
        for (var item : node) {
            if (!item.isTextual() || item.asText().isBlank()) {
                throw rejected(field + " 条目必须为非空字符串");
            }
            target.add(item.asText().trim());
        }
    }

    private static void validatePlaceholders(String value, Map<String, String> credentials) {
        if (value == null) {
            return;
        }
        var matcher = PLACEHOLDER.matcher(value);
        while (matcher.find()) {
            var name = matcher.group(1);
            if (!credentials.containsKey(name)) {
                throw rejected("缺少凭证: " + name);
            }
        }
    }

    private static String normalizeTransport(String raw) {
        if (raw == null || raw.isBlank()) {
            return "streamableHttp";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "sse" -> "sse";
            case "streamablehttp", "streamable_http", "http" -> "streamableHttp";
            default -> throw rejected("不支持的 transport: " + raw);
        };
    }

    private static void validateUrl(String url, String transport) {
        if (url == null || url.isBlank()) {
            throw rejected("mcpServers.url 不能为空");
        }
        try {
            var uri = URI.create(url.trim());
            var scheme = uri.getScheme();
            if (scheme == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                throw rejected("mcpServers.url 仅支持 http/https");
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw rejected("mcpServers.url 缺少主机名");
            }
        } catch (IllegalArgumentException e) {
            throw rejected("mcpServers.url 不合法");
        }
    }

    private static String text(JsonNode node, String... names) {
        for (var name : names) {
            var value = node.get(name);
            if (value != null && !value.isNull()) {
                if (!value.isTextual()) {
                    throw rejected(name + " 必须为字符串");
                }
                return value.asText();
            }
        }
        return null;
    }

    private static String sha256(String value) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("sha256 unavailable", e);
        }
    }

    private static ConnectorException rejected(String detail) {
        return new ConnectorException("connector_rejected", "连接器解析失败: " + detail);
    }
}
