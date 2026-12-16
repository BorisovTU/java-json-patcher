package ru.borisov.console;

import org.junit.jupiter.api.Test;
import ru.borisov.console.engine.PayloadValidator;
import ru.borisov.console.model.PatchModels.ActionType;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TargetSpec;
import ru.borisov.console.model.PatchModels.TargetType;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PayloadValidatorTest {

    private final PayloadValidator validator = new PayloadValidator();

    @Test
    void shouldRejectTypoInPayloadKey() {
        ChangeOperation op = new ChangeOperation();
        op.action = ActionType.CREATE;
        op.targetType = TargetType.JAVA_METHOD;
        op.filePath = "A.java";
        op.payload = Map.of(
                "name", "foo",
                "modifers", List.of("public") // опечатка
        );

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> validator.validate(op, "step-1"));
        assertTrue(ex.getMessage().contains("Unknown payload key 'modifers'"));
    }

    @Test
    void shouldRejectUnsupportedActionForJavaImportModify() {
        ChangeOperation op = new ChangeOperation();
        op.action = ActionType.MODIFY;
        op.targetType = TargetType.JAVA_IMPORT;
        op.filePath = "A.java";
        op.payload = Map.of("importName", "java.util.List");

        assertThrows(IllegalArgumentException.class, () -> validator.validate(op, "step-1"));
    }

    @Test
    void shouldRejectMissingRequiredFields() {
        ChangeOperation missingMavenArtifact = new ChangeOperation();
        missingMavenArtifact.action = ActionType.CREATE;
        missingMavenArtifact.targetType = TargetType.MAVEN_PROJECT;
        missingMavenArtifact.filePath = "pom.xml";
        missingMavenArtifact.payload = Map.of("groupId", "com.demo");
        assertThrows(IllegalArgumentException.class, () -> validator.validate(missingMavenArtifact, "mvn"));

        ChangeOperation missingFieldTarget = new ChangeOperation();
        missingFieldTarget.action = ActionType.MODIFY;
        missingFieldTarget.targetType = TargetType.JAVA_FIELD;
        missingFieldTarget.filePath = "A.java";
        missingFieldTarget.payload = Map.of("type", "int");
        assertThrows(IllegalArgumentException.class, () -> validator.validate(missingFieldTarget, "fld"));

        ChangeOperation missingStmtOperation = new ChangeOperation();
        missingStmtOperation.action = ActionType.MODIFY;
        missingStmtOperation.targetType = TargetType.JAVA_STATEMENT;
        missingStmtOperation.filePath = "A.java";
        missingStmtOperation.payload = Map.of("code", "return;");
        assertThrows(IllegalArgumentException.class, () -> validator.validate(missingStmtOperation, "stmt"));
    }

    @Test
    void shouldAcceptValidSpecialCases() {
        // MAVEN_PROJECT с parent без groupId
        ChangeOperation childPom = new ChangeOperation();
        childPom.action = ActionType.CREATE;
        childPom.targetType = TargetType.MAVEN_PROJECT;
        childPom.filePath = "sub/pom.xml";
        childPom.payload = Map.of(
                "artifactId", "sub-module",
                "parent", Map.of("groupId", "com.demo", "artifactId", "root", "version", "1.0.0")
        );
        assertDoesNotThrow(() -> validator.validate(childPom, "child-pom"));

        // JAVA_IMPORT DELETE с removeUnused=true без importName
        ChangeOperation rmUnused = new ChangeOperation();
        rmUnused.action = ActionType.DELETE;
        rmUnused.targetType = TargetType.JAVA_IMPORT;
        rmUnused.filePath = "A.java";
        rmUnused.payload = Map.of("removeUnused", true);
        assertDoesNotThrow(() -> validator.validate(rmUnused, "rm-unused"));

        // JAVA_PARAMETER CREATE с receiver=true без name
        ChangeOperation receiverParam = new ChangeOperation();
        receiverParam.action = ActionType.CREATE;
        receiverParam.targetType = TargetType.JAVA_PARAMETER;
        receiverParam.filePath = "A.java";
        receiverParam.target = new TargetSpec();
        receiverParam.target.enclosingType = "A";
        receiverParam.target.name = "m";
        receiverParam.payload = Map.of("receiver", true, "type", "A");
        assertDoesNotThrow(() -> validator.validate(receiverParam, "recv"));
    }

    @Test
    void shouldAcceptExtendedJavaPayloadKeys() {
        ChangeOperation enumConst = new ChangeOperation();
        enumConst.action = ActionType.CREATE;
        enumConst.targetType = TargetType.JAVA_ENUM_CONSTANT;
        enumConst.filePath = "E.java";
        enumConst.payload = Map.of("name", "ONE", "javadoc", "Doc", "markdownJavadoc", true);
        assertDoesNotThrow(() -> validator.validate(enumConst, "enum-md"));

        ChangeOperation stmtTryRes = new ChangeOperation();
        stmtTryRes.action = ActionType.MODIFY;
        stmtTryRes.targetType = TargetType.JAVA_STATEMENT;
        stmtTryRes.filePath = "S.java";
        stmtTryRes.payload = Map.of(
                "operation", "WRAP_TRY_CATCH",
                "statementMatch", "read()",
                "resources", List.of("var in = open()"),
                "catchClauses", List.of(Map.of("types", List.of("IOException"), "variable", "e", "body", "{}")),
                "convertExpressionToBlock", true
        );
        assertDoesNotThrow(() -> validator.validate(stmtTryRes, "stmt-try"));

        ChangeOperation modModule = new ChangeOperation();
        modModule.action = ActionType.MODIFY;
        modModule.targetType = TargetType.JAVA_MODULE;
        modModule.filePath = "module-info.java";
        modModule.payload = Map.of(
                "preserveFormatting", true,
                "javadoc", "Module docs",
                "markdownJavadoc", true,
                "removeDirectives", List.of("exports com.foo to com.bar")
        );
        assertDoesNotThrow(() -> validator.validate(modModule, "mod-info"));

        ChangeOperation modMethodParams = new ChangeOperation();
        modMethodParams.action = ActionType.MODIFY;
        modMethodParams.targetType = TargetType.JAVA_METHOD;
        modMethodParams.filePath = "M.java";
        modMethodParams.target = new TargetSpec();
        modMethodParams.target.name = "run";
        modMethodParams.payload = Map.of(
                "parameters", List.of(Map.of("type", "String", "name", "arg")),
                "updateReferences", true
        );
        assertDoesNotThrow(() -> validator.validate(modMethodParams, "method-params"));

        ChangeOperation modImport = new ChangeOperation();
        modImport.action = ActionType.CREATE;
        modImport.targetType = TargetType.JAVA_IMPORT;
        modImport.filePath = "M.java";
        modImport.payload = Map.of("importName", "java.base", "isModule", true);
        assertDoesNotThrow(() -> validator.validate(modImport, "module-import"));

        ChangeOperation varArgsParam = new ChangeOperation();
        varArgsParam.action = ActionType.CREATE;
        varArgsParam.targetType = TargetType.JAVA_PARAMETER;
        varArgsParam.filePath = "M.java";
        varArgsParam.payload = Map.of(
                "type", "String",
                "name", "items",
                "varArgs", true,
                "varArgsAnnotations", List.of("@NotNull")
        );
        assertDoesNotThrow(() -> validator.validate(varArgsParam, "varargs-ann"));

        ChangeOperation commentPreserve = new ChangeOperation();
        commentPreserve.action = ActionType.CREATE;
        commentPreserve.targetType = TargetType.JAVA_COMMENT;
        commentPreserve.filePath = "M.java";
        commentPreserve.payload = Map.of("preserveFormatting", true, "scope", "PACKAGE", "text", "Pkg doc");
        assertDoesNotThrow(() -> validator.validate(commentPreserve, "comment-pkg"));

        ChangeOperation pkgPreserve = new ChangeOperation();
        pkgPreserve.action = ActionType.MODIFY;
        pkgPreserve.targetType = TargetType.JAVA_PACKAGE_INFO;
        pkgPreserve.filePath = "package-info.java";
        pkgPreserve.payload = Map.of("preserveFormatting", true, "javadoc", "Updated");
        assertDoesNotThrow(() -> validator.validate(pkgPreserve, "pkg-preserve"));
    }

    @Test
    void shouldAcceptPreserveFormattingForFileOpsAndJavaPackageAndRejectOnNonJavaFiles() {
        ChangeOperation fileMove = new ChangeOperation();
        fileMove.action = ActionType.MODIFY;
        fileMove.targetType = TargetType.FILE_MOVE;
        fileMove.filePath = "src/main/java/a/A.java";
        fileMove.payload = Map.of("destination", "src/main/java/b/A.java", "preserveFormatting", true);
        assertDoesNotThrow(() -> validator.validate(fileMove, "file-move"));

        ChangeOperation fileCopy = new ChangeOperation();
        fileCopy.action = ActionType.CREATE;
        fileCopy.targetType = TargetType.FILE_COPY;
        fileCopy.filePath = "src/main/java/a/A.java";
        fileCopy.payload = Map.of("destination", "src/main/java/b/ACopy.java", "preserveFormatting", true);
        assertDoesNotThrow(() -> validator.validate(fileCopy, "file-copy"));

        ChangeOperation pkgMove = new ChangeOperation();
        pkgMove.action = ActionType.MODIFY;
        pkgMove.targetType = TargetType.JAVA_PACKAGE;
        pkgMove.filePath = "src/main/java/a";
        pkgMove.payload = Map.of("oldPackage", "a", "newPackage", "b", "preserveFormatting", true);
        assertDoesNotThrow(() -> validator.validate(pkgMove, "pkg-move"));

        ChangeOperation sqlWithPreserve = new ChangeOperation();
        sqlWithPreserve.action = ActionType.MODIFY;
        sqlWithPreserve.targetType = TargetType.SQL_FILE;
        sqlWithPreserve.filePath = "V1.sql";
        sqlWithPreserve.payload = Map.of("append", "SELECT 1;", "preserveFormatting", true);
        assertThrows(IllegalArgumentException.class, () -> validator.validate(sqlWithPreserve, "sql-preserve"));
    }
}
