package ru.borisov.console;

import com.github.javaparser.ParserConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.engine.PatchExecutor;

import javax.tools.*;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class PatchWorkflowIntegrationTest {

    @TempDir
    Path tempRoot;

    @Test
    void shouldCreateCompileModifyAndRecompileProjectFromJsonResources() throws Exception {
        Path projectDir = tempRoot.resolve("demo-project");
        Files.createDirectories(projectDir);

        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);

        // 1. Читаем первый JSON из resources и строим проект с нуля
        Path createPatch = resourcePath("/patches/01-create-project.json");
        List<String> createLog = executor.execute(projectDir, createPatch, false, false);
        assertEquals(4, createLog.size());

        Path sqlFile = projectDir.resolve("src/main/resources/db/migration/V1__init.sql");
        assertTrue(Files.exists(sqlFile), "SQL migration must be created");

        // 2. Компилируем созданный проект через JavaCompiler
        Path classesStep1 = tempRoot.resolve("out-step1");
        compileProject(projectDir, classesStep1);

        try (URLClassLoader loader1 = new URLClassLoader(new URL[]{classesStep1.toUri().toURL()})) {
            Class<?> itemCls = Class.forName("com.demo.OrderItem", true, loader1);
            assertTrue(itemCls.isRecord());
            assertEquals(2, itemCls.getRecordComponents().length);

            Class<?> statusCls = Class.forName("com.demo.OrderStatus", true, loader1);
            Object paid = Enum.valueOf(asEnum(statusCls), "PAID");
            assertEquals("paid", statusCls.getMethod("getLabel").invoke(paid));
        }

        // 3. Проверяем dry-run второго патча (файлы не должны измениться)
        Path modifyPatch = resourcePath("/patches/02-modify-project.json");
        String sqlBeforeDryRun = Files.readString(sqlFile, StandardCharsets.UTF_8);
        executor.execute(projectDir, modifyPatch, true, false);
        assertEquals(sqlBeforeDryRun, Files.readString(sqlFile, StandardCharsets.UTF_8),
                "dry-run must not modify files on disk");

        // 4. Применяем второй JSON-патч с созданием .bak резервных копий
        List<String> modifyLog = executor.execute(projectDir, modifyPatch, false, true);
        assertEquals(11, modifyLog.size());
        assertTrue(Files.exists(Path.of(sqlFile + ".bak")), "Backup .bak must exist for SQL");
        assertTrue(Files.exists(projectDir.resolve("src/main/java/com/demo/OrderService.java.bak")),
                "Backup .bak must exist for Java file");

        // Проверяем обновлённый SQL
        String updatedSql = Files.readString(sqlFile, StandardCharsets.UTF_8);
        assertTrue(updatedSql.contains("discount DECIMAL(10,2)"));
        assertTrue(updatedSql.contains("CREATE INDEX idx_orders_status"));

        // 5. Повторно компилируем изменённый проект через JavaCompiler
        Path classesStep2 = tempRoot.resolve("out-step2");
        compileProject(projectDir, classesStep2);

        // 6. Проверяем скомпилированные классы в runtime через reflection
        try (URLClassLoader loader2 = new URLClassLoader(new URL[]{classesStep2.toUri().toURL()})) {
            Class<?> statusCls = Class.forName("com.demo.OrderStatus", true, loader2);
            Object cancelled = Enum.valueOf(asEnum(statusCls), "CANCELLED");
            assertEquals("cancelled", statusCls.getMethod("getLabel").invoke(cancelled));

            Class<?> itemCls = Class.forName("com.demo.OrderItem", true, loader2);
            assertEquals(3, itemCls.getRecordComponents().length);
            Object item = itemCls.getConstructor(String.class, int.class, double.class)
                    .newInstance("SKU-42", 3, 15.5);
            assertEquals(46.5, (double) itemCls.getMethod("totalPrice").invoke(item), 0.0001);

            Class<?> serviceCls = Class.forName("com.demo.OrderService", true, loader2);
            Object service = serviceCls.getMethod("createDefault").invoke(null);
            String summary = (String) serviceCls.getMethod("createSummary", itemCls, boolean.class)
                    .invoke(service, item, true);
            assertEquals("created:SKU-42x3=46.5 USD", summary);

            assertThrows(NoSuchMethodException.class,
                    () -> serviceCls.getDeclaredMethod("logAction", String.class));

            Class<?> auditCls = Class.forName("com.demo.OrderService$AuditContext", true, loader2);
            assertTrue(Modifier.isPublic(auditCls.getModifiers()));
            assertTrue(Modifier.isStatic(auditCls.getModifiers()));
            Object audit = auditCls.getConstructor(String.class).newInstance("admin");
            assertEquals("admin", auditCls.getMethod("getActor").invoke(audit));
        }
    }

    @Test
    void shouldRejectInvalidJavaRecordInstanceField() throws Exception {
        Path projectDir = tempRoot.resolve("invalid-project");
        Files.createDirectories(projectDir);

        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);
        executor.execute(projectDir, resourcePath("/patches/01-create-project.json"), false, false);

        Path invalidPatch = tempRoot.resolve("invalid-field.json");
        Files.writeString(invalidPatch, """
                {
                  "schemaVersion": "1.0",
                  "changes": [
                    {
                      "id": "bad-record-field",
                      "action": "CREATE",
                      "targetType": "JAVA_FIELD",
                      "filePath": "src/main/java/com/demo/OrderItem.java",
                      "target": { "enclosingType": "OrderItem" },
                      "payload": {
                        "modifiers": ["private"],
                        "type": "String",
                        "name": "illegalInstanceField"
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> executor.execute(projectDir, invalidPatch, false, false));
        assertTrue(ex.getMessage().contains("JAVA_RECORD_COMPONENT"),
                "Unexpected error message: " + ex.getMessage());
    }

    @Test
    void shouldRejectInvalidTypeConstraintsForEnumInterfaceAndAbstractFinalClass() throws Exception {
        Path projectDir = tempRoot.resolve("constraints-project");
        Files.createDirectories(projectDir);
        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);

        Path badEnumPatch = tempRoot.resolve("bad-enum.json");
        Files.writeString(badEnumPatch, """
                {
                  "schemaVersion": "1.0",
                  "changes": [
                    {
                      "id": "bad-enum",
                      "action": "CREATE",
                      "targetType": "JAVA_TYPE",
                      "filePath": "src/main/java/com/demo/BadEnum.java",
                      "payload": {
                        "kind": "ENUM",
                        "packageName": "com.demo",
                        "modifiers": ["public", "final"],
                        "name": "BadEnum"
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);
        assertThrows(RuntimeException.class, () -> executor.execute(projectDir, badEnumPatch, false, false));

        Path badInterfacePatch = tempRoot.resolve("bad-iface.json");
        Files.writeString(badInterfacePatch, """
                {
                  "schemaVersion": "1.0",
                  "changes": [
                    {
                      "id": "bad-iface",
                      "action": "CREATE",
                      "targetType": "JAVA_TYPE",
                      "filePath": "src/main/java/com/demo/BadIface.java",
                      "payload": {
                        "kind": "INTERFACE",
                        "packageName": "com.demo",
                        "modifiers": ["public", "final"],
                        "name": "BadIface"
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);
        assertThrows(RuntimeException.class, () -> executor.execute(projectDir, badInterfacePatch, false, false));

        Path badClassPatch = tempRoot.resolve("bad-class.json");
        Files.writeString(badClassPatch, """
                {
                  "schemaVersion": "1.0",
                  "changes": [
                    {
                      "id": "bad-class",
                      "action": "CREATE",
                      "targetType": "JAVA_TYPE",
                      "filePath": "src/main/java/com/demo/BadClass.java",
                      "payload": {
                        "kind": "CLASS",
                        "packageName": "com.demo",
                        "modifiers": ["public", "abstract", "final"],
                        "name": "BadClass"
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);
        assertThrows(RuntimeException.class, () -> executor.execute(projectDir, badClassPatch, false, false));
    }

    @Test
    void shouldSplitMultiVariableFieldSafelyAndCompile() throws Exception {
        Path projectDir = tempRoot.resolve("multivar-project");
        Files.createDirectories(projectDir.resolve("src/main/java/com/demo"));
        Path javaFile = projectDir.resolve("src/main/java/com/demo/PairHolder.java");
        Files.writeString(javaFile, """
                package com.demo;

                public class PairHolder {
                    private int first = 1, second = 2;

                    public int getFirst() { return first; }
                    public long getSecond() { return second; }
                }
                """, StandardCharsets.UTF_8);

        Path patch = tempRoot.resolve("split-field.json");
        Files.writeString(patch, """
                {
                  "schemaVersion": "1.0",
                  "changes": [
                    {
                      "id": "split-second",
                      "action": "MODIFY",
                      "targetType": "JAVA_FIELD",
                      "filePath": "src/main/java/com/demo/PairHolder.java",
                      "target": { "enclosingType": "PairHolder", "name": "second" },
                      "payload": {
                        "type": "long",
                        "addModifiers": ["final"]
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);
        executor.execute(projectDir, patch, false, false);

        String updated = Files.readString(javaFile, StandardCharsets.UTF_8);
        assertTrue(updated.contains("private int first = 1;"));
        assertTrue(updated.contains("private final long second = 2;"));

        compileProject(projectDir, tempRoot.resolve("out-multivar"));
    }

    private void compileProject(Path projectRoot, Path classesOutDir) throws IOException {
        Files.createDirectories(classesOutDir);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "System JavaCompiler not found — run tests with a JDK, not a JRE");

        List<Path> javaFiles;
        try (Stream<Path> walk = Files.walk(projectRoot)) {
            javaFiles = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .sorted()
                    .toList();
        }
        assertFalse(javaFiles.isEmpty(), "No .java files found under " + projectRoot);

        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fileManager =
                     compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjectsFromPaths(javaFiles);
            List<String> options = List.of("-d", classesOutDir.toString(), "--release", "21");

            JavaCompiler.CompilationTask task =
                    compiler.getTask(null, fileManager, diagnostics, options, null, units);
            boolean success = Boolean.TRUE.equals(task.call());

            if (!success) {
                StringBuilder report = new StringBuilder("Javac compilation failed:\n");
                for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
                    report.append(String.format("[%s] %s:%d:%d - %s%n",
                            d.getKind(),
                            d.getSource() != null ? d.getSource().getName() : "<unknown>",
                            d.getLineNumber(),
                            d.getColumnNumber(),
                            d.getMessage(Locale.ROOT)));
                }
                for (Path jf : javaFiles) {
                    report.append("\n--- ").append(projectRoot.relativize(jf)).append(" ---\n")
                            .append(Files.readString(jf, StandardCharsets.UTF_8));
                }
                fail(report.toString());
            }
        }
    }

    private Path resourcePath(String resource) throws URISyntaxException {
        URL url = Objects.requireNonNull(getClass().getResource(resource), "Missing resource: " + resource);
        return Path.of(url.toURI());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Class<? extends Enum> asEnum(Class<?> cls) {
        return (Class<? extends Enum>) cls;
    }
}
