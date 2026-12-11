package io.agentmanager.framework.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import javax.sql.DataSource;
import io.agentmanager.framework.config.DbTableNames;
import io.agentmanager.framework.config.StructuredOutputMode;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 托管模型配置持久化（model_config 表）——会话可切换模型的配置来源。
 *
 * <p>与系统模型（LLM_* 环境变量，只读）并列：本表存运行期经 REST CRUD 的备选模型，
 * 由 {@link ModelCatalog} 装配为 Model 实例供会话路由使用（设计见
 * docs/session-model-switch-design.md）。
 *
 * <p><b>api_key 为明文列</b>（内网库，决策#1）：不参与任何日志输出；读接口一律掩码展示。
 * 留空 = 运行时回落系统模型 LLM_API_KEY（同端点多模型场景）。
 *
 * <p>写操作失败直接抛 {@link IllegalStateException}（配置管理接口需要如实报错，不做静默吞异常）；
 * 读操作同样抛出，由调用方决定降级策略（ModelCatalog.resolve 对会话链路做 fail-soft 回落默认模型）。
 */
@Service
public class ModelConfigStore {

    private static final Logger log = LoggerFactory.getLogger(ModelConfigStore.class);

    /** 托管模型配置（model_config 一行） */
    public record ModelConfig(
        String id,
        String name,
        String provider,
        String modelId,
        String baseUrl,
        String apiKey,
        double temperature,
        int maxTokens,
        int timeoutSeconds,
        boolean enableThinking,
        /** 推理强度；null = 不下发（方言映射见 ChatModelFactory.applyDialect） */
        String reasoningEffort,
        /** 频率惩罚；null = 不下发 */
        Double frequencyPenalty,
        int contextLength,
        String structuredOutputMode,
        boolean enabled,
        Instant createdAt,
        Instant updatedAt
    ) {
        public ModelConfig {
            structuredOutputMode = StructuredOutputMode.resolve(structuredOutputMode).wireValue();
        }

        public ModelConfig(String id, String name, String provider, String modelId, String baseUrl,
                           String apiKey, double temperature, int maxTokens, int timeoutSeconds,
                           boolean enableThinking, String reasoningEffort, Double frequencyPenalty,
                           int contextLength, boolean enabled,
                           Instant createdAt, Instant updatedAt) {
            this(id, name, provider, modelId, baseUrl, apiKey, temperature, maxTokens,
                timeoutSeconds, enableThinking, reasoningEffort, frequencyPenalty, contextLength,
                StructuredOutputMode.WITHOUT_TOOLS.wireValue(), enabled, createdAt, updatedAt);
        }

        /** 兼容旧调用（既有测试 14 参签名）：新采样参数缺省 = 不下发 */
        public ModelConfig(String id, String name, String provider, String modelId, String baseUrl,
                           String apiKey, double temperature, int maxTokens, int timeoutSeconds,
                           boolean enableThinking, int contextLength, boolean enabled,
                           Instant createdAt, Instant updatedAt) {
            this(id, name, provider, modelId, baseUrl, apiKey, temperature, maxTokens,
                timeoutSeconds, enableThinking, null, null, contextLength,
                StructuredOutputMode.WITHOUT_TOOLS.wireValue(), enabled, createdAt, updatedAt);
        }
    }

    private static final String COLUMNS =
        "id, name, provider, model_id, base_url, api_key, temperature, max_tokens, "
            + "timeout_seconds, enable_thinking, reasoning_effort, frequency_penalty, "
            + "context_length, structured_output_mode, enabled, created_at, updated_at";

    private final DataSource dataSource;
    private final DbTableNames tableNames;

    public ModelConfigStore(DataSource dataSource) {
        this(dataSource, DbTableNames.unprefixed());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ModelConfigStore(DataSource dataSource, DbTableNames tableNames) {
        this.tableNames = tableNames != null ? tableNames : DbTableNames.unprefixed();
        this.dataSource = dataSource;
    }

    /** 全部托管模型（管理视图：含 disabled），按创建时间升序 */
    public List<ModelConfig> listAll() {
        return list("SELECT " + COLUMNS + " FROM " + tableNames.modelConfig() + " ORDER BY created_at");
    }

    /** 启用的托管模型（会话可选列表：GET /models） */
    public List<ModelConfig> listEnabled() {
        return list("SELECT " + COLUMNS + " FROM " + tableNames.modelConfig() + " WHERE enabled = 1 ORDER BY created_at");
    }

    public Optional<ModelConfig> findById(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement("SELECT " + COLUMNS + " FROM " + tableNames.modelConfig() + " WHERE id = ?")) {
            ps.setString(1, id);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (Exception e) {
            throw new IllegalStateException("model_config lookup failed (id=" + id + "): " + e.getMessage(), e);
        }
    }

    /**
     * 当前默认对话模型 id（仅 enabled）；empty = 未配置/已不可用（回落系统模型 LLM_*）。
     * 读库异常直接抛出，由 {@link ModelCatalog} 对会话链路 fail-soft。
     */
    public Optional<String> findDefaultId() {
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement(
                 "SELECT id FROM " + tableNames.modelConfig() + " WHERE is_default = 1 AND enabled = 1 "
                     + "ORDER BY updated_at DESC LIMIT 1");
             var rs = ps.executeQuery()) {
            return rs.next() ? Optional.of(rs.getString("id")) : Optional.empty();
        } catch (Exception e) {
            throw new IllegalStateException("model_config default lookup failed: " + e.getMessage(), e);
        }
    }

    /**
     * 设为默认（单语句原子：目标行置 1、其余置 0，多副本并发下最终仍只有一行默认）。
     * 调用方需预检目标存在且 enabled（否则语义上不允许成为默认）。
     */
    public void setDefault(String id) {
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement(
                 "UPDATE " + tableNames.modelConfig() + " SET is_default = CASE WHEN id = ? THEN 1 ELSE 0 END")) {
            ps.setString(1, id);
            ps.executeUpdate();
            log.info("model_config default updated: id={}", id);
        } catch (Exception e) {
            throw new IllegalStateException("model_config set default failed (id=" + id + "): "
                + e.getMessage(), e);
        }
    }

    /** 清除默认（回落系统模型） */
    public void clearDefault() {
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement("UPDATE " + tableNames.modelConfig() + " SET is_default = 0 WHERE is_default = 1")) {
            ps.executeUpdate();
            log.info("model_config default cleared (fallback to system model)");
        } catch (Exception e) {
            throw new IllegalStateException("model_config clear default failed: " + e.getMessage(), e);
        }
    }

    /**
     * 当前数据库配置的备用模型 id（仅 enabled）；empty = 未配置/已不可用
     * （运行时回退 LLM_FALLBACK_MODEL_ID）。读库异常直接抛出，由 {@link ModelCatalog} fail-soft。
     */
    public Optional<String> findFallbackId() {
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement(
                 "SELECT id FROM " + tableNames.modelConfig() + " WHERE is_fallback = 1 AND enabled = 1 "
                     + "ORDER BY updated_at DESC LIMIT 1");
             var rs = ps.executeQuery()) {
            return rs.next() ? Optional.of(rs.getString("id")) : Optional.empty();
        } catch (Exception e) {
            throw new IllegalStateException("model_config fallback lookup failed: " + e.getMessage(), e);
        }
    }

    /**
     * 设为备用（单语句原子：目标行置 1、其余置 0，多副本并发下最终仍只有一行备用）。
     * 调用方需预检目标存在且 enabled。
     */
    public void setFallback(String id) {
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement(
                 "UPDATE " + tableNames.modelConfig() + " SET is_fallback = CASE WHEN id = ? THEN 1 ELSE 0 END")) {
            ps.setString(1, id);
            ps.executeUpdate();
            log.info("model_config fallback updated: id={}", id);
        } catch (Exception e) {
            throw new IllegalStateException("model_config set fallback failed (id=" + id + "): "
                + e.getMessage(), e);
        }
    }

    /** 清除数据库备用覆盖（运行时可能回退到 LLM_FALLBACK_MODEL_ID） */
    public void clearFallback() {
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement("UPDATE " + tableNames.modelConfig() + " SET is_fallback = 0 WHERE is_fallback = 1")) {
            ps.executeUpdate();
            log.info("model_config fallback cleared (may fall back to LLM_FALLBACK_MODEL_ID)");
        } catch (Exception e) {
            throw new IllegalStateException("model_config clear fallback failed: " + e.getMessage(), e);
        }
    }

    /** 按展示名查（唯一性预检）：新建/改名时判重 */
    public Optional<ModelConfig> findByName(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement("SELECT " + COLUMNS + " FROM " + tableNames.modelConfig() + " WHERE name = ?")) {
            ps.setString(1, name);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (Exception e) {
            throw new IllegalStateException("model_config name lookup failed: " + e.getMessage(), e);
        }
    }

    public void insert(ModelConfig cfg) {
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement("""
                 INSERT INTO __TBL_model_config__ (id, name, provider, model_id, base_url, api_key, temperature,
                     max_tokens, timeout_seconds, enable_thinking, reasoning_effort, frequency_penalty,
                     context_length, structured_output_mode, enabled, created_at, updated_at)
                 VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(3), NOW(3))
                 """.replace("__TBL_model_config__", tableNames.modelConfig()))) {
            ps.setString(1, cfg.id());
            ps.setString(2, cfg.name());
            ps.setString(3, cfg.provider());
            ps.setString(4, cfg.modelId());
            ps.setString(5, cfg.baseUrl());
            ps.setString(6, cfg.apiKey());
            ps.setDouble(7, cfg.temperature());
            ps.setInt(8, cfg.maxTokens());
            ps.setInt(9, cfg.timeoutSeconds());
            ps.setBoolean(10, cfg.enableThinking());
            ps.setString(11, cfg.reasoningEffort());
            if (cfg.frequencyPenalty() != null) {
                ps.setDouble(12, cfg.frequencyPenalty());
            } else {
                ps.setNull(12, java.sql.Types.DOUBLE);
            }
            ps.setInt(13, cfg.contextLength());
            ps.setString(14, StructuredOutputMode.resolve(cfg.structuredOutputMode()).wireValue());
            ps.setBoolean(15, cfg.enabled());
            ps.executeUpdate();
            log.info("model_config created: id={}, name={}, modelId={}", cfg.id(), cfg.name(), cfg.modelId());
        } catch (Exception e) {
            throw new IllegalStateException("model_config insert failed (name=" + cfg.name() + "): "
                + e.getMessage(), e);
        }
    }

    /** 全量更新（api_key 以传入值为准；上层用掩码==原值判断"未修改"并回填） */
    public boolean update(ModelConfig cfg) {
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement("""
                 UPDATE __TBL_model_config__ SET name = ?, provider = ?, model_id = ?, base_url = ?, api_key = ?,
                     temperature = ?, max_tokens = ?, timeout_seconds = ?, enable_thinking = ?,
                     reasoning_effort = ?, frequency_penalty = ?, context_length = ?,
                     structured_output_mode = ?, enabled = ?,
                     is_default = CASE WHEN ? = 1 THEN is_default ELSE 0 END,
                     is_fallback = CASE WHEN ? = 1 THEN is_fallback ELSE 0 END,
                     updated_at = NOW(3)
                 WHERE id = ?
                 """.replace("__TBL_model_config__", tableNames.modelConfig()))) {
            // 参数顺序与 bindAll 不同：UPDATE 以 name 起始，WHERE id 收尾
            ps.setString(1, cfg.name());
            ps.setString(2, cfg.provider());
            ps.setString(3, cfg.modelId());
            ps.setString(4, cfg.baseUrl());
            ps.setString(5, cfg.apiKey());
            ps.setDouble(6, cfg.temperature());
            ps.setInt(7, cfg.maxTokens());
            ps.setInt(8, cfg.timeoutSeconds());
            ps.setBoolean(9, cfg.enableThinking());
            ps.setString(10, cfg.reasoningEffort());
            if (cfg.frequencyPenalty() != null) {
                ps.setDouble(11, cfg.frequencyPenalty());
            } else {
                ps.setNull(11, java.sql.Types.DOUBLE);
            }
            ps.setInt(12, cfg.contextLength());
            ps.setString(13, StructuredOutputMode.resolve(cfg.structuredOutputMode()).wireValue());
            ps.setBoolean(14, cfg.enabled());
            // 禁用即失去默认/备用资格；启用时保留原标记
            ps.setBoolean(15, cfg.enabled());
            ps.setBoolean(16, cfg.enabled());
            ps.setString(17, cfg.id());
            var n = ps.executeUpdate() > 0;
            if (n) {
                log.info("model_config updated: id={}, name={}", cfg.id(), cfg.name());
            }
            return n;
        } catch (Exception e) {
            throw new IllegalStateException("model_config update failed (id=" + cfg.id() + "): "
                + e.getMessage(), e);
        }
    }

    public boolean deleteById(String id) {
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement("DELETE FROM " + tableNames.modelConfig() + " WHERE id = ?")) {
            ps.setString(1, id);
            var n = ps.executeUpdate() > 0;
            if (n) {
                log.info("model_config deleted: id={}", id);
            }
            return n;
        } catch (Exception e) {
            throw new IllegalStateException("model_config delete failed (id=" + id + "): "
                + e.getMessage(), e);
        }
    }

    private List<ModelConfig> list(String sql) {
        var result = new ArrayList<ModelConfig>();
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement(sql);
             var rs = ps.executeQuery()) {
            while (rs.next()) {
                result.add(map(rs));
            }
        } catch (Exception e) {
            throw new IllegalStateException("model_config list failed: " + e.getMessage(), e);
        }
        return result;
    }

    /** model_config 行 → ModelConfig */
    private ModelConfig map(ResultSet rs) throws SQLException {
        var reasoningEffort = rs.getString("reasoning_effort"); // getString：NULL 直接返回 null
        Double frequencyPenalty = rs.getDouble("frequency_penalty"); // getDouble：NULL 返回 0.0，需紧跟 wasNull 判定
        if (rs.wasNull()) {
            frequencyPenalty = null;
        }
        return new ModelConfig(
            rs.getString("id"),
            rs.getString("name"),
            rs.getString("provider"),
            rs.getString("model_id"),
            rs.getString("base_url"),
            rs.getString("api_key"),
            rs.getDouble("temperature"),
            rs.getInt("max_tokens"),
            rs.getInt("timeout_seconds"),
            rs.getBoolean("enable_thinking"),
            reasoningEffort,
            frequencyPenalty,
            rs.getInt("context_length"),
            StructuredOutputMode.resolve(rs.getString("structured_output_mode")).wireValue(),
            rs.getBoolean("enabled"),
            toInstant(rs.getTimestamp("created_at")),
            toInstant(rs.getTimestamp("updated_at"))
        );
    }

    private static Instant toInstant(java.sql.Timestamp ts) {
        return ts != null ? ts.toInstant() : null;
    }
}
