package io.agentmanager.framework.guard;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

public final class StreamingRepetitionDetector {

    private static final int MAX_RECENT_SENTENCES = 20;
    private static final int MIN_SENTENCE_LEN = 12;

    private final int windowChars;
    private final int checkIntervalChars;
    private final int minWindowChars;
    private final int minSubstringLen;
    private final int maxSubstringLen;
    private final int substringRepeatThreshold;
    private final int sentenceRepeatThreshold;

    private final StringBuilder window;
    private final StringBuilder currentSentence;
    private final Deque<String> recentSentences;
    private final Map<String, Integer> sentenceCounts;
    private int charsSinceLastCheck;
    private int totalChars;
    private boolean inCodeFence;

    public StreamingRepetitionDetector(
        int windowChars,
        int checkIntervalChars,
        int minWindowChars,
        int minSubstringLen,
        int maxSubstringLen,
        int substringRepeatThreshold,
        int sentenceRepeatThreshold
    ) {
        this.windowChars = Math.max(256, windowChars);
        this.checkIntervalChars = Math.max(1, checkIntervalChars);
        this.minWindowChars = Math.max(48, minWindowChars);
        this.minSubstringLen = Math.max(8, minSubstringLen);
        this.maxSubstringLen = Math.max(this.minSubstringLen, maxSubstringLen);
        this.substringRepeatThreshold = Math.max(2, substringRepeatThreshold);
        this.sentenceRepeatThreshold = Math.max(3, sentenceRepeatThreshold);
        this.window = new StringBuilder(this.windowChars * 2);
        this.currentSentence = new StringBuilder(128);
        this.recentSentences = new ArrayDeque<>(MAX_RECENT_SENTENCES + 1);
        this.sentenceCounts = new HashMap<>(32);
    }

    public record Detection(String kind, String snippet, int totalChars) {}

    public Detection feed(String delta) {
        if (delta == null || delta.isEmpty()) {
            return null;
        }
        window.append(delta);
        totalChars += delta.length();
        charsSinceLastCheck += delta.length();

        if (window.length() >= windowChars * 2) {
            window.delete(0, window.length() - windowChars);
        }

        Detection sentenceHit = feedSentences(delta);
        if (sentenceHit != null) {
            return sentenceHit;
        }

        if (window.length() >= minWindowChars && charsSinceLastCheck >= checkIntervalChars) {
            charsSinceLastCheck = 0;
            Detection subHit = detectTrailingSubstringRepeat();
            if (subHit != null) {
                return subHit;
            }
        }
        return null;
    }

    public int totalChars() {
        return totalChars;
    }

    private Detection detectTrailingSubstringRepeat() {
        int end = window.length();
        int maxPossibleL = Math.min(maxSubstringLen, end / substringRepeatThreshold);
        if (maxPossibleL < minSubstringLen) {
            return null;
        }
        char lastChar = window.charAt(end - 1);
        for (int len = minSubstringLen; len <= maxPossibleL; len++) {
            if (window.charAt(end - 1 - len) != lastChar) {
                continue;
            }
            if (matchesRepeatedTrailing(end, len)) {
                int start = end - len;
                if (!isLowEntropyDecoration(window, start, len)) {
                    String snippet = window.substring(start, Math.min(end, start + 80));
                    return new Detection("trailing_substring", snippet, totalChars);
                }
            }
        }
        return null;
    }

    private boolean matchesRepeatedTrailing(int end, int len) {
        int baseStart = end - len;
        for (int rep = 1; rep < substringRepeatThreshold; rep++) {
            int compareStart = end - (rep + 1) * len;
            for (int i = 0; i < len; i++) {
                if (window.charAt(compareStart + i) != window.charAt(baseStart + i)) {
                    return false;
                }
            }
        }
        return true;
    }

    private Detection feedSentences(String delta) {
        int len = delta.length();
        for (int i = 0; i < len; i++) {
            char c = delta.charAt(i);
            if (isSentenceDelimiter(c)) {
                String rawLine = currentSentence.toString().trim();
                if (rawLine.startsWith("```")) {
                    inCodeFence = !inCodeFence;
                } else if (!inCodeFence && currentSentence.length() >= MIN_SENTENCE_LEN && !isStructuredDataLine(rawLine)) {
                    String normalized = normalizeSentence(currentSentence);
                    if (normalized.length() >= MIN_SENTENCE_LEN
                        && !isLowEntropyDecoration(normalized, 0, normalized.length())) {
                        int count = recordSentence(normalized);
                        if (count >= sentenceRepeatThreshold) {
                            String snippet = normalized.length() > 80
                                ? normalized.substring(0, 80) : normalized;
                            return new Detection("sentence_repeat", snippet, totalChars);
                        }
                    }
                }
                currentSentence.setLength(0);
            } else if (currentSentence.length() < 256) {
                currentSentence.append(c);
            }
        }
        return null;
    }

    private static boolean isStructuredDataLine(String trimmed) {
        if (trimmed.isEmpty()) {
            return true;
        }
        char first = trimmed.charAt(0);
        if (first == '"' || first == '{' || first == '}' || first == '[' || first == ']' || first == '|') {
            return true;
        }
        if (trimmed.startsWith("- ") && trimmed.contains(": ")) {
            return true;
        }
        int colon = trimmed.indexOf(": ");
        if (colon > 0 && colon < 40) {
            boolean keyOk = true;
            for (int i = 0; i < colon; i++) {
                char k = trimmed.charAt(i);
                if (!Character.isLetterOrDigit(k) && k != '_' && k != '-' && k != '.') {
                    keyOk = false;
                    break;
                }
            }
            if (keyOk) {
                return true;
            }
        }
        return false;
    }

    private int recordSentence(String normalized) {
        if (recentSentences.size() >= MAX_RECENT_SENTENCES) {
            String evicted = recentSentences.pollFirst();
            if (evicted != null) {
                sentenceCounts.computeIfPresent(evicted, (k, v) -> v <= 1 ? null : v - 1);
            }
        }
        recentSentences.addLast(normalized);
        return sentenceCounts.merge(normalized, 1, Integer::sum);
    }

    private static boolean isSentenceDelimiter(char c) {
        return c == '\n' || c == '。' || c == '!' || c == '?' || c == '！' || c == '？' || c == ';' || c == '；';
    }

    private static String normalizeSentence(CharSequence raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        boolean prevSpace = false;
        boolean prevDigit = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isWhitespace(c)) {
                if (!prevSpace && sb.length() > 0) {
                    sb.append(' ');
                    prevSpace = true;
                }
                prevDigit = false;
            } else if (c >= '0' && c <= '9') {
                if (!prevDigit) {
                    sb.append('#');
                    prevDigit = true;
                }
                prevSpace = false;
            } else {
                sb.append(Character.toLowerCase(c));
                prevSpace = false;
                prevDigit = false;
            }
        }
        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) == ' ') {
            end--;
        }
        return sb.substring(0, end);
    }

    private static boolean isLowEntropyDecoration(CharSequence seq, int start, int len) {
        int meaningful = 0;
        for (int i = 0; i < len; i++) {
            char c = seq.charAt(start + i);
            if (!Character.isWhitespace(c)
                && c != '-' && c != '=' && c != '|' && c != '*' && c != '`'
                && c != '#' && c != '_' && c != '.' && c != ',' && c != ':') {
                meaningful++;
            }
        }
        return meaningful * 10 < len * 4;
    }
}
