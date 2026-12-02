package io.agentmanager.framework.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class LLMLogger {
    public static final int DEFAULT_MAX_CALLS_PER_THREAD = 50;
    public static final int DEFAULT_MAX_THREADS = 256;

    private final int maxCallsPerThread;
    private final Map<String, List<CallRecord>> storage;

    public LLMLogger() {
        this(DEFAULT_MAX_CALLS_PER_THREAD, DEFAULT_MAX_THREADS);
    }

    public LLMLogger(int maxCallsPerThread) {
        this(maxCallsPerThread, DEFAULT_MAX_THREADS);
    }

    public LLMLogger(int maxCallsPerThread, int maxThreads) {
        this.maxCallsPerThread = Math.max(1, maxCallsPerThread);
        this.storage = BoundedLruMap.of(Math.max(1, maxThreads));
    }

    public String logCall(String threadId, Map<String, Object> requestInfo, Map<String, Object> responseInfo) {
        if (threadId == null || threadId.isBlank()) {
            return "";
        }
        synchronized (storage) {
            var calls = storage.computeIfAbsent(threadId, k -> new ArrayList<>());
            var callId = "call-" + System.currentTimeMillis() + "-" + calls.size();
            var record = new CallRecord(callId, System.currentTimeMillis(), requestInfo, responseInfo);
            calls.add(record);
            if (calls.size() > maxCallsPerThread) {
                calls.remove(0);
            }
            return callId;
        }
    }

    public List<CallRecord> getCalls(String threadId) {
        if (threadId == null || threadId.isBlank()) {
            return List.of();
        }
        synchronized (storage) {
            var calls = storage.get(threadId);
            return calls == null ? List.of() : List.copyOf(calls);
        }
    }

    public void clearThread(String threadId) {
        if (threadId == null || threadId.isBlank()) {
            return;
        }
        synchronized (storage) {
            storage.remove(threadId);
        }
    }

    int threadCount() {
        synchronized (storage) {
            return storage.size();
        }
    }

    public record CallRecord(
        String callId, long timestamp,
        Map<String, Object> request,
        Map<String, Object> response
    ) {}
}
