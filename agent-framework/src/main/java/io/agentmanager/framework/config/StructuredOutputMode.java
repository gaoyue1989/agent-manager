package io.agentmanager.framework.config;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import io.agentscope.extensions.model.openai.OpenAIChatModel;

public enum StructuredOutputMode {
    ALWAYS("always", true, true),
    WITHOUT_TOOLS("without_tools", true, false),
    OFF("off", false, false);

    private static final List<String> ALLOWED_WIRE_VALUES =
        Arrays.stream(values()).map(StructuredOutputMode::wireValue).toList();

    private final String wireValue;
    private final boolean nativeStructuredOutput;
    private final boolean nativeStructuredOutputWithTools;

    StructuredOutputMode(String wireValue, boolean nativeStructuredOutput,
                         boolean nativeStructuredOutputWithTools) {
        this.wireValue = wireValue;
        this.nativeStructuredOutput = nativeStructuredOutput;
        this.nativeStructuredOutputWithTools = nativeStructuredOutputWithTools;
    }

    public String wireValue() {
        return wireValue;
    }

    public boolean nativeStructuredOutput() {
        return nativeStructuredOutput;
    }

    public boolean nativeStructuredOutputWithTools() {
        return nativeStructuredOutputWithTools;
    }

    public void applyTo(OpenAIChatModel.Builder builder) {
        builder.nativeStructuredOutput(nativeStructuredOutput)
            .nativeStructuredOutputWithTools(nativeStructuredOutputWithTools);
    }

    public static List<String> allowedWireValues() {
        return ALLOWED_WIRE_VALUES;
    }

    public static Optional<StructuredOutputMode> parseStrict(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        var trimmed = raw.trim();
        for (var mode : values()) {
            if (mode.wireValue.equals(trimmed)) {
                return Optional.of(mode);
            }
        }
        return Optional.empty();
    }

    public static StructuredOutputMode resolve(String raw) {
        if (raw == null || raw.isBlank()) {
            return ALWAYS;
        }
        var normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (var mode : values()) {
            if (mode.wireValue.equals(normalized)) {
                return mode;
            }
        }
        return ALWAYS;
    }
}
