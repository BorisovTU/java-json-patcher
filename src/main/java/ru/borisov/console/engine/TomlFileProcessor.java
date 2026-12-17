package ru.borisov.console.engine;

import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TextReplacement;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class TomlFileProcessor {

    private static final Pattern ARRAY_TABLE_HEADER = Pattern.compile("^\\[\\[([^\\]]+)]]\\s*(#.*)?$");
    private static final Pattern SECTION_HEADER = Pattern.compile("^\\[([^\\[\\]][^\\]]*)]\\s*(#.*)?$");
    private static final Pattern KV_LINE = Pattern.compile("^((?:\"[^\"]+\"|'[^']+'|[A-Za-z0-9_.-]+))\\s*=\\s*(.+)$");
    private final AstHelper ast;

    public TomlFileProcessor(AstHelper ast) {
        this.ast = ast;
    }

    public String apply(Path targetFile, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();

        return switch (op.action) {
            case CREATE -> {
                boolean overwrite = Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")));
                if (workspace.exists(targetFile) && !overwrite) {
                    throw new IllegalStateException("TOML file already exists (overwrite=false): " + targetFile);
                }
                String rendered;
                if (payload.containsKey("content")) {
                    rendered = ast.asString(payload.get("content"));
                } else if (payload.containsKey("sections")) {
                    rendered = renderSections(asSectionsMap(payload.get("sections")));
                } else {
                    throw new IllegalArgumentException("TOML_FILE CREATE requires content or sections");
                }
                workspace.writeString(targetFile, rendered);
                yield "CREATED TOML file: " + op.filePath;
            }
            case MODIFY -> {
                if (!workspace.exists(targetFile)) {
                    throw new IllegalStateException("TOML file not found: " + targetFile);
                }
                String current = workspace.readString(targetFile);
                if (payload.containsKey("content")) {
                    workspace.writeString(targetFile, ast.asString(payload.get("content")));
                    yield "MODIFIED TOML file: " + op.filePath;
                }
                if (payload.containsKey("replacements")) {
                    current = ast.applyReplacements(current, ast.convertList(payload.get("replacements"), TextReplacement.class));
                }
                if (payload.containsKey("set") || payload.containsKey("remove")) {
                    current = updateToml(current, asSectionsMap(payload.get("set")), asRemovalMap(payload.get("remove")));
                }
                workspace.writeString(targetFile, current);
                yield "MODIFIED TOML file: " + op.filePath;
            }
            case DELETE -> {
                if (!workspace.exists(targetFile)) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                        yield "SKIPPED missing TOML file: " + op.filePath;
                    }
                    throw new IllegalStateException("TOML file not found for deletion: " + targetFile);
                }
                workspace.delete(targetFile);
                yield "DELETED TOML file: " + op.filePath;
            }
        };
    }

    private String renderSections(Map<String, Map<String, Object>> sections) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (var entry : sections.entrySet()) {
            if (!first) sb.append("\n");
            first = false;
            if (!entry.getKey().isEmpty()) {
                sb.append("[").append(entry.getKey()).append("]\n");
            }
            for (var kv : entry.getValue().entrySet()) {
                sb.append(formatTomlKey(kv.getKey())).append(" = ").append(formatTomlValue(kv.getValue())).append("\n");
            }
        }
        return sb.toString();
    }

    private String updateToml(
            String raw,
            Map<String, Map<String, Object>> updates,
            Map<String, Set<String>> removals) {
        List<String> lines = new ArrayList<>(Arrays.asList(raw.replace("\r\n", "\n").split("\n", -1)));
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) {
            lines.remove(lines.size() - 1);
        }

        Map<String, Set<String>> applied = new HashMap<>();
        List<String> out = new ArrayList<>();
        String currentSection = "";
        boolean insideArrayTable = false;

        int i = 0;
        while (i < lines.size()) {
            String line = lines.get(i);
            String trimmed = line.trim();

            Matcher arrTableM = ARRAY_TABLE_HEADER.matcher(trimmed);
            if (arrTableM.matches()) {
                if (!insideArrayTable) {
                    flushPendingForSection(out, currentSection, updates.get(currentSection), applied);
                }
                insideArrayTable = true;
                currentSection = "[[" + arrTableM.group(1).trim() + "]]";
                out.add(line);
                i++;
                continue;
            }

            Matcher secM = SECTION_HEADER.matcher(trimmed);
            if (secM.matches()) {
                if (!insideArrayTable) {
                    flushPendingForSection(out, currentSection, updates.get(currentSection), applied);
                }
                insideArrayTable = false;
                currentSection = secM.group(1).trim();
                out.add(line);
                i++;
                continue;
            }

            if (!insideArrayTable) {
                Matcher kvM = KV_LINE.matcher(trimmed);
                if (kvM.matches()) {
                    String rawKey = kvM.group(1);
                    String logicalKey = unquoteKey(rawKey);
                    String valPart = kvM.group(2);
                    int endLineIdx = findValueEndLine(lines, i, valPart);

                    Set<String> secRemovals = removals.getOrDefault(currentSection, Set.of());
                    if (secRemovals.contains(logicalKey) || secRemovals.contains(rawKey)) {
                        i = endLineIdx + 1;
                        continue;
                    }

                    Map<String, Object> secUpd = updates.get(currentSection);
                    String matchedUpdKey = null;
                    if (secUpd != null) {
                        if (secUpd.containsKey(logicalKey)) {
                            matchedUpdKey = logicalKey;
                        } else if (secUpd.containsKey(rawKey)) {
                            matchedUpdKey = rawKey;
                        }
                    }
                    if (matchedUpdKey != null) {
                        String inlineComment = endLineIdx == i ? extractInlineComment(valPart) : "";
                        String indent = leadingWhitespace(line);
                        out.add(indent + rawKey + " = " + formatTomlValue(secUpd.get(matchedUpdKey)) + inlineComment);
                        applied.computeIfAbsent(currentSection, k -> new HashSet<>()).add(matchedUpdKey);
                        i = endLineIdx + 1;
                        continue;
                    }

                    // Keep untouched multiline value intact
                    for (int k = i; k <= endLineIdx; k++) {
                        out.add(lines.get(k));
                    }
                    i = endLineIdx + 1;
                    continue;
                }
            }

            out.add(line);
            i++;
        }

        if (!insideArrayTable) {
            flushPendingForSection(out, currentSection, updates.get(currentSection), applied);
        }

        // Add brand-new sections that didn't exist in the file
        for (var entry : updates.entrySet()) {
            String sec = entry.getKey();
            Set<String> done = applied.getOrDefault(sec, Set.of());
            List<String> missing = new ArrayList<>();
            entry.getValue().forEach((k, v) -> {
                if (!done.contains(k)) {
                    missing.add(formatTomlKey(k) + " = " + formatTomlValue(v));
                }
            });
            if (!missing.isEmpty()) {
                if (!out.isEmpty() && !out.get(out.size() - 1).isEmpty()) out.add("");
                if (!sec.isEmpty()) out.add("[" + sec + "]");
                out.addAll(missing);
            }
        }
        return String.join("\n", out) + "\n";
    }

    private int findValueEndLine(List<String> lines, int startIdx, String valPart) {
        String trimmedVal = valPart.trim();
        // Multiline basic or literal string
        if (trimmedVal.startsWith("\"\"\"") || trimmedVal.startsWith("'''")) {
            String delim = trimmedVal.substring(0, 3);
            if (trimmedVal.indexOf(delim, 3) >= 0) {
                return startIdx;
            }
            for (int j = startIdx + 1; j < lines.size(); j++) {
                if (lines.get(j).contains(delim)) {
                    return j;
                }
            }
            return lines.size() - 1;
        }
        // Multiline array or inline table
        int bracketBalance = countBracketDelta(trimmedVal);
        if (bracketBalance > 0) {
            int j = startIdx;
            while (bracketBalance > 0 && j + 1 < lines.size()) {
                j++;
                bracketBalance += countBracketDelta(lines.get(j));
            }
            return j;
        }
        return startIdx;
    }

    private int countBracketDelta(String text) {
        int delta = 0;
        boolean inDouble = false;
        boolean inSingle = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!inDouble && !inSingle && c == '#') {
                break;
            }
            if (c == '\\' && inDouble) {
                i++;
                continue;
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (!inDouble && !inSingle) {
                if (c == '[') delta++;
                else if (c == ']') delta--;
            }
        }
        return delta;
    }

    private String extractInlineComment(String valPart) {
        boolean inDouble = false;
        boolean inSingle = false;
        for (int i = 0; i < valPart.length(); i++) {
            char c = valPart.charAt(i);
            if (c == '\\' && inDouble) {
                i++;
                continue;
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '#' && !inDouble && !inSingle) {
                int start = i;
                while (start > 0 && (valPart.charAt(start - 1) == ' ' || valPart.charAt(start - 1) == '\t')) {
                    start--;
                }
                return valPart.substring(start);
            }
        }
        return "";
    }

    private String leadingWhitespace(String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        return line.substring(0, i);
    }

    private String unquoteKey(String rawKey) {
        if ((rawKey.startsWith("\"") && rawKey.endsWith("\""))
                || (rawKey.startsWith("'") && rawKey.endsWith("'"))) {
            return rawKey.substring(1, rawKey.length() - 1);
        }
        return rawKey;
    }

    private String formatTomlKey(String key) {
        if (key.matches("^[A-Za-z0-9_.-]+$")) {
            return key;
        }
        return "\"" + key.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private void flushPendingForSection(
            List<String> out,
            String section,
            Map<String, Object> secUpd,
            Map<String, Set<String>> applied) {
        if (secUpd == null) return;
        Set<String> done = applied.computeIfAbsent(section, k -> new HashSet<>());
        int insertPos = out.size();
        while (insertPos > 0 && out.get(insertPos - 1).trim().isEmpty()) {
            insertPos--;
        }
        List<String> toAdd = new ArrayList<>();
        secUpd.forEach((k, v) -> {
            if (!done.contains(k)) {
                toAdd.add(formatTomlKey(k) + " = " + formatTomlValue(v));
                done.add(k);
            }
        });
        out.addAll(insertPos, toAdd);
    }

    @SuppressWarnings("unchecked")
    private String formatTomlValue(Object v) {
        if (v instanceof Boolean || v instanceof Number) return String.valueOf(v);
        if (v instanceof List<?> list) {
            return "[" + String.join(", ", list.stream().map(this::formatTomlValue).toList()) + "]";
        }
        if (v instanceof Map<?, ?> map) {
            List<String> parts = new ArrayList<>();
            ((Map<Object, Object>) map).forEach((k, val) -> parts.add(formatTomlKey(String.valueOf(k)) + " = " + formatTomlValue(val)));
            return "{ " + String.join(", ", parts) + " }";
        }
        String s = String.valueOf(v);
        if ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'"))) {
            return s;
        }
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> asSectionsMap(Object raw) {
        if (!(raw instanceof Map<?, ?> m)) return Map.of();
        Map<String, Map<String, Object>> res = new LinkedHashMap<>();
        m.forEach((k, v) -> {
            if (v instanceof Map<?, ?> inner) {
                res.put(String.valueOf(k), (Map<String, Object>) inner);
            }
        });
        return res;
    }

    private Map<String, Set<String>> asRemovalMap(Object raw) {
        if (!(raw instanceof Map<?, ?> m)) return Map.of();
        Map<String, Set<String>> res = new LinkedHashMap<>();
        m.forEach((k, v) -> res.put(String.valueOf(k), new HashSet<>(ast.asStringList(v))));
        return res;
    }
}
