package ru.borisov.console.engine;

import ru.borisov.console.model.PatchModels.*;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

/**
 * Generates a JSON Schema (Draft 2020-12) directly from {@link PatchModels} and
 * {@link PayloadValidator} so AI clients and editors always see the exact supported schema.
 */
public final class SchemaGenerator {

    private SchemaGenerator() {
    }

    public static Map<String, Object> generatePatchJsonSchema() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("$schema", "https://json-schema.org/draft/2020-12/schema");
        root.put("title", "java-json-patcher PatchDocument");
        root.put("type", "object");
        root.put("required", List.of("changes"));

        Map<String, Object> rootProps = new LinkedHashMap<>();
        rootProps.put("schemaVersion", Map.of("type", "string", "description", "Patch document schema version (e.g. \"1.0\")"));
        rootProps.put("description", Map.of("type", "string", "description", "Human-readable description of the patch"));
        rootProps.put("preserveFormatting", Map.of("type", "boolean", "description", "Default LexicalPreservingPrinter mode for Java operations"));
        rootProps.put("changes", Map.of(
                "type", "array",
                "items", Map.of("$ref", "#/$defs/ChangeOperation")
        ));
        root.put("properties", rootProps);

        Map<String, Object> defs = new LinkedHashMap<>();
        defs.put("ActionType", enumSchema(ActionType.values()));
        defs.put("TargetType", enumSchema(TargetType.values()));
        defs.put("JavaTypeKind", enumSchema(JavaTypeKind.values()));
        defs.put("PlacementStrategy", enumSchema(PlacementStrategy.values()));
        defs.put("BlockType", enumSchema(BlockType.values()));
        defs.put("StatementAction", enumSchema(StatementAction.values()));
        defs.put("TargetSpec", objectSchemaFromClass(TargetSpec.class));
        defs.put("PlacementSpec", objectSchemaFromClass(PlacementSpec.class));
        defs.put("ChangeOperation", buildChangeOperationSchema());

        // Add payload schemas per TargetType + ActionType
        Map<String, Object> operationsCatalog = new LinkedHashMap<>();
        Map<TargetType, Map<ActionType, Set<String>>> allowedSchema = PayloadValidator.getAllowedPayloadSchema();
        for (Map.Entry<TargetType, Map<ActionType, Set<String>>> entry : allowedSchema.entrySet()) {
            Map<String, Object> actionsMap = new LinkedHashMap<>();
            for (Map.Entry<ActionType, Set<String>> actionEntry : entry.getValue().entrySet()) {
                actionsMap.put(actionEntry.getKey().name(), new ArrayList<>(actionEntry.getValue()));
            }
            operationsCatalog.put(entry.getKey().name(), actionsMap);
        }
        defs.put("AllowedPayloadKeysByOperation", operationsCatalog);

        root.put("$defs", defs);
        return root;
    }

    private static Map<String, Object> buildChangeOperationSchema() {
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("type", "object");
        op.put("required", List.of("action", "targetType", "filePath"));
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", Map.of("type", "string"));
        props.put("action", Map.of("$ref", "#/$defs/ActionType"));
        props.put("targetType", Map.of("$ref", "#/$defs/TargetType"));
        props.put("filePath", Map.of("type", "string"));
        props.put("target", Map.of("$ref", "#/$defs/TargetSpec"));
        props.put("placement", Map.of("$ref", "#/$defs/PlacementSpec"));
        props.put("payload", Map.of("type", "object"));
        op.put("properties", props);

        List<Map<String, Object>> allOf = new ArrayList<>();
        Map<TargetType, Map<ActionType, Set<String>>> allowedSchema = PayloadValidator.getAllowedPayloadSchema();
        for (Map.Entry<TargetType, Map<ActionType, Set<String>>> entry : allowedSchema.entrySet()) {
            for (Map.Entry<ActionType, Set<String>> actionEntry : entry.getValue().entrySet()) {
                Map<String, Object> payloadProps = new LinkedHashMap<>();
                for (String key : actionEntry.getValue()) {
                    payloadProps.put(key, Map.of());
                }
                Map<String, Object> cond = new LinkedHashMap<>();
                cond.put("if", Map.of(
                        "properties", Map.of(
                                "targetType", Map.of("const", entry.getKey().name()),
                                "action", Map.of("const", actionEntry.getKey().name())
                        ),
                        "required", List.of("targetType", "action")
                ));
                cond.put("then", Map.of(
                        "properties", Map.of(
                                "payload", Map.of(
                                        "type", "object",
                                        "properties", payloadProps,
                                        "additionalProperties", false
                                )
                        )
                ));
                allOf.add(cond);
            }
        }
        op.put("allOf", allOf);
        return op;
    }

    private static Map<String, Object> enumSchema(Enum<?>[] values) {
        return Map.of(
                "type", "string",
                "enum", Arrays.stream(values).map(Enum::name).toList()
        );
    }

    private static Map<String, Object> objectSchemaFromClass(Class<?> cls) {
        Map<String, Object> props = new LinkedHashMap<>();
        for (Field f : cls.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            props.put(f.getName(), fieldTypeSchema(f.getType()));
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("additionalProperties", false);
        return schema;
    }

    private static Map<String, Object> fieldTypeSchema(Class<?> type) {
        if (type == String.class) {
            return Map.of("type", "string");
        }
        if (type == Integer.class || type == int.class) {
            return Map.of("type", "integer");
        }
        if (type == Boolean.class || type == boolean.class) {
            return Map.of("type", "boolean");
        }
        if (List.class.isAssignableFrom(type)) {
            return Map.of("type", "array");
        }
        if (Map.class.isAssignableFrom(type)) {
            return Map.of("type", "object");
        }
        if (type.isEnum()) {
            return Map.of("$ref", "#/$defs/" + type.getSimpleName());
        }
        return Map.of("type", "string");
    }
}
