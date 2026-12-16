package ru.borisov.console;

import com.github.javaparser.ParserConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.engine.PatchExecutor;
import ru.borisov.console.engine.PayloadValidator;
import ru.borisov.console.model.PatchModels.ActionType;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TargetSpec;
import ru.borisov.console.model.PatchModels.TargetType;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

class AdvancedTargetsAndFixesIntegrationTest {

    @TempDir
    Path tempRoot;

    @Test
    void shouldSupportIndexedLocalVarCatchSwitchExprLambdaLocalInterfaceInitBlockAndAnon() throws Exception {
        Path projectDir = tempRoot.resolve("adv-targets");
        Path javaFile = projectDir.resolve("src/main/java/demo/FeatureBox.java");
        Files.createDirectories(javaFile.getParent());
        Files.writeString(javaFile, """
            package demo;
            import java.util.function.IntUnaryOperator;
            public class FeatureBox {
                private int initVal;
                {
                    int k = 1;
                    this.initVal = k;
                }
                public Runnable makeRunner() {
                    return new Runnable() {
                        @Override
                        public void run() {
                            int x = 1;
                        }
                    };
                }
                public int demo(int a) {
                    int res = 0;
                    if (a > 0) {
                        int val = 1;
                        res += val;
                    } else {
                        int val = 2;
                        res += val;
                    }
                    try {
                        if (a == 99) throw new IllegalArgumentException();
                    } catch (IllegalArgumentException e) {
                        res += 1;
                    }
                    try {
                        if (a == 100) throw new IllegalStateException();
                    } catch (IllegalArgumentException e) {
                        res += 2;
                    }
                    int exprVal = switch (a) {
                        case 1 -> 100;
                        default -> 0;
                    };
                    res += exprVal;
                    IntUnaryOperator op1 = n -> n + 1;
                    IntUnaryOperator op2 = n -> n + 2;
                    res += op1.applyAsInt(1) + op2.applyAsInt(1);
                    switch (a) {
                        case 1:
                            return res + 10;
                        default:
                            return res;
                    }
                }
                public String localHost() {
                    return "host";
                }
            }
            """, StandardCharsets.UTF_8);
        Path patch = tempRoot.resolve("patch.json");
        Files.writeString(patch, """
            {
              "schemaVersion": "1.0",
              "changes": [
                {
                  "id": "mod-second-local-var",
                  "action": "MODIFY",
                  "targetType": "JAVA_LOCAL_VARIABLE",
                  "filePath": "src/main/java/demo/FeatureBox.java",
                  "target": { "enclosingType": "FeatureBox", "name": "demo", "variableName": "val", "index": 1 },
                  "payload": { "type": "long", "initializer": "20L", "newName": "val2" }
                },
                {
                  "id": "mod-second-catch",
                  "action": "MODIFY",
                  "targetType": "JAVA_CATCH_CLAUSE",
                  "filePath": "src/main/java/demo/FeatureBox.java",
                  "target": { "enclosingType": "FeatureBox", "name": "demo", "exceptionVariable": "e", "index": 1 },
                  "payload": { "addExceptionTypes": ["IllegalStateException", "IllegalArgumentException"] }
                },
                {
                  "id": "add-switch-expr-case",
                  "action": "CREATE",
                  "targetType": "JAVA_SWITCH_ENTRY",
                  "filePath": "src/main/java/demo/FeatureBox.java",
                  "target": { "enclosingType": "FeatureBox", "name": "demo", "index": 0 },
                  "payload": { "label": "2", "code": "{ yield 200; }" }
                },
                {
                  "id": "add-switch-stmt-case",
                  "action": "CREATE",
                  "targetType": "JAVA_SWITCH_ENTRY",
                  "filePath": "src/main/java/demo/FeatureBox.java",
                  "target": { "enclosingType": "FeatureBox", "name": "demo", "index": 1 },
                  "payload": { "label": "2", "code": "return res + 20;" }
                },
                {
                  "id": "mod-second-lambda",
                  "action": "MODIFY",
                  "targetType": "JAVA_LAMBDA",
                  "filePath": "src/main/java/demo/FeatureBox.java",
                  "target": { "enclosingType": "FeatureBox", "name": "demo", "lambdaContext": "op2" },
                  "payload": { "parameters": [{ "type": "int", "name": "n", "finalModifier": true }] }
                },
                {
                  "id": "add-local-interface",
                  "action": "CREATE",
                  "targetType": "JAVA_LOCAL_TYPE",
                  "filePath": "src/main/java/demo/FeatureBox.java",
                  "target": { "enclosingType": "FeatureBox", "name": "localHost" },
                  "placement": { "strategy": "START" },
                  "payload": { "rawCode": "interface Tag { String tag(); }" }
                },
                {
                  "id": "add-local-class",
                  "action": "CREATE",
                  "targetType": "JAVA_LOCAL_TYPE",
                  "filePath": "src/main/java/demo/FeatureBox.java",
                  "target": { "enclosingType": "FeatureBox", "name": "localHost" },
                  "placement": { "strategy": "AT_INDEX", "index": 1 },
                  "payload": { "rawCode": "class TagImpl implements Tag { public String tag() { return \\"local-ok\\"; } }" }
                },
                {
                  "id": "mod-init-block-var",
                  "action": "MODIFY",
                  "targetType": "JAVA_LOCAL_VARIABLE",
                  "filePath": "src/main/java/demo/FeatureBox.java",
                  "target": { "enclosingType": "FeatureBox", "name": "<init-block>", "index": 0, "variableName": "k" },
                  "payload": { "initializer": "42" }
                },
                {
                  "id": "mod-anon-local-var",
                  "action": "MODIFY",
                  "targetType": "JAVA_LOCAL_VARIABLE",
                  "filePath": "src/main/java/demo/FeatureBox.java",
                  "target": { "enclosingType": "FeatureBox", "anonymousClassIndex": 0, "name": "run", "variableName": "x" },
                  "payload": { "initializer": "77" }
                }
              ]
            }
            """, StandardCharsets.UTF_8);
        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);
        executor.execute(projectDir, patch, false, false);
        String updated = Files.readString(javaFile, StandardCharsets.UTF_8);
        assertTrue(updated.contains("int val = 1;"), "First val must remain intact");
        assertTrue(updated.contains("long val2 = 20L;"), "Second val must be modified");
        assertTrue(updated.contains("catch (IllegalArgumentException | IllegalStateException e)"));
        assertTrue(updated.contains("(final int n) -> n + 2"), "Second lambda must be modified");
        assertTrue(updated.contains("int k = 42;"), "Instance initializer local var must be modified");
        assertTrue(updated.contains("int x = 77;"), "Anonymous class local var must be modified");
        String runnableSrc = updated.replace("long val2 = 20L;\n            res += val;", "long val2 = 20L;\n            res += (int) val2;").replace("return \"host\";", "return new TagImpl().tag();");
        Files.writeString(javaFile, runnableSrc, StandardCharsets.UTF_8);
        Path out = tempRoot.resolve("classes");
        compileProject(projectDir, out);
        try (URLClassLoader cl = new URLClassLoader(new URL[] { out.toUri().toURL() })) {
            Class<?> cls = Class.forName("demo.FeatureBox", true, cl);
            Object box = cls.getConstructor().newInstance();
            // a=2 -> res=1 (if) + exprVal=200 + op1(1)=2 + op2(1)=3 + switchStmt(+20) = 226
            assertEquals(226, cls.getMethod("demo", int.class).invoke(box, 2));
            assertEquals("local-ok", cls.getMethod("localHost").invoke(box));
        }
    }

    @Test
    void shouldAllowPrependBeforeSuperInJava25() throws Exception {
        Path projectDir = tempRoot.resolve("java25-ctor");
        Path javaFile = projectDir.resolve("src/main/java/demo/Child.java");
        Files.createDirectories(javaFile.getParent());
        Files.writeString(javaFile, """
            package demo;
            public class Child extends Base {
                public Child(int x) {
                    super(x);
                }
            }
            class Base { Base(int x) {} }
            """, StandardCharsets.UTF_8);
        Path patch = tempRoot.resolve("before-super.json");
        Files.writeString(patch, """
            {
              "schemaVersion": "1.0",
              "changes": [
                {
                  "id": "prepend-before-super",
                  "action": "MODIFY",
                  "targetType": "JAVA_STATEMENT",
                  "filePath": "src/main/java/demo/Child.java",
                  "target": { "enclosingType": "Child", "name": "<init>", "signature": "(int)" },
                  "payload": {
                    "operation": "PREPEND",
                    "code": "if (x < 0) throw new IllegalArgumentException();",
                    "allowBeforeSuper": true
                  }
                }
              ]
            }
            """, StandardCharsets.UTF_8);
        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_25);
        executor.execute(projectDir, patch, false, false);
        String code = Files.readString(javaFile, StandardCharsets.UTF_8);
        assertTrue(code.indexOf("if (x < 0)") < code.indexOf("super(x);"), "Statement must be placed before super(x):\n" + code);
    }

    @Test
    void shouldValidateRequiredFieldsForNewJavaTargetsAndUpdateStringLiteralsSafely() throws Exception {
        PayloadValidator validator = new PayloadValidator();
        ChangeOperation badLocalType = new ChangeOperation();
        badLocalType.action = ActionType.CREATE;
        badLocalType.targetType = TargetType.JAVA_LOCAL_TYPE;
        badLocalType.filePath = "A.java";
        badLocalType.payload = Map.of();
        assertThrows(IllegalArgumentException.class, () -> validator.validate(badLocalType, "lt"));
        ChangeOperation badLocalVar = new ChangeOperation();
        badLocalVar.action = ActionType.MODIFY;
        badLocalVar.targetType = TargetType.JAVA_LOCAL_VARIABLE;
        badLocalVar.filePath = "A.java";
        badLocalVar.payload = Map.of("type", "long");
        assertThrows(IllegalArgumentException.class, () -> validator.validate(badLocalVar, "lv"));
        ChangeOperation badCatch = new ChangeOperation();
        badCatch.action = ActionType.MODIFY;
        badCatch.targetType = TargetType.JAVA_CATCH_CLAUSE;
        badCatch.filePath = "A.java";
        badCatch.payload = Map.of("addExceptionTypes", List.of("IOException"));
        assertThrows(IllegalArgumentException.class, () -> validator.validate(badCatch, "cc"));
        ChangeOperation badSwitchDel = new ChangeOperation();
        badSwitchDel.action = ActionType.DELETE;
        badSwitchDel.targetType = TargetType.JAVA_SWITCH_ENTRY;
        badSwitchDel.filePath = "A.java";
        badSwitchDel.payload = Map.of();
        assertThrows(IllegalArgumentException.class, () -> validator.validate(badSwitchDel, "sw"));
        Path proj = tempRoot.resolve("fqn-strings");
        Path oldCls = proj.resolve("src/main/java/com/old/OldClass.java");
        Path consumer = proj.resolve("src/main/java/com/app/Consumer.java");
        Files.createDirectories(oldCls.getParent());
        Files.createDirectories(consumer.getParent());
        Files.writeString(oldCls, "package com.old;\npublic class OldClass {}\n", StandardCharsets.UTF_8);
        Files.writeString(consumer, """
            package com.app;
            public class Consumer {
                public String a() { return "com.old.OldClass"; }
                public String b() { return "com.old.OldClassHelper"; }
                public Class<?> c() throws Exception { return Class.forName("com.old.OldClass"); }
            }
            """, StandardCharsets.UTF_8);
        Path renamePatch = tempRoot.resolve("rename.json");
        Files.writeString(renamePatch, """
            {
              "schemaVersion": "1.0",
              "changes": [
                {
                  "id": "move-old-class",
                  "action": "MODIFY",
                  "targetType": "JAVA_TYPE",
                  "filePath": "src/main/java/com/old/OldClass.java",
                  "target": { "enclosingType": "OldClass" },
                  "payload": { "newName": "NewClass", "moveToPackage": "com.moved" }
                }
              ]
            }
            """, StandardCharsets.UTF_8);
        new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21).execute(proj, renamePatch, false, false);
        String updatedConsumer = Files.readString(consumer, StandardCharsets.UTF_8);
        assertTrue(updatedConsumer.contains("\"com.moved.NewClass\""));
        assertTrue(updatedConsumer.contains("Class.forName(\"com.moved.NewClass\")"));
        assertTrue(updatedConsumer.contains("\"com.old.OldClassHelper\""), "Prefixed class name must not be corrupted");
    }

    private void compileProject(Path projectRoot, Path classesOutDir) throws IOException {
        Files.createDirectories(classesOutDir);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        List<Path> javaFiles;
        try (Stream<Path> walk = Files.walk(projectRoot)) {
            javaFiles = walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".java")).toList();
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(javaFiles);
            boolean ok = Boolean.TRUE.equals(compiler.getTask(null, fm, diagnostics, List.of("-d", classesOutDir.toString(), "--release", "21"), null, units).call());
            assertTrue(ok, () -> diagnostics.getDiagnostics().toString());
        }
    }
}
