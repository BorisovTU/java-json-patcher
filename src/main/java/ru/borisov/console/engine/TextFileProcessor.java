package ru.borisov.console.engine;

import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.LineInsertSpec;
import ru.borisov.console.model.PatchModels.TextReplacement;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

public class TextFileProcessor {

    private final AstHelper ast;

    public TextFileProcessor(AstHelper ast) {
        this.ast = ast;
    }

    public String apply(Path targetFile, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();

        return switch (op.action) {
            case CREATE -> {
                boolean overwrite = Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")));
                if (workspace.exists(targetFile) && !overwrite) {
                    throw new IllegalStateException("File already exists (overwrite=false): " + targetFile);
                }
                String content;
                if (payload.containsKey("content")) {
                    content = ast.asString(payload.get("content"));
                } else if (payload.containsKey("lines")) {
                    content = String.join("\n", ast.asStringList(payload.get("lines"))) + "\n";
                } else {
                    throw new IllegalArgumentException("TEXT_FILE CREATE requires payload.content or payload.lines");
                }
                workspace.writeString(targetFile, content);
                yield "CREATED file: " + op.filePath;
            }
            case MODIFY -> {
                if (!workspace.exists(targetFile)) {
                    throw new IllegalStateException("File not found: " + targetFile);
                }
                String current = workspace.readString(targetFile);

                if (payload.containsKey("content")) {
                    workspace.writeString(targetFile, ast.asString(payload.get("content")));
                    yield "MODIFIED file: " + op.filePath;
                }
                if (payload.containsKey("replacements")) {
                    List<TextReplacement> reps = ast.convertList(payload.get("replacements"), TextReplacement.class);
                    current = ast.applyReplacements(current, reps);
                }
                if (payload.containsKey("removeLinesMatching")) {
                    current = removeLines(current, ast.asStringList(payload.get("removeLinesMatching")), false);
                }
                if (payload.containsKey("removeLinesRegex")) {
                    current = removeLines(current, ast.asStringList(payload.get("removeLinesRegex")), true);
                }
                if (payload.containsKey("insertBefore")) {
                    for (LineInsertSpec ins : toInsertSpecs(payload.get("insertBefore"))) {
                        current = insertRelative(current, ins, true);
                    }
                }
                if (payload.containsKey("insertAfter")) {
                    for (LineInsertSpec ins : toInsertSpecs(payload.get("insertAfter"))) {
                        current = insertRelative(current, ins, false);
                    }
                }
                if (payload.containsKey("prepend")) {
                    String pre = ast.asString(payload.get("prepend"));
                    if (!pre.endsWith("\n")) pre += "\n";
                    current = pre + current;
                }
                if (payload.containsKey("append")) {
                    String app = ast.asString(payload.get("append"));
                    if (!current.isEmpty() && !current.endsWith("\n")) current += "\n";
                    current += app;
                }
                if (payload.containsKey("appendLines")) {
                    String app = String.join("\n", ast.asStringList(payload.get("appendLines"))) + "\n";
                    if (!current.isEmpty() && !current.endsWith("\n")) current += "\n";
                    current += app;
                }

                workspace.writeString(targetFile, current);
                yield "MODIFIED file: " + op.filePath;
            }
            case DELETE -> {
                if (!workspace.exists(targetFile)) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                        yield "SKIPPED missing file: " + op.filePath;
                    }
                    throw new IllegalStateException("File not found for deletion: " + targetFile);
                }
                workspace.delete(targetFile);
                yield "DELETED file: " + op.filePath;
            }
        };
    }

    private String removeLines(String text, List<String> patterns, boolean regex) {
        List<String> lines = splitLines(text);
        List<Pattern> compiled = regex ? patterns.stream().map(Pattern::compile).toList() : List.of();
        List<String> kept = new ArrayList<>();
        for (String line : lines) {
            boolean drop = regex
                    ? compiled.stream().anyMatch(p -> p.matcher(line).find())
                    : patterns.stream().anyMatch(line::contains);
            if (!drop) {
                kept.add(line);
            }
        }
        return kept.isEmpty() ? "" : String.join("\n", kept) + "\n";
    }

    private String insertRelative(String text, LineInsertSpec spec, boolean before) {
        if (spec.anchor == null || spec.anchor.isBlank()) {
            throw new IllegalArgumentException("Line insertion requires 'anchor'");
        }
        List<String> toInsert;
        if (spec.lines != null && !spec.lines.isEmpty()) {
            toInsert = spec.lines;
        } else if (spec.content != null) {
            toInsert = Arrays.asList(spec.content.split("\\R", -1));
        } else {
            throw new IllegalArgumentException("Line insertion requires 'content' or 'lines'");
        }

        List<String> lines = new ArrayList<>(splitLines(text));
        Pattern pattern = spec.regex ? Pattern.compile(spec.anchor) : null;
        int matchIdx = -1;
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i);
            boolean matches = spec.regex ? pattern.matcher(l).find() : l.contains(spec.anchor);
            if (matches) {
                matchIdx = i;
                break;
            }
        }
        if (matchIdx == -1) {
            throw new IllegalArgumentException("Anchor line not found: " + spec.anchor);
        }
        int insertAt = before ? matchIdx : matchIdx + 1;
        lines.addAll(insertAt, toInsert);
        return String.join("\n", lines) + "\n";
    }

    private List<String> splitLines(String text) {
        if (text.isEmpty()) return List.of();
        String normalized = text.replace("\r\n", "\n");
        String[] arr = normalized.split("\n", -1);
        List<String> list = new ArrayList<>(Arrays.asList(arr));
        if (!list.isEmpty() && list.get(list.size() - 1).isEmpty()) {
            list.remove(list.size() - 1);
        }
        return list;
    }

    private List<LineInsertSpec> toInsertSpecs(Object raw) {
        if (raw instanceof List<?>) {
            return ast.convertList(raw, LineInsertSpec.class);
        }
        if (raw instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) m;
            return List.of(ast.convertPayload(map, LineInsertSpec.class));
        }
        throw new IllegalArgumentException("Expected object or list for insertBefore/insertAfter");
    }
}
