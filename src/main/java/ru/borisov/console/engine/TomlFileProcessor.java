package ru.borisov.console.engine;

import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TextReplacement;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class TomlFileProcessor {

    private static final Pattern SECTION_HEADER = Pattern.compile("^\\[([^\\]]+)]\\s*(#.*)?$");
    private static final Pattern KV_LINE = Pattern.compile("^([A-Za-z0-9_.-]+)\\s*=\\s*(.+)$");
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
                sb.append(kv.getKey()).append(" = ").append(formatTomlValue(kv.getValue())).append("\n");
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

        for (String line : lines) {
            String trimmed = line.trim();
            Matcher secM = SECTION_HEADER.matcher(trimmed);
            if (secM.matches()) {
                flushPendingForSection(out, currentSection, updates.get(currentSection), applied);
                currentSection = secM.group(1).trim();
                out.add(line);
                continue;
            }
            Matcher kvM = KV_LINE.matcher(trimmed);
            if (kvM.matches()) {
                String key = kvM.group(1);
                if (removals.getOrDefault(currentSection, Set.of()).contains(key)) {
                    continue;
                }
                Map<String, Object> secUpd = updates.get(currentSection);
                if (secUpd != null && secUpd.containsKey(key)) {
                    out.add(key + " = " + formatTomlValue(secUpd.get(key)));
                    applied.computeIfAbsent(currentSection, k -> new HashSet<>()).add(key);
                    continue;
                }
            }
            out.add(line);
        }
        flushPendingForSection(out, currentSection, updates.get(currentSection), applied);

        // Новые секции, которых раньше не было в файле
        for (var entry : updates.entrySet()) {
            String sec = entry.getKey();
            Set<String> done = applied.getOrDefault(sec, Set.of());
            List<String> missing = new ArrayList<>();
            entry.getValue().forEach((k, v) -> {
                if (!done.contains(k)) missing.add(k + " = " + formatTomlValue(v));
            });
            if (!missing.isEmpty()) {
                if (!out.isEmpty() && !out.get(out.size() - 1).isEmpty()) out.add("");
                if (!sec.isEmpty()) out.add("[" + sec + "]");
                out.addAll(missing);
            }
        }
        return String.join("\n", out) + "\n";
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
                toAdd.add(k + " = " + formatTomlValue(v));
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
            ((Map<Object, Object>) map).forEach((k, val) -> parts.add(k + " = " + formatTomlValue(val)));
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
