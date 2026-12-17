package ru.borisov.console.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.*;
import org.yaml.snakeyaml.representer.Representer;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TextReplacement;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.*;

public class YamlFileProcessor {

    private final AstHelper ast;
    private final YAMLMapper yamlMapper;

    public YamlFileProcessor(AstHelper ast) {
        this.ast = ast;
        YAMLFactory factory = YAMLFactory.builder()
                .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
                .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
                .build();
        this.yamlMapper = new YAMLMapper(factory);
    }

    public String apply(Path targetFile, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();

        return switch (op.action) {
            case CREATE -> {
                boolean overwrite = Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")));
                if (workspace.exists(targetFile) && !overwrite) {
                    throw new IllegalStateException("YAML file already exists (overwrite=false): " + targetFile);
                }
                String rendered;
                if (payload.containsKey("content")) {
                    rendered = ast.asString(payload.get("content"));
                    yamlMapper.readTree(rendered);
                } else if (payload.containsKey("data")) {
                    JsonNode node = yamlMapper.valueToTree(payload.get("data"));
                    rendered = yamlMapper.writeValueAsString(node);
                } else {
                    throw new IllegalArgumentException("YAML_FILE CREATE requires payload.content or payload.data");
                }
                workspace.writeString(targetFile, rendered);
                yield "CREATED YAML file: " + op.filePath;
            }
            case MODIFY -> {
                if (!workspace.exists(targetFile)) {
                    throw new IllegalStateException("YAML file not found: " + targetFile);
                }
                String current = workspace.readString(targetFile);

                if (payload.containsKey("content")) {
                    String next = ast.asString(payload.get("content"));
                    yamlMapper.readTree(next);
                    workspace.writeString(targetFile, next);
                    yield "MODIFIED YAML file: " + op.filePath;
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
                    current = applyStructuralChangesPreservingComments(current, payload);
                }

                workspace.writeString(targetFile, current);
                yield "MODIFIED YAML file: " + op.filePath;
            }
            case DELETE -> {
                if (!workspace.exists(targetFile)) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                        yield "SKIPPED missing YAML file: " + op.filePath;
                    }
                    throw new IllegalStateException("YAML file not found for deletion: " + targetFile);
                }
                workspace.delete(targetFile);
                yield "DELETED YAML file: " + op.filePath;
            }
        };
    }

    private String applyStructuralChangesPreservingComments(String current, Map<String, Object> payload) {
        Yaml yaml = createCommentAwareYaml();
        List<Node> docs = new ArrayList<>();
        for (Node n : yaml.composeAll(new StringReader(current))) {
            docs.add(n);
        }

        Integer docIdxObj = ast.asInteger(payload.get("documentIndex"));
        int docIdx = docIdxObj != null ? docIdxObj : 0;

        if (docs.isEmpty()) {
            if (docIdx != 0) {
                throw new IllegalArgumentException("YAML documentIndex " + docIdx + " out of bounds (documents=0)");
            }
            docs.add(new MappingNode(Tag.MAP, new ArrayList<>(), DumperOptions.FlowStyle.BLOCK));
        } else if (docIdx < 0 || docIdx >= docs.size()) {
            throw new IllegalArgumentException(
                    "YAML documentIndex " + docIdx + " out of bounds (documents=" + docs.size() + ")");
        }

        Node targetDoc = docs.get(docIdx);
        MappingNode root;
        if (targetDoc == null || (targetDoc instanceof ScalarNode sn && Tag.NULL.equals(sn.getTag()))) {
            root = new MappingNode(Tag.MAP, new ArrayList<>(), DumperOptions.FlowStyle.BLOCK);
            docs.set(docIdx, root);
        } else if (targetDoc instanceof MappingNode mn) {
            root = mn;
        } else {
            throw new IllegalArgumentException("Expected YAML mapping/object at root of document #" + docIdx);
        }

        if (payload.containsKey("merge")) {
            Node mergeNode = yaml.represent(asMap(payload.get("merge")));
            if (!(mergeNode instanceof MappingNode srcMap)) {
                throw new IllegalArgumentException("Expected YAML mapping/object for merge");
            }
            deepMerge(root, srcMap);
        }
        if (payload.containsKey("set")) {
            asMap(payload.get("set")).forEach((path, val) -> setByPath(yaml, root, path, val));
        }
        if (payload.containsKey("appendToList")) {
            boolean allowDuplicates = Boolean.TRUE.equals(ast.asBoolean(payload.get("allowDuplicates")));
            asMap(payload.get("appendToList"))
                    .forEach((path, items) -> appendToList(yaml, root, path, items, allowDuplicates));
        }
        for (String rmPath : ast.asStringList(payload.get("remove"))) {
            removeByPath(root, rmPath);
        }

        if (docs.size() == 1) {
            StringWriter sw = new StringWriter();
            yaml.serialize(docs.get(0), sw);
            return sw.toString();
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < docs.size(); i++) {
            if (i > 0) {
                if (!sb.toString().endsWith("\n")) {
                    sb.append("\n");
                }
                sb.append("---\n");
            }
            StringWriter sw = new StringWriter();
            yaml.serialize(docs.get(i), sw);
            sb.append(sw);
        }
        return sb.toString();
    }

    private Yaml createCommentAwareYaml() {
        LoaderOptions loadOptions = new LoaderOptions();
        loadOptions.setProcessComments(true);
        DumperOptions dumpOptions = new DumperOptions();
        dumpOptions.setProcessComments(true);
        dumpOptions.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        dumpOptions.setIndent(2);
        dumpOptions.setSplitLines(false);
        return new Yaml(new SafeConstructor(loadOptions), new Representer(dumpOptions), dumpOptions, loadOptions);
    }

    private void deepMerge(MappingNode target, MappingNode source) {
        List<NodeTuple> tuples = target.getValue();
        for (NodeTuple srcTuple : source.getValue()) {
            String key = extractScalarKey(srcTuple.getKeyNode());
            int existingIdx = findTupleIndex(tuples, key);
            if (existingIdx >= 0) {
                NodeTuple existingTuple = tuples.get(existingIdx);
                Node existingVal = existingTuple.getValueNode();
                Node srcVal = srcTuple.getValueNode();
                if (existingVal instanceof MappingNode existingMap && srcVal instanceof MappingNode srcMap) {
                    deepMerge(existingMap, srcMap);
                } else {
                    copyComments(existingVal, srcVal);
                    tuples.set(existingIdx, new NodeTuple(existingTuple.getKeyNode(), srcVal));
                }
            } else {
                tuples.add(srcTuple);
            }
        }
    }

    private void setByPath(Yaml yaml, MappingNode root, String path, Object value) {
        List<String> segments = splitPath(path);
        MappingNode parent = navigateToParent(yaml, root, segments, true);
        String leaf = segments.get(segments.size() - 1);

        Node newVal = yaml.represent(value);
        List<NodeTuple> tuples = parent.getValue();
        int idx = findTupleIndex(tuples, leaf);
        if (idx >= 0) {
            NodeTuple oldTuple = tuples.get(idx);
            copyComments(oldTuple.getValueNode(), newVal);
            tuples.set(idx, new NodeTuple(oldTuple.getKeyNode(), newVal));
        } else {
            tuples.add(new NodeTuple(yaml.represent(leaf), newVal));
        }
    }

    private void appendToList(Yaml yaml, MappingNode root, String path, Object itemsObj, boolean allowDuplicates) {
        List<String> segments = splitPath(path);
        MappingNode parent = navigateToParent(yaml, root, segments, true);
        String leaf = segments.get(segments.size() - 1);

        List<NodeTuple> tuples = parent.getValue();
        int idx = findTupleIndex(tuples, leaf);
        SequenceNode seq;
        if (idx < 0) {
            seq = new SequenceNode(Tag.SEQ, new ArrayList<>(), DumperOptions.FlowStyle.BLOCK);
            tuples.add(new NodeTuple(yaml.represent(leaf), seq));
        } else {
            Node existing = tuples.get(idx).getValueNode();
            if (existing instanceof ScalarNode sn && Tag.NULL.equals(sn.getTag())) {
                seq = new SequenceNode(Tag.SEQ, new ArrayList<>(), DumperOptions.FlowStyle.BLOCK);
                copyComments(existing, seq);
                tuples.set(idx, new NodeTuple(tuples.get(idx).getKeyNode(), seq));
            } else if (existing instanceof SequenceNode sn) {
                seq = sn;
            } else {
                throw new IllegalArgumentException("YAML path '" + path + "' is not a list");
            }
        }

        List<?> items = (itemsObj instanceof List<?> list) ? list : List.of(itemsObj);
        for (Object item : items) {
            Node itemNode = yaml.represent(item);
            if (!allowDuplicates && seq.getValue().stream().anyMatch(n -> nodesEqual(n, itemNode))) {
                continue;
            }
            seq.getValue().add(itemNode);
        }
    }

    private void removeByPath(MappingNode root, String path) {
        List<String> segments = splitPath(path);
        MappingNode parent = navigateToParent(null, root, segments, false);
        if (parent != null) {
            String leaf = segments.get(segments.size() - 1);
            int idx = findTupleIndex(parent.getValue(), leaf);
            if (idx >= 0) {
                parent.getValue().remove(idx);
            }
        }
    }

    private MappingNode navigateToParent(Yaml yaml, MappingNode root, List<String> segments, boolean createMissing) {
        if (segments.isEmpty()) {
            throw new IllegalArgumentException("Empty YAML path");
        }
        MappingNode curr = root;
        for (int i = 0; i < segments.size() - 1; i++) {
            String key = segments.get(i);
            List<NodeTuple> tuples = curr.getValue();
            int idx = findTupleIndex(tuples, key);
            if (idx < 0) {
                if (!createMissing) return null;
                MappingNode created = new MappingNode(Tag.MAP, new ArrayList<>(), DumperOptions.FlowStyle.BLOCK);
                tuples.add(new NodeTuple(yaml.represent(key), created));
                curr = created;
            } else {
                Node next = tuples.get(idx).getValueNode();
                if (next instanceof ScalarNode sn && Tag.NULL.equals(sn.getTag())) {
                    if (!createMissing) return null;
                    MappingNode created = new MappingNode(Tag.MAP, new ArrayList<>(), DumperOptions.FlowStyle.BLOCK);
                    copyComments(next, created);
                    tuples.set(idx, new NodeTuple(tuples.get(idx).getKeyNode(), created));
                    curr = created;
                } else if (next instanceof MappingNode mn) {
                    curr = mn;
                } else {
                    throw new IllegalArgumentException("Cannot traverse non-object YAML node at '" + key + "'");
                }
            }
        }
        return curr;
    }

    private int findTupleIndex(List<NodeTuple> tuples, String key) {
        for (int i = 0; i < tuples.size(); i++) {
            if (Objects.equals(extractScalarKey(tuples.get(i).getKeyNode()), key)) {
                return i;
            }
        }
        return -1;
    }

    private String extractScalarKey(Node keyNode) {
        if (keyNode instanceof ScalarNode sn) {
            return sn.getValue();
        }
        return String.valueOf(keyNode);
    }

    private void copyComments(Node from, Node to) {
        if (from == null || to == null) return;
        if (from.getBlockComments() != null && !from.getBlockComments().isEmpty()) {
            to.setBlockComments(new ArrayList<>(from.getBlockComments()));
        }
        if (from.getInLineComments() != null && !from.getInLineComments().isEmpty()) {
            to.setInLineComments(new ArrayList<>(from.getInLineComments()));
        }
        if (from.getEndComments() != null && !from.getEndComments().isEmpty()) {
            to.setEndComments(new ArrayList<>(from.getEndComments()));
        }
    }

    private boolean nodesEqual(Node a, Node b) {
        if (a == b) return true;
        if (a == null || b == null || !Objects.equals(a.getTag(), b.getTag())) return false;
        if (a instanceof ScalarNode sa && b instanceof ScalarNode sb) {
            return Objects.equals(sa.getValue(), sb.getValue());
        }
        if (a instanceof SequenceNode sa && b instanceof SequenceNode sb) {
            if (sa.getValue().size() != sb.getValue().size()) return false;
            for (int i = 0; i < sa.getValue().size(); i++) {
                if (!nodesEqual(sa.getValue().get(i), sb.getValue().get(i))) return false;
            }
            return true;
        }
        if (a instanceof MappingNode ma && b instanceof MappingNode mb) {
            if (ma.getValue().size() != mb.getValue().size()) return false;
            for (int i = 0; i < ma.getValue().size(); i++) {
                NodeTuple ta = ma.getValue().get(i);
                NodeTuple tb = mb.getValue().get(i);
                if (!nodesEqual(ta.getKeyNode(), tb.getKeyNode())
                        || !nodesEqual(ta.getValueNode(), tb.getValueNode())) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private List<String> splitPath(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("YAML path must not be blank");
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
