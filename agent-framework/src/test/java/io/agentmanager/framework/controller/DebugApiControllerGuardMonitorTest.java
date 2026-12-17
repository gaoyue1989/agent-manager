package io.agentmanager.framework.controller;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.web.servlet.MockMvc;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.OafConfigHolder;
import io.agentmanager.framework.config.SandboxConfig;
import io.agentmanager.framework.service.ConfirmContextStore;
import io.agentmanager.framework.service.LogCollector;
import io.agentmanager.framework.service.SandboxRuntime;
import io.agentmanager.framework.service.SkillCatalogService;
import io.agentmanager.framework.service.UserSkillService;

@WebMvcTest(DebugApiController.class)
class DebugApiControllerGuardMonitorTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private AgentManagerProperties props;
    @MockBean
    private OafConfigHolder oafConfigHolder;
    @MockBean
    private DataSource dataSource;
    @MockBean
    private LogCollector logCollector;
    @MockBean
    private SandboxConfig sandboxConfig;
    @MockBean
    private SandboxRuntime sandboxRuntime;
    @MockBean
    private SkillCatalogService skillCatalog;
    @MockBean
    private UserSkillService userSkillService;
    @MockBean
    private ConfirmContextStore confirmContextStore;

    @Test
    void returnsSummaryBucketsAndKeysetPaginatedItemsWithoutRequestJsonByDefault() throws Exception {
        Connection conn = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(conn);

        List<String> executedSqls = new ArrayList<>();
        PreparedStatement summaryPs = mock(PreparedStatement.class);
        ResultSet summaryRs = mock(ResultSet.class);
        when(summaryPs.executeQuery()).thenReturn(summaryRs);
        when(summaryRs.next()).thenReturn(true, false);
        when(summaryRs.getLong("total")).thenReturn(10L);
        when(summaryRs.getLong("missing_count")).thenReturn(3L);
        when(summaryRs.getLong("nudge_count")).thenReturn(1L);
        when(summaryRs.getLong("fail_open_count")).thenReturn(1L);
        when(summaryRs.getDouble("avg_latency_ms")).thenReturn(620.5);
        when(summaryRs.getInt("max_latency_ms")).thenReturn(2100);
        when(summaryRs.getLong("lt_500")).thenReturn(4L);
        when(summaryRs.getLong("b_500_1000")).thenReturn(3L);
        when(summaryRs.getLong("b_1000_2000")).thenReturn(2L);
        when(summaryRs.getLong("ge_2000")).thenReturn(1L);

        PreparedStatement byModelPs = mock(PreparedStatement.class);
        ResultSet byModelRs = mock(ResultSet.class);
        when(byModelPs.executeQuery()).thenReturn(byModelRs);
        when(byModelRs.next()).thenReturn(true, false);
        when(byModelRs.getString("model")).thenReturn("Kev-4b");
        when(byModelRs.getLong("total")).thenReturn(10L);
        when(byModelRs.getLong("missing_count")).thenReturn(3L);
        when(byModelRs.getLong("fail_open_count")).thenReturn(1L);
        when(byModelRs.getDouble("avg_latency_ms")).thenReturn(620.5);

        PreparedStatement itemsPs = mock(PreparedStatement.class);
        ResultSet itemsRs = mock(ResultSet.class);
        when(itemsPs.executeQuery()).thenReturn(itemsRs);
        when(itemsRs.next()).thenReturn(true, true, false);
        when(itemsRs.getLong("id")).thenReturn(102L, 101L);
        when(itemsRs.getString("session_id")).thenReturn("u1:s1", "u1:s2");
        when(itemsRs.getString("turn_id")).thenReturn("t2", "t1");
        when(itemsRs.getString("mode")).thenReturn("shadow", "shadow");
        when(itemsRs.getString("model")).thenReturn("Kev-4b", "Kev-4b");
        when(itemsRs.getString("verdict")).thenReturn("MISSING_TOOL_CALL", "COMPLETED");
        when(itemsRs.getDouble("confidence")).thenReturn(0.91, 0.85);
        when(itemsRs.getString("suggested_tool")).thenReturn("query_logs", "");
        when(itemsRs.getBoolean("nudge_triggered")).thenReturn(false, false);
        when(itemsRs.getBoolean("error_fail_open")).thenReturn(false, false);
        when(itemsRs.getInt("latency_ms")).thenReturn(450, 320);
        when(itemsRs.getString("probs_json")).thenReturn("{\"missing_tool_call\":0.91}", "{}");
        when(itemsRs.getString("reason")).thenReturn("promised_without_execution", "below_threshold");
        when(itemsRs.getString("human_label")).thenReturn(null, null);
        when(itemsRs.getTimestamp("created_at")).thenReturn(Timestamp.from(Instant.now()));

        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            executedSqls.add(sql);
            if (sql.contains("GROUP BY")) {
                return byModelPs;
            }
            if (sql.contains("COUNT(*) AS total")) {
                return summaryPs;
            }
            return itemsPs;
        });

        mockMvc.perform(get("/debug/api/monitor/guard")
                .param("limit", "1")
                .param("beforeId", "200")
                .param("from", "2026-01-01")
                .param("to", "2026-12-01"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.connected").value(true))
            .andExpect(jsonPath("$.window_clamped").value(true))
            .andExpect(jsonPath("$.summary.total").value(10))
            .andExpect(jsonPath("$.summary.missing_count").value(3))
            .andExpect(jsonPath("$.summary.latency_buckets.lt_500").value(4))
            .andExpect(jsonPath("$.by_model[0].model").value("Kev-4b"))
            .andExpect(jsonPath("$.items.length()").value(1))
            .andExpect(jsonPath("$.items[0].id").value(102))
            .andExpect(jsonPath("$.has_more").value(true))
            .andExpect(jsonPath("$.next_before_id").value(102));

        String itemsSql = executedSqls.stream().filter(s -> s.contains("ORDER BY g.id DESC")).findFirst().orElse("");
        assertTrue(itemsSql.contains("g.id < ?"));
        assertFalse(itemsSql.contains("request_json"));
    }

    @Test
    void monitorGuardDefaultsToLastOneDayWhenFromOmitted() throws Exception {
        Connection conn = mock(Connection.class);
        PreparedStatement itemsPs = mock(PreparedStatement.class);
        ResultSet itemsRs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(itemsPs);
        when(itemsPs.executeQuery()).thenReturn(itemsRs);
        when(itemsRs.next()).thenReturn(false);

        var result = mockMvc.perform(get("/debug/monitor/guard")
                .param("includeSummary", "false")
                .param("to", "2026-12-16 12:00:00"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.connected").value(true))
            .andExpect(jsonPath("$.window_clamped").value(false))
            .andReturn();

        var body = new com.fasterxml.jackson.databind.ObjectMapper()
            .readTree(result.getResponse().getContentAsString());
        var from = java.time.OffsetDateTime.parse(body.path("from").asText()).toInstant();
        var to = java.time.OffsetDateTime.parse(body.path("to").asText()).toInstant();
        org.junit.jupiter.api.Assertions.assertEquals(
            java.time.Duration.ofDays(1), java.time.Duration.between(from, to));
    }
}
