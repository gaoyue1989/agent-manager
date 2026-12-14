package io.agentmanager.framework.controller;

import java.util.LinkedHashMap;
import java.util.Map;

public class ProtocolMismatchException extends RuntimeException {

    private final String sessionId;
    private final String sessionProtocol;

    public ProtocolMismatchException(String sessionId, String sessionProtocol) {
        super("protocol_mismatch: session '" + sessionId + "' is bound to protocol '" + sessionProtocol + "'");
        this.sessionId = sessionId;
        this.sessionProtocol = sessionProtocol;
    }

    public String sessionId() {
        return sessionId;
    }

    public String sessionProtocol() {
        return sessionProtocol;
    }

    public Map<String, Object> payload409() {
        var body = new LinkedHashMap<String, Object>();
        body.put("error", "protocol_mismatch");
        body.put("message", getMessage());
        body.put("sessionProtocol", sessionProtocol);
        return body;
    }
}
