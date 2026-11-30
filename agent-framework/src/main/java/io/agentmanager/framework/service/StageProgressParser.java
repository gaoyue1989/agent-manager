package io.agentmanager.framework.service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

public final class StageProgressParser {

    public static final String STAGE_OPEN = "<stage>";
    public static final String STAGE_CLOSE = "</stage>";
    public static final String SUMMARY_OPEN = "<summary>";
    public static final String SUMMARY_CLOSE = "</summary>";
    public static final int MAX_TAG_CONTENT_LEN = 160;

    private static final int MAX_STAGE_LEN = 60;

    private StageProgressParser() {
    }

    public record ParsedContent(String cleanText, List<String> stages, String turnSummary) {
    }

    public static ParsedContent parse(String text) {
        if (text == null || text.isEmpty()) {
            return new ParsedContent("", List.of(), null);
        }
        if (!text.contains("<")) {
            return new ParsedContent(text, List.of(), null);
        }
        int len = text.length();
        String lower = text.toLowerCase(Locale.ROOT);
        List<String> stages = new ArrayList<>();
        String summary = null;
        StringBuilder clean = new StringBuilder(len);
        boolean inFence = false;
        char fenceChar = 0;
        int fenceLen = 0;
        int detailsDepth = 0;
        boolean atLineStart = true;
        int i = 0;
        while (i < len) {
            if (atLineStart) {
                int ws = i;
                while (ws < len && (text.charAt(ws) == ' ' || text.charAt(ws) == '	')) {
                    ws++;
                }
                if (ws < len && (text.charAt(ws) == '`' || text.charAt(ws) == '~')) {
                    char ch = text.charAt(ws);
                    int run = 0;
                    while (ws + run < len && text.charAt(ws + run) == ch) {
                        run++;
                    }
                    if (run >= 3) {
                        if (!inFence) {
                            inFence = true;
                            fenceChar = ch;
                            fenceLen = run;
                        } else if (ch == fenceChar && run >= fenceLen) {
                            inFence = false;
                            fenceChar = 0;
                            fenceLen = 0;
                        }
                        int lineEnd = text.indexOf('\n', ws + run);
                        int copyEnd = lineEnd >= 0 ? lineEnd + 1 : len;
                        clean.append(text, i, copyEnd);
                        i = copyEnd;
                        atLineStart = true;
                        continue;
                    }
                }
            }
            char c = text.charAt(i);
            if (inFence) {
                clean.append(c);
                atLineStart = (c == '\n');
                i++;
                continue;
            }
            if (c == '<') {
                if (matchesDetailsOpen(lower, i)) {
                    int gt = text.indexOf('>', i);
                    if (gt > i) {
                        detailsDepth++;
                        clean.append(text, i, gt + 1);
                        i = gt + 1;
                        atLineStart = false;
                        continue;
                    }
                } else if (lower.startsWith("</details>", i)) {
                    if (detailsDepth > 0) {
                        detailsDepth--;
                    }
                    clean.append(text, i, i + 10);
                    i += 10;
                    atLineStart = false;
                    continue;
                }
                String tagName = null;
                int openLen = 0;
                if (lower.startsWith(STAGE_OPEN, i)) {
                    tagName = "stage";
                    openLen = STAGE_OPEN.length();
                } else if (detailsDepth == 0 && lower.startsWith(SUMMARY_OPEN, i)) {
                    tagName = "summary";
                    openLen = SUMMARY_OPEN.length();
                }
                if (tagName != null) {
                    String closeTag = "stage".equals(tagName) ? STAGE_CLOSE : SUMMARY_CLOSE;
                    int contentStart = i + openLen;
                    int searchLimit = Math.min(len, contentStart + MAX_TAG_CONTENT_LEN + closeTag.length());
                    int closeIdx = lower.indexOf(closeTag, contentStart, searchLimit);
                    if (closeIdx >= 0 && closeIdx - contentStart <= MAX_TAG_CONTENT_LEN && closeIdx + closeTag.length() <= searchLimit) {
                        String inner = text.substring(contentStart, closeIdx);
                        String value = normalizeLine(inner);
                        if (!value.isEmpty()) {
                            if ("stage".equals(tagName)) {
                                if (stages.isEmpty() || !stages.get(stages.size() - 1).equals(value)) {
                                    stages.add(value);
                                }
                            } else {
                                summary = value;
                            }
                        }
                        i = closeIdx + closeTag.length();
                        while (i < len && (text.charAt(i) == '\r' || text.charAt(i) == '\n')) {
                            i++;
                        }
                        atLineStart = true;
                        continue;
                    }
                }
            }
            clean.append(c);
            atLineStart = (c == '\n');
            i++;
        }
        if (stages.isEmpty() && summary == null) {
            return new ParsedContent(text, List.of(), null);
        }
        String stripped = clean.toString().replaceFirst("^[\r\n]+", "");
        return new ParsedContent(stripped, List.copyOf(stages), summary);
    }

    private static boolean matchesDetailsOpen(String lower, int idx) {
        if (!lower.startsWith("<details", idx)) {
            return false;
        }
        int next = idx + 8;
        if (next >= lower.length()) {
            return false;
        }
        char ch = lower.charAt(next);
        return ch == '>' || Character.isWhitespace(ch);
    }

    public static String normalizeLine(String raw) {
        if (raw == null) {
            return "";
        }
        String collapsed = raw.replaceAll("\\s+", " ").trim();
        if (collapsed.length() > MAX_STAGE_LEN) {
            return collapsed.substring(0, MAX_STAGE_LEN) + "…";
        }
        return collapsed;
    }

    public static String fallbackStageForTools(List<String> toolNames) {
        if (toolNames == null || toolNames.isEmpty()) {
            return "";
        }
        boolean hasRead = false;
        boolean hasWrite = false;
        boolean hasExec = false;
        boolean hasWeb = false;
        boolean hasMemory = false;
        boolean hasSubagent = false;
        LinkedHashSet<String> mcpServers = new LinkedHashSet<>();
        for (String raw : toolNames) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            if (raw.startsWith("mcp__")) {
                int second = raw.indexOf("__", 5);
                if (second > 5) {
                    mcpServers.add(raw.substring(5, second));
                    continue;
                }
            }
            String name = raw.contains("__") ? raw.substring(raw.lastIndexOf("__") + 2) : raw;
            switch (name) {
                case "read_file", "list_files", "glob_files", "grep_files" -> hasRead = true;
                case "write_file", "edit_file" -> hasWrite = true;
                case "execute" -> hasExec = true;
                case "web_search", "web_fetch" -> hasWeb = true;
                case "memory_search", "memory_get", "memory_save", "session_search" -> hasMemory = true;
                case "agent_spawn", "agent_send", "wait_async_results" -> hasSubagent = true;
                default -> { }
            }
        }
        if (!mcpServers.isEmpty()) {
            String servers = String.join("、", mcpServers);
            return normalizeLine("正在调用 " + servers + " 处理请求");
        }
        if (hasSubagent) {
            return "正在协同子智能体处理任务";
        }
        if (hasWrite && hasExec) {
            return "正在修改文件并运行验证命令";
        }
        if (hasWrite) {
            return "正在更新工作区文件内容";
        }
        if (hasExec) {
            return "正在执行命令并检查结果";
        }
        if (hasRead && hasWeb) {
            return "正在检索资料并核对本地文件";
        }
        if (hasRead) {
            return "正在查阅并分析相关文件";
        }
        if (hasWeb) {
            return "正在检索外部信息";
        }
        if (hasMemory) {
            return "正在检索历史上下文与记忆";
        }
        return "正在执行相关工具操作";
    }

    public static String fallbackTurnSummary(List<String> stages) {
        if (stages == null || stages.isEmpty()) {
            return "";
        }
        String last = toCompletedPhrase(stages.get(stages.size() - 1));
        if (stages.size() == 1) {
            return normalizeLine(last);
        }
        return normalizeLine("已完成 " + stages.size() + " 个阶段：" + last);
    }

    private static String toCompletedPhrase(String phrase) {
        String s = normalizeLine(phrase);
        if (s.startsWith("正在为你")) {
            return "已为你" + s.substring(4);
        }
        if (s.startsWith("正在")) {
            return "已" + s.substring(2);
        }
        if (s.startsWith("已")) {
            return s;
        }
        return "已完成" + s;
    }
}
