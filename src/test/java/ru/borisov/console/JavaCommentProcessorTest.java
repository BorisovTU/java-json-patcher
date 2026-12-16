package ru.borisov.console.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ParserConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.model.PatchModels.ActionType;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TargetSpec;
import ru.borisov.console.model.PatchModels.TargetType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.*;

class JavaCommentProcessorTest {

    @TempDir
    Path tempRoot;

    private final AstHelper ast = new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper());

    private final JavaPatchProcessor javaPatchProcessor = new JavaPatchProcessor(ast, new PlacementResolver(ast));

    private final JavaCommentProcessor commentProcessor = new JavaCommentProcessor(ast, javaPatchProcessor);

    @Test
    void shouldAttachStatementCommentToInnermostMatchingStatementAndRespectStatementIndex() throws Exception {
        Path file = tempRoot.resolve("Flow.java");
        Files.writeString(file, """
            package demo;
            public class Flow {
                public int compute(boolean flag) {
                    if (flag) {
                        return 1;
                    }
                    return 2;
                }
            }
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation op = new ChangeOperation();
        op.action = ActionType.CREATE;
        op.targetType = TargetType.JAVA_COMMENT;
        op.filePath = "Flow.java";
        op.target = new TargetSpec();
        op.target.enclosingType = "Flow";
        op.target.name = "compute";
        op.target.signature = "(boolean)";
        op.payload = Map.of("scope", "STATEMENT", "kind", "LINE", "statementMatch", "return ", "statementIndex", 1, "text", "Ветка по умолчанию");
        commentProcessor.apply(file, op, ws);
        String out = ws.readString(file);
        assertFalse(out.contains("// Ветка по умолчанию\n    public int compute") || out.contains("compute(boolean flag) // Ветка по умолчанию"), "Comment must not attach to method BlockStmt");
        assertTrue(Pattern.compile("return 1;\\R\\s*}\\R\\s*// Ветка по умолчанию\\R\\s*return 2;").matcher(out).find(), "Comment must attach specifically to the second return statement:\n" + out);
    }

    @Test
    void shouldSupportStatementCommentInsideConstructorAndFileHeaderAndDelete() throws Exception {
        Path file = tempRoot.resolve("HeaderAndCtor.java");
        Files.writeString(file, """
            package demo;
            public class HeaderAndCtor {
                private final int x;
                public HeaderAndCtor(int x) {
                    this.x = x;
                }
            }
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation headerOp = new ChangeOperation();
        headerOp.action = ActionType.CREATE;
        headerOp.targetType = TargetType.JAVA_COMMENT;
        headerOp.filePath = "HeaderAndCtor.java";
        headerOp.payload = Map.of("scope", "FILE_HEADER", "kind", "BLOCK", "text", "Copyright 2026");
        commentProcessor.apply(file, headerOp, ws);
        assertTrue(ws.readString(file).contains("/* Copyright 2026 */"));
        ChangeOperation ctorStmtOp = new ChangeOperation();
        ctorStmtOp.action = ActionType.CREATE;
        ctorStmtOp.targetType = TargetType.JAVA_COMMENT;
        ctorStmtOp.filePath = "HeaderAndCtor.java";
        ctorStmtOp.target = new TargetSpec();
        ctorStmtOp.target.enclosingType = "HeaderAndCtor";
        ctorStmtOp.target.name = "<init>";
        ctorStmtOp.target.signature = "(int)";
        ctorStmtOp.payload = Map.of("scope", "STATEMENT", "kind", "LINE", "statementMatch", "this.x = x", "text", "Инициализация поля");
        commentProcessor.apply(file, ctorStmtOp, ws);
        assertTrue(Pattern.compile("// Инициализация поля\\R\\s+this\\.x = x;").matcher(ws.readString(file)).find());
        ChangeOperation deleteHeader = new ChangeOperation();
        deleteHeader.action = ActionType.DELETE;
        deleteHeader.targetType = TargetType.JAVA_COMMENT;
        deleteHeader.filePath = "HeaderAndCtor.java";
        deleteHeader.payload = Map.of("scope", "FILE_HEADER");
        commentProcessor.apply(file, deleteHeader, ws);
        assertFalse(ws.readString(file).contains("Copyright 2026"));
    }

    @Test
    void shouldSupportMarkdownJavadocCommentOnType() throws Exception {
        Path file = tempRoot.resolve("Doc.java");
        Files.writeString(file, "package demo;\npublic class Doc {}\n");
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation op = new ChangeOperation();
        op.action = ActionType.CREATE;
        op.targetType = TargetType.JAVA_COMMENT;
        op.filePath = "Doc.java";
        op.target = new TargetSpec();
        op.target.enclosingType = "Doc";
        op.payload = Map.of("scope", "TYPE", "kind", "MARKDOWN", "text", "Документация в формате Markdown");
        commentProcessor.apply(file, op, ws);
        String out = ws.readString(file);
        assertTrue(out.contains("/// Документация в формате Markdown"), () -> "Unexpected output:\n" + out);
    }

    @Test
    void shouldSupportCommentsOnStaticAndInstanceInitializers() throws Exception {
        Path file = tempRoot.resolve("InitDemo.java");
        Files.writeString(file, """
            package demo;
            public class InitDemo {
                static {
                    System.out.println("static-init");
                }
                {
                    System.out.println("instance-init");
                }
            }
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        // Комментарий на static initializer (scope = INITIALIZER)
        ChangeOperation staticInitOp = new ChangeOperation();
        staticInitOp.action = ActionType.CREATE;
        staticInitOp.targetType = TargetType.JAVA_COMMENT;
        staticInitOp.filePath = "InitDemo.java";
        staticInitOp.target = new TargetSpec();
        staticInitOp.target.enclosingType = "InitDemo";
        staticInitOp.target.index = 0;
        staticInitOp.payload = Map.of("scope", "INITIALIZER", "kind", "LINE", "text", "Static block");
        commentProcessor.apply(file, staticInitOp, ws);
        // Комментарий на instance initializer (target.name = "<init-block>")
        ChangeOperation instInitOp = new ChangeOperation();
        instInitOp.action = ActionType.CREATE;
        instInitOp.targetType = TargetType.JAVA_COMMENT;
        instInitOp.filePath = "InitDemo.java";
        instInitOp.target = new TargetSpec();
        instInitOp.target.enclosingType = "InitDemo";
        instInitOp.target.name = "<init-block>";
        instInitOp.target.index = 0;
        instInitOp.payload = Map.of("scope", "INITIALIZER", "kind", "BLOCK", "text", "Instance block");
        commentProcessor.apply(file, instInitOp, ws);
        // Комментарий на statement внутри instance initializer
        ChangeOperation stmtInInstInit = new ChangeOperation();
        stmtInInstInit.action = ActionType.CREATE;
        stmtInInstInit.targetType = TargetType.JAVA_COMMENT;
        stmtInInstInit.filePath = "InitDemo.java";
        stmtInInstInit.target = new TargetSpec();
        stmtInInstInit.target.enclosingType = "InitDemo";
        stmtInInstInit.target.name = "<init-block>";
        stmtInInstInit.target.index = 0;
        stmtInInstInit.payload = Map.of("scope", "STATEMENT", "kind", "LINE", "statementMatch", "instance-init", "text", "Логируем инициализацию экземпляра");
        commentProcessor.apply(file, stmtInInstInit, ws);
        String out = ws.readString(file);
        assertTrue(Pattern.compile("// Static block\\R\\s+static \\{").matcher(out).find());
        assertTrue(Pattern.compile("/\\* Instance block \\*/\\R\\s+\\{").matcher(out).find());
        assertTrue(Pattern.compile("// Логируем инициализацию экземпляра\\R\\s+System\\.out\\.println\\(\"instance-init\"\\);").matcher(out).find());
    }

    @Test
    void shouldSupportPackageCommentAndPreserveFormatting() throws Exception {
        Path file = tempRoot.resolve("package-info.java");
        Files.writeString(file, """
            // existing comment
            package com.demo;
            """, StandardCharsets.UTF_8);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation op = new ChangeOperation();
        op.action = ActionType.CREATE;
        op.targetType = TargetType.JAVA_COMMENT;
        op.filePath = "package-info.java";
        op.payload = Map.of("scope", "PACKAGE", "kind", "JAVADOC", "text", "Пакетная документация.", "preserveFormatting", true);
        commentProcessor.apply(file, op, ws);
        String out = ws.readString(file);
        assertTrue(out.contains("/**\n * Пакетная документация.\n */"));
        assertTrue(out.contains("// existing comment"));
    }

    @Test
    void shouldPreserveUnrelatedFormattingWhenAddingMethodAndStatementComments() throws Exception {
        Path file = tempRoot.resolve("CustomStyle.java");
        Files.writeString(file, "package demo;\n\n" + "public class CustomStyle {\n" + "  private int   weirdSpacing  =  42; // keep\n\n\n" + "  int compact(){return 1;}\n\n" + "  public int work() {\n" + "    return 2;\n" + "  }\n" + "}\n", StandardCharsets.UTF_8);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation methodDoc = new ChangeOperation();
        methodDoc.action = ActionType.CREATE;
        methodDoc.targetType = TargetType.JAVA_COMMENT;
        methodDoc.filePath = "CustomStyle.java";
        methodDoc.target = new TargetSpec();
        methodDoc.target.enclosingType = "CustomStyle";
        methodDoc.target.name = "work";
        methodDoc.target.signature = "()";
        methodDoc.payload = Map.of("scope", "METHOD", "kind", "JAVADOC", "text", "Документация метода", "preserveFormatting", true);
        commentProcessor.apply(file, methodDoc, ws);
        ChangeOperation stmtComment = new ChangeOperation();
        stmtComment.action = ActionType.CREATE;
        stmtComment.targetType = TargetType.JAVA_COMMENT;
        stmtComment.filePath = "CustomStyle.java";
        stmtComment.target = new TargetSpec();
        stmtComment.target.enclosingType = "CustomStyle";
        stmtComment.target.name = "work";
        stmtComment.target.signature = "()";
        stmtComment.payload = Map.of("scope", "STATEMENT", "kind", "LINE", "statementMatch", "return 2;", "text", "Результат", "preserveFormatting", true);
        commentProcessor.apply(file, stmtComment, ws);
        String out = ws.readString(file);
        assertTrue(out.contains("private int   weirdSpacing  =  42; // keep"), out);
        assertTrue(out.contains("int compact(){return 1;}"), out);
        assertTrue(out.contains("  /**\n   * Документация метода\n   */\n  public int work()"), out);
        assertTrue(out.contains("// Результат"), out);
        assertTrue(out.contains("return 2;"), out);
        assertDoesNotThrow(() -> ast.parseCompilationUnit(out, "CustomStyle.java"));
    }
}
