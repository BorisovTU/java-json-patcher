package ru.borisov.console.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.AnnotationDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.model.PatchModels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class JavaPatchProcessorTest {

    @TempDir
    Path tempRoot;

    private final AstHelper ast = new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper());

    private final JavaPatchProcessor processor = new JavaPatchProcessor(ast, new PlacementResolver(ast));

    private final AstHelper ast25 = new AstHelper(ParserConfiguration.LanguageLevel.JAVA_25, new ObjectMapper());

    private final JavaPatchProcessor processor25 = new JavaPatchProcessor(ast25, new PlacementResolver(ast25));

    @Test
    void shouldCreateWithStaticImportGenericConstructorAndSecondTopLevelType() throws Exception {
        Path file = tempRoot.resolve("src/main/java/com/demo/Sample.java");
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation createOp = new ChangeOperation();
        createOp.action = ActionType.CREATE;
        createOp.targetType = TargetType.JAVA_TYPE;
        createOp.filePath = "src/main/java/com/demo/Sample.java";
        createOp.payload = Map.of("kind", "CLASS", "packageName", "com.demo", "imports", List.of("static java.util.Objects.requireNonNull"), "modifiers", List.of("public"), "name", "Sample", "members", List.of(Map.of("memberType", "CONSTRUCTOR", "modifiers", List.of("public"), "typeParameters", List.of("T"), "parameters", List.of(Map.of("type", "T", "name", "arg")), "body", "{ requireNonNull(arg); }")));
        processor.apply(file, createOp, ws);
        ChangeOperation addSecondTopLevel = new ChangeOperation();
        addSecondTopLevel.action = ActionType.CREATE;
        addSecondTopLevel.targetType = TargetType.JAVA_TYPE;
        addSecondTopLevel.filePath = "src/main/java/com/demo/Sample.java";
        addSecondTopLevel.payload = Map.of("topLevel", true, "kind", "CLASS", "name", "SampleSupport");
        processor.apply(file, addSecondTopLevel, ws);
        String code = ws.readString(file);
        assertTrue(code.contains("import static java.util.Objects.requireNonNull;"));
        assertTrue(code.contains("public <T> Sample(T arg)"));
        assertTrue(code.contains("class SampleSupport {"));
    }

    @Test
    void shouldSplitMultiVariableFieldWhenModifyingTypeOrModifiers() throws Exception {
        Path file = tempRoot.resolve("Holder.java");
        Files.writeString(file, """
            package demo;
            public class Holder {
                @Deprecated
                private int a = 1, b = 2;
            }
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation modField = new ChangeOperation();
        modField.action = ActionType.MODIFY;
        modField.targetType = TargetType.JAVA_FIELD;
        modField.filePath = "Holder.java";
        modField.target = new TargetSpec();
        modField.target.enclosingType = "Holder";
        modField.target.name = "b";
        modField.payload = Map.of("type", "long", "addModifiers", List.of("final"));
        processor.apply(file, modField, ws);
        String result = ws.readString(file);
        assertTrue(result.contains("private int a = 1;"));
        assertTrue(result.contains("private final long b = 2;"));
    }

    @Test
    void shouldUpdateImplementsPermitsThrownExceptionsIncrementally() throws Exception {
        Path file = tempRoot.resolve("Node.java");
        Files.writeString(file, """
            package demo;
            import java.io.Serializable;
            public sealed class Node implements Serializable permits LeafA {
                public void work() throws IllegalStateException {}
            }
            final class LeafA extends Node {}
            final class LeafB extends Node {}
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation modType = new ChangeOperation();
        modType.action = ActionType.MODIFY;
        modType.targetType = TargetType.JAVA_TYPE;
        modType.filePath = "Node.java";
        modType.target = new TargetSpec();
        modType.target.enclosingType = "Node";
        modType.payload = Map.of("addPermitsTypes", List.of("LeafB"), "removeImplementsTypes", List.of("Serializable"), "addImplementsTypes", List.of("Cloneable"));
        processor.apply(file, modType, ws);
        ChangeOperation modMethod = new ChangeOperation();
        modMethod.action = ActionType.MODIFY;
        modMethod.targetType = TargetType.JAVA_METHOD;
        modMethod.filePath = "Node.java";
        modMethod.target = new TargetSpec();
        modMethod.target.enclosingType = "Node";
        modMethod.target.name = "work";
        modMethod.payload = Map.of("removeThrownExceptions", List.of("IllegalStateException"), "addThrownExceptions", List.of("java.io.IOException"));
        processor.apply(file, modMethod, ws);
        String code = ws.readString(file);
        assertTrue(code.contains("implements Cloneable"));
        assertFalse(code.contains("implements Serializable"));
        assertTrue(code.contains("permits LeafA, LeafB"));
        assertTrue(code.contains("throws java.io.IOException"));
    }

    @Test
    void shouldMovePackageRenameFileAndUpdateReferencesAcrossProject() throws Exception {
        Path oldFile = tempRoot.resolve("src/main/java/com/old/Foo.java");
        Files.createDirectories(oldFile.getParent());
        Files.writeString(oldFile, """
            package com.old;
            public class Foo {
                public Foo() {}
            }
            class Helper {}
            """, StandardCharsets.UTF_8);
        Path consumerFile = tempRoot.resolve("src/main/java/com/app/Consumer.java");
        Files.createDirectories(consumerFile.getParent());
        Files.writeString(consumerFile, """
            package com.app;
            import com.old.Foo;
            public class Consumer {
                private Foo foo = new Foo();
            }
            """, StandardCharsets.UTF_8);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation op = new ChangeOperation();
        op.action = ActionType.MODIFY;
        op.targetType = TargetType.JAVA_TYPE;
        op.filePath = "src/main/java/com/old/Foo.java";
        op.target = new TargetSpec();
        op.target.enclosingType = "Foo";
        op.payload = Map.of("newName", "Bar", "moveToPackage", "com.moved.v2");
        String msg = processor.apply(tempRoot, oldFile, op, ws);
        ws.commit();
        assertTrue(msg.contains("updated references in 1 file(s)"));
        Path expectedNewFile = tempRoot.resolve("src/main/java/com/moved/v2/Bar.java");
        assertFalse(Files.exists(oldFile));
        assertTrue(Files.exists(expectedNewFile));
        String content = Files.readString(expectedNewFile, StandardCharsets.UTF_8);
        assertTrue(content.contains("package com.moved.v2;"));
        assertTrue(content.contains("public class Bar"));
        assertTrue(content.contains("public Bar()"));
        assertTrue(content.contains("class Helper"));
        String consumerContent = Files.readString(consumerFile, StandardCharsets.UTF_8);
        assertTrue(consumerContent.contains("import com.moved.v2.Bar;"));
        assertTrue(consumerContent.contains("private Bar foo = new Bar();"));
    }

    @Test
    void shouldSkipDuplicateMembersWhenIfNotExistsIsTrue() throws Exception {
        Path file = tempRoot.resolve("Idempotent.java");
        Files.writeString(file, """
            package demo;
            public class Idempotent {
                private int count = 1;
                public void ping() {}
            }
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation dupField = new ChangeOperation();
        dupField.action = ActionType.CREATE;
        dupField.targetType = TargetType.JAVA_FIELD;
        dupField.filePath = "Idempotent.java";
        dupField.target = new TargetSpec();
        dupField.target.enclosingType = "Idempotent";
        dupField.payload = Map.of("ifNotExists", true, "type", "int", "name", "count");
        String fieldRes = processor.apply(file, dupField, ws);
        assertTrue(fieldRes.startsWith("SKIPPED"));
        ChangeOperation dupMethod = new ChangeOperation();
        dupMethod.action = ActionType.CREATE;
        dupMethod.targetType = TargetType.JAVA_METHOD;
        dupMethod.filePath = "Idempotent.java";
        dupMethod.target = new TargetSpec();
        dupMethod.target.enclosingType = "Idempotent";
        dupMethod.payload = Map.of("ifNotExists", true, "name", "ping", "returnType", "void");
        String methodRes = processor.apply(file, dupMethod, ws);
        assertTrue(methodRes.startsWith("SKIPPED"));
    }

    @Test
    void shouldSupportReceiverParameterAndVarArgsAnnotations() throws Exception {
        Path file = tempRoot.resolve("Recv.java");
        Files.writeString(file, """
            package demo;
            public class Recv {
                public void handle(int x) {}
            }
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation addReceiver = new ChangeOperation();
        addReceiver.action = ActionType.CREATE;
        addReceiver.targetType = TargetType.JAVA_PARAMETER;
        addReceiver.filePath = "Recv.java";
        addReceiver.target = new TargetSpec();
        addReceiver.target.enclosingType = "Recv";
        addReceiver.target.name = "handle";
        addReceiver.payload = Map.of("receiver", true, "type", "Recv", "name", "this");
        processor.apply(file, addReceiver, ws);
        ChangeOperation addVarArgs = new ChangeOperation();
        addVarArgs.action = ActionType.CREATE;
        addVarArgs.targetType = TargetType.JAVA_PARAMETER;
        addVarArgs.filePath = "Recv.java";
        addVarArgs.target = new TargetSpec();
        addVarArgs.target.enclosingType = "Recv";
        addVarArgs.target.name = "handle";
        addVarArgs.payload = Map.of("type", "String", "name", "tags", "varArgs", true, "varArgsAnnotations", List.of("@NotNull"));
        processor.apply(file, addVarArgs, ws);
        String code = ws.readString(file);
        assertTrue(code.contains("Recv this") && code.contains("int x") && code.contains("@NotNull") && code.contains("tags"));
    }

    @Test
    void shouldCreateNativeMethodsArrayInitializersAndBulkParameters() throws Exception {
        Path file = tempRoot.resolve("NativeAndArrays.java");
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation createClass = new ChangeOperation();
        createClass.action = ActionType.CREATE;
        createClass.targetType = TargetType.JAVA_TYPE;
        createClass.filePath = "NativeAndArrays.java";
        createClass.payload = Map.of("kind", "CLASS", "packageName", "demo", "modifiers", List.of("public"), "name", "NativeAndArrays", "members", List.of(Map.of("memberType", "FIELD", "modifiers", List.of("private", "final"), "type", "int[]", "name", "nums", "initializer", "{1, 2, 3}"), Map.of("memberType", "METHOD", "modifiers", List.of("public", "native"), "returnType", "void", "name", "callNative")));
        processor.apply(file, createClass, ws);
        ChangeOperation createNativeOp = new ChangeOperation();
        createNativeOp.action = ActionType.CREATE;
        createNativeOp.targetType = TargetType.JAVA_METHOD;
        createNativeOp.filePath = "NativeAndArrays.java";
        createNativeOp.target = new TargetSpec();
        createNativeOp.target.enclosingType = "NativeAndArrays";
        createNativeOp.payload = Map.of("modifiers", List.of("private", "native"), "returnType", "int", "name", "compute", "parameters", List.of(Map.of("type", "int", "name", "a")));
        processor.apply(file, createNativeOp, ws);
        ChangeOperation bulkParams = new ChangeOperation();
        bulkParams.action = ActionType.MODIFY;
        bulkParams.targetType = TargetType.JAVA_METHOD;
        bulkParams.filePath = "NativeAndArrays.java";
        bulkParams.target = new TargetSpec();
        bulkParams.target.enclosingType = "NativeAndArrays";
        bulkParams.target.name = "compute";
        bulkParams.payload = Map.of("parameters", List.of(Map.of("type", "long", "name", "x"), Map.of("type", "String", "name", "y")));
        processor.apply(file, bulkParams, ws);
        CompilationUnit parsed = ast.parseCompilationUnit(ws.readString(file), "NativeAndArrays.java");
        var cls = parsed.getClassByName("NativeAndArrays").orElseThrow();
        assertInstanceOf(ArrayInitializerExpr.class, cls.getFieldByName("nums").orElseThrow().getVariable(0).getInitializer().orElseThrow());
        MethodDeclaration callNative = cls.getMethodsByName("callNative").get(0);
        assertTrue(callNative.isNative());
        assertTrue(callNative.getBody().isEmpty(), "Native method must not have a body");
        MethodDeclaration compute = cls.getMethodsByName("compute").get(0);
        assertTrue(compute.getBody().isEmpty());
        assertEquals(2, compute.getParameters().size());
        assertEquals("long", compute.getParameter(0).getTypeAsString());
        assertEquals("y", compute.getParameter(1).getNameAsString());
        // Аннотация с array defaultValue {"a", "b"}
        Path annFile = tempRoot.resolve("Tags.java");
        ChangeOperation createAnn = new ChangeOperation();
        createAnn.action = ActionType.CREATE;
        createAnn.targetType = TargetType.JAVA_TYPE;
        createAnn.filePath = "Tags.java";
        createAnn.payload = Map.of("kind", "ANNOTATION", "packageName", "demo", "modifiers", List.of("public"), "name", "Tags", "members", List.of(Map.of("memberType", "ANNOTATION_MEMBER", "type", "String[]", "name", "value", "defaultValue", "{\"a\", \"b\"}")));
        processor.apply(annFile, createAnn, ws);
        CompilationUnit annCu = ast.parseCompilationUnit(ws.readString(annFile), "Tags.java");
        AnnotationDeclaration ad = annCu.getAnnotationDeclarationByName("Tags").orElseThrow();
        assertInstanceOf(ArrayInitializerExpr.class, ad.getMember(0).asAnnotationMemberDeclaration().getDefaultValue().orElseThrow());
    }

    @Test
    void shouldPatchMembersInsideEnumConstantLocalClassAndAnonymousClass() throws Exception {
        Path file = tempRoot.resolve("ComplexTargets.java");
        Files.writeString(file, """
            package demo;
            public class ComplexTargets {
                public enum Mode {
                    FAST {
                        public int factor() { return 2; }
                    };
                    public abstract int factor();
                }
            
                public Runnable make() {
                    class LocalHelper {
                        public String label() { return "local"; }
                    }
                    return new Runnable() {
                        @Override
                        public void run() {}
                    };
                }
            }
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        // 1. Добавление поля внутрь enum constant FAST
        ChangeOperation enumBodyField = new ChangeOperation();
        enumBodyField.action = ActionType.CREATE;
        enumBodyField.targetType = TargetType.JAVA_FIELD;
        enumBodyField.filePath = "ComplexTargets.java";
        enumBodyField.target = new TargetSpec();
        enumBodyField.target.enclosingType = "ComplexTargets.Mode";
        enumBodyField.target.enumConstant = "FAST";
        enumBodyField.payload = Map.of("modifiers", List.of("private", "final"), "type", "int", "name", "scale", "initializer", "10");
        processor.apply(file, enumBodyField, ws);
        // 2. Модификация метода внутри локального класса LocalHelper
        ChangeOperation localMethodMod = new ChangeOperation();
        localMethodMod.action = ActionType.MODIFY;
        localMethodMod.targetType = TargetType.JAVA_METHOD;
        localMethodMod.filePath = "ComplexTargets.java";
        localMethodMod.target = new TargetSpec();
        localMethodMod.target.enclosingType = "ComplexTargets";
        localMethodMod.target.localType = "LocalHelper";
        localMethodMod.target.name = "label";
        localMethodMod.payload = Map.of("body", "{ return \"updated-local\"; }");
        processor.apply(file, localMethodMod, ws);
        // 3. Добавление поля в анонимный класс Runnable
        ChangeOperation anonField = new ChangeOperation();
        anonField.action = ActionType.CREATE;
        anonField.targetType = TargetType.JAVA_FIELD;
        anonField.filePath = "ComplexTargets.java";
        anonField.target = new TargetSpec();
        anonField.target.enclosingType = "ComplexTargets";
        anonField.target.anonymousClassIndex = 0;
        anonField.payload = Map.of("modifiers", List.of("private"), "type", "int", "name", "runs", "initializer", "0");
        processor.apply(file, anonField, ws);
        String out = ws.readString(file);
        assertTrue(out.contains("private final int scale = 10;"));
        assertTrue(out.contains("return \"updated-local\";"));
        assertTrue(out.contains("private int runs = 0;"));
    }

    @Test
    void shouldSupportModuleImportsAndCompactSourceFilesInJava25() throws Exception {
        Path file = tempRoot.resolve("CompactApp.java");
        Files.writeString(file, """
            void main() {
                System.out.println("hello");
            }
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation addModuleImport = new ChangeOperation();
        addModuleImport.action = ActionType.CREATE;
        addModuleImport.targetType = TargetType.JAVA_IMPORT;
        addModuleImport.filePath = "CompactApp.java";
        addModuleImport.payload = Map.of("importName", "java.base", "isModule", true);
        processor25.apply(file, addModuleImport, ws);
        ChangeOperation addField = new ChangeOperation();
        addField.action = ActionType.CREATE;
        addField.targetType = TargetType.JAVA_FIELD;
        addField.filePath = "CompactApp.java";
        addField.target = new TargetSpec();
        addField.target.enclosingType = "<compact>";
        addField.payload = Map.of("modifiers", List.of("private"), "type", "String", "name", "greeting", "initializer", "\"hi\"");
        processor25.apply(file, addField, ws);
        String code = ws.readString(file);
        assertTrue(code.contains("import module java.base;"));
        assertTrue(code.contains("private String greeting = \"hi\";"));
        ChangeOperation delModuleImport = new ChangeOperation();
        delModuleImport.action = ActionType.DELETE;
        delModuleImport.targetType = TargetType.JAVA_IMPORT;
        delModuleImport.filePath = "CompactApp.java";
        delModuleImport.payload = Map.of("importName", "java.base", "isModule", true);
        processor25.apply(file, delModuleImport, ws);
        assertFalse(ws.readString(file).contains("import module java.base;"));
    }
}
