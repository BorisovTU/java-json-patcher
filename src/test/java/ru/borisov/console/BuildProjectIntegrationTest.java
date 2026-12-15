package ru.borisov.console;

import com.github.javaparser.ParserConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Document;
import ru.borisov.console.engine.PatchExecutor;

import javax.tools.*;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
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

class BuildProjectIntegrationTest {

    @TempDir
    Path tempRoot;

    @Test
    void shouldCreateModifyAndCompileMavenProjectFromJson() throws Exception {
        Path projectDir = tempRoot.resolve("maven-demo");
        Files.createDirectories(projectDir);

        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);
        Path patch = resourcePath("/patches/03-maven-project.json");

        // Проверяем dry-run (в том числе последовательное CREATE -> MODIFY одного pom.xml)
        executor.execute(projectDir, patch, true, false);
        assertFalse(Files.exists(projectDir.resolve("pom.xml")));

        // Применяем реально
        executor.execute(projectDir, patch, false, false);

        Path pom = projectDir.resolve("pom.xml");
        assertTrue(Files.exists(pom));
        assertTrue(Files.isDirectory(projectDir.resolve("src/main/java")));
        assertTrue(Files.isDirectory(projectDir.resolve("src/test/resources")));

        // Валидируем XML-структуру pom.xml
        Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(pom.toFile());
        assertEquals("project", doc.getDocumentElement().getNodeName());
        String pomContent = Files.readString(pom, StandardCharsets.UTF_8);
        assertTrue(pomContent.contains("<artifactId>maven-app</artifactId>"));
        assertTrue(pomContent.contains("<slf4j.version>2.0.16</slf4j.version>"));
        assertTrue(pomContent.contains("<artifactId>slf4j-api</artifactId>"));

        // Компилируем Java-код внутри созданного Maven-проекта
        Path out = tempRoot.resolve("maven-classes");
        compileJavaSources(projectDir, out);
        try (URLClassLoader cl = new URLClassLoader(new URL[]{out.toUri().toURL()})) {
            Class<?> app = Class.forName("com.demo.App", true, cl);
            assertEquals("Maven OK", app.getMethod("greeting").invoke(null));
        }
    }

    @Test
    void shouldCreateModifyAndCompileGradleProjectFromJson() throws Exception {
        Path projectDir = tempRoot.resolve("gradle-demo");
        Files.createDirectories(projectDir);

        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);
        Path patch = resourcePath("/patches/04-gradle-project.json");

        // Dry-run
        executor.execute(projectDir, patch, true, false);
        assertFalse(Files.exists(projectDir.resolve("build.gradle.kts")));

        // Реальное применение
        executor.execute(projectDir, patch, false, false);

        Path buildKts = projectDir.resolve("build.gradle.kts");
        Path settingsKts = projectDir.resolve("settings.gradle.kts");
        Path props = projectDir.resolve("gradle.properties");

        assertTrue(Files.exists(buildKts));
        assertTrue(Files.exists(settingsKts));
        assertTrue(Files.exists(props));
        assertTrue(Files.isDirectory(projectDir.resolve("src/main/java")));
        assertTrue(Files.isDirectory(projectDir.resolve("src/test/java")));

        String buildText = Files.readString(buildKts, StandardCharsets.UTF_8);
        assertTrue(buildText.contains("application"));
        assertTrue(buildText.contains("mainClass = \"com.demo.GradleApp\""));
        assertTrue(buildText.contains("implementation(\"com.google.guava:guava:33.4.0-jre\")"));
        assertTrue(buildText.contains("useJUnitPlatform()"));

        String settingsText = Files.readString(settingsKts, StandardCharsets.UTF_8);
        assertTrue(settingsText.contains("rootProject.name = \"gradle-app\""));
        assertTrue(settingsText.contains("include(\":core\")"));

        String propsText = Files.readString(props, StandardCharsets.UTF_8);
        assertTrue(propsText.contains("org.gradle.caching=true"));
        assertTrue(propsText.contains("org.gradle.parallel=true"));

        // Компилируем Java-код внутри созданного Gradle-проекта
        Path out = tempRoot.resolve("gradle-classes");
        compileJavaSources(projectDir, out);
        try (URLClassLoader cl = new URLClassLoader(new URL[]{out.toUri().toURL()})) {
            Class<?> app = Class.forName("com.demo.GradleApp", true, cl);
            assertEquals("Gradle OK", app.getMethod("greeting").invoke(null));
        }
    }

    private void compileJavaSources(Path projectRoot, Path classesOutDir) throws IOException {
        Files.createDirectories(classesOutDir);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK JavaCompiler is required");

        List<Path> javaFiles;
        try (Stream<Path> walk = Files.walk(projectRoot)) {
            javaFiles = walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .toList();
        }
        assertFalse(javaFiles.isEmpty());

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
