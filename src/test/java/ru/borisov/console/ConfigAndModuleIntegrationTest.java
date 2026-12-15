package ru.borisov.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.github.javaparser.ParserConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.engine.PatchExecutor;

import javax.tools.*;
import java.io.IOException;
import java.lang.module.ModuleDescriptor;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class ConfigAndModuleIntegrationTest {

    @TempDir
    Path tempRoot;

    @Test
    void shouldCreateModifyAndCompileConfigsAndJavaModule() throws Exception {
        Path projectDir = tempRoot.resolve("mod-project");
        Files.createDirectories(projectDir);

        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);

        // 1. Создаём YAML, properties, Dockerfile, module-info.java и классы
        executor.execute(projectDir, resourcePath("/patches/05-create-configs-and-module.json"), false, false);
        compileProject(projectDir, tempRoot.resolve("out-step1"));

        // 2. Dry-run второго патча не меняет файлы на диске
        Path modifyPatch = resourcePath("/patches/06-modify-configs-and-module.json");
        String dockerBefore = Files.readString(projectDir.resolve("Dockerfile"), StandardCharsets.UTF_8);
        executor.execute(projectDir, modifyPatch, true, false);
        assertEquals(dockerBefore, Files.readString(projectDir.resolve("Dockerfile"), StandardCharsets.UTF_8));

        // 3. Применяем второй патч реально с backup
        executor.execute(projectDir, modifyPatch, false, true);

        // 4. Компилируем изменённый JPMS-модуль и проверяем байткод module-info.class через ModuleDescriptor
        Path out2 = tempRoot.resolve("out-step2");
        compileProject(projectDir, out2);

        try (var in = Files.newInputStream(out2.resolve("module-info.class"))) {
            ModuleDescriptor md = ModuleDescriptor.read(in);
            assertEquals("com.demo.mod", md.name());
            assertTrue(md.requires().stream().anyMatch(r -> r.name().equals("java.logging")));
            assertTrue(md.requires().stream().anyMatch(r -> r.name().equals("java.net.http")));
            assertTrue(md.exports().stream().anyMatch(e -> e.source().equals("com.demo.mod")));
            assertTrue(md.uses().contains("com.demo.mod.Greeter"));
            assertTrue(md.provides().stream().anyMatch(p ->
                    p.service().equals("com.demo.mod.Greeter")
                            && p.providers().contains("com.demo.mod.impl.DefaultGreeter")));
        }

        // 5. Проверяем YAML (docker-compose.yaml и application.yaml)
        YAMLMapper yaml = new YAMLMapper();
        JsonNode compose = yaml.readTree(Files.readString(projectDir.resolve("docker-compose.yaml"), StandardCharsets.UTF_8));
        assertEquals("postgres:16-alpine", compose.at("/services/postgres/image").asText());
        assertEquals(2, compose.at("/services/app/ports").size());
        assertEquals("8443:8443", compose.at("/services/app/ports/1").asText());

        JsonNode appYaml = yaml.readTree(Files.readString(projectDir.resolve("src/main/resources/application.yaml"), StandardCharsets.UTF_8));
        assertEquals(9090, appYaml.at("/server/port").asInt());
        assertEquals("DEBUG", appYaml.at("/logging/level/com.demo.mod").asText());
        assertTrue(appYaml.at("/spring/h2").isMissingNode());

        // 6. Проверяем .properties (комментарий сохранён, ключи обновлены/удалены)
        String props = Files.readString(projectDir.resolve("src/main/resources/application.properties"), StandardCharsets.UTF_8);
        assertTrue(props.contains("# App settings"));
        assertTrue(props.contains("server.port=9090"));
        assertTrue(props.contains("app.feature.enabled=true"));
        assertFalse(props.contains("app.legacy"));

        // 7. Проверяем Dockerfile (файл без расширения)
        String dockerfile = Files.readString(projectDir.resolve("Dockerfile"), StandardCharsets.UTF_8);
        assertTrue(dockerfile.contains("FROM eclipse-temurin:21-jre-alpine"));
        assertTrue(dockerfile.contains("ENV JAVA_OPTS=\"-Xmx512m\"\nENTRYPOINT"));
        assertTrue(dockerfile.contains("HEALTHCHECK CMD"));
    }

    private void compileProject(Path projectRoot, Path classesOutDir) throws IOException {
        Files.createDirectories(classesOutDir);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK JavaCompiler is required");

        List<Path> javaFiles;
        try (Stream<Path> walk = Files.walk(projectRoot)) {
            javaFiles = walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .toList();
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
