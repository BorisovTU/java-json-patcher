package ru.borisov.console.engine;

import java.util.ArrayList;
import java.util.List;

/**
 * Structured result of applying a single patch operation, separating summary text from warnings.
 */
public record OperationResult(String summary, List<String> warnings) {

    public OperationResult {
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    public static OperationResult of(String summary) {
        return new OperationResult(summary, List.of());
    }

    public static OperationResult of(String summary, List<String> warnings) {
        return new OperationResult(summary, warnings);
    }

    public static OperationResult ofWarning(String summary, String warning) {
        if (warning == null || warning.isBlank()) {
            return of(summary);
        }
        return new OperationResult(summary, List.of(cleanWarning(warning)));
    }

    public static OperationResult fromLegacyMessage(String rawMessage) {
        if (rawMessage == null) {
            return of("");
        }
        List<String> warnings = new ArrayList<>();
        String remaining = rawMessage;
        int idx;
        while ((idx = remaining.indexOf(" [warning:")) >= 0) {
            int end = remaining.indexOf(']', idx);
            if (end < 0) {
                warnings.add(cleanWarning(remaining.substring(idx).trim()));
                remaining = remaining.substring(0, idx).trim();
                break;
            }
            warnings.add(cleanWarning(remaining.substring(idx + 2, end)));
            remaining = (remaining.substring(0, idx) + remaining.substring(end + 1)).trim();
        }
        return new OperationResult(remaining, warnings);
    }

    public String toLegacyString() {
        if (warnings.isEmpty()) {
            return summary;
        }
        StringBuilder sb = new StringBuilder(summary);
        for (String w : warnings) {
            sb.append(" [").append(w).append("]");
        }
        return sb.toString();
    }

    private static String cleanWarning(String raw) {
        String trimmed = raw.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length() >= 2) {
            return trimmed.substring(1, trimmed.length() - 1).trim();
        }
        return trimmed;
    }
}
