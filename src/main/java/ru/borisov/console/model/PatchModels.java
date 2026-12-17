package ru.borisov.console.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

public final class PatchModels {

    private PatchModels() {
    }

    public enum ActionType {
        CREATE, MODIFY, DELETE
    }

    public enum TargetType {
        SQL_FILE,
        YAML_FILE,
        JSON_FILE,
        PROPERTIES_FILE,
        CSV_FILE,
        TOML_FILE,
        XML_FILE,
        TEXT_FILE,
        MAVEN_PROJECT,
        GRADLE_PROJECT,
        JAVA_MODULE,
        JAVA_PACKAGE_INFO,
        JAVA_TYPE,
        JAVA_IMPORT,
        JAVA_FIELD,
        JAVA_RECORD_COMPONENT,
        JAVA_ENUM_CONSTANT,
        JAVA_ANNOTATION_MEMBER,
        JAVA_INITIALIZER,
        JAVA_CONSTRUCTOR,
        JAVA_METHOD,
        JAVA_PARAMETER,
        JAVA_COMMENT,
        JAVA_STATEMENT,
        JAVA_LOCAL_VARIABLE,
        JAVA_CATCH_CLAUSE,
        JAVA_SWITCH_ENTRY,
        JAVA_LAMBDA,
        JAVA_LOCAL_TYPE,
        FILE_MOVE,
        FILE_COPY,
        JAVA_PACKAGE
    }

    public enum JavaTypeKind {
        CLASS, INTERFACE, RECORD, ENUM, ANNOTATION
    }

    public enum PlacementStrategy {
        AFTER_MEMBER,
        BEFORE_MEMBER,
        FIRST_IN_BLOCK,
        LAST_IN_BLOCK,
        AT_INDEX,
        START,
        END
    }

    public enum BlockType {
        ENUM_CONSTANTS,
        PUBLIC_STATIC_FIELDS,
        STATIC_FIELDS,
        STATIC_INITIALIZERS,
        INSTANCE_FIELDS,
        INSTANCE_INITIALIZERS,
        CONSTRUCTORS,
        PUBLIC_STATIC_METHODS,
        STATIC_METHODS,
        PUBLIC_METHODS,
        PROTECTED_METHODS,
        PACKAGE_PRIVATE_METHODS,
        PRIVATE_METHODS,
        NESTED_PUBLIC_STATIC,
        NESTED_TYPES,
        CUSTOM_MODIFIERS
    }

    public enum StatementAction {
        INSERT_BEFORE,
        INSERT_AFTER,
        REPLACE,
        DELETE,
        PREPEND,
        APPEND,
        WRAP_TRY_CATCH
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class PatchDocument {
        public String schemaVersion;
        public String description;
        public Boolean preserveFormatting;
        public List<ChangeOperation> changes;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ChangeOperation {
        public String id;
        public ActionType action;
        public TargetType targetType;
        public String filePath;
        public TargetSpec target;
        public PlacementSpec placement;
        public Map<String, Object> payload;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TargetSpec {
        public String enclosingType;
        public String name;
        public String signature;
        public String parameterName;
        public Integer index;
        public String statementMatch;
        public Integer statementIndex;
        public String enumConstant;
        public String localType;
        public Integer anonymousClassIndex;
        public String variableName;
        public String exceptionVariable;
        public String switchLabel;
        public String lambdaContext;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class PlacementSpec {
        public PlacementStrategy strategy;
        public String anchor;
        public BlockType block;
        public List<String> blockModifiers;
        public Integer index;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TextReplacement {
        public String find;
        public String replace;
        public boolean regex;
        public boolean mustMatchOnce;
        public Integer occurrence;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ImportSpec {
        public String name;
        public boolean isStatic;
        public boolean wildcard;
        public boolean isModule;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ParameterSpec {
        public String type;
        public String name;
        public List<String> annotations;
        public boolean finalModifier;
        public boolean varArgs;
        public List<String> varArgsAnnotations;
        public boolean receiver;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class EnumConstantSpec {
        public String name;
        public List<String> arguments;
        public List<String> annotations;
        public String classBody;
        public String javadoc;
        public Boolean markdownJavadoc;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MemberSpec {
        // FIELD, METHOD, CONSTRUCTOR, COMPACT_CONSTRUCTOR, ANNOTATION_MEMBER, INITIALIZER, NESTED_TYPE
        public String memberType;
        public String rawCode;
        public List<String> modifiers;
        public List<String> annotations;
        public List<String> typeParameters;
        public String type;
        public String returnType;
        public String name;
        public String initializer;
        public List<ParameterSpec> parameters;
        public List<String> thrownExceptions;
        public String body;
        public Boolean isAbstract;
        public String javadoc;
        public Boolean markdownJavadoc;
        // для ANNOTATION_MEMBER
        public String defaultValue;
        // для INITIALIZER
        public Boolean staticInitializer;
        // для вложенных типов
        public JavaTypeKind kind;
        public List<String> extendsTypes;
        public List<String> implementsTypes;
        public List<String> permitsTypes;
        public List<ParameterSpec> recordComponents;
        public List<EnumConstantSpec> enumConstants;
        public List<MemberSpec> members;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CatchClauseSpec {
        public List<String> types;
        public String variable;
        public String body;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class StatementPatchSpec {
        public StatementAction operation;
        public String statementMatch;
        public Integer statementIndex;
        public String code;
        public List<String> resources;
        public List<String> catchTypes;
        public String catchVariable;
        public String catchBody;
        public List<CatchClauseSpec> catchClauses;
        public String finallyBody;
        public Boolean convertExpressionToBlock;
        public Boolean allowBeforeSuper;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MavenParentSpec {
        public String groupId;
        public String artifactId;
        public String version;
        public String relativePath;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MavenExclusionSpec {
        public String groupId;
        public String artifactId;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MavenDependencySpec {
        public String groupId;
        public String artifactId;
        public String version;
        public String scope;
        public String type;
        public String classifier;
        public Boolean optional;
        public List<MavenExclusionSpec> exclusions;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MavenRepositorySpec {
        public String id;
        public String name;
        public String url;
        public Boolean releasesEnabled;
        public Boolean snapshotsEnabled;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MavenPluginSpec {
        public String groupId;
        public String artifactId;
        public String version;
        public String configurationXml;
        public String executionsXml;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class GradlePluginSpec {
        public String id;
        public String version;
        public Boolean apply;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class GradleDependencySpec {
        // implementation, testImplementation, compileOnly, runtimeOnly, annotationProcessor, api
        public String configuration;
        public String group;
        public String name;
        public String version;
        // альтернатива: "org.slf4j:slf4j-api:2.0.16"
        public String notation;
        // для подпроектов: ":common"
        public String project;
        public Boolean platform;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class LineInsertSpec {
        public String anchor;
        public String content;
        public List<String> lines;
        public boolean regex;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ModuleRequiresSpec {
        public String name;
        public boolean transitive;
        public boolean staticModifier;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ModulePackageSpec {
        public String packageName;
        public List<String> to;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ModuleProvidesSpec {
        public String service;
        public List<String> with;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CsvColumnSpec {
        public String name;
        public String defaultValue;
        public Integer index;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CsvRowUpdateSpec {
        public Map<String, String> where;
        public Map<String, String> set;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class XmlAttrSpec {
        public String xpath;
        public String name;
        public String value;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class XmlAppendSpec {
        public String parentXpath;
        public String xml;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class OperationReport {
        public String id;
        public ActionType action;
        public TargetType targetType;
        public String filePath;
        public String summary;
        public List<String> warnings;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class FileChangeSummary {
        public String path;
        public String kind;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class VerifyResult {
        public String command;
        public int exitCode;
        public boolean timedOut;
        public String output;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class PatchExecutionReport {
        public boolean success;
        public boolean dryRun;
        public String projectRoot;
        public String patchFile;
        public List<OperationReport> operations;
        public List<FileChangeSummary> changedFiles;
        public List<String> diffLines;
        public VerifyResult verification;
        public String error;
    }
}
