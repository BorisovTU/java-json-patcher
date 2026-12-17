package ru.borisov.console.engine;

import ru.borisov.console.model.PatchModels;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public class SqlFileProcessor {

    private final AstHelper astHelper;

    public SqlFileProcessor(AstHelper astHelper) {
        this.astHelper = astHelper;
    }

    public String apply(Path targetFile, PatchModels.ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();

        return switch (op.action) {
            case CREATE -> {
                boolean overwrite = Boolean.TRUE.equals(astHelper.asBoolean(payload.get("overwrite")));
                if (workspace.exists(targetFile) && !overwrite) {
                    throw new IllegalStateException("SQL file already exists (overwrite=false): " + targetFile);
                }
                String content = astHelper.asString(payload.get("content"));
                if (content == null) {
                    throw new IllegalArgumentException("SQL_FILE CREATE requires payload.content");
                }
                workspace.writeString(targetFile, content);
                yield "CREATED SQL file: " + op.filePath;
            }
            case MODIFY -> {
                if (!workspace.exists(targetFile)) {
                    throw new IllegalStateException("SQL file not found: " + targetFile);
                }
                String updated = workspace.readString(targetFile);

                if (payload.containsKey("content")) {
                    updated = astHelper.asString(payload.get("content"));
                } else {
                    if (payload.containsKey("replacements")) {
                        List<PatchModels.TextReplacement> reps = astHelper.convertList(
                                payload.get("replacements"), PatchModels.TextReplacement.class);
                        updated = astHelper.applyReplacements(updated, reps);
                    }
                    if (payload.containsKey("append")) {
                        String toAppend = astHelper.asString(payload.get("append"));
                        if (!updated.endsWith("\n") && !updated.isEmpty()) {
                            updated += "\n";
                        }
                        updated += toAppend;
                    }
                }

                workspace.writeString(targetFile, updated);
                yield "MODIFIED SQL file: " + op.filePath;
            }
            case DELETE -> {
                if (!workspace.exists(targetFile)) {
                    if (Boolean.TRUE.equals(astHelper.asBoolean(payload.get("ifExists")))) {
                        yield "SKIPPED missing SQL file: " + op.filePath;
                    }
                    throw new IllegalStateException("SQL file not found for deletion: " + targetFile);
                }
                workspace.delete(targetFile);
                yield "DELETED SQL file: " + op.filePath;
            }
        };
    }
}
