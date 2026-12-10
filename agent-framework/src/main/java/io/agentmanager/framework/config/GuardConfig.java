package io.agentmanager.framework.config;

import java.util.Locale;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "agent.guard")
public record GuardConfig(
    @DefaultValue LoopGuardConfig loop,
    @DefaultValue MissingToolGuardConfig missingTool
) {
    public static GuardConfig defaults() {
        return new GuardConfig(LoopGuardConfig.defaults(), MissingToolGuardConfig.defaults());
    }

    public LoopGuardConfig effectiveLoop() {
        return loop != null ? loop : LoopGuardConfig.defaults();
    }

    public MissingToolGuardConfig effectiveMissingTool() {
        return missingTool != null ? missingTool : MissingToolGuardConfig.defaults();
    }

    public enum GuardMode {
        OFF,
        SHADOW,
        ENFORCE;

        public static GuardMode parse(String raw, GuardMode fallback) {
            if (raw == null || raw.isBlank()) {
                return fallback;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "off", "disabled", "false" -> OFF;
                case "shadow" -> SHADOW;
                case "enforce" -> ENFORCE;
                default -> fallback;
            };
        }
    }

    public record LoopGuardConfig(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("enforce") String mode,
        @DefaultValue("2048") int windowChars,
        @DefaultValue("24") int checkIntervalChars,
        @DefaultValue("128") int minWindowChars,
        @DefaultValue("16") int minSubstringLen,
        @DefaultValue("128") int maxSubstringLen,
        @DefaultValue("3") int substringRepeatThreshold,
        @DefaultValue("5") int sentenceRepeatThreshold,
        @DefaultValue("1") int maxRepetitionRetries,
        @DefaultValue("3") int toolSameArgsConsecutiveLimit,
        @DefaultValue("4") int toolSameArgsTotalLimit,
        @DefaultValue("3") int toolConsecutiveErrorLimit,
        @DefaultValue("2") int maxToolLoopInterventions,
        @DefaultValue("browser_snapshot,*_status,get_*_status") String exemptTools
    ) {
        @ConstructorBinding
        public LoopGuardConfig {
        }

        public LoopGuardConfig(
            boolean enabled,
            String mode,
            int windowChars,
            int checkIntervalChars,
            int minWindowChars,
            int minSubstringLen,
            int maxSubstringLen,
            int substringRepeatThreshold,
            int sentenceRepeatThreshold,
            int maxRepetitionRetries,
            int toolSameArgsConsecutiveLimit,
            int toolSameArgsTotalLimit,
            int toolConsecutiveErrorLimit,
            int maxToolLoopInterventions
        ) {
            this(enabled, mode, windowChars, checkIntervalChars, minWindowChars, minSubstringLen,
                maxSubstringLen, substringRepeatThreshold, sentenceRepeatThreshold, maxRepetitionRetries,
                toolSameArgsConsecutiveLimit, toolSameArgsTotalLimit, toolConsecutiveErrorLimit,
                maxToolLoopInterventions, "browser_snapshot,*_status,get_*_status");
        }

        public static LoopGuardConfig defaults() {
            return new LoopGuardConfig(
                true, "enforce", 2048, 24, 128, 16, 128, 3, 5, 1, 3, 4, 3, 2,
                "browser_snapshot,*_status,get_*_status");
        }

        public GuardMode resolvedMode() {
            if (!enabled) {
                return GuardMode.OFF;
            }
            return GuardMode.parse(mode, GuardMode.ENFORCE);
        }
    }

    public record MissingToolGuardConfig(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("shadow") String mode,
        @DefaultValue("https://api.siliconflow.cn/v1/systemone") String endpoint,
        @DefaultValue("") String apiKey,
        @DefaultValue("Kev-4b") String modelId,
        @DefaultValue("5000") long timeoutMs,
        @DefaultValue("0.75") double minConfidence,
        @DefaultValue("0.65") double clarifySuppressThreshold,
        @DefaultValue("0.30") double choiceMinConfidence,
        @DefaultValue("2") int maxNudges,
        @DefaultValue("false") boolean judgeAllNoToolTurns,
        @DefaultValue("400") int shortReplyMaxChars,
        @DefaultValue("16") int maxConcurrentJudges,
        @DefaultValue("14") int logRetentionDays
    ) {
        public static MissingToolGuardConfig defaults() {
            return new MissingToolGuardConfig(
                false, "shadow", "https://api.siliconflow.cn/v1/systemone", "", "Kev-4b",
                5000L, 0.75, 0.65, 0.30, 2, false, 400, 16, 14);
        }

        public GuardMode resolvedMode() {
            if (!enabled) {
                return GuardMode.OFF;
            }
            return GuardMode.parse(mode, GuardMode.SHADOW);
        }
    }
}
