package io.agentmanager.framework.connector;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;

public final class ConnectorSpecs {

    public static final int MAX_CONNECTORS = 20;
    private static final Pattern KEY_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");
    private static final Pattern VERSION_PATTERN = Pattern.compile("^\\d+\\.\\d+\\.\\d+$");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ConnectorSpecs() {
    }

    public static List<ConnectorSpec> validate(List<ConnectorSpec> raw) {
        if (raw == null) {
            return null;
        }
        if (raw.size() > MAX_CONNECTORS) {
            throw new ConnectorException("invalid_connectors",
                "连接器数量超过上限: " + raw.size() + " > " + MAX_CONNECTORS);
        }
        var normalized = new ArrayList<ConnectorSpec>(raw.size());
        var seen = new LinkedHashSet<String>();
        for (var item : raw) {
            if (item == null) {
                throw new ConnectorException("invalid_connectors", "连接器条目不能为空");
            }
            var key = item.connectorKey() == null ? null : item.connectorKey().strip();
            var version = item.version() == null ? null : item.version().strip();
            if (key == null || !KEY_PATTERN.matcher(key).matches()) {
                throw new ConnectorException("invalid_connectors", "connectorKey 不合法: " + item.connectorKey());
            }
            if (version == null || !VERSION_PATTERN.matcher(version).matches()) {
                throw new ConnectorException("invalid_connectors", "version 不合法: " + item.version());
            }
            var dedup = key + "@" + version;
            if (!seen.add(dedup)) {
                throw new ConnectorException("invalid_connectors", "重复连接器: " + dedup);
            }
            normalized.add(new ConnectorSpec(key, version));
        }
        return List.copyOf(normalized);
    }

    public static List<ConnectorSpec> fromRaw(Object raw) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof List<?> list)) {
            throw new ConnectorException("invalid_connectors", "connectors 必须为数组");
        }
        var converted = new ArrayList<ConnectorSpec>(list.size());
        for (var item : list) {
            if (item instanceof ConnectorSpec spec) {
                converted.add(spec);
            } else if (item instanceof Map<?, ?> map) {
                var key = map.get("connectorKey");
                var version = map.get("version");
                if (!(key instanceof String keyText) || !(version instanceof String versionText)) {
                    throw new ConnectorException("invalid_connectors", "connectorKey 与 version 必须为字符串");
                }
                converted.add(new ConnectorSpec(keyText, versionText));
            } else {
                throw new ConnectorException("invalid_connectors", "connectors 条目格式不合法");
            }
        }
        return validate(converted);
    }

    public static List<ConnectorSpec> fromMetadata(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof String text) {
            if (text.isBlank()) {
                return List.of();
            }
            try {
                var parsed = MAPPER.readValue(text, List.class);
                return fromRaw(parsed);
            } catch (ConnectorException e) {
                throw e;
            } catch (Exception e) {
                throw new ConnectorException("invalid_connectors", "connectors 格式不合法");
            }
        }
        if (raw instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof ConnectorSpec) {
            return validate(list.stream().map(item -> (ConnectorSpec) item).toList());
        }
        return fromRaw(raw);
    }
}
