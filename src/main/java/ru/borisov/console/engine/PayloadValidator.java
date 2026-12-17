package ru.borisov.console.engine;

import ru.borisov.console.model.PatchModels.*;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

public class PayloadValidator {

    private record RuleKey(TargetType targetType, ActionType action) {
    }

    private static final Set<String> JAVA_UNIT_KEYS = Set.of(
            "preserveFormatting", "removeUnusedImports", "moveToPackage", "updateReferences");

    private static final Set<String> JAVA_STATEMENT_UNIT_KEYS = Set.of(
            "preserveFormatting", "removeUnusedImports");

    private static final Set<String> COMMENT_SCOPES = Set.of(
            "FILE_HEADER", "PACKAGE", "TYPE", "FIELD", "METHOD", "CONSTRUCTOR",
            "COMPACT_CONSTRUCTOR", "ANNOTATION_MEMBER", "ENUM_CONSTANT", "STATEMENT", "INITIALIZER");

    private static final Set<String> COMMENT_KINDS = Set.of("JAVADOC", "MARKDOWN", "LINE", "BLOCK");

    private static final Map<RuleKey, Set<String>> ALLOWED_KEYS = buildAllowedKeys();

    private static final Map<Class<?>, Set<String>> SPEC_FIELDS = buildSpecFieldsCache();

    public static Map<TargetType, Map<ActionType, Set<String>>> getAllowedPayloadSchema() {
        Map<TargetType, Map<ActionType, Set<String>>> schema = new EnumMap<>(TargetType.class);
        for (Map.Entry<RuleKey, Set<String>> entry : ALLOWED_KEYS.entrySet()) {
            schema.computeIfAbsent(entry.getKey().targetType(), k -> new EnumMap<>(ActionType.class))
                    .put(entry.getKey().action(), new TreeSet<>(entry.getValue()));
        }
        return schema;
    }

    public void validate(ChangeOperation op, String stepLabel) {
        RuleKey key = new RuleKey(op.targetType, op.action);
        Set<String> allowed = ALLOWED_KEYS.get(key);
        if (allowed == null) {
            throw new IllegalArgumentException(
                    "[" + stepLabel + "] Unsupported action " + op.action + " for targetType " + op.targetType);
        }
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();
        for (String payloadKey : payload.keySet()) {
            if (!allowed.contains(payloadKey)) {
                throw new IllegalArgumentException(
                        "[" + stepLabel + "] Unknown payload key '" + payloadKey + "' for "
                                + op.targetType + " " + op.action + ". Allowed keys: " + new TreeSet<>(allowed));
            }
        }
        validateRequiredFields(op, payload, stepLabel);
        validateNestedAndEnumValues(op, payload, stepLabel);
    }

    private void validateRequiredFields(ChangeOperation op, Map<String, Object> payload, String stepLabel) {
        TargetSpec target = op.target;
        switch (op.targetType) {
            case SQL_FILE -> {
                if (op.action == ActionType.CREATE) {
                    requireAnyKey(payload, stepLabel, "content");
                }
            }
            case YAML_FILE, JSON_FILE -> {
                if (op.action == ActionType.CREATE) {
                    requireAnyKey(payload, stepLabel, "content", "data");
                }
            }
            case PROPERTIES_FILE -> {
                if (op.action == ActionType.CREATE) {
                    requireAnyKey(payload, stepLabel, "content", "properties");
                }
            }
            case CSV_FILE -> {
                if (op.action == ActionType.CREATE) {
                    requireAnyKey(payload, stepLabel, "content", "headers", "rows");
                }
            }
            case TOML_FILE -> {
                if (op.action == ActionType.CREATE) {
                    requireAnyKey(payload, stepLabel, "content", "sections");
                }
            }
            case XML_FILE -> {
                if (op.action == ActionType.CREATE) {
                    requireAnyKey(payload, stepLabel, "content");
                }
            }
            case TEXT_FILE -> {
                if (op.action == ActionType.CREATE) {
                    requireAnyKey(payload, stepLabel, "content", "lines");
                }
            }
            case FILE_MOVE, FILE_COPY -> requireKey(payload, stepLabel, "destination");
            case JAVA_PACKAGE -> {
                if (op.action == ActionType.MODIFY) {
                    requireAnyKey(payload, stepLabel, "newPackage", "newName");
                }
            }
            case MAVEN_PROJECT -> {
                if (op.action == ActionType.CREATE) {
                    requireKey(payload, stepLabel, "artifactId");
                    if (!payload.containsKey("parent")) {
                        requireKey(payload, stepLabel, "groupId");
                    }
                }
            }
            case JAVA_MODULE -> {
                if (op.action == ActionType.CREATE) {
                    requireKey(payload, stepLabel, "name");
                }
            }
            case JAVA_PACKAGE_INFO -> {
                if (op.action == ActionType.CREATE) {
                    requireKey(payload, stepLabel, "packageName");
                }
            }
            case JAVA_TYPE -> {
                if (op.action == ActionType.CREATE && !payload.containsKey("rawCode")) {
                    requireKey(payload, stepLabel, "name");
                }
            }
            case JAVA_IMPORT -> {
                if (op.action == ActionType.CREATE) {
                    requireKey(payload, stepLabel, "importName");
                } else if (op.action == ActionType.DELETE && !isTruthy(payload.get("removeUnused"))) {
                    requireKey(payload, stepLabel, "importName");
                }
            }
            case JAVA_FIELD -> {
                if (op.action == ActionType.CREATE) {
                    requireKey(payload, stepLabel, "type");
                    requireKey(payload, stepLabel, "name");
                } else {
                    requireTargetName(target, stepLabel, op.targetType);
                }
            }
            case JAVA_RECORD_COMPONENT -> {
                if (op.action == ActionType.CREATE) {
                    requireKey(payload, stepLabel, "type");
                    requireKey(payload, stepLabel, "name");
                } else if (target == null || ((target.name == null || target.name.isBlank()) && target.index == null)) {
                    throw new IllegalArgumentException(
                            "[" + stepLabel + "] JAVA_RECORD_COMPONENT " + op.action
                                    + " requires target.name or target.index");
                }
            }
            case JAVA_ENUM_CONSTANT -> {
                if (op.action == ActionType.CREATE) {
                    requireKey(payload, stepLabel, "name");
                } else {
                    requireTargetName(target, stepLabel, op.targetType);
                }
            }
            case JAVA_ANNOTATION_MEMBER -> {
                if (op.action == ActionType.CREATE) {
                    requireKey(payload, stepLabel, "type");
                    requireKey(payload, stepLabel, "name");
                } else {
                    requireTargetName(target, stepLabel, op.targetType);
                }
            }
            case JAVA_METHOD -> {
                if (op.action == ActionType.CREATE) {
                    requireKey(payload, stepLabel, "name");
                } else {
                    requireTargetName(target, stepLabel, op.targetType);
                }
            }
            case JAVA_PARAMETER -> {
                if (op.action == ActionType.CREATE) {
                    requireKey(payload, stepLabel, "type");
                    if (!isTruthy(payload.get("receiver"))) {
                        requireKey(payload, stepLabel, "name");
                    }
                }
            }
            case JAVA_COMMENT -> {
                if (op.action == ActionType.CREATE || op.action == ActionType.MODIFY) {
                    requireKey(payload, stepLabel, "text");
                }
            }
            case JAVA_STATEMENT -> requireKey(payload, stepLabel, "operation");
            case JAVA_LOCAL_VARIABLE -> {
                if (op.action == ActionType.CREATE) {
                    requireKey(payload, stepLabel, "type");
                    requireKey(payload, stepLabel, "name");
                } else {
                    boolean hasTargetVar = target != null && target.variableName != null && !target.variableName.isBlank();
                    Object payloadVar = payload.get("targetName");
                    boolean hasPayloadVar = payloadVar != null && !String.valueOf(payloadVar).isBlank();
                    if (!hasTargetVar && !hasPayloadVar) {
                        throw new IllegalArgumentException(
                                "[" + stepLabel + "] JAVA_LOCAL_VARIABLE requires target.variableName or payload.targetName");
                    }
                }
            }
            case JAVA_CATCH_CLAUSE -> {
                if (op.action != ActionType.CREATE) {
                    boolean hasTargetEx = target != null && target.exceptionVariable != null && !target.exceptionVariable.isBlank();
                    Object payloadEx = payload.get("exceptionVariable");
                    boolean hasPayloadEx = payloadEx != null && !String.valueOf(payloadEx).isBlank();
                    if (!hasTargetEx && !hasPayloadEx) {
                        throw new IllegalArgumentException(
                                "[" + stepLabel + "] JAVA_CATCH_CLAUSE requires target.exceptionVariable or payload.exceptionVariable");
                    }
                }
            }
            case JAVA_SWITCH_ENTRY -> {
                if (op.action == ActionType.DELETE || op.action == ActionType.MODIFY) {
                    boolean hasTargetLbl = target != null && target.switchLabel != null && !target.switchLabel.isBlank();
                    Object payloadLbl = payload.get("label");
                    boolean hasPayloadLbl = payloadLbl != null && !String.valueOf(payloadLbl).isBlank();
                    boolean hasStmtIdx = target != null && target.statementIndex != null;
                    if (!hasTargetLbl && !hasPayloadLbl && !hasStmtIdx) {
                        throw new IllegalArgumentException(
                                "[" + stepLabel + "] JAVA_SWITCH_ENTRY " + op.action
                                        + " requires target.switchLabel, payload.label, or target.statementIndex");
                    }
                }
            }
            case JAVA_LAMBDA -> {
                if (op.action == ActionType.CREATE) {
                    requireKey(payload, stepLabel, "body");
                }
            }
            case JAVA_LOCAL_TYPE -> {
                if (op.action == ActionType.CREATE) {
                    requireKey(payload, stepLabel, "rawCode");
                } else {
                    boolean hasTargetLocal = target != null && target.localType != null && !target.localType.isBlank();
                    Object payloadName = payload.get("name");
                    boolean hasPayloadName = payloadName != null && !String.valueOf(payloadName).isBlank();
                    if (!hasTargetLocal && !hasPayloadName) {
                        throw new IllegalArgumentException(
                                "[" + stepLabel + "] JAVA_LOCAL_TYPE " + op.action
                                        + " requires target.localType or payload.name");
                    }
                }
            }
            default -> {
            }
        }
    }

    private void validateNestedAndEnumValues(ChangeOperation op, Map<String, Object> payload, String stepLabel) {
        if (payload.containsKey("replacements")) {
            validateSpecList(payload.get("replacements"), TextReplacement.class, "replacements", stepLabel);
        }
        if (payload.containsKey("bodyReplacements")) {
            validateSpecList(payload.get("bodyReplacements"), TextReplacement.class, "bodyReplacements", stepLabel);
        }
        if (payload.containsKey("parameters")) {
            validateSpecList(payload.get("parameters"), ParameterSpec.class, "parameters", stepLabel);
        }
        if (payload.containsKey("recordComponents")) {
            validateSpecList(payload.get("recordComponents"), ParameterSpec.class, "recordComponents", stepLabel);
        }
        if (payload.containsKey("receiverParameter") && payload.get("receiverParameter") != null) {
            validateSpecObject(payload.get("receiverParameter"), ParameterSpec.class, "receiverParameter", stepLabel);
        }
        if (payload.containsKey("enumConstants")) {
            validateSpecList(payload.get("enumConstants"), EnumConstantSpec.class, "enumConstants", stepLabel);
        }
        if (payload.containsKey("members")) {
            validateMemberSpecList(payload.get("members"), "members", stepLabel);
        }
        if (payload.containsKey("catchClauses")) {
            validateSpecList(payload.get("catchClauses"), CatchClauseSpec.class, "catchClauses", stepLabel);
        }
        if (payload.containsKey("setAttributes")) {
            validateSpecList(payload.get("setAttributes"), XmlAttrSpec.class, "setAttributes", stepLabel);
        }
        if (payload.containsKey("appendXml")) {
            validateSpecList(payload.get("appendXml"), XmlAppendSpec.class, "appendXml", stepLabel);
        }
        if (payload.containsKey("insertBefore")) {
            validateLineInsertSpec(payload.get("insertBefore"), "insertBefore", stepLabel);
        }
        if (payload.containsKey("insertAfter")) {
            validateLineInsertSpec(payload.get("insertAfter"), "insertAfter", stepLabel);
        }
        if (payload.containsKey("updateRows")) {
            validateSpecList(payload.get("updateRows"), CsvRowUpdateSpec.class, "updateRows", stepLabel);
        }
        if (payload.containsKey("addColumns")) {
            validateMixedStringOrSpecList(payload.get("addColumns"), CsvColumnSpec.class, "addColumns", stepLabel);
        }
        if (payload.containsKey("imports")) {
            validateMixedStringOrSpecList(payload.get("imports"), ImportSpec.class, "imports", stepLabel);
        }
        if (payload.containsKey("addImports")) {
            validateMixedStringOrSpecList(payload.get("addImports"), ImportSpec.class, "addImports", stepLabel);
        }
        if (payload.containsKey("removeImports")) {
            validateMixedStringOrSpecList(payload.get("removeImports"), ImportSpec.class, "removeImports", stepLabel);
        }

        // Target-specific enum and nested spec validation
        switch (op.targetType) {
            case JAVA_TYPE -> {
                Object kindObj = payload.get("kind");
                if (kindObj != null) {
                    validateEnum(String.valueOf(kindObj), JavaTypeKind.class, "kind", stepLabel);
                }
            }
            case JAVA_STATEMENT -> {
                Object opObj = payload.get("operation");
                if (opObj != null) {
                    validateEnum(String.valueOf(opObj), StatementAction.class, "operation", stepLabel);
                }
            }
            case JAVA_COMMENT -> {
                Object scopeObj = payload.get("scope");
                if (scopeObj != null && !COMMENT_SCOPES.contains(String.valueOf(scopeObj).toUpperCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("[" + stepLabel + "] Invalid JAVA_COMMENT scope: '" + scopeObj
                            + "'. Allowed: " + new TreeSet<>(COMMENT_SCOPES));
                }
                Object kindObj = payload.get("kind");
                if (kindObj != null && !COMMENT_KINDS.contains(String.valueOf(kindObj).toUpperCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("[" + stepLabel + "] Invalid JAVA_COMMENT kind: '" + kindObj
                            + "'. Allowed: " + new TreeSet<>(COMMENT_KINDS));
                }
            }
            case MAVEN_PROJECT -> {
                if (payload.get("parent") != null) {
                    validateSpecObject(payload.get("parent"), MavenParentSpec.class, "parent", stepLabel);
                }
                if (payload.containsKey("repositories")) {
                    validateSpecList(payload.get("repositories"), MavenRepositorySpec.class, "repositories", stepLabel);
                }
                if (payload.containsKey("addRepositories")) {
                    validateSpecList(payload.get("addRepositories"), MavenRepositorySpec.class, "addRepositories", stepLabel);
                }
                for (String depKey : List.of("dependencies", "dependencyManagement",
                        "addDependencies", "removeDependencies",
                        "addDependencyManagement", "removeDependencyManagement")) {
                    if (payload.containsKey(depKey)) {
                        validateMavenDependencyList(payload.get(depKey), depKey, stepLabel);
                    }
                }
                for (String plKey : List.of("plugins", "addPlugins", "removePlugins")) {
                    if (payload.containsKey(plKey)) {
                        validateSpecList(payload.get(plKey), MavenPluginSpec.class, plKey, stepLabel);
                    }
                }
            }
            case GRADLE_PROJECT -> {
                Object dslObj = payload.get("dsl");
                if (dslObj != null) {
                    validateEnum(String.valueOf(dslObj), GradleProjectProcessor.GradleDsl.class, "dsl", stepLabel);
                }
                if (payload.containsKey("plugins")) {
                    validateSpecList(payload.get("plugins"), GradlePluginSpec.class, "plugins", stepLabel);
                }
                if (payload.containsKey("addPlugins")) {
                    validateSpecList(payload.get("addPlugins"), GradlePluginSpec.class, "addPlugins", stepLabel);
                }
                if (payload.containsKey("dependencies")) {
                    validateSpecList(payload.get("dependencies"), GradleDependencySpec.class, "dependencies", stepLabel);
                }
                if (payload.containsKey("addDependencies")) {
                    validateSpecList(payload.get("addDependencies"), GradleDependencySpec.class, "addDependencies", stepLabel);
                }
            }
            case JAVA_MODULE -> {
                for (String reqKey : List.of("requires", "addRequires")) {
                    if (payload.containsKey(reqKey)) {
                        validateMixedStringOrSpecList(payload.get(reqKey), ModuleRequiresSpec.class, reqKey, stepLabel);
                    }
                }
                for (String pkgKey : List.of("exports", "opens", "addExports", "addOpens")) {
                    if (payload.containsKey(pkgKey)) {
                        validateMixedStringOrSpecList(payload.get(pkgKey), ModulePackageSpec.class, pkgKey, stepLabel);
                    }
                }
                for (String provKey : List.of("provides", "addProvides")) {
                    if (payload.containsKey(provKey)) {
                        validateMixedStringOrSpecList(payload.get(provKey), ModuleProvidesSpec.class, provKey, stepLabel);
                    }
                }
            }
            default -> {
            }
        }
    }

    private <E extends Enum<E>> void validateEnum(String raw, Class<E> enumType, String field, String stepLabel) {
        try {
            Enum.valueOf(enumType, raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("[" + stepLabel + "] Invalid value '" + raw + "' for payload." + field
                    + ". Allowed: " + Arrays.toString(enumType.getEnumConstants()));
        }
    }

    private void validateLineInsertSpec(Object raw, String key, String stepLabel) {
        if (raw == null) return;
        if (raw instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                validateSpecObject(list.get(i), LineInsertSpec.class, key + "[" + i + "]", stepLabel);
            }
        } else {
            validateSpecObject(raw, LineInsertSpec.class, key, stepLabel);
        }
    }

    private void validateMavenDependencyList(Object raw, String key, String stepLabel) {
        if (raw == null) return;
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException("[" + stepLabel + "] payload." + key + " must be a list");
        }
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            validateSpecObject(item, MavenDependencySpec.class, key + "[" + i + "]", stepLabel);
            if (item instanceof Map<?, ?> m && m.containsKey("exclusions")) {
                validateSpecList(m.get("exclusions"), MavenExclusionSpec.class, key + "[" + i + "].exclusions", stepLabel);
            }
        }
    }

    private void validateMemberSpecList(Object raw, String key, String stepLabel) {
        if (raw == null) return;
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException("[" + stepLabel + "] payload." + key + " must be a list");
        }
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            String elemPath = key + "[" + i + "]";
            validateSpecObject(item, MemberSpec.class, elemPath, stepLabel);
            if (item instanceof Map<?, ?> m) {
                if (m.containsKey("parameters")) {
                    validateSpecList(m.get("parameters"), ParameterSpec.class, elemPath + ".parameters", stepLabel);
                }
                if (m.containsKey("recordComponents")) {
                    validateSpecList(m.get("recordComponents"), ParameterSpec.class, elemPath + ".recordComponents", stepLabel);
                }
                if (m.containsKey("enumConstants")) {
                    validateSpecList(m.get("enumConstants"), EnumConstantSpec.class, elemPath + ".enumConstants", stepLabel);
                }
                if (m.containsKey("members")) {
                    validateMemberSpecList(m.get("members"), elemPath + ".members", stepLabel);
                }
            }
        }
    }

    private void validateMixedStringOrSpecList(Object raw, Class<?> specClass, String key, String stepLabel) {
        if (raw == null) return;
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException("[" + stepLabel + "] payload." + key + " must be a list");
        }
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (!(item instanceof String)) {
                validateSpecObject(item, specClass, key + "[" + i + "]", stepLabel);
            }
        }
    }

    private void validateSpecList(Object raw, Class<?> specClass, String key, String stepLabel) {
        if (raw == null) return;
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException("[" + stepLabel + "] payload." + key + " must be a list");
        }
        for (int i = 0; i < list.size(); i++) {
            validateSpecObject(list.get(i), specClass, key + "[" + i + "]", stepLabel);
        }
    }

    private void validateSpecObject(Object raw, Class<?> specClass, String path, String stepLabel) {
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("[" + stepLabel + "] payload." + path + " must be an object");
        }
        Set<String> allowed = SPEC_FIELDS.get(specClass);
        if (allowed == null) {
            return;
        }
        for (Object k : map.keySet()) {
            String fieldName = String.valueOf(k);
            if (!allowed.contains(fieldName)) {
                throw new IllegalArgumentException(
                        "[" + stepLabel + "] Unknown nested key '" + fieldName + "' in payload." + path
                                + " (" + specClass.getSimpleName() + "). Allowed keys: " + new TreeSet<>(allowed));
            }
        }
    }

    private void requireKey(Map<String, Object> payload, String stepLabel, String key) {
        Object val = payload.get(key);
        if (val == null || (val instanceof String s && s.isBlank())) {
            throw new IllegalArgumentException("[" + stepLabel + "] Missing required payload key '" + key + "'");
        }
    }

    private void requireAnyKey(Map<String, Object> payload, String stepLabel, String... keys) {
        for (String k : keys) {
            if (payload.containsKey(k) && payload.get(k) != null) {
                return;
            }
        }
        throw new IllegalArgumentException(
                "[" + stepLabel + "] Payload requires one of keys: " + Arrays.toString(keys));
    }

    private void requireTargetName(TargetSpec target, String stepLabel, TargetType type) {
        if (target == null || target.name == null || target.name.isBlank()) {
            throw new IllegalArgumentException("[" + stepLabel + "] " + type + " requires target.name");
        }
    }

    private boolean isTruthy(Object val) {
        return val instanceof Boolean b ? b : val != null && Boolean.parseBoolean(String.valueOf(val));
    }

    private static Map<Class<?>, Set<String>> buildSpecFieldsCache() {
        List<Class<?>> classes = List.of(
                TextReplacement.class,
                ImportSpec.class,
                ParameterSpec.class,
                EnumConstantSpec.class,
                MemberSpec.class,
                CatchClauseSpec.class,
                StatementPatchSpec.class,
                MavenParentSpec.class,
                MavenExclusionSpec.class,
                MavenDependencySpec.class,
                MavenRepositorySpec.class,
                MavenPluginSpec.class,
                GradlePluginSpec.class,
                GradleDependencySpec.class,
                LineInsertSpec.class,
                ModuleRequiresSpec.class,
                ModulePackageSpec.class,
                ModuleProvidesSpec.class,
                CsvColumnSpec.class,
                CsvRowUpdateSpec.class,
                XmlAttrSpec.class,
                XmlAppendSpec.class
        );
        Map<Class<?>, Set<String>> cache = new HashMap<>();
        for (Class<?> cls : classes) {
            Set<String> names = new HashSet<>();
            for (Field f : cls.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) {
                    names.add(f.getName());
                }
            }
            cache.put(cls, Collections.unmodifiableSet(names));
        }
        return Collections.unmodifiableMap(cache);
    }

    private static Map<RuleKey, Set<String>> buildAllowedKeys() {
        Map<RuleKey, Set<String>> m = new HashMap<>();
        // SQL_FILE
        put(m, TargetType.SQL_FILE, ActionType.CREATE, "overwrite", "content");
        put(m, TargetType.SQL_FILE, ActionType.MODIFY, "content", "replacements", "append");
        put(m, TargetType.SQL_FILE, ActionType.DELETE, "ifExists");
        // YAML_FILE
        put(m, TargetType.YAML_FILE, ActionType.CREATE, "overwrite", "content", "data");
        put(m, TargetType.YAML_FILE, ActionType.MODIFY, "content", "replacements", "set", "merge", "appendToList", "remove", "documentIndex", "allowDuplicates");
        put(m, TargetType.YAML_FILE, ActionType.DELETE, "ifExists");
        // JSON_FILE
        put(m, TargetType.JSON_FILE, ActionType.CREATE, "overwrite", "content", "data", "prettyPrint");
        put(m, TargetType.JSON_FILE, ActionType.MODIFY, "content", "replacements", "set", "merge", "appendToList", "remove", "allowDuplicates", "prettyPrint");
        put(m, TargetType.JSON_FILE, ActionType.DELETE, "ifExists");
        // PROPERTIES_FILE
        put(m, TargetType.PROPERTIES_FILE, ActionType.CREATE, "overwrite", "content", "properties");
        put(m, TargetType.PROPERTIES_FILE, ActionType.MODIFY, "content", "replacements", "set", "remove");
        put(m, TargetType.PROPERTIES_FILE, ActionType.DELETE, "ifExists");
        // CSV_FILE
        put(m, TargetType.CSV_FILE, ActionType.CREATE, "overwrite", "delimiter", "content", "headers", "rows");
        put(m, TargetType.CSV_FILE, ActionType.MODIFY, "delimiter", "content", "replacements", "removeColumns", "renameColumns", "addColumns", "deleteRows", "updateRows", "addRows");
        put(m, TargetType.CSV_FILE, ActionType.DELETE, "ifExists");
        // TOML_FILE
        put(m, TargetType.TOML_FILE, ActionType.CREATE, "overwrite", "content", "sections");
        put(m, TargetType.TOML_FILE, ActionType.MODIFY, "content", "replacements", "set", "remove");
        put(m, TargetType.TOML_FILE, ActionType.DELETE, "ifExists");
        // XML_FILE
        put(m, TargetType.XML_FILE, ActionType.CREATE, "overwrite", "content", "namespaces", "namespaceAware");
        put(m, TargetType.XML_FILE, ActionType.MODIFY, "content", "replacements", "removeByXPath", "setText", "setAttributes", "appendXml", "namespaces", "namespaceAware");
        put(m, TargetType.XML_FILE, ActionType.DELETE, "ifExists");
        // TEXT_FILE
        put(m, TargetType.TEXT_FILE, ActionType.CREATE, "overwrite", "content", "lines");
        put(m, TargetType.TEXT_FILE, ActionType.MODIFY, "content", "replacements", "removeLinesMatching", "removeLinesRegex", "insertBefore", "insertAfter", "prepend", "append", "appendLines");
        put(m, TargetType.TEXT_FILE, ActionType.DELETE, "ifExists");
        // FILE_MOVE & FILE_COPY
        put(m, TargetType.FILE_MOVE, ActionType.CREATE, "destination", "overwrite", "updatePackage", "updateReferences", "preserveFormatting");
        put(m, TargetType.FILE_MOVE, ActionType.MODIFY, "destination", "overwrite", "updatePackage", "updateReferences", "preserveFormatting");
        put(m, TargetType.FILE_COPY, ActionType.CREATE, "destination", "overwrite", "updatePackage", "preserveFormatting");
        put(m, TargetType.FILE_COPY, ActionType.MODIFY, "destination", "overwrite", "updatePackage", "preserveFormatting");
        // JAVA_PACKAGE
        put(m, TargetType.JAVA_PACKAGE, ActionType.CREATE, "packageName", "createPackageInfo", "javadoc", "markdownJavadoc", "annotations");
        put(m, TargetType.JAVA_PACKAGE, ActionType.MODIFY, "oldPackage", "newPackage", "newName", "recursive", "includeTests", "updateReferences", "updateConfigs", "preserveFormatting");
        put(m, TargetType.JAVA_PACKAGE, ActionType.DELETE, "packageName", "recursive", "includeTests");
        // MAVEN_PROJECT
        put(m, TargetType.MAVEN_PROJECT, ActionType.CREATE, "overwrite", "artifactId", "parent", "groupId", "version", "packaging", "name", "description", "modules", "javaVersion", "properties", "repositories", "dependencyManagement", "dependencies", "plugins", "createDirectories");
        put(m, TargetType.MAVEN_PROJECT, ActionType.MODIFY, "replacements", "parent", "removeParent", "groupId", "version", "packaging", "name", "description", "setProperties", "removeProperties", "addModules", "removeModules", "addRepositories", "removeRepositories", "addDependencyManagement", "removeDependencyManagement", "addDependencies", "removeDependencies", "addPlugins", "removePlugins");
        put(m, TargetType.MAVEN_PROJECT, ActionType.DELETE, "ifExists");
        // GRADLE_PROJECT
        put(m, TargetType.GRADLE_PROJECT, ActionType.CREATE, "overwrite", "dsl", "plugins", "mainClass", "group", "version", "javaVersion", "repositories", "dependencies", "useJUnitPlatform", "extraScript", "isSubproject", "rootProjectName", "includeModules", "gradleProperties", "createDirectories");
        put(m, TargetType.GRADLE_PROJECT, ActionType.MODIFY, "dsl", "replacements", "addPlugins", "addRepositories", "removeDependencies", "addDependencies", "append", "addModules", "setGradleProperties");
        put(m, TargetType.GRADLE_PROJECT, ActionType.DELETE, "dsl", "deleteSettings", "ifExists");
        // JAVA_MODULE
        put(m, TargetType.JAVA_MODULE, ActionType.CREATE, "overwrite", "name", "imports", "open", "annotations", "javadoc", "markdownJavadoc", "requires", "exports", "opens", "uses", "provides", "directives");
        put(m, TargetType.JAVA_MODULE, ActionType.MODIFY, "preserveFormatting", "newName", "open", "annotations", "addAnnotations", "removeAnnotations", "javadoc", "markdownJavadoc", "addImports", "removeImports", "removeRequires", "removeExports", "removeOpens", "removeUses", "removeProvides", "removeDirectives", "addRequires", "addExports", "addOpens", "addUses", "addProvides", "addDirectives");
        put(m, TargetType.JAVA_MODULE, ActionType.DELETE, "ifExists");
        // JAVA_PACKAGE_INFO
        put(m, TargetType.JAVA_PACKAGE_INFO, ActionType.CREATE, "overwrite", "packageName", "imports", "annotations", "javadoc", "markdownJavadoc");
        put(m, TargetType.JAVA_PACKAGE_INFO, ActionType.MODIFY, "preserveFormatting", "packageName", "addImports", "removeImports", "annotations", "addAnnotations", "removeAnnotations", "javadoc", "markdownJavadoc", "removeUnusedImports");
        put(m, TargetType.JAVA_PACKAGE_INFO, ActionType.DELETE, "ifExists");
        // JAVA_TYPE
        putJava(m, TargetType.JAVA_TYPE, ActionType.CREATE, "overwrite", "topLevel", "ifNotExists", "packageName", "imports", "rawCode", "kind", "name", "typeParameters", "extendsTypes", "implementsTypes", "permitsTypes", "recordComponents", "enumConstants", "modifiers", "annotations", "javadoc", "markdownJavadoc", "members");
        putJava(m, TargetType.JAVA_TYPE, ActionType.MODIFY, "newName", "modifiers", "addModifiers", "removeModifiers", "annotations", "addAnnotations", "removeAnnotations", "extendsTypes", "addExtendsTypes", "removeExtendsTypes", "implementsTypes", "addImplementsTypes", "removeImplementsTypes", "permitsTypes", "addPermitsTypes", "removePermitsTypes", "typeParameters", "addTypeParameters", "removeTypeParameters", "javadoc", "markdownJavadoc");
        putJava(m, TargetType.JAVA_TYPE, ActionType.DELETE, "ifExists");
        // JAVA_IMPORT
        putJava(m, TargetType.JAVA_IMPORT, ActionType.CREATE, "importName", "isStatic", "wildcard", "isModule");
        putJava(m, TargetType.JAVA_IMPORT, ActionType.DELETE, "removeUnused", "importName", "isStatic", "wildcard", "isModule", "ifExists");
        // JAVA_FIELD
        putJava(m, TargetType.JAVA_FIELD, ActionType.CREATE, "type", "name", "initializer", "modifiers", "annotations", "javadoc", "markdownJavadoc", "ifNotExists");
        putJava(m, TargetType.JAVA_FIELD, ActionType.MODIFY, "newName", "type", "removeInitializer", "initializer", "modifiers", "addModifiers", "removeModifiers", "annotations", "addAnnotations", "removeAnnotations", "javadoc", "markdownJavadoc");
        putJava(m, TargetType.JAVA_FIELD, ActionType.DELETE, "ifExists");
        // JAVA_RECORD_COMPONENT
        putJava(m, TargetType.JAVA_RECORD_COMPONENT, ActionType.CREATE, "type", "name", "annotations", "finalModifier", "varArgs", "ifNotExists");
        putJava(m, TargetType.JAVA_RECORD_COMPONENT, ActionType.MODIFY, "newName", "type", "varArgs", "finalModifier", "annotations", "addAnnotations", "removeAnnotations");
        putJava(m, TargetType.JAVA_RECORD_COMPONENT, ActionType.DELETE, "ifExists");
        // JAVA_ENUM_CONSTANT
        putJava(m, TargetType.JAVA_ENUM_CONSTANT, ActionType.CREATE, "name", "arguments", "annotations", "classBody", "javadoc", "markdownJavadoc", "ifNotExists");
        putJava(m, TargetType.JAVA_ENUM_CONSTANT, ActionType.MODIFY, "newName", "arguments", "annotations", "addAnnotations", "removeAnnotations", "classBody", "javadoc", "markdownJavadoc");
        putJava(m, TargetType.JAVA_ENUM_CONSTANT, ActionType.DELETE, "ifExists");
        // JAVA_ANNOTATION_MEMBER
        putJava(m, TargetType.JAVA_ANNOTATION_MEMBER, ActionType.CREATE, "type", "name", "modifiers", "annotations", "defaultValue", "javadoc", "markdownJavadoc", "ifNotExists");
        putJava(m, TargetType.JAVA_ANNOTATION_MEMBER, ActionType.MODIFY, "newName", "type", "removeDefault", "defaultValue", "annotations", "addAnnotations", "removeAnnotations", "javadoc", "markdownJavadoc");
        putJava(m, TargetType.JAVA_ANNOTATION_MEMBER, ActionType.DELETE, "ifExists");
        // JAVA_INITIALIZER
        putJava(m, TargetType.JAVA_INITIALIZER, ActionType.CREATE, "static", "body");
        putJava(m, TargetType.JAVA_INITIALIZER, ActionType.MODIFY, "static", "body", "bodyReplacements");
        putJava(m, TargetType.JAVA_INITIALIZER, ActionType.DELETE, "static", "ifExists");
        // JAVA_CONSTRUCTOR
        putJava(m, TargetType.JAVA_CONSTRUCTOR, ActionType.CREATE, "compact", "modifiers", "annotations", "typeParameters", "parameters", "thrownExceptions", "body", "javadoc", "markdownJavadoc", "ifNotExists");
        putJava(m, TargetType.JAVA_CONSTRUCTOR, ActionType.MODIFY, "compact", "modifiers", "addModifiers", "removeModifiers", "annotations", "addAnnotations", "removeAnnotations", "typeParameters", "addTypeParameters", "removeTypeParameters", "parameters", "thrownExceptions", "addThrownExceptions", "removeThrownExceptions", "receiverParameter", "removeReceiverParameter", "body", "bodyReplacements", "javadoc", "markdownJavadoc");
        putJava(m, TargetType.JAVA_CONSTRUCTOR, ActionType.DELETE, "compact", "ifExists");
        // JAVA_METHOD
        putJava(m, TargetType.JAVA_METHOD, ActionType.CREATE, "name", "returnType", "modifiers", "annotations", "typeParameters", "parameters", "thrownExceptions", "abstract", "body", "javadoc", "markdownJavadoc", "ifNotExists");
        putJava(m, TargetType.JAVA_METHOD, ActionType.MODIFY, "newName", "returnType", "modifiers", "addModifiers", "removeModifiers", "annotations", "addAnnotations", "removeAnnotations", "typeParameters", "addTypeParameters", "removeTypeParameters", "parameters", "defaultArgs", "thrownExceptions", "addThrownExceptions", "removeThrownExceptions", "receiverParameter", "removeReceiverParameter", "removeBody", "body", "bodyReplacements", "javadoc", "markdownJavadoc");
        putJava(m, TargetType.JAVA_METHOD, ActionType.DELETE, "ifExists");
        // JAVA_PARAMETER
        putJava(m, TargetType.JAVA_PARAMETER, ActionType.CREATE, "type", "name", "annotations", "finalModifier", "varArgs", "varArgsAnnotations", "receiver", "ifNotExists");
        putJava(m, TargetType.JAVA_PARAMETER, ActionType.MODIFY, "receiver", "targetName", "newName", "type", "varArgs", "varArgsAnnotations", "finalModifier", "annotations", "addAnnotations", "removeAnnotations");
        putJava(m, TargetType.JAVA_PARAMETER, ActionType.DELETE, "receiver", "targetName", "ifExists");
        // JAVA_COMMENT (includes "static" for INITIALIZER scope)
        put(m, TargetType.JAVA_COMMENT, ActionType.CREATE, "preserveFormatting", "scope", "kind", "text", "statementMatch", "statementIndex", "compact", "static");
        put(m, TargetType.JAVA_COMMENT, ActionType.MODIFY, "preserveFormatting", "scope", "kind", "text", "statementMatch", "statementIndex", "compact", "static");
        put(m, TargetType.JAVA_COMMENT, ActionType.DELETE, "preserveFormatting", "scope", "statementMatch", "statementIndex", "compact", "static");
        // JAVA_STATEMENT (no moveToPackage / updateReferences — prevents package/path desync)
        putJavaStatement(m, ActionType.CREATE, "operation", "statementMatch", "statementIndex", "code", "resources", "catchTypes", "catchVariable", "catchBody", "catchClauses", "finallyBody", "compact", "convertExpressionToBlock", "allowBeforeSuper");
        putJavaStatement(m, ActionType.MODIFY, "operation", "statementMatch", "statementIndex", "code", "resources", "catchTypes", "catchVariable", "catchBody", "catchClauses", "finallyBody", "compact", "convertExpressionToBlock", "allowBeforeSuper");
        putJavaStatement(m, ActionType.DELETE, "operation", "statementMatch", "statementIndex", "compact", "convertExpressionToBlock");
        // JAVA_LOCAL_VARIABLE (full CRUD)
        putJava(m, TargetType.JAVA_LOCAL_VARIABLE, ActionType.CREATE, "type", "name", "initializer", "finalModifier", "annotations");
        putJava(m, TargetType.JAVA_LOCAL_VARIABLE, ActionType.MODIFY, "targetName", "type", "initializer", "removeInitializer", "newName", "finalModifier", "annotations", "addAnnotations", "removeAnnotations");
        putJava(m, TargetType.JAVA_LOCAL_VARIABLE, ActionType.DELETE, "targetName", "ifExists");
        // JAVA_CATCH_CLAUSE (full CRUD)
        putJava(m, TargetType.JAVA_CATCH_CLAUSE, ActionType.CREATE, "types", "exceptionVariable", "variable", "body", "finalModifier", "annotations");
        putJava(m, TargetType.JAVA_CATCH_CLAUSE, ActionType.MODIFY, "exceptionVariable", "types", "addExceptionTypes", "removeExceptionTypes", "newVariable", "body", "bodyReplacements", "finalModifier", "annotations", "addAnnotations", "removeAnnotations");
        putJava(m, TargetType.JAVA_CATCH_CLAUSE, ActionType.DELETE, "exceptionVariable", "ifExists");
        // JAVA_SWITCH_ENTRY (full CRUD + guard)
        putJava(m, TargetType.JAVA_SWITCH_ENTRY, ActionType.CREATE, "label", "guard", "code");
        putJava(m, TargetType.JAVA_SWITCH_ENTRY, ActionType.MODIFY, "label", "newLabel", "guard", "removeGuard", "code");
        putJava(m, TargetType.JAVA_SWITCH_ENTRY, ActionType.DELETE, "label", "ifExists");
        // JAVA_LAMBDA (full CRUD)
        putJava(m, TargetType.JAVA_LAMBDA, ActionType.CREATE, "type", "parameters", "body", "replaceExpression");
        putJava(m, TargetType.JAVA_LAMBDA, ActionType.MODIFY, "parameters", "body", "bodyReplacements", "convertToBlock", "convertToExpression", "voidReturn");
        putJava(m, TargetType.JAVA_LAMBDA, ActionType.DELETE, "removeStatement", "ifExists");
        // JAVA_LOCAL_TYPE (full CRUD)
        putJava(m, TargetType.JAVA_LOCAL_TYPE, ActionType.CREATE, "rawCode", "ifNotExists");
        putJava(m, TargetType.JAVA_LOCAL_TYPE, ActionType.MODIFY, "name", "rawCode", "newName", "modifiers", "addModifiers", "removeModifiers", "annotations", "addAnnotations", "removeAnnotations", "extendsTypes", "addExtendsTypes", "removeExtendsTypes", "implementsTypes", "addImplementsTypes", "removeImplementsTypes", "permitsTypes", "addPermitsTypes", "removePermitsTypes", "typeParameters", "addTypeParameters", "removeTypeParameters", "javadoc", "markdownJavadoc");
        putJava(m, TargetType.JAVA_LOCAL_TYPE, ActionType.DELETE, "name", "ifExists");
        return Collections.unmodifiableMap(m);
    }

    private static void put(Map<RuleKey, Set<String>> map, TargetType type, ActionType action, String... keys) {
        map.put(new RuleKey(type, action), Set.of(keys));
    }

    private static void putJava(Map<RuleKey, Set<String>> map, TargetType type, ActionType action, String... keys) {
        Set<String> all = new HashSet<>(JAVA_UNIT_KEYS);
        all.addAll(Arrays.asList(keys));
        map.put(new RuleKey(type, action), Collections.unmodifiableSet(all));
    }

    private static void putJavaStatement(Map<RuleKey, Set<String>> map, ActionType action, String... keys) {
        Set<String> all = new HashSet<>(JAVA_STATEMENT_UNIT_KEYS);
        all.addAll(Arrays.asList(keys));
        map.put(new RuleKey(TargetType.JAVA_STATEMENT, action), Collections.unmodifiableSet(all));
    }
}
