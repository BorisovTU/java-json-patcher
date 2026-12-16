package ru.borisov.console.engine;

import ru.borisov.console.model.PatchModels.ActionType;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TargetSpec;
import ru.borisov.console.model.PatchModels.TargetType;
import java.util.*;

public class PayloadValidator {

    private record RuleKey(TargetType targetType, ActionType action) {
    }

    private static final Set<String> JAVA_UNIT_KEYS = Set.of("preserveFormatting", "removeUnusedImports", "moveToPackage", "updateReferences");

    private static final Map<RuleKey, Set<String>> ALLOWED_KEYS = buildAllowedKeys();

    public void validate(ChangeOperation op, String stepLabel) {
        RuleKey key = new RuleKey(op.targetType, op.action);
        Set<String> allowed = ALLOWED_KEYS.get(key);
        if (allowed == null) {
            throw new IllegalArgumentException("[" + stepLabel + "] Unsupported action " + op.action + " for targetType " + op.targetType);
        }
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();
        for (String payloadKey : payload.keySet()) {
            if (!allowed.contains(payloadKey)) {
                throw new IllegalArgumentException("[" + stepLabel + "] Unknown payload key '" + payloadKey + "' for " + op.targetType + " " + op.action + ". Allowed keys: " + new TreeSet<>(allowed));
            }
        }
        validateRequiredFields(op, payload, stepLabel);
    }

    private void validateRequiredFields(ChangeOperation op, Map<String, Object> payload, String stepLabel) {
        TargetSpec target = op.target;
        switch(op.targetType) {
            case SQL_FILE ->
                {
                    if (op.action == ActionType.CREATE)
                        requireAnyKey(payload, stepLabel, "content");
                }
            case YAML_FILE ->
                {
                    if (op.action == ActionType.CREATE)
                        requireAnyKey(payload, stepLabel, "content", "data");
                }
            case PROPERTIES_FILE ->
                {
                    if (op.action == ActionType.CREATE)
                        requireAnyKey(payload, stepLabel, "content", "properties");
                }
            case CSV_FILE ->
                {
                    if (op.action == ActionType.CREATE)
                        requireAnyKey(payload, stepLabel, "content", "headers", "rows");
                }
            case TOML_FILE ->
                {
                    if (op.action == ActionType.CREATE)
                        requireAnyKey(payload, stepLabel, "content", "sections");
                }
            case XML_FILE ->
                {
                    if (op.action == ActionType.CREATE)
                        requireAnyKey(payload, stepLabel, "content");
                }
            case TEXT_FILE ->
                {
                    if (op.action == ActionType.CREATE)
                        requireAnyKey(payload, stepLabel, "content", "lines");
                }
            case FILE_MOVE, FILE_COPY ->
                requireKey(payload, stepLabel, "destination");
            case JAVA_PACKAGE ->
                {
                    if (op.action == ActionType.MODIFY) {
                        requireAnyKey(payload, stepLabel, "newPackage", "newName");
                    }
                }
            case MAVEN_PROJECT ->
                {
                    if (op.action == ActionType.CREATE) {
                        requireKey(payload, stepLabel, "artifactId");
                        if (!payload.containsKey("parent")) {
                            requireKey(payload, stepLabel, "groupId");
                        }
                    }
                }
            case JAVA_MODULE ->
                {
                    if (op.action == ActionType.CREATE)
                        requireKey(payload, stepLabel, "name");
                }
            case JAVA_PACKAGE_INFO ->
                {
                    if (op.action == ActionType.CREATE)
                        requireKey(payload, stepLabel, "packageName");
                }
            case JAVA_TYPE ->
                {
                    if (op.action == ActionType.CREATE && !payload.containsKey("rawCode")) {
                        requireKey(payload, stepLabel, "name");
                    }
                }
            case JAVA_IMPORT ->
                {
                    if (op.action == ActionType.CREATE) {
                        requireKey(payload, stepLabel, "importName");
                    } else if (op.action == ActionType.DELETE && !isTruthy(payload.get("removeUnused"))) {
                        requireKey(payload, stepLabel, "importName");
                    }
                }
            case JAVA_FIELD ->
                {
                    if (op.action == ActionType.CREATE) {
                        requireKey(payload, stepLabel, "type");
                        requireKey(payload, stepLabel, "name");
                    } else {
                        requireTargetName(target, stepLabel, op.targetType);
                    }
                }
            case JAVA_RECORD_COMPONENT ->
                {
                    if (op.action == ActionType.CREATE) {
                        requireKey(payload, stepLabel, "type");
                        requireKey(payload, stepLabel, "name");
                    } else if (target == null || ((target.name == null || target.name.isBlank()) && target.index == null)) {
                        throw new IllegalArgumentException("[" + stepLabel + "] JAVA_RECORD_COMPONENT " + op.action + " requires target.name or target.index");
                    }
                }
            case JAVA_ENUM_CONSTANT ->
                {
                    if (op.action == ActionType.CREATE) {
                        requireKey(payload, stepLabel, "name");
                    } else {
                        requireTargetName(target, stepLabel, op.targetType);
                    }
                }
            case JAVA_ANNOTATION_MEMBER ->
                {
                    if (op.action == ActionType.CREATE) {
                        requireKey(payload, stepLabel, "type");
                        requireKey(payload, stepLabel, "name");
                    } else {
                        requireTargetName(target, stepLabel, op.targetType);
                    }
                }
            case JAVA_METHOD ->
                {
                    if (op.action == ActionType.CREATE) {
                        requireKey(payload, stepLabel, "name");
                    } else {
                        requireTargetName(target, stepLabel, op.targetType);
                    }
                }
            case JAVA_PARAMETER ->
                {
                    if (op.action == ActionType.CREATE) {
                        requireKey(payload, stepLabel, "type");
                        if (!isTruthy(payload.get("receiver"))) {
                            requireKey(payload, stepLabel, "name");
                        }
                    }
                }
            case JAVA_COMMENT ->
                {
                    if (op.action == ActionType.CREATE || op.action == ActionType.MODIFY) {
                        requireKey(payload, stepLabel, "text");
                    }
                }
            case JAVA_STATEMENT ->
                requireKey(payload, stepLabel, "operation");
            case JAVA_LOCAL_VARIABLE ->
                {
                    if (op.action == ActionType.CREATE) {
                        requireKey(payload, stepLabel, "type");
                        requireKey(payload, stepLabel, "name");
                    } else {
                        boolean hasTargetVar = target != null && target.variableName != null && !target.variableName.isBlank();
                        Object payloadVar = payload.get("targetName");
                        boolean hasPayloadVar = payloadVar != null && !String.valueOf(payloadVar).isBlank();
                        if (!hasTargetVar && !hasPayloadVar) {
                            throw new IllegalArgumentException("[" + stepLabel + "] JAVA_LOCAL_VARIABLE requires target.variableName or payload.targetName");
                        }
                    }
                }
            case JAVA_CATCH_CLAUSE ->
                {
                    if (op.action != ActionType.CREATE) {
                        boolean hasTargetEx = target != null && target.exceptionVariable != null && !target.exceptionVariable.isBlank();
                        Object payloadEx = payload.get("exceptionVariable");
                        boolean hasPayloadEx = payloadEx != null && !String.valueOf(payloadEx).isBlank();
                        if (!hasTargetEx && !hasPayloadEx) {
                            throw new IllegalArgumentException("[" + stepLabel + "] JAVA_CATCH_CLAUSE requires target.exceptionVariable or payload.exceptionVariable");
                        }
                    }
                }
            case JAVA_SWITCH_ENTRY ->
                {
                    if (op.action == ActionType.DELETE || op.action == ActionType.MODIFY) {
                        boolean hasTargetLbl = target != null && target.switchLabel != null && !target.switchLabel.isBlank();
                        Object payloadLbl = payload.get("label");
                        boolean hasPayloadLbl = payloadLbl != null && !String.valueOf(payloadLbl).isBlank();
                        boolean hasStmtIdx = target != null && target.statementIndex != null;
                        if (!hasTargetLbl && !hasPayloadLbl && !hasStmtIdx) {
                            throw new IllegalArgumentException("[" + stepLabel + "] JAVA_SWITCH_ENTRY " + op.action + " requires target.switchLabel, payload.label, or target.statementIndex");
                        }
                    }
                }
            case JAVA_LAMBDA ->
                {
                    if (op.action == ActionType.CREATE) {
                        requireKey(payload, stepLabel, "body");
                    }
                }
            case JAVA_LOCAL_TYPE ->
                requireKey(payload, stepLabel, "rawCode");
            default ->
                {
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
        throw new IllegalArgumentException("[" + stepLabel + "] Payload requires one of keys: " + Arrays.toString(keys));
    }

    private void requireTargetName(TargetSpec target, String stepLabel, TargetType type) {
        if (target == null || target.name == null || target.name.isBlank()) {
            throw new IllegalArgumentException("[" + stepLabel + "] " + type + " requires target.name");
        }
    }

    private boolean isTruthy(Object val) {
        return val instanceof Boolean b ? b : val != null && Boolean.parseBoolean(String.valueOf(val));
    }

    private static Map<RuleKey, Set<String>> buildAllowedKeys() {
        Map<RuleKey, Set<String>> m = new HashMap<>();
        // SQL_FILE
        put(m, TargetType.SQL_FILE, ActionType.CREATE, "overwrite", "content");
        put(m, TargetType.SQL_FILE, ActionType.MODIFY, "content", "replacements", "append");
        put(m, TargetType.SQL_FILE, ActionType.DELETE);
        // YAML_FILE
        put(m, TargetType.YAML_FILE, ActionType.CREATE, "overwrite", "content", "data");
        put(m, TargetType.YAML_FILE, ActionType.MODIFY, "content", "replacements", "set", "merge", "appendToList", "remove");
        put(m, TargetType.YAML_FILE, ActionType.DELETE);
        // PROPERTIES_FILE
        put(m, TargetType.PROPERTIES_FILE, ActionType.CREATE, "overwrite", "content", "properties");
        put(m, TargetType.PROPERTIES_FILE, ActionType.MODIFY, "content", "replacements", "set", "remove");
        put(m, TargetType.PROPERTIES_FILE, ActionType.DELETE);
        // CSV_FILE
        put(m, TargetType.CSV_FILE, ActionType.CREATE, "overwrite", "delimiter", "content", "headers", "rows");
        put(m, TargetType.CSV_FILE, ActionType.MODIFY, "delimiter", "content", "replacements", "removeColumns", "renameColumns", "addColumns", "deleteRows", "updateRows", "addRows");
        put(m, TargetType.CSV_FILE, ActionType.DELETE);
        // TOML_FILE
        put(m, TargetType.TOML_FILE, ActionType.CREATE, "overwrite", "content", "sections");
        put(m, TargetType.TOML_FILE, ActionType.MODIFY, "content", "replacements", "set", "remove");
        put(m, TargetType.TOML_FILE, ActionType.DELETE);
        // XML_FILE
        put(m, TargetType.XML_FILE, ActionType.CREATE, "overwrite", "content", "namespaces", "namespaceAware");
        put(m, TargetType.XML_FILE, ActionType.MODIFY, "content", "replacements", "removeByXPath", "setText", "setAttributes", "appendXml", "namespaces", "namespaceAware");
        put(m, TargetType.XML_FILE, ActionType.DELETE);
        // TEXT_FILE
        put(m, TargetType.TEXT_FILE, ActionType.CREATE, "overwrite", "content", "lines");
        put(m, TargetType.TEXT_FILE, ActionType.MODIFY, "content", "replacements", "removeLinesMatching", "removeLinesRegex", "insertBefore", "insertAfter", "prepend", "append", "appendLines");
        put(m, TargetType.TEXT_FILE, ActionType.DELETE);
        // FILE_MOVE & FILE_COPY
        put(m, TargetType.FILE_MOVE, ActionType.CREATE, "destination", "overwrite", "updatePackage", "updateReferences");
        put(m, TargetType.FILE_MOVE, ActionType.MODIFY, "destination", "overwrite", "updatePackage", "updateReferences");
        put(m, TargetType.FILE_COPY, ActionType.CREATE, "destination", "overwrite", "updatePackage");
        put(m, TargetType.FILE_COPY, ActionType.MODIFY, "destination", "overwrite", "updatePackage");
        // JAVA_PACKAGE
        put(m, TargetType.JAVA_PACKAGE, ActionType.CREATE, "packageName", "createPackageInfo", "javadoc", "markdownJavadoc", "annotations");
        put(m, TargetType.JAVA_PACKAGE, ActionType.MODIFY, "oldPackage", "newPackage", "newName", "recursive", "includeTests", "updateReferences", "updateConfigs");
        put(m, TargetType.JAVA_PACKAGE, ActionType.DELETE, "packageName", "recursive", "includeTests");
        // MAVEN_PROJECT
        put(m, TargetType.MAVEN_PROJECT, ActionType.CREATE, "overwrite", "artifactId", "parent", "groupId", "version", "packaging", "name", "description", "modules", "javaVersion", "properties", "repositories", "dependencyManagement", "dependencies", "plugins", "createDirectories");
        put(m, TargetType.MAVEN_PROJECT, ActionType.MODIFY, "replacements", "version", "packaging", "name", "description", "setProperties", "removeProperties", "addModules", "removeModules", "addDependencies", "removeDependencies", "addPlugins", "removePlugins");
        put(m, TargetType.MAVEN_PROJECT, ActionType.DELETE);
        // GRADLE_PROJECT
        put(m, TargetType.GRADLE_PROJECT, ActionType.CREATE, "overwrite", "dsl", "plugins", "mainClass", "group", "version", "javaVersion", "repositories", "dependencies", "useJUnitPlatform", "extraScript", "isSubproject", "rootProjectName", "includeModules", "gradleProperties", "createDirectories");
        put(m, TargetType.GRADLE_PROJECT, ActionType.MODIFY, "dsl", "replacements", "addPlugins", "addRepositories", "removeDependencies", "addDependencies", "append", "addModules", "setGradleProperties");
        put(m, TargetType.GRADLE_PROJECT, ActionType.DELETE, "dsl", "deleteSettings");
        // JAVA_MODULE
        put(m, TargetType.JAVA_MODULE, ActionType.CREATE, "overwrite", "name", "imports", "open", "annotations", "javadoc", "markdownJavadoc", "requires", "exports", "opens", "uses", "provides", "directives");
        put(m, TargetType.JAVA_MODULE, ActionType.MODIFY, "preserveFormatting", "newName", "open", "annotations", "addAnnotations", "removeAnnotations", "javadoc", "markdownJavadoc", "addImports", "removeImports", "removeRequires", "removeExports", "removeOpens", "removeUses", "removeProvides", "removeDirectives", "addRequires", "addExports", "addOpens", "addUses", "addProvides", "addDirectives");
        put(m, TargetType.JAVA_MODULE, ActionType.DELETE);
        // JAVA_PACKAGE_INFO
        put(m, TargetType.JAVA_PACKAGE_INFO, ActionType.CREATE, "overwrite", "packageName", "imports", "annotations", "javadoc", "markdownJavadoc");
        put(m, TargetType.JAVA_PACKAGE_INFO, ActionType.MODIFY, "preserveFormatting", "packageName", "addImports", "removeImports", "annotations", "addAnnotations", "removeAnnotations", "javadoc", "markdownJavadoc", "removeUnusedImports");
        put(m, TargetType.JAVA_PACKAGE_INFO, ActionType.DELETE);
        // JAVA_TYPE
        putJava(m, TargetType.JAVA_TYPE, ActionType.CREATE, "overwrite", "topLevel", "ifNotExists", "packageName", "imports", "rawCode", "kind", "name", "typeParameters", "extendsTypes", "implementsTypes", "permitsTypes", "recordComponents", "enumConstants", "modifiers", "annotations", "javadoc", "markdownJavadoc", "members");
        putJava(m, TargetType.JAVA_TYPE, ActionType.MODIFY, "newName", "modifiers", "addModifiers", "removeModifiers", "annotations", "addAnnotations", "removeAnnotations", "extendsTypes", "addExtendsTypes", "removeExtendsTypes", "implementsTypes", "addImplementsTypes", "removeImplementsTypes", "permitsTypes", "addPermitsTypes", "removePermitsTypes", "typeParameters", "addTypeParameters", "removeTypeParameters", "javadoc", "markdownJavadoc");
        putJava(m, TargetType.JAVA_TYPE, ActionType.DELETE);
        // JAVA_IMPORT
        putJava(m, TargetType.JAVA_IMPORT, ActionType.CREATE, "importName", "isStatic", "wildcard", "isModule");
        putJava(m, TargetType.JAVA_IMPORT, ActionType.DELETE, "removeUnused", "importName", "isStatic", "wildcard", "isModule");
        // JAVA_FIELD
        putJava(m, TargetType.JAVA_FIELD, ActionType.CREATE, "type", "name", "initializer", "modifiers", "annotations", "javadoc", "markdownJavadoc", "ifNotExists");
        putJava(m, TargetType.JAVA_FIELD, ActionType.MODIFY, "newName", "type", "removeInitializer", "initializer", "modifiers", "addModifiers", "removeModifiers", "annotations", "addAnnotations", "removeAnnotations", "javadoc", "markdownJavadoc");
        putJava(m, TargetType.JAVA_FIELD, ActionType.DELETE);
        // JAVA_RECORD_COMPONENT
        putJava(m, TargetType.JAVA_RECORD_COMPONENT, ActionType.CREATE, "type", "name", "annotations", "finalModifier", "varArgs", "ifNotExists");
        putJava(m, TargetType.JAVA_RECORD_COMPONENT, ActionType.MODIFY, "newName", "type", "varArgs", "finalModifier", "annotations", "addAnnotations", "removeAnnotations");
        putJava(m, TargetType.JAVA_RECORD_COMPONENT, ActionType.DELETE);
        // JAVA_ENUM_CONSTANT
        putJava(m, TargetType.JAVA_ENUM_CONSTANT, ActionType.CREATE, "name", "arguments", "annotations", "classBody", "javadoc", "markdownJavadoc", "ifNotExists");
        putJava(m, TargetType.JAVA_ENUM_CONSTANT, ActionType.MODIFY, "newName", "arguments", "annotations", "addAnnotations", "removeAnnotations", "classBody", "javadoc", "markdownJavadoc");
        putJava(m, TargetType.JAVA_ENUM_CONSTANT, ActionType.DELETE);
        // JAVA_ANNOTATION_MEMBER
        putJava(m, TargetType.JAVA_ANNOTATION_MEMBER, ActionType.CREATE, "type", "name", "modifiers", "annotations", "defaultValue", "javadoc", "markdownJavadoc", "ifNotExists");
        putJava(m, TargetType.JAVA_ANNOTATION_MEMBER, ActionType.MODIFY, "newName", "type", "removeDefault", "defaultValue", "annotations", "addAnnotations", "removeAnnotations", "javadoc", "markdownJavadoc");
        putJava(m, TargetType.JAVA_ANNOTATION_MEMBER, ActionType.DELETE);
        // JAVA_INITIALIZER
        putJava(m, TargetType.JAVA_INITIALIZER, ActionType.CREATE, "static", "body");
        putJava(m, TargetType.JAVA_INITIALIZER, ActionType.MODIFY, "static", "body", "bodyReplacements");
        putJava(m, TargetType.JAVA_INITIALIZER, ActionType.DELETE, "static");
        // JAVA_CONSTRUCTOR
        putJava(m, TargetType.JAVA_CONSTRUCTOR, ActionType.CREATE, "compact", "modifiers", "annotations", "typeParameters", "parameters", "thrownExceptions", "body", "javadoc", "markdownJavadoc", "ifNotExists");
        putJava(m, TargetType.JAVA_CONSTRUCTOR, ActionType.MODIFY, "compact", "modifiers", "addModifiers", "removeModifiers", "annotations", "addAnnotations", "removeAnnotations", "typeParameters", "addTypeParameters", "removeTypeParameters", "parameters", "thrownExceptions", "addThrownExceptions", "removeThrownExceptions", "receiverParameter", "removeReceiverParameter", "body", "bodyReplacements", "javadoc", "markdownJavadoc");
        putJava(m, TargetType.JAVA_CONSTRUCTOR, ActionType.DELETE, "compact");
        // JAVA_METHOD
        putJava(m, TargetType.JAVA_METHOD, ActionType.CREATE, "name", "returnType", "modifiers", "annotations", "typeParameters", "parameters", "thrownExceptions", "abstract", "body", "javadoc", "markdownJavadoc", "ifNotExists");
        putJava(m, TargetType.JAVA_METHOD, ActionType.MODIFY, "newName", "returnType", "modifiers", "addModifiers", "removeModifiers", "annotations", "addAnnotations", "removeAnnotations", "typeParameters", "addTypeParameters", "removeTypeParameters", "parameters", "thrownExceptions", "addThrownExceptions", "removeThrownExceptions", "receiverParameter", "removeReceiverParameter", "removeBody", "body", "bodyReplacements", "javadoc", "markdownJavadoc");
        putJava(m, TargetType.JAVA_METHOD, ActionType.DELETE);
        // JAVA_PARAMETER
        putJava(m, TargetType.JAVA_PARAMETER, ActionType.CREATE, "type", "name", "annotations", "finalModifier", "varArgs", "varArgsAnnotations", "receiver", "ifNotExists");
        putJava(m, TargetType.JAVA_PARAMETER, ActionType.MODIFY, "receiver", "targetName", "newName", "type", "varArgs", "varArgsAnnotations", "finalModifier", "annotations", "addAnnotations", "removeAnnotations");
        putJava(m, TargetType.JAVA_PARAMETER, ActionType.DELETE, "receiver", "targetName");
        // JAVA_COMMENT
        put(m, TargetType.JAVA_COMMENT, ActionType.CREATE, "preserveFormatting", "scope", "kind", "text", "statementMatch", "statementIndex", "compact");
        put(m, TargetType.JAVA_COMMENT, ActionType.MODIFY, "preserveFormatting", "scope", "kind", "text", "statementMatch", "statementIndex", "compact");
        put(m, TargetType.JAVA_COMMENT, ActionType.DELETE, "preserveFormatting", "scope", "statementMatch", "statementIndex", "compact");
        // JAVA_STATEMENT
        putJava(m, TargetType.JAVA_STATEMENT, ActionType.CREATE, "operation", "statementMatch", "statementIndex", "code", "resources", "catchTypes", "catchVariable", "catchBody", "catchClauses", "finallyBody", "compact", "convertExpressionToBlock", "allowBeforeSuper");
        putJava(m, TargetType.JAVA_STATEMENT, ActionType.MODIFY, "operation", "statementMatch", "statementIndex", "code", "resources", "catchTypes", "catchVariable", "catchBody", "catchClauses", "finallyBody", "compact", "convertExpressionToBlock", "allowBeforeSuper");
        putJava(m, TargetType.JAVA_STATEMENT, ActionType.DELETE, "operation", "statementMatch", "statementIndex", "compact", "convertExpressionToBlock");
        // JAVA_LOCAL_VARIABLE (full CRUD)
        putJava(m, TargetType.JAVA_LOCAL_VARIABLE, ActionType.CREATE, "type", "name", "initializer", "finalModifier", "annotations");
        putJava(m, TargetType.JAVA_LOCAL_VARIABLE, ActionType.MODIFY, "targetName", "type", "initializer", "removeInitializer", "newName", "finalModifier", "annotations", "addAnnotations", "removeAnnotations");
        putJava(m, TargetType.JAVA_LOCAL_VARIABLE, ActionType.DELETE, "targetName");
        // JAVA_CATCH_CLAUSE (full CRUD)
        putJava(m, TargetType.JAVA_CATCH_CLAUSE, ActionType.CREATE, "types", "exceptionVariable", "variable", "body", "finalModifier", "annotations");
        putJava(m, TargetType.JAVA_CATCH_CLAUSE, ActionType.MODIFY, "exceptionVariable", "types", "addExceptionTypes", "removeExceptionTypes", "newVariable", "body", "bodyReplacements", "finalModifier", "annotations", "addAnnotations", "removeAnnotations");
        putJava(m, TargetType.JAVA_CATCH_CLAUSE, ActionType.DELETE, "exceptionVariable");
        // JAVA_SWITCH_ENTRY (full CRUD + guard)
        putJava(m, TargetType.JAVA_SWITCH_ENTRY, ActionType.CREATE, "label", "guard", "code");
        putJava(m, TargetType.JAVA_SWITCH_ENTRY, ActionType.MODIFY, "label", "newLabel", "guard", "removeGuard", "code");
        putJava(m, TargetType.JAVA_SWITCH_ENTRY, ActionType.DELETE, "label");
        // JAVA_LAMBDA (full CRUD)
        putJava(m, TargetType.JAVA_LAMBDA, ActionType.CREATE, "type", "parameters", "body", "replaceExpression");
        putJava(m, TargetType.JAVA_LAMBDA, ActionType.MODIFY, "parameters", "body", "bodyReplacements", "convertToBlock", "convertToExpression", "voidReturn");
        putJava(m, TargetType.JAVA_LAMBDA, ActionType.DELETE, "removeStatement");
        // JAVA_LOCAL_TYPE
        putJava(m, TargetType.JAVA_LOCAL_TYPE, ActionType.CREATE, "rawCode");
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
}
