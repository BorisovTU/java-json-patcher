package ru.borisov.console;

import com.github.javaparser.ParserConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.engine.PatchExecutor;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

class RefactoringAndPatternMatchingIntegrationTest {

    @TempDir
    Path tempRoot;

    @Test
    void shouldCommentNestedContainersPruneEmptyDirsAndCleanBackupsOnRollback() throws Exception {
        Path projectDir = tempRoot.resolve("comment-and-ws");
        Path oldJava = projectDir.resolve("src/main/java/com/old/Sample.java");
        Files.createDirectories(oldJava.getParent());
        Files.writeString(oldJava, """
            package com.old;
            public class Sample {
                public enum Mode {
                    FAST {
                        public int weight = 1;
                    };
                }
                public Runnable make() {
                    class LocalBox {
                        public void ping() {}
                    }
                    return new Runnable() {
                        @Override
                        public void run() {}
                    };
                }
            }
            """, StandardCharsets.UTF_8);
        Path patch = tempRoot.resolve("comments-move.json");
        Files.writeString(patch, """
            {
              "schemaVersion": "1.0",
              "changes": [
                {
                  "id": "comment-enum-const-field",
                  "action": "CREATE",
                  "targetType": "JAVA_COMMENT",
                  "filePath": "src/main/java/com/old/Sample.java",
                  "target": { "enclosingType": "Sample.Mode", "enumConstant": "FAST", "name": "weight" },
                  "payload": { "scope": "FIELD", "kind": "LINE", "text": "Fast weight" }
                },
                {
                  "id": "comment-local-method",
                  "action": "CREATE",
                  "targetType": "JAVA_COMMENT",
                  "filePath": "src/main/java/com/old/Sample.java",
                  "target": { "enclosingType": "Sample", "localType": "LocalBox", "name": "ping" },
                  "payload": { "scope": "METHOD", "kind": "LINE", "text": "Local ping" }
                },
                {
                  "id": "comment-anon-method",
                  "action": "CREATE",
                  "targetType": "JAVA_COMMENT",
                  "filePath": "src/main/java/com/old/Sample.java",
                  "target": { "enclosingType": "Sample", "anonymousClassIndex": 0, "name": "run" },
                  "payload": { "scope": "METHOD", "kind": "LINE", "text": "Anon run" }
                },
                {
                  "id": "move-to-new-pkg",
                  "action": "MODIFY",
                  "targetType": "JAVA_TYPE",
                  "filePath": "src/main/java/com/old/Sample.java",
                  "target": { "enclosingType": "Sample" },
                  "payload": { "moveToPackage": "com.moved" }
                }
              ]
            }
            """, StandardCharsets.UTF_8);
        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);
        executor.execute(projectDir, patch, false, false);
        Path movedJava = projectDir.resolve("src/main/java/com/moved/Sample.java");
        assertTrue(Files.exists(movedJava));
        assertFalse(Files.exists(projectDir.resolve("src/main/java/com/old")), "Empty package dir must be pruned");
        String code = Files.readString(movedJava, StandardCharsets.UTF_8);
        assertTrue(code.contains("// Fast weight"));
        assertTrue(code.contains("// Local ping"));
        assertTrue(code.contains("// Anon run"));
        Path failingBackupPatch = tempRoot.resolve("fail-bak.json");
        Files.writeString(failingBackupPatch, """
            {
              "schemaVersion": "1.0",
              "changes": [
                {
                  "id": "touch-sample",
                  "action": "CREATE",
                  "targetType": "JAVA_FIELD",
                  "filePath": "src/main/java/com/moved/Sample.java",
                  "target": { "enclosingType": "Sample" },
                  "payload": { "modifiers": ["private"], "type": "int", "name": "tmp" }
                }
              ]
            }
            """, StandardCharsets.UTF_8);
        assertThrows(RuntimeException.class, () -> executor.execute(projectDir, failingBackupPatch, false, true, "exit 1"));
        assertFalse(Files.exists(Path.of(movedJava + ".bak")), ".bak must be cleaned up on rollback");
    }

    @Test
    void shouldFixGenericFqnNestedWildcardFileMoveAndMemberRenameWithSymbolSolver() throws Exception {
        Path projectDir = tempRoot.resolve("refactor-proj");
        Path boxFile = projectDir.resolve("src/main/java/com/old/Box.java");
        Path svcFile = projectDir.resolve("src/main/java/com/old/BoxService.java");
        Path consumerFile = projectDir.resolve("src/main/java/com/app/Consumer.java");
        Path cfgFile = projectDir.resolve("src/main/resources/application.yaml");
        Path pomFile = projectDir.resolve("pom.xml");
        Files.createDirectories(boxFile.getParent());
        Files.createDirectories(consumerFile.getParent());
        Files.createDirectories(cfgFile.getParent());
        Files.writeString(boxFile, """
            package com.old;
            public class Box<T> {
                public static class Entry {}
                public int count = 1;
                public T getValue() { return null; }
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(svcFile, """
            package com.old;
            import java.util.function.Supplier;
            public class BoxService extends Box<String> {
                public int read(Box<String> b) {
                    int count = 99;
                    Supplier<String> s = this::getValue;
                    return b.count + count + (s.get() == null ? 0 : 1);
                }
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(consumerFile, """
            package com.app;
            import com.old.*;
            public class Consumer {
                private com.old.Box<String> fqnGeneric = new com.old.Box<>();
                private com.old.Box.Entry nested = new com.old.Box.Entry();
                private Box<String> wildcardRef;
                public int use(Box<String> b) {
                    return b.count;
                }
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(cfgFile, "app:\n  box-class: com.old.Box\n", StandardCharsets.UTF_8);
        Files.writeString(pomFile, "<project><properties><main.class>com.old.Box</main.class></properties></project>\n", StandardCharsets.UTF_8);
        Path patch = tempRoot.resolve("refactor.json");
        Files.writeString(patch, """
            {
              "schemaVersion": "1.0",
              "changes": [
                {
                  "id": "rename-box-field",
                  "action": "MODIFY",
                  "targetType": "JAVA_FIELD",
                  "filePath": "src/main/java/com/old/Box.java",
                  "target": { "enclosingType": "Box", "name": "count" },
                  "payload": { "newName": "totalCount" }
                },
                {
                  "id": "rename-box-method",
                  "action": "MODIFY",
                  "targetType": "JAVA_METHOD",
                  "filePath": "src/main/java/com/old/Box.java",
                  "target": { "enclosingType": "Box", "name": "getValue", "signature": "()" },
                  "payload": { "newName": "fetchValue" }
                },
                {
                  "id": "move-rename-box",
                  "action": "MODIFY",
                  "targetType": "JAVA_TYPE",
                  "filePath": "src/main/java/com/old/Box.java",
                  "target": { "enclosingType": "Box" },
                  "payload": { "newName": "Crate", "moveToPackage": "com.moved" }
                },
                {
                  "id": "copy-cfg",
                  "action": "CREATE",
                  "targetType": "FILE_COPY",
                  "filePath": "src/main/resources/application.yaml",
                  "payload": { "destination": "src/main/resources/application-backup.yaml" }
                },
                {
                  "id": "move-cfg",
                  "action": "MODIFY",
                  "targetType": "FILE_MOVE",
                  "filePath": "src/main/resources/application-backup.yaml",
                  "payload": { "destination": "config/app.yaml" }
                }
              ]
            }
            """, StandardCharsets.UTF_8);
        new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21).execute(projectDir, patch, false, false);
        String consumerSrc = Files.readString(consumerFile, StandardCharsets.UTF_8);
        assertTrue(consumerSrc.contains("com.moved.Crate<String> fqnGeneric"), consumerSrc);
        assertTrue(consumerSrc.contains("com.moved.Crate.Entry nested"), consumerSrc);
        assertTrue(consumerSrc.contains("import com.moved.Crate;"), consumerSrc);
        assertTrue(consumerSrc.contains("Crate<String> wildcardRef"), consumerSrc);
        assertTrue(consumerSrc.contains("b.totalCount"), consumerSrc);
        String svcSrc = Files.readString(svcFile, StandardCharsets.UTF_8);
        assertTrue(svcSrc.contains("int count = 99;"), "Shadowed local var must not be renamed:\n" + svcSrc);
        assertTrue(svcSrc.contains("return b.totalCount + count"), svcSrc);
        assertTrue(svcSrc.contains("this::fetchValue"), svcSrc);
        assertTrue(Files.readString(cfgFile, StandardCharsets.UTF_8).contains("com.moved.Crate"));
        assertTrue(Files.readString(pomFile, StandardCharsets.UTF_8).contains("com.moved.Crate"));
        assertTrue(Files.exists(projectDir.resolve("config/app.yaml")));
        assertFalse(Files.exists(projectDir.resolve("src/main/resources/application-backup.yaml")));
        compileProject(projectDir, tempRoot.resolve("out-refactor"));
    }

    @Test
    void shouldMoveWholePackageAndUpdateModuleInfoAndConfigs() throws Exception {
        Path projectDir = tempRoot.resolve("pkg-move");
        Path modInfo = projectDir.resolve("src/main/java/module-info.java");
        Path svc = projectDir.resolve("src/main/java/com/legacy/api/Greeter.java");
        Path impl = projectDir.resolve("src/main/java/com/legacy/api/impl/GreeterImpl.java");
        Path caller = projectDir.resolve("src/main/java/com/app/Runner.java");
        Path props = projectDir.resolve("src/main/resources/application.properties");
        Path spi = projectDir.resolve("src/main/resources/META-INF/services/com.legacy.api.Greeter");
        Files.createDirectories(impl.getParent());
        Files.createDirectories(caller.getParent());
        Files.createDirectories(spi.getParent());
        Files.writeString(modInfo, """
            module demo.app {
                exports com.legacy.api;
                opens com.legacy.api.impl;
                uses com.legacy.api.Greeter;
                provides com.legacy.api.Greeter with com.legacy.api.impl.GreeterImpl;
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(svc, "package com.legacy.api;\npublic interface Greeter { String hi(); }\n", StandardCharsets.UTF_8);
        Files.writeString(impl, "package com.legacy.api.impl;\nimport com.legacy.api.Greeter;\npublic class GreeterImpl implements Greeter { public String hi() { return \"ok\"; } }\n", StandardCharsets.UTF_8);
        Files.writeString(caller, "package com.app;\nimport com.legacy.api.*;\npublic class Runner { Greeter g; }\n", StandardCharsets.UTF_8);
        Files.writeString(props, "logging.level.com.legacy.api=DEBUG\n", StandardCharsets.UTF_8);
        Files.writeString(spi, "com.legacy.api.impl.GreeterImpl\n", StandardCharsets.UTF_8);
        Path patch = tempRoot.resolve("pkg-patch.json");
        Files.writeString(patch, """
            {
              "schemaVersion": "1.0",
              "changes": [
                {
                  "id": "move-legacy-pkg",
                  "action": "MODIFY",
                  "targetType": "JAVA_PACKAGE",
                  "filePath": "src/main/java/com/legacy/api",
                  "payload": { "oldPackage": "com.legacy.api", "newPackage": "com.modern.api" }
                }
              ]
            }
            """, StandardCharsets.UTF_8);
        new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21).execute(projectDir, patch, false, false);
        assertTrue(Files.exists(projectDir.resolve("src/main/java/com/modern/api/Greeter.java")));
        assertTrue(Files.exists(projectDir.resolve("src/main/java/com/modern/api/impl/GreeterImpl.java")));
        assertFalse(Files.exists(projectDir.resolve("src/main/java/com/legacy")));
        String modSrc = Files.readString(modInfo, StandardCharsets.UTF_8);
        assertTrue(modSrc.contains("exports com.modern.api;"), modSrc);
        assertTrue(modSrc.contains("opens com.modern.api.impl;"), modSrc);
        assertTrue(modSrc.contains("uses com.modern.api.Greeter;"), modSrc);
        assertTrue(modSrc.contains("provides com.modern.api.Greeter with com.modern.api.impl.GreeterImpl;"), modSrc);
        assertTrue(Files.readString(caller, StandardCharsets.UTF_8).contains("import com.modern.api.*;"));
        assertTrue(Files.readString(props, StandardCharsets.UTF_8).contains("logging.level.com.modern.api=DEBUG"));
        Path newSpi = projectDir.resolve("src/main/resources/META-INF/services/com.modern.api.Greeter");
        assertFalse(Files.exists(spi));
        assertTrue(Files.exists(newSpi));
        assertTrue(Files.readString(newSpi, StandardCharsets.UTF_8).contains("com.modern.api.impl.GreeterImpl"));
        compileProject(projectDir, tempRoot.resolve("out-pkg"));
    }

    @Test
    void shouldSupportPatternMatchingSwitchAndCrudForLocalVarCatchAndLambda() throws Exception {
        Path projectDir = tempRoot.resolve("crud-patterns");
        Path javaFile = projectDir.resolve("src/main/java/demo/Modern.java");
        Files.createDirectories(javaFile.getParent());
        Files.writeString(javaFile, """
            package demo;
            import java.util.function.IntUnaryOperator;
            public class Modern {
                public record Pair(int a, int b) {}
                public int eval(Object obj) {
                    int base = 10;
                    try {
                        if (obj == null) throw new IllegalArgumentException();
                    } catch (IllegalArgumentException e) {
                        base += 1;
                    }
                    IntUnaryOperator op = n -> n + 1;
                    int sw = switch (obj) {
                        case Integer i -> i + op.applyAsInt(base);
                        default -> 0;
                    };
                    return sw;
                }
            }
            """, StandardCharsets.UTF_8);
        Path patch = tempRoot.resolve("crud.json");
        Files.writeString(patch, """
            {
              "schemaVersion": "1.0",
              "changes": [
                {
                  "id": "create-local-var",
                  "action": "CREATE",
                  "targetType": "JAVA_LOCAL_VARIABLE",
                  "filePath": "src/main/java/demo/Modern.java",
                  "target": { "enclosingType": "Modern", "name": "eval" },
                  "placement": { "strategy": "START" },
                  "payload": { "type": "int", "name": "bonus", "initializer": "5", "finalModifier": true }
                },
                {
                  "id": "delete-local-var",
                  "action": "DELETE",
                  "targetType": "JAVA_LOCAL_VARIABLE",
                  "filePath": "src/main/java/demo/Modern.java",
                  "target": { "enclosingType": "Modern", "name": "eval", "variableName": "bonus" }
                },
                {
                  "id": "create-catch",
                  "action": "CREATE",
                  "targetType": "JAVA_CATCH_CLAUSE",
                  "filePath": "src/main/java/demo/Modern.java",
                  "target": { "enclosingType": "Modern", "name": "eval", "index": 0 },
                  "payload": { "types": ["IllegalStateException"], "variable": "ise", "body": "{ base += 2; }" }
                },
                {
                  "id": "delete-catch",
                  "action": "DELETE",
                  "targetType": "JAVA_CATCH_CLAUSE",
                  "filePath": "src/main/java/demo/Modern.java",
                  "target": { "enclosingType": "Modern", "name": "eval", "exceptionVariable": "ise" }
                },
                {
                  "id": "create-pattern-switch-entry",
                  "action": "CREATE",
                  "targetType": "JAVA_SWITCH_ENTRY",
                  "filePath": "src/main/java/demo/Modern.java",
                  "target": { "enclosingType": "Modern", "name": "eval", "index": 0 },
                  "payload": { "label": "Pair(int a, int b)", "guard": "a > 0", "code": "{ yield a + b; }" }
                },
                {
                  "id": "modify-pattern-switch-entry",
                  "action": "MODIFY",
                  "targetType": "JAVA_SWITCH_ENTRY",
                  "filePath": "src/main/java/demo/Modern.java",
                  "target": { "enclosingType": "Modern", "name": "eval", "index": 0, "switchLabel": "Pair(int a, int b) when a > 0" },
                  "payload": { "guard": "a >= 0 && b >= 0", "code": "{ yield a + b + base; }" }
                },
                {
                  "id": "modify-lambda-block",
                  "action": "MODIFY",
                  "targetType": "JAVA_LAMBDA",
                  "filePath": "src/main/java/demo/Modern.java",
                  "target": { "enclosingType": "Modern", "name": "eval", "lambdaContext": "op" },
                  "payload": { "convertToBlock": true, "bodyReplacements": [{ "find": "n + 1", "replace": "n + 2" }] }
                }
              ]
            }
            """, StandardCharsets.UTF_8);
        new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21).execute(projectDir, patch, false, false);
        String updated = Files.readString(javaFile, StandardCharsets.UTF_8);
        assertFalse(updated.contains("bonus"));
        assertFalse(updated.contains("IllegalStateException ise"));
        assertTrue(updated.contains("case Pair(int a, int b) when a >= 0 && b >= 0 ->"), updated);
        assertTrue(updated.contains("return n + 2;"), updated);
        compileProject(projectDir, tempRoot.resolve("out-crud"));
    }

    @Test
    void shouldResolveStagedTypesInMultiStepPatchAndPreserveFormattingAcrossRefs() throws Exception {
        Path projectDir = tempRoot.resolve("multistep-workspace-solver");
        Files.createDirectories(projectDir);
        Path runnerFile = projectDir.resolve("src/main/java/com/app/Runner.java");
        Files.createDirectories(runnerFile.getParent());
        Files.writeString(runnerFile, "package com.app;\n\n" + "import com.demo.Counter;\n" + "import com.demo.Decoy;\n\n" + "public class Runner {\n" + "  private final int   gap  =  1; // keep spacing\n" + "  void tiny(){int z=0;}\n\n" + "  public int run(Counter counter, Decoy decoy) {\n" + "    int value = 99;\n" + "    return counter.increment(2) + decoy.increment(3) + counter.value + decoy.value + value + gap;\n" + "  }\n" + "}\n", StandardCharsets.UTF_8);
        Path patch = tempRoot.resolve("multistep.json");
        Files.writeString(patch, """
            {
              "schemaVersion": "1.0",
              "changes": [
                {
                  "id": "create-counter",
                  "action": "CREATE",
                  "targetType": "JAVA_TYPE",
                  "filePath": "src/main/java/com/demo/Counter.java",
                  "payload": {
                    "kind": "CLASS",
                    "packageName": "com.demo",
                    "modifiers": ["public"],
                    "name": "Counter",
                    "members": [
                      { "memberType": "FIELD", "modifiers": ["public"], "type": "int", "name": "value", "initializer": "10" },
                      { "memberType": "METHOD", "modifiers": ["public"], "returnType": "int", "name": "increment", "parameters": [{ "type": "int", "name": "delta" }], "body": "{ return value + delta; }" }
                    ]
                  }
                },
                {
                  "id": "create-decoy",
                  "action": "CREATE",
                  "targetType": "JAVA_TYPE",
                  "filePath": "src/main/java/com/demo/Decoy.java",
                  "payload": {
                    "kind": "CLASS",
                    "packageName": "com.demo",
                    "modifiers": ["public"],
                    "name": "Decoy",
                    "members": [
                      { "memberType": "FIELD", "modifiers": ["public"], "type": "int", "name": "value", "initializer": "20" },
                      { "memberType": "METHOD", "modifiers": ["public"], "returnType": "int", "name": "increment", "parameters": [{ "type": "int", "name": "delta" }], "body": "{ return value + delta; }" }
                    ]
                  }
                },
                {
                  "id": "rename-counter-method",
                  "action": "MODIFY",
                  "targetType": "JAVA_METHOD",
                  "filePath": "src/main/java/com/demo/Counter.java",
                  "target": { "enclosingType": "Counter", "name": "increment", "signature": "(int)" },
                  "payload": { "newName": "add" }
                },
                {
                  "id": "rename-counter-field",
                  "action": "MODIFY",
                  "targetType": "JAVA_FIELD",
                  "filePath": "src/main/java/com/demo/Counter.java",
                  "target": { "enclosingType": "Counter", "name": "value" },
                  "payload": { "newName": "amount" }
                },
                {
                  "id": "move-rename-counter",
                  "action": "MODIFY",
                  "targetType": "JAVA_TYPE",
                  "filePath": "src/main/java/com/demo/Counter.java",
                  "target": { "enclosingType": "Counter" },
                  "payload": { "newName": "Accumulator", "moveToPackage": "com.v2" }
                }
              ]
            }
            """, StandardCharsets.UTF_8);
        new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21).execute(projectDir, patch, false, false);
        String runnerSrc = Files.readString(runnerFile, StandardCharsets.UTF_8);
        assertTrue(runnerSrc.contains("import com.v2.Accumulator;"), runnerSrc);
        assertTrue(runnerSrc.contains("public int run(Accumulator counter, Decoy decoy)"), runnerSrc);
        assertTrue(runnerSrc.contains("counter.add(2)"), runnerSrc);
        assertTrue(runnerSrc.contains("counter.amount"), runnerSrc);
        assertTrue(runnerSrc.contains("decoy.increment(3)"), "Unrelated Decoy method must not be renamed:\n" + runnerSrc);
        assertTrue(runnerSrc.contains("decoy.value"), "Unrelated Decoy field must not be renamed:\n" + runnerSrc);
        assertTrue(runnerSrc.contains("int value = 99;"), "Local variable must not be renamed:\n" + runnerSrc);
        assertTrue(runnerSrc.contains("private final int   gap  =  1; // keep spacing"), runnerSrc);
        assertTrue(runnerSrc.contains("void tiny(){int z=0;}"), runnerSrc);
        assertFalse(Files.exists(projectDir.resolve("src/main/java/com/demo/Counter.java")));
        assertTrue(Files.exists(projectDir.resolve("src/main/java/com/v2/Accumulator.java")));
        compileProject(projectDir, tempRoot.resolve("out-multistep"));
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
