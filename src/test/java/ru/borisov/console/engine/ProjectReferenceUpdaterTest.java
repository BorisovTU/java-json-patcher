package ru.borisov.console.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TargetSpec;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProjectReferenceUpdaterTest {

    @TempDir
    Path tempRoot;

    @Test
    void shouldUpdateStringLiteralsContainingFqn() throws Exception {
        Path consumerFile = tempRoot.resolve("src/main/java/com/app/Consumer.java");
        java.nio.file.Files.createDirectories(consumerFile.getParent());
        java.nio.file.Files.writeString(consumerFile, """
            package com.app;
            public class Consumer {
            public void doSomething() {
            String className = "com.old.OldClass";
            try {
            Class.forName("com.old.OldClass");
            } catch (Exception e) {}
            }
            }
            """);
        Path oldClassFile = tempRoot.resolve("src/main/java/com/old/OldClass.java");
        java.nio.file.Files.createDirectories(oldClassFile.getParent());
        java.nio.file.Files.writeString(oldClassFile, """
            package com.old;
            public class OldClass {}
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation op = new ChangeOperation();
        op.action = ru.borisov.console.model.PatchModels.ActionType.MODIFY;
        op.targetType = ru.borisov.console.model.PatchModels.TargetType.JAVA_TYPE;
        op.filePath = "src/main/java/com/old/OldClass.java";
        op.target = new TargetSpec();
        op.target.enclosingType = "OldClass";
        op.payload = java.util.Map.of("newName", "NewClass", "moveToPackage", "com.new");
        ProjectReferenceUpdater updater = new ProjectReferenceUpdater(new AstHelper(com.github.javaparser.ParserConfiguration.LanguageLevel.JAVA_21, new com.fasterxml.jackson.databind.ObjectMapper()));
        updater.updateReferences(tempRoot, ws, "com.old.OldClass", "com.new.NewClass");
        ws.commit();
        String updatedContent = java.nio.file.Files.readString(consumerFile);
        assertTrue(updatedContent.contains("\"com.new.NewClass\""), "String literal should be updated to new FQN");
        assertTrue(updatedContent.contains("Class.forName(\"com.new.NewClass\")"), "Class.forName string should be updated");
        assertFalse(updatedContent.contains("\"com.old.OldClass\""), "Old FQN string literal should be removed");
    }

    @Test
    void shouldResolveStagedTypesAndIgnoreDeletedDiskTypesWithWorkspaceAwareTypeSolver() throws Exception {
        Path staleFile = tempRoot.resolve("src/main/java/com/old/Stale.java");
        Path baseFile = tempRoot.resolve("src/main/java/com/demo/Base.java");
        Files.createDirectories(staleFile.getParent());
        Files.createDirectories(baseFile.getParent());
        Files.writeString(staleFile, "package com.old;\npublic class Stale { public void legacy() {} }\n", StandardCharsets.UTF_8);
        Files.writeString(baseFile, "package com.demo;\npublic class Base {}\n", StandardCharsets.UTF_8);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ws.delete(staleFile);
        ws.writeString(baseFile, "package com.demo;\npublic class Base {\n    public void ping() {}\n}\n");
        Path newHelperFile = tempRoot.resolve("src/main/java/com/demo/NewHelper.java");
        ws.writeString(newHelperFile, "package com.demo;\npublic class NewHelper {\n    public static class Nested {}\n    public int compute(int x) { return x + 1; }\n}\n");
        Path subFile = tempRoot.resolve("src/main/java/com/app/Sub.java");
        ws.writeString(subFile, "package com.app;\nimport com.demo.Base;\npublic class Sub extends Base {\n    public void call() { this.ping(); }\n}\n");
        JavaParser parser = SymbolSolverSupport.createParserWithSymbolSolver(tempRoot, ParserConfiguration.LanguageLevel.JAVA_21, ws);
        try {
            CompilationUnit subCu = SymbolSolverSupport.parseQuietly(parser, ws.readString(subFile)).orElseThrow();
            MethodCallExpr pingCall = subCu.findFirst(MethodCallExpr.class).orElseThrow();
            ResolvedMethodDeclaration resolved = pingCall.resolve();
            assertEquals("com.demo.Base", resolved.declaringType().getQualifiedName());
            assertEquals("ping", resolved.getName());
            CompilationUnit nestedUser = SymbolSolverSupport.parseQuietly(parser, "package com.app; class U { com.demo.NewHelper.Nested ref; }").orElseThrow();
            ClassOrInterfaceType nestedType = nestedUser.findFirst(ClassOrInterfaceType.class).orElseThrow();
            assertEquals("com.demo.NewHelper.Nested", nestedType.resolve().asReferenceType().getQualifiedName());
            CompilationUnit staleUser = SymbolSolverSupport.parseQuietly(parser, "package com.app; class V { com.old.Stale ref; }").orElseThrow();
            ClassOrInterfaceType staleType = staleUser.findFirst(ClassOrInterfaceType.class).orElseThrow();
            assertThrows(RuntimeException.class, staleType::resolve);
        } finally {
            SymbolSolverSupport.clearCaches();
        }
        ProjectReferenceUpdater updater = new ProjectReferenceUpdater(new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper()));
        List<Path> updated = updater.updateMethodReferences(tempRoot, ws, "com.demo.Base", "ping", "pong", "()", null, null);
        assertTrue(updated.contains(subFile.toAbsolutePath().normalize()));
        assertTrue(ws.readString(subFile).contains("this.pong();"));
    }

    @Test
    void shouldPreserveFormattingWithLexicalPreservingPrinterDuringRefactoring() throws Exception {
        Path oldBoxFile = tempRoot.resolve("src/main/java/com/old/OldBox.java");
        Path consumerFile = tempRoot.resolve("src/main/java/com/app/Consumer.java");
        Files.createDirectories(oldBoxFile.getParent());
        Files.createDirectories(consumerFile.getParent());
        Files.writeString(oldBoxFile, "package com.old;\npublic class OldBox {\n    public int oldValue() { return 1; }\n}\n", StandardCharsets.UTF_8);
        Files.writeString(consumerFile, "package com.app;\n\n" + "import com.old.OldBox;\n\n" + "/**\n" + " * Использует {@link OldBox#oldValue}.\n" + " */\n" + "public class Consumer {\n" + "  private final int   keepSpacing  =  1; // keep inline\n" + "  private OldBox box;\n\n\n" + "  void compact(){int a=1;int b=2;}\n\n" + "  public int read() {\n" + "    OldBox local = box;\n" + "    return local.oldValue();\n" + "  }\n" + "}\n", StandardCharsets.UTF_8);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ProjectReferenceUpdater updater = new ProjectReferenceUpdater(new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper()));
        updater.updateMethodReferences(tempRoot, ws, "com.old.OldBox", "oldValue", "newValue", "()", null, null);
        updater.updateReferences(tempRoot, ws, "com.old.OldBox", "com.moved.NewBox");
        String updated = ws.readString(consumerFile);
        assertTrue(updated.contains("import com.moved.NewBox;"), updated);
        assertTrue(updated.contains("private NewBox box;"), updated);
        assertTrue(updated.contains("NewBox local = box;"), updated);
        assertTrue(updated.contains("return local.newValue();"), updated);
        assertTrue(updated.contains("{@link NewBox#newValue}"), updated);
        assertTrue(updated.contains("private final int   keepSpacing  =  1; // keep inline"), updated);
        assertTrue(updated.contains("void compact(){int a=1;int b=2;}"), updated);
        assertTrue(updated.contains("private NewBox box;\n\n\n  void compact()"), updated);
    }
}
