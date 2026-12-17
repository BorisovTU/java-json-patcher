package ru.borisov.console.engine;

import ru.borisov.console.model.PatchModels.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

public class CsvFileProcessor {

    private final AstHelper ast;

    public CsvFileProcessor(AstHelper ast) {
        this.ast = ast;
    }

    public String apply(Path targetFile, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();
        char delimiter = resolveDelimiter(ast.asString(payload.get("delimiter")));

        return switch (op.action) {
            case CREATE -> {
                boolean overwrite = Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")));
                if (workspace.exists(targetFile) && !overwrite) {
                    throw new IllegalStateException("CSV file already exists (overwrite=false): " + targetFile);
                }
                String rendered;
                if (payload.containsKey("content")) {
                    rendered = ast.asString(payload.get("content"));
                } else {
                    List<String> headers = new ArrayList<>(ast.asStringList(payload.get("headers")));
                    List<List<String>> rows = parsePayloadRows(payload.get("rows"), headers);
                    if (headers.isEmpty() && rows.isEmpty()) {
                        throw new IllegalArgumentException("CSV_FILE CREATE requires content, headers, or rows");
                    }
                    rendered = serializeCsv(headers, rows, delimiter);
                }
                workspace.writeString(targetFile, rendered);
                yield "CREATED CSV file: " + op.filePath;
            }
            case MODIFY -> {
                if (!workspace.exists(targetFile)) {
                    throw new IllegalStateException("CSV file not found: " + targetFile);
                }
                String current = workspace.readString(targetFile);
                if (payload.containsKey("content")) {
                    workspace.writeString(targetFile, ast.asString(payload.get("content")));
                    yield "MODIFIED CSV file: " + op.filePath;
                }
                if (payload.containsKey("replacements")) {
                    List<TextReplacement> reps = ast.convertList(payload.get("replacements"), TextReplacement.class);
                    current = ast.applyReplacements(current, reps);
                }

                List<List<String>> table = parseCsv(current, delimiter);
                List<String> headers = table.isEmpty() ? new ArrayList<>() : new ArrayList<>(table.get(0));
                List<List<String>> rows = new ArrayList<>();
                for (int i = 1; i < table.size(); i++) {
                    rows.add(new ArrayList<>(table.get(i)));
                }

                // 1. Удаление колонок
                for (String rmCol : ast.asStringList(payload.get("removeColumns"))) {
                    int idx = headers.indexOf(rmCol);
                    if (idx >= 0) {
                        headers.remove(idx);
                        for (List<String> row : rows) {
                            if (idx < row.size()) row.remove(idx);
                        }
                    }
                }

                // 2. Переименование колонок
                asStringMap(payload.get("renameColumns")).forEach((oldName, newName) -> {
                    int idx = headers.indexOf(oldName);
                    if (idx >= 0) headers.set(idx, newName);
                });

                // 3. Добавление колонок
                if (payload.containsKey("addColumns")) {
                    for (CsvColumnSpec col : parseColumnSpecs(payload.get("addColumns"))) {
                        if (!headers.contains(col.name)) {
                            int pos = col.index != null
                                    ? Math.max(0, Math.min(col.index, headers.size()))
                                    : headers.size();
                            headers.add(pos, col.name);
                            String def = col.defaultValue != null ? col.defaultValue : "";
                            for (List<String> row : rows) {
                                while (row.size() < pos) row.add("");
                                row.add(pos, def);
                            }
                        }
                    }
                }

                // 4. Удаление строк по фильтру
                if (payload.containsKey("deleteRows")) {
                    for (Map<String, String> filter : asListOfStringMaps(payload.get("deleteRows"))) {
                        rows.removeIf(r -> matchesFilter(headers, r, filter));
                    }
                }

                // 5. Обновление строк по фильтру
                if (payload.containsKey("updateRows")) {
                    for (CsvRowUpdateSpec upd : ast.convertList(payload.get("updateRows"), CsvRowUpdateSpec.class)) {
                        for (List<String> row : rows) {
                            if (matchesFilter(headers, row, upd.where)) {
                                if (upd.set != null) {
                                    upd.set.forEach((col, val) -> {
                                        int idx = headers.indexOf(col);
                                        if (idx < 0) throw new IllegalArgumentException("CSV column not found: " + col);
                                        while (row.size() <= idx) row.add("");
                                        row.set(idx, val != null ? val : "");
                                    });
                                }
                            }
                        }
                    }
                }

                // 6. Добавление новых строк
                if (payload.containsKey("addRows")) {
                    rows.addAll(parsePayloadRows(payload.get("addRows"), headers));
                }

                workspace.writeString(targetFile, serializeCsv(headers, rows, delimiter));
                yield "MODIFIED CSV file: " + op.filePath;
            }
            case DELETE -> {
                if (!workspace.exists(targetFile)) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                        yield "SKIPPED missing CSV file: " + op.filePath;
                    }
                    throw new IllegalStateException("CSV file not found for deletion: " + targetFile);
                }
                workspace.delete(targetFile);
                yield "DELETED CSV file: " + op.filePath;
            }
        };
    }

    private boolean matchesFilter(List<String> headers, List<String> row, Map<String, String> where) {
        if (where == null || where.isEmpty()) return true;
        for (Map.Entry<String, String> e : where.entrySet()) {
            int idx = headers.indexOf(e.getKey());
            if (idx < 0) return false;
            String actual = idx < row.size() ? row.get(idx) : "";
            if (!Objects.equals(actual, e.getValue())) return false;
        }
        return true;
    }

    private List<CsvColumnSpec> parseColumnSpecs(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        List<CsvColumnSpec> res = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof String s) {
                CsvColumnSpec spec = new CsvColumnSpec();
                spec.name = s;
                res.add(spec);
            } else {
                @SuppressWarnings("unchecked")
                Map<String, Object> m = (Map<String, Object>) item;
                res.add(ast.convertPayload(m, CsvColumnSpec.class));
            }
        }
        return res;
    }

    private List<List<String>> parsePayloadRows(Object raw, List<String> headers) {
        if (!(raw instanceof List<?> list)) return List.of();
        List<List<String>> rows = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof List<?> arr) {
                rows.add(arr.stream().map(v -> v == null ? "" : String.valueOf(v)).toList());
            } else if (item instanceof Map<?, ?> map) {
                if (headers.isEmpty()) {
                    map.keySet().forEach(k -> headers.add(String.valueOf(k)));
                }
                List<String> row = new ArrayList<>(Collections.nCopies(headers.size(), ""));
                map.forEach((k, v) -> {
                    int idx = headers.indexOf(String.valueOf(k));
                    if (idx < 0) {
                        throw new IllegalArgumentException("Unknown CSV column in row: " + k);
                    }
                    row.set(idx, v == null ? "" : String.valueOf(v));
                });
                rows.add(row);
            }
        }
        return rows;
    }

    public List<List<String>> parseCsv(String text, char delimiter) {
        List<List<String>> records = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        boolean startedField = false;

        String normalized = text.replace("\r\n", "\n").replace("\r", "\n");
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < normalized.length() && normalized.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(c);
                }
            } else {
                if (c == '"' && !startedField) {
                    inQuotes = true;
                    startedField = true;
                } else if (c == delimiter) {
                    currentRow.add(field.toString());
                    field.setLength(0);
                    startedField = false;
                } else if (c == '\n') {
                    currentRow.add(field.toString());
                    records.add(currentRow);
                    currentRow = new ArrayList<>();
                    field.setLength(0);
                    startedField = false;
                } else {
                    field.append(c);
                    startedField = true;
                }
            }
        }
        if (startedField || !currentRow.isEmpty()) {
            currentRow.add(field.toString());
            records.add(currentRow);
        }
        return records;
    }

    private String serializeCsv(List<String> headers, List<List<String>> rows, char delimiter) {
        StringBuilder sb = new StringBuilder();
        if (!headers.isEmpty()) {
            appendCsvRow(sb, headers, delimiter);
        }
        for (List<String> row : rows) {
            appendCsvRow(sb, row, delimiter);
        }
        return sb.toString();
    }

    private void appendCsvRow(StringBuilder sb, List<String> row, char delimiter) {
        for (int i = 0; i < row.size(); i++) {
            if (i > 0) sb.append(delimiter);
            sb.append(escapeCell(row.get(i), delimiter));
        }
        sb.append("\n");
    }

    private String escapeCell(String val, char delimiter) {
        if (val == null) return "";
        boolean needsQuotes = val.indexOf(delimiter) >= 0 || val.contains("\"")
                || val.contains("\n") || val.contains("\r");
        if (!needsQuotes) return val;
        return "\"" + val.replace("\"", "\"\"") + "\"";
    }

    private char resolveDelimiter(String raw) {
        if (raw == null || raw.isEmpty()) return ',';
        if ("\\t".equals(raw) || "TAB".equalsIgnoreCase(raw)) return '\t';
        return raw.charAt(0);
    }

    private Map<String, String> asStringMap(Object obj) {
        if (!(obj instanceof Map<?, ?> m)) return Map.of();
        Map<String, String> res = new LinkedHashMap<>();
        m.forEach((k, v) -> res.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        return res;
    }

    private List<Map<String, String>> asListOfStringMaps(Object obj) {
        if (!(obj instanceof List<?> list)) return List.of();
        return list.stream().map(this::asStringMap).toList();
    }
}
