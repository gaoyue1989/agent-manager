package io.agentmanager.framework.controller;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentmanager.framework.service.SessionArchiveAckStore;
import io.agentmanager.framework.service.SessionMessageStore;
import io.agentmanager.framework.service.SessionUserStore;

@RestController
@RequestMapping("/internal/sessions")
public class SessionArchiveInternalController {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final SessionMessageStore sessionMessageStore;
    private final SessionArchiveAckStore archiveAckStore;
    private final SessionUserStore sessionUserStore;
    private final String internalToken;

    public SessionArchiveInternalController(
            SessionMessageStore sessionMessageStore,
            SessionArchiveAckStore archiveAckStore,
            SessionUserStore sessionUserStore,
            @Value("${agent.buddy.internal-token:${BUDDY_INTERNAL_TOKEN:}}") String internalToken) {
        this.sessionMessageStore = sessionMessageStore;
        this.archiveAckStore = archiveAckStore;
        this.sessionUserStore = sessionUserStore;
        this.internalToken = internalToken == null ? "" : internalToken;
    }

    @GetMapping("/{sessionKey}/messages")
    public List<Map<String, Object>> messages(
            @PathVariable String sessionKey,
            @RequestParam(value = "afterId", defaultValue = "0") long afterId,
            @RequestParam(value = "limit", defaultValue = "200") int limit,
            @RequestHeader(value = "X-Buddy-Internal-Token", required = false) String token) {
        requireToken(token);
        int safeLimit = Math.max(1, Math.min(limit, 500));
        var rows = sessionMessageStore.exportAfter(sessionKey, Math.max(0L, afterId), safeLimit);
        var result = new ArrayList<Map<String, Object>>(rows.size());
        for (var row : rows) {
            var item = new LinkedHashMap<String, Object>();
            item.put("id", row.id());
            item.put("msg_id", row.msgId());
            item.put("kind", row.kind());
            item.put("role", row.role());
            item.put("reply_id", row.replyId());
            item.put("trace_id", row.traceId());
            item.put("msg_data", parseJsonOrText(row.msgJson()));
            item.put("created_at", row.createdAt() == null ? null : row.createdAt().toLocalDateTime().toString());
            result.add(item);
        }
        return result;
    }

    public record ArchiveAckRequest(Long ackedId) {
    }

    @PostMapping("/{sessionKey}/archive-ack")
    public Map<String, Object> archiveAck(
            @PathVariable String sessionKey,
            @RequestBody(required = false) ArchiveAckRequest request,
            @RequestHeader(value = "X-Buddy-Internal-Token", required = false) String token) {
        requireToken(token);
        if (request == null || request.ackedId() == null || request.ackedId() < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "ackedId is required");
        }
        long ackId = archiveAckStore.upsert(sessionKey, request.ackedId());
        var body = new LinkedHashMap<String, Object>();
        body.put("sessionId", sessionKey);
        body.put("ackedId", ackId);
        return body;
    }

    @GetMapping("/{sessionKey}/exists")
    public Map<String, Object> exists(
            @PathVariable String sessionKey,
            @RequestHeader(value = "X-Buddy-Internal-Token", required = false) String token) {
        requireToken(token);
        String userId = sessionUserStore.findUserIdBySession(sessionKey);
        boolean sessionUserExists = userId != null && !SessionUserStore.PLACEHOLDER_USER.equals(userId);
        boolean exists = sessionUserExists || sessionMessageStore.existsForSession(sessionKey);
        var body = new LinkedHashMap<String, Object>();
        body.put("sessionId", sessionKey);
        body.put("exists", exists);
        return body;
    }

    private void requireToken(String token) {
        if (internalToken.isBlank() || token == null
                || !MessageDigest.isEqual(internalToken.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "unauthorized");
        }
    }

    private static Object parseJsonOrText(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(json);
            return node;
        } catch (Exception exception) {
            return json;
        }
    }
}
