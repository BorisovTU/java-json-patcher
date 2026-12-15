package ru.borisov.console;

import com.github.javaparser.ParserConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.engine.AstHelper;
import ru.borisov.console.engine.CsvFileProcessor;
import ru.borisov.console.engine.PatchExecutor;

import javax.tools.*;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class AnnotationCommentCsvAndAdvancedIntegrationTest {

    @TempDir
    Path tempRoot;

    @Test
    void shouldHandleAnnotationsCommentsCsvTomlXmlRenameAndCompile() throws Exception {
        Path projectDir = tempRoot.resolve("adv-project");
        Files.createDirectories(projectDir);

        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);

        // 1. Создание
        executor.execute(projectDir, resourcePath("/patches/07-create-advanced.json"), false, false);
        compileProject(projectDir, tempRoot.resolve("out-1"));

        // 2. Модификация (включая переименование OldHandler.java -> NewHandler.java)
        executor.execute(projectDir, resourcePath("/patches/08-modify-advanced.json"), false, false);

        assertFalse(Files.exists(projectDir.resolve("src/main/java/com/adv/OldHandler.java")));
        Path newHandlerFile = projectDir.resolve("src/main/java/com/adv/NewHandler.java");
        assertTrue(Files.exists(newHandlerFile));

        String newHandlerSrc = Files.readString(newHandlerFile, StandardCharsets.UTF_8);
        assertFalse(newHandlerSrc.contains("import java.util.List;"), "Unused import must be removed");
        assertTrue(newHandlerSrc.contains("Обрабатывает запрос."));
        assertTrue(newHandlerSrc.contains("public NewHandler()"));

        // Комментарий scope=STATEMENT должен стоять именно перед return-оператором, а не перед '{' тела метода
        assertTrue(Pattern.compile("public String handle\\(\\) \\{\\R").matcher(newHandlerSrc).find(),
                "Method block must not receive the statement comment");
        assertTrue(Pattern.compile("// Возвращаем итоговый ответ\\R\\s+return prefix \\+ \":done\";")
                        .matcher(newHandlerSrc).find(),
                "Statement comment must be placed right before return statement");

        // 3. Проверка CSV
        CsvFileProcessor csvProc = new CsvFileProcessor(
                new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new com.fasterxml.jackson.databind.ObjectMapper()));
        List<List<String>> csv = csvProc.parseCsv(
                Files.readString(projectDir.resolve("data/users.csv"), StandardCharsets.UTF_8), ',');
        assertEquals(List.of("id", "name", "note", "role"), csv.get(0));
        assertEquals(List.of("1", "Alice", "admin, owner", "ADMIN"), csv.get(1));
        assertEquals(List.of("3", "Charlie", "new, \"quoted\"", "GUEST"), csv.get(2));
        assertEquals(3, csv.size());

        // 4. Проверка TOML & XML
        String toml = Files.readString(projectDir.resolve("gradle/libs.versions.toml"), StandardCharsets.UTF_8);
        assertTrue(toml.contains("slf4j = \"2.0.16\""));
        assertTrue(toml.contains("slf4j-api = { module = \"org.slf4j:slf4j-api\", version.ref = \"slf4j\" }"));

        String xml = Files.readString(projectDir.resolve("src/main/resources/logback.xml"), StandardCharsets.UTF_8);
        assertTrue(xml.contains("level=\"DEBUG\""));
        assertTrue(xml.contains("name=\"com.adv\""));

        // 5. Компиляция и проверка @interface + NewHandler в runtime
        Path out2 = tempRoot.resolve("out-2");
        compileProject(projectDir, out2);

        try (URLClassLoader cl = new URLClassLoader(new URL[]{out2.toUri().toURL()})) {
            Class<?> handlerCls = Class.forName("com.adv.NewHandler", true, cl);
            @SuppressWarnings("unchecked")
            Class<? extends Annotation> auditedCls = (Class<? extends Annotation>) Class.forName("com.adv.Audited", true, cl);
            Annotation ann = handlerCls.getAnnotation(auditedCls);
            assertNotNull(ann);
            assertEquals("handler", auditedCls.getMethod("value").invoke(ann));
            assertEquals(1, auditedCls.getMethod("level").invoke(ann));

            Object handler = handlerCls.getConstructor().newInstance();
            assertEquals("v2:done", handlerCls.getMethod("handle").invoke(handler));
        }
    }

    @Test
    void shouldRollbackAllFilesWhenStepFailsMidPatch() throws Exception {
        Path projectDir = tempRoot.resolve("tx-project");
        Files.createDirectories(projectDir);

        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);
        executor.execute(projectDir, resourcePath("/patches/07-create-advanced.json"), false, false);

        String originalCsv = Files.readString(projectDir.resolve("data/users.csv"), StandardCharsets.UTF_8);

        Path failingPatch = tempRoot.resolve("failing.json");
        Files.writeString(failingPatch, """
                {
                  "schemaVersion": "1.0",
                  "changes": [
                    {
                      "id": "step-1-ok",
                      "action": "MODIFY",
                      "targetType": "CSV_FILE",
                      "filePath": "data/users.csv",
                      "payload": { "addColumns": ["extra"] }
                    },
                    {
                      "id": "step-2-boom",
                      "action": "DELETE",
                      "targetType": "JAVA_METHOD",
                      "filePath": "src/main/java/com/adv/OldHandler.java",
                      "target": { "enclosingType": "OldHandler", "name": "nonExistentMethod" }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        assertThrows(RuntimeException.class,
                () -> executor.execute(projectDir, failingPatch, false, false));

        assertEquals(originalCsv, Files.readString(projectDir.resolve("data/users.csv"), StandardCharsets.UTF_8));
    }

    @Test
    void shouldRollbackCreatedFilesAndEmptyDirectoriesWhenVerifyFails() throws Exception {
        Path projectDir = tempRoot.resolve("verify-rollback-project");
        Files.createDirectories(projectDir);

        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);

        Path patch = tempRoot.resolve("create-new-dir.json");
        Files.writeString(patch, """
                {
                  "schemaVersion": "1.0",
                  "changes": [
                    {
                      "id": "create-in-new-dir",
                      "action": "CREATE",
                      "targetType": "JAVA_TYPE",
                      "filePath": "brand/new/pkg/Generated.java",
                      "payload": {
                        "kind": "CLASS",
                        "packageName": "pkg",
                        "modifiers": ["public"],
                        "name": "Generated"
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        assertThrows(RuntimeException.class,
                () -> executor.execute(projectDir, patch, false, false, "exit 1"));

        assertFalse(Files.exists(projectDir.resolve("brand/new/pkg/Generated.java")));
        assertFalse(Files.exists(projectDir.resolve("brand")),
                "Newly created empty directories must be removed on rollback");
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
            boolean ok = Boolean.TRUE.equals(compiler.getTask(
                    null, fm, diagnostics, List.of("-d", classesOutDir.toString(), "--release", "21"), null, units).call());
            assertTrue(ok, () -> diagnostics.getDiagnostics().toString());
        }
    }

    private Path resourcePath(String resource) throws URISyntaxException {
        URL url = Objects.requireNonNull(getClass().getResource(resource), "Missing resource: " + resource);
        return Path.of(url.toURI());
    }
}
