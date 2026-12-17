package ru.borisov.console.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TextReplacement;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/**
 * Structured processor for JSON files supporting CREATE, MODIFY (content, replacements,
 * deep merge, dot-path / JSON Pointer set, appendToList, remove), and DELETE.
 */
public class JsonFileProcessor {

    private final AstHelper ast;
    private final ObjectMapper mapper;
    private final ObjectMapper prettyMapper;

    public JsonFileProcessor(AstHelper ast) {
        this.ast = ast;
        this.mapper = new ObjectMapper();
        this.prettyMapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    }

    public String apply(Path targetFile, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();
        boolean prettyPrint = !Boolean.FALSE.equals(ast.asBoolean(payload.get("prettyPrint")));

        return switch (op.action) {
            case CREATE -> {
                boolean overwrite = Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")));
                if (workspace.exists(targetFile) && !overwrite) {
                    throw new IllegalStateException("JSON file already exists (overwrite=false): " + targetFile);
                }
                String rendered;
                if (payload.containsKey("content")) {
                    String raw = ast.asString(payload.get("content"));
                    JsonNode validated = mapper.readTree(raw);
                    rendered = Boolean.TRUE.equals(ast.asBoolean(payload.get("prettyPrint")))
                            ? serialize(validated, true)
                            : raw;
                } else if (payload.containsKey("data")) {
                    JsonNode node = mapper.valueToTree(payload.get("data"));
                    rendered = serialize(node, prettyPrint);
                } else {
                    throw new IllegalArgumentException("JSON_FILE CREATE requires payload.content or payload.data");
                }
                workspace.writeString(targetFile, rendered);
                yield "CREATED JSON file: " + op.filePath;
            }
            case MODIFY -> {
                if (!workspace.exists(targetFile)) {
                    throw new IllegalStateException("JSON file not found: " + targetFile);
                }
                String current = workspace.readString(targetFile);
                if (payload.containsKey("content")) {
                    String next = ast.asString(payload.get("content"));
                    JsonNode validated = mapper.readTree(next);
                    String out = Boolean.TRUE.equals(ast.asBoolean(payload.get("prettyPrint")))
                            ? serialize(validated, true)
                            : next;
                    workspace.writeString(targetFile, out);
                    yield "MODIFIED JSON file: " + op.filePath;
                }
                if (payload.containsKey("replacements")) {
                    List<TextReplacement> reps = ast.convertList(payload.get("replacements"), TextReplacement.class);
                    current = ast.applyReplacements(current, reps);
                }

                boolean hasStructuralOps = payload.containsKey("set")
                        || payload.containsKey("merge")
                        || payload.containsKey("appendToList")
                        || payload.containsKey("remove");

                if (hasStructuralOps) {
                    JsonNode rootNode = current.isBlank() ? mapper.createObjectNode() : mapper.readTree(current);
                    if (!(rootNode instanceof ObjectNode root)) {
                        throw new IllegalArgumentException("Expected JSON object at root");
                    }
                    if (payload.containsKey("merge")) {
                        JsonNode mergeNode = mapper.valueToTree(asMap(payload.get("merge")));
                        if (!(mergeNode instanceof ObjectNode srcObj)) {
                            throw new IllegalArgumentException("Expected JSON object for merge");
                        }
                        deepMerge(root, srcObj);
                    }
                    if (payload.containsKey("set")) {
                        asMap(payload.get("set")).forEach((path, val) -> setByPath(root, path, val));
                    }
                    if (payload.containsKey("appendToList")) {
                        boolean allowDuplicates = Boolean.TRUE.equals(ast.asBoolean(payload.get("allowDuplicates")));
                        asMap(payload.get("appendToList"))
                                .forEach((path, items) -> appendToList(root, path, items, allowDuplicates));
                    }
                    for (String rmPath : ast.asStringList(payload.get("remove"))) {
                        removeByPath(root, rmPath);
                    }
                    current = serialize(root, prettyPrint);
                }

                workspace.writeString(targetFile, current);
                yield "MODIFIED JSON file: " + op.filePath;
            }
            case DELETE -> {
                if (!workspace.exists(targetFile)) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                        yield "SKIPPED missing JSON file: " + op.filePath;
                    }
                    throw new IllegalStateException("JSON file not found for deletion: " + targetFile);
                }
                workspace.delete(targetFile);
                yield "DELETED JSON file: " + op.filePath;
            }
        };
    }

    private String serialize(JsonNode node, boolean pretty) throws IOException {
        String raw = pretty ? prettyMapper.writeValueAsString(node) : mapper.writeValueAsString(node);
        return raw.replace("\r\n", "\n") + "\n";
    }

    private void deepMerge(ObjectNode target, ObjectNode source) {
        Iterator<Map.Entry<String, JsonNode>> fields = source.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            JsonNode srcVal = entry.getValue();
            JsonNode existing = target.get(key);
            if (existing instanceof ObjectNode existingObj && srcVal instanceof ObjectNode srcObj) {
                deepMerge(existingObj, srcObj);
            } else {
                target.set(key, srcVal.deepCopy());
            }
        }
    }

    private void setByPath(ObjectNode root, String path, Object value) {
        List<String> segments = splitPath(path);
        ObjectNode parent = navigateToParent(root, segments, true);
        String leaf = segments.get(segments.size() - 1);
        parent.set(leaf, mapper.valueToTree(value));
    }

    private void appendToList(ObjectNode root, String path, Object itemsObj, boolean allowDuplicates) {
        List<String> segments = splitPath(path);
        ObjectNode parent = navigateToParent(root, segments, true);
        String leaf = segments.get(segments.size() - 1);

        JsonNode existing = parent.get(leaf);
        ArrayNode array;
        if (existing == null || existing.isNull()) {
            array = mapper.createArrayNode();
            parent.set(leaf, array);
        } else if (existing instanceof ArrayNode an) {
            array = an;
        } else {
            throw new IllegalArgumentException("JSON path '" + path + "' is not an array");
        }

        List<?> items = (itemsObj instanceof List<?> list) ? list : List.of(itemsObj);
        for (Object item : items) {
            JsonNode itemNode = mapper.valueToTree(item);
            if (!allowDuplicates) {
                boolean exists = false;
                for (JsonNode n : array) {
                    if (Objects.equals(n, itemNode)) {
                        exists = true;
                        break;
                    }
                }
                if (exists) {
                    continue;
                }
            }
            array.add(itemNode);
        }
    }

    private void removeByPath(ObjectNode root, String path) {
        List<String> segments = splitPath(path);
        ObjectNode parent = navigateToParent(root, segments, false);
        if (parent != null) {
            parent.remove(segments.get(segments.size() - 1));
        }
    }

    private ObjectNode navigateToParent(ObjectNode root, List<String> segments, boolean createMissing) {
        if (segments.isEmpty()) {
            throw new IllegalArgumentException("Empty JSON path");
        }
        ObjectNode curr = root;
        for (int i = 0; i < segments.size() - 1; i++) {
            String key = segments.get(i);
            JsonNode next = curr.get(key);
            if (next == null || next.isNull()) {
                if (!createMissing) {
                    return null;
                }
                ObjectNode created = mapper.createObjectNode();
                curr.set(key, created);
                curr = created;
            } else if (next instanceof ObjectNode on) {
                curr = on;
            } else {
                throw new IllegalArgumentException("Cannot traverse non-object JSON node at '" + key + "'");
            }
        }
        return curr;
    }

    static List<String> splitPath(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("JSON path must not be blank");
        }
        if (path.startsWith("/")) {
            return Arrays.stream(path.substring(1).split("/"))
                    .filter(s -> !s.isEmpty())
                    .map(s -> s.replace("~1", "/").replace("~0", "~"))
                    .toList();
        }
        return Arrays.stream(path.split("\\."))
                .filter(s -> !s.isEmpty())
                .toList();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object obj) {
        if (obj instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        throw new IllegalArgumentException("Expected map");
    }
}
