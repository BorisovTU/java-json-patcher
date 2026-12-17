package ru.borisov.console.engine;

import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TextReplacement;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

public class PropertiesFileProcessor {

    private final AstHelper ast;

    public PropertiesFileProcessor(AstHelper ast) {
        this.ast = ast;
    }

    public String apply(Path targetFile, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();

        return switch (op.action) {
            case CREATE -> {
                boolean overwrite = Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")));
                if (workspace.exists(targetFile) && !overwrite) {
                    throw new IllegalStateException("Properties file already exists (overwrite=false): " + targetFile);
                }
                String content;
                if (payload.containsKey("content")) {
                    content = ast.asString(payload.get("content"));
                } else if (payload.containsKey("properties")) {
                    StringBuilder sb = new StringBuilder();
                    asStringMap(payload.get("properties")).forEach((k, v) -> sb.append(k).append("=").append(v).append("\n"));
                    content = sb.toString();
                } else {
                    throw new IllegalArgumentException("PROPERTIES_FILE CREATE requires payload.content or payload.properties");
                }
                workspace.writeString(targetFile, content);
                yield "CREATED properties file: " + op.filePath;
            }
            case MODIFY -> {
                if (!workspace.exists(targetFile)) {
                    throw new IllegalStateException("Properties file not found: " + targetFile);
                }
                String current = workspace.readString(targetFile);
                if (payload.containsKey("content")) {
                    workspace.writeString(targetFile, ast.asString(payload.get("content")));
                    yield "MODIFIED properties file: " + op.filePath;
                }
                if (payload.containsKey("replacements")) {
                    List<TextReplacement> reps = ast.convertList(payload.get("replacements"), TextReplacement.class);
                    current = ast.applyReplacements(current, reps);
                }
                if (payload.containsKey("set") || payload.containsKey("remove")) {
                    Map<String, String> updates = asStringMap(payload.get("set"));
                    Set<String> removals = new HashSet<>(ast.asStringList(payload.get("remove")));
                    current = updatePropertiesPreservingComments(current, updates, removals);
                }
                workspace.writeString(targetFile, current);
                yield "MODIFIED properties file: " + op.filePath;
            }
            case DELETE -> {
                if (!workspace.exists(targetFile)) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                        yield "SKIPPED missing properties file: " + op.filePath;
                    }
                    throw new IllegalStateException("Properties file not found for deletion: " + targetFile);
                }
                workspace.delete(targetFile);
                yield "DELETED properties file: " + op.filePath;
            }
        };
    }

    String updatePropertiesPreservingComments(
            String raw, Map<String, String> updates, Set<String> removals) {
        String normalized = raw.replace("\r\n", "\n");
        String[] lines = normalized.split("\n", -1);
        int limit = lines.length;
        if (limit > 0 && lines[limit - 1].isEmpty()) {
            limit--; // финальный перевод строки восстановим в конце
        }

        List<String> out = new ArrayList<>();
        Set<String> applied = new HashSet<>();

        int i = 0;
        while (i < limit) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) {
                out.add(line);
                i++;
                continue;
            }

            ParsedProperty parsed = parsePropertyStart(line);
            List<String> physicalLines = new ArrayList<>();
            physicalLines.add(line);
            while (hasLineContinuation(lines[i]) && i + 1 < limit) {
                i++;
                physicalLines.add(lines[i]);
            }
            i++;

            boolean shouldRemove = removals.contains(parsed.logicalKey()) || removals.contains(parsed.rawKey());
            if (shouldRemove) {
                continue;
            }

            String matchedUpdateKey = updates.containsKey(parsed.logicalKey())
                    ? parsed.logicalKey()
                    : (updates.containsKey(parsed.rawKey()) ? parsed.rawKey() : null);

            if (matchedUpdateKey != null) {
                String newVal = updates.get(matchedUpdateKey);
                String sep = parsed.separator().isEmpty() ? "=" : parsed.separator();
                out.add(parsed.indent() + parsed.rawKey() + sep + newVal);
                applied.add(matchedUpdateKey);
            } else {
                out.addAll(physicalLines);
            }
        }

        updates.forEach((k, v) -> {
            if (!applied.contains(k) && !removals.contains(k)) {
                out.add(escapePropertyKey(k) + "=" + v);
            }
        });

        return out.isEmpty() ? "" : String.join("\n", out) + "\n";
    }

    private record ParsedProperty(String indent, String rawKey, String logicalKey, String separator) {}

    private ParsedProperty parsePropertyStart(String line) {
        int len = line.length();
        int idx = 0;
        while (idx < len && (line.charAt(idx) == ' ' || line.charAt(idx) == '\t')) {
            idx++;
        }
        String indent = line.substring(0, idx);

        StringBuilder rawKey = new StringBuilder();
        StringBuilder logicalKey = new StringBuilder();
        while (idx < len) {
            char c = line.charAt(idx);
            if (c == '\\' && idx + 1 < len) {
                char next = line.charAt(idx + 1);
                rawKey.append(c).append(next);
                logicalKey.append(next);
                idx += 2;
                continue;
            }
            if (c == '=' || c == ':' || c == ' ' || c == '\t') {
                break;
            }
            rawKey.append(c);
            logicalKey.append(c);
            idx++;
        }

        int sepStart = idx;
        while (idx < len && (line.charAt(idx) == ' ' || line.charAt(idx) == '\t')) {
            idx++;
        }
        if (idx < len && (line.charAt(idx) == '=' || line.charAt(idx) == ':')) {
            idx++;
            while (idx < len && (line.charAt(idx) == ' ' || line.charAt(idx) == '\t')) {
                idx++;
            }
        }
        String sep = line.substring(sepStart, idx);
        return new ParsedProperty(indent, rawKey.toString(), logicalKey.toString(), sep);
    }

    private boolean hasLineContinuation(String line) {
        int backslashes = 0;
        for (int i = line.length() - 1; i >= 0 && line.charAt(i) == '\\'; i--) {
            backslashes++;
        }
        return (backslashes % 2) == 1;
    }

    private String escapePropertyKey(String key) {
        StringBuilder sb = new StringBuilder(key.length());
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c == '=' || c == ':' || c == ' ') {
                sb.append('\\').append(c);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private Map<String, String> asStringMap(Object obj) {
        if (obj == null) return Map.of();
        if (!(obj instanceof Map<?, ?> m)) {
            throw new IllegalArgumentException("Expected map of properties");
        }
        Map<String, String> res = new LinkedHashMap<>();
        m.forEach((k, v) -> res.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        return res;
    }
}
