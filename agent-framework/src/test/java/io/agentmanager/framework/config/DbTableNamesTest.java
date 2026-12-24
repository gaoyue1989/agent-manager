package io.agentmanager.framework.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.agentmanager.framework.sandbox.opensandbox.SandboxBindingStore;
import io.agentmanager.framework.service.AgentStateReader;
import io.agentmanager.framework.service.ConfirmContextStore;
import io.agentmanager.framework.service.FileAssetStore;
import io.agentmanager.framework.service.ModelConfigStore;
import io.agentmanager.framework.service.MySqlTaskStore;
import io.agentmanager.framework.service.RemoteTaskRegistryStore;
import io.agentmanager.framework.service.SessionContextStore;
import io.agentmanager.framework.service.SessionMessageStore;
import io.agentmanager.framework.service.SessionUserStore;
import io.agentmanager.framework.service.ToolAuditStore;
import io.agentmanager.framework.service.TurnIntentStore;
import io.agentmanager.framework.service.TurnLeaseStore;
import io.agentmanager.framework.service.TurnStopStore;
import io.agentmanager.framework.service.UiContextStore;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class DbTableNamesTest {

    @Test
    void unprefixedReturnsOriginalTableNames() {
        var names = DbTableNames.of("");
        assertFalse(names.isPrefixed());
        assertEquals("", names.prefix());
        assertEquals("agent_state", names.agentState());
        assertEquals("agent_fs", names.agentFs());
        assertEquals("session_user", names.sessionUser());
        assertEquals("session_message", names.sessionMessage());
        assertEquals("confirm_context", names.confirmContext());
        assertEquals("turn_lease", names.turnLease());
        assertEquals("tool_audit_log", names.toolAuditLog());
        assertEquals("guard_judge_log", names.guardJudgeLog());
        assertEquals("file_asset", names.fileAsset());
        assertEquals("model_config", names.modelConfig());
        assertEquals("ui_context", names.uiContext());
        assertEquals("turn_intent", names.turnIntent());
        assertEquals("turn_stop", names.turnStop());
        assertEquals("sandbox_user", names.sandboxUser());
        assertEquals("sandbox_binding", names.sandboxBinding());
        assertEquals("remote_task_registry", names.remoteTaskRegistry());
        assertEquals("session_context", names.sessionContext());
        assertEquals("skill_state", names.skillState());
        assertEquals("session_archive_ack", names.sessionArchiveAck());
        assertEquals("flyway_schema_history", names.flywaySchemaHistory());
        assertSame(DbTableNames.unprefixed(), DbTableNames.of(null));
    }

    @Test
    void prefixedAppliesToAllTablesAndResolve() {
        var names = DbTableNames.of("oaf_demo_");
        assertTrue(names.isPrefixed());
        assertEquals("oaf_demo_", names.prefix());
        assertEquals("oaf_demo_agent_state", names.agentState());
        assertEquals("oaf_demo_agent_fs", names.agentFs());
        assertEquals("oaf_demo_session_user", names.resolve("session_user"));
        assertEquals("oaf_demo_session_archive_ack", names.sessionArchiveAck());
        assertEquals("oaf_demo_flyway_schema_history", names.flywaySchemaHistory());
        assertThrows(IllegalArgumentException.class, () -> names.resolve("unknown_table"));
    }

    @Test
    void rejectsInvalidPrefixes() {
        assertDoesNotThrow(() -> DbTableNames.of("a".repeat(DbTableNames.MAX_PREFIX_LENGTH)));
        assertThrows(IllegalArgumentException.class, () -> DbTableNames.of("a".repeat(DbTableNames.MAX_PREFIX_LENGTH + 1)));
        assertThrows(IllegalArgumentException.class, () -> DbTableNames.of("Upper_"));
        assertThrows(IllegalArgumentException.class, () -> DbTableNames.of("1abc_"));
        assertThrows(IllegalArgumentException.class, () -> DbTableNames.of("_abc"));
        assertThrows(IllegalArgumentException.class, () -> DbTableNames.of("oaf-demo_"));
        assertThrows(IllegalArgumentException.class, () -> DbTableNames.of("oaf;drop_"));
        assertThrows(IllegalArgumentException.class, () -> DbTableNames.of("oaf demo"));
    }

    @Test
    void flywayCustomizerConfiguresUnprefixedAndPrefixedModes() {
        var config = new AgentScopeConfig();

        var unprefixedCfg = Flyway.configure();
        config.flywayTablePrefixCustomizer(DbTableNames.unprefixed()).customize(unprefixedCfg);
        assertEquals("", unprefixedCfg.getPlaceholders().get("table_prefix"));
        assertEquals("flyway_schema_history", unprefixedCfg.getTable());
        var unprefixedLocs = List.of(unprefixedCfg.getLocations()).stream().map(Object::toString).toList();
        assertTrue(unprefixedLocs.contains("classpath:db/migration"));
        assertTrue(unprefixedLocs.contains("classpath:db/migration-common"));

        var prefixedCfg = Flyway.configure();
        config.flywayTablePrefixCustomizer(DbTableNames.of("agent_a_")).customize(prefixedCfg);
        assertEquals("agent_a_", prefixedCfg.getPlaceholders().get("table_prefix"));
        assertEquals("agent_a_flyway_schema_history", prefixedCfg.getTable());
        assertTrue(prefixedCfg.isBaselineOnMigrate());
        assertEquals("0", prefixedCfg.getBaselineVersion().getVersion());
        var prefixedLocs = List.of(prefixedCfg.getLocations()).stream().map(Object::toString).toList();
        assertTrue(prefixedLocs.contains("classpath:db/migration-prefixed"));
        assertTrue(prefixedLocs.contains("classpath:db/migration-common"));
        assertFalse(prefixedLocs.contains("classpath:db/migration"));
    }

    @Test
    void storesEmitPrefixedTableNamesInSql(@org.junit.jupiter.api.io.TempDir Path tempDir) throws Exception {
        var ds = mock(DataSource.class);
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        var names = DbTableNames.of("ag_one_");
        new SessionUserStore(ds, names).findSessionIdsByUser("u1");
        new ModelConfigStore(ds, names).findById("m1");
        new FileAssetStore(ds, names).get("f1");
        new TurnLeaseStore(ds, java.time.Duration.ofSeconds(60), java.time.Duration.ofSeconds(20), names).cleanupExpired();
        new ConfirmContextStore(ds, java.time.Duration.ofMinutes(30), names).findPending("s1");
        new TurnIntentStore(ds, names).clear("s1", "r1");
        new TurnStopStore(ds, names).find("s1");
        new UiContextStore(ds, names).findBySession("u1:s1");
        new RemoteTaskRegistryStore(ds, names).findEndpoint("s1", "t1");
        new SessionMessageStore(ds, names).deleteBySession("s1");
        new io.agentmanager.framework.service.SessionArchiveAckStore(ds, names).getAckId("s1");
        new SessionContextStore(ds, 1000, names).deleteBySession("s1");
        var sbs = new SandboxBindingStore(ds, names);
        sbs.findBySessionId("s1");
        sbs.cleanupEmptyAnchors(java.time.Instant.now());
        new AgentStateReader(ds, names).loadFragments("s1");
        new MySqlTaskStore(ds, names).get("s1");
        new ToolAuditStore(ds, 30, names).deleteBefore(java.time.Instant.now());
        var guardStore = new io.agentmanager.framework.guard.GuardJudgeLogStore(ds, 14, names);
        try {
            guardStore.deleteBefore(java.time.Instant.now());
        } finally {
            guardStore.shutdown();
        }
        var s3Props = new SkillStorageProperties("s3", "", "v1", "", "", "", "b", "p", 0L, "merge");
        var s3Sync = new io.agentmanager.framework.service.S3SkillSyncService(
            mock(io.agentmanager.framework.service.storage.S3SkillStore.class),
            ds, names, s3Props, tempDir.resolve("s3-prefix-test"), null, null);
        s3Sync.pollAndSync();
        try {
            s3Sync.writeSkillContent("alpha", "body");
        } catch (Exception ignored) {
        }

        var captor = ArgumentCaptor.forClass(String.class);
        verify(conn, atLeast(16)).prepareStatement(captor.capture());
        var sqls = captor.getAllValues();
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_session_user")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_model_config")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_file_asset")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_turn_lease")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_confirm_context")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_turn_intent")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_turn_stop")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_ui_context")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_remote_task_registry")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_session_message")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_session_context")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_sandbox_binding")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_sandbox_user")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_agent_state")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_tool_audit_log")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_guard_judge_log")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_global_skill_sync")));
        assertTrue(sqls.stream().anyMatch(s -> s.contains("ag_one_session_archive_ack")));
    }

    @Test
    void noHardcodedSqlTableNamesInMainSources() throws Exception {
        var root = Path.of("src/main/java");
        var tables = List.of(
            "agent_state", "agent_fs", "session_user", "session_message",
            "confirm_context", "turn_lease", "tool_audit_log", "file_asset",
            "model_config", "ui_context", "turn_intent", "turn_stop",
            "sandbox_user", "sandbox_binding", "remote_task_registry",
            "session_context", "skill_state", "global_skill_sync", "guard_judge_log"
        );
        var pat = Pattern.compile("(?:\\b(?:FROM|INTO|UPDATE|JOIN|TABLE)\\s+`?|TABLE_NAME\\s*=\\s*['\"])(" + String.join("|", tables) + ")\\b",
            Pattern.CASE_INSENSITIVE);
        var violations = new ArrayList<String>();
        try (var stream = Files.walk(root)) {
            for (var p : stream.filter(f -> f.toString().endsWith(".java")).toList()) {
                if (p.getFileName().toString().equals("DbTableNames.java")) {
                    continue;
                }
                var lines = Files.readAllLines(p);
                for (int i = 0; i < lines.size(); i++) {
                    var trimmed = lines.get(i).strip();
                    if (trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*")) {
                        continue;
                    }
                    if (trimmed.contains("log.") || trimmed.contains("LOG.")) {
                        continue;
                    }
                    if (pat.matcher(trimmed).find()) {
                        violations.add(p + ":" + (i + 1) + " -> " + trimmed);
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(), "Found hardcoded SQL table names:\n" + String.join("\n", violations));
    }

    @Test
    void noNewMigrationsAfterV21InLegacyUnprefixedDir() throws Exception {
        var dir = Path.of("src/main/resources/db/migration");
        var verPat = Pattern.compile("^V(\\d+)__.*\\.sql$");
        var violations = new ArrayList<String>();
        try (var stream = Files.list(dir)) {
            for (var f : stream.toList()) {
                var name = f.getFileName().toString();
                if ("V25__confirm_context_system_prompt.sql".equals(name)) {
                    continue;
                }
                var m = verPat.matcher(name);
                if (m.matches() && Integer.parseInt(m.group(1)) > 21) {
                    violations.add(name);
                }
            }
        }
        assertTrue(violations.isEmpty(), "Migrations > V21 must live in db/migration-common/: " + violations);
    }
}
