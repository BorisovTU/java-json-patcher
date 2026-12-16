package ru.borisov.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ParserConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.engine.PatchExecutor;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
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

class CliAndWorkspaceReliabilityIntegrationTest {

    @TempDir
    Path tempRoot;

    private PrintStream originalOut;

    private PrintStream originalErr;

    private ByteArrayOutputStream outBuf;

    private ByteArrayOutputStream errBuf;

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void captureStreams() {
        originalOut = System.out;
        originalErr = System.err;
        outBuf = new ByteArrayOutputStream();
        errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void restoreStreams() {
        System.setOut(originalOut);
        System.setErr(originalErr);
    }

    @Test
    void shouldApplyGlobalPreserveFormattingAndLocalOverrideFromJsonPatch() throws Exception {
        Path projectDir = tempRoot.resolve("global-preserve-proj");
        Path formattedFile = projectDir.resolve("src/main/java/com/style/FormattedService.java");
        Path reformattedFile = projectDir.resolve("src/main/java/com/style/Reformatted.java");
        Path moduleFile = projectDir.resolve("src/main/java/module-info.java");
        Files.createDirectories(formattedFile.getParent());
        Files.writeString(formattedFile, """
            package com.style;
            
            public class FormattedService {
              private final int   keepGap  =  1; // keep spacing
              void tiny(){int z=0;}
            
              public int compute(int value) {
                return value + keepGap;
              }
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(reformattedFile, """
            package com.style;
            public class Reformatted {
                private int   messy  =  1;
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(moduleFile, """
            // keep header comment
            module com.style.app {
              exports com.style;
            }
            """, StandardCharsets.UTF_8);
        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);
        executor.execute(projectDir, resourcePath("/patches/10-global-preserve-formatting.json"), false, false);
        String formattedOut = Files.readString(formattedFile, StandardCharsets.UTF_8);
        assertTrue(formattedOut.contains("private final int   keepGap  =  1; // keep spacing"), formattedOut);
        assertTrue(formattedOut.contains("void tiny(){int z=0;}"), formattedOut);
        assertTrue(formattedOut.contains("private final int bonus = 5;"), formattedOut);
        assertTrue(formattedOut.contains("Computes result."), formattedOut);
        assertTrue(formattedOut.contains("value += bonus;"), formattedOut);
        String moduleOut = Files.readString(moduleFile, StandardCharsets.UTF_8);
        assertTrue(moduleOut.contains("// keep header comment"), moduleOut);
        assertTrue(moduleOut.contains("requires java.logging;"), moduleOut);
        String reformattedOut = Files.readString(reformattedFile, StandardCharsets.UTF_8);
        assertTrue(reformattedOut.contains("    private int messy = 1;"), reformattedOut);
        assertTrue(reformattedOut.contains("    private int added = 2;"), reformattedOut);
        compileProject(projectDir, tempRoot.resolve("out-global-preserve"));
    }

    @Test
    void shouldPreserveUtf8BomAndCrlfAndRollbackOnVerifyTimeoutAndEmitJsonReport() throws Exception {
        Path projectDir = tempRoot.resolve("bom-verify-proj");
        Path javaFile = projectDir.resolve("src/main/java/com/bom/BomBean.java");
        Path propsFile = projectDir.resolve("src/main/resources/app.properties");
        Path readmeFile = projectDir.resolve("README.txt");
        Files.createDirectories(javaFile.getParent());
        Files.createDirectories(propsFile.getParent());
        byte[] origJavaBytes = withUtf8Bom("package com.bom;\r\npublic class BomBean {\r\n  private int   gap  =  1;\r\n}\r\n");
        byte[] origPropsBytes = withUtf8Bom("# comment\r\napp.status=init\r\n");
        byte[] origReadmeBytes = withUtf8Bom("Bom readme\n");
        Files.write(javaFile, origJavaBytes);
        Files.write(propsFile, origPropsBytes);
        Files.write(readmeFile, origReadmeBytes);
        Path patch12 = resourcePath("/patches/12-bom-encoding-and-verify-workflow.json");
        boolean isWindows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
        String sleepCmd = isWindows ? "ping -n 6 127.0.0.1 > nul" : "sleep 5";
        int timeoutExit = Main.run(new String[] { "-p", projectDir.toString(), "-f", patch12.toString(), "--verify-cmd", sleepCmd, "--verify-timeout", "1", "--json" });
        assertEquals(2, timeoutExit);
        JsonNode errJson = mapper.readTree(outBuf.toString(StandardCharsets.UTF_8));
        assertFalse(errJson.path("success").asBoolean());
        assertTrue(errJson.path("error").asText().contains("timed out after 1s"), errJson.toString());
        assertArrayEquals(origJavaBytes, Files.readAllBytes(javaFile));
        assertArrayEquals(origPropsBytes, Files.readAllBytes(propsFile));
        assertArrayEquals(origReadmeBytes, Files.readAllBytes(readmeFile));
        outBuf.reset();
        int okExit = Main.run(new String[] { "-p", projectDir.toString(), "-f", patch12.toString(), "--verify-cmd", "java -version", "--verify-timeout", "30", "--json" });
        assertEquals(0, okExit);
        JsonNode okJson = mapper.readTree(outBuf.toString(StandardCharsets.UTF_8));
        assertTrue(okJson.path("success").asBoolean());
        assertFalse(okJson.path("dryRun").asBoolean());
        assertEquals(3, okJson.path("operations").size());
        assertEquals(3, okJson.path("changedFiles").size());
        assertEquals(0, okJson.path("verification").path("exitCode").asInt());
        assertFalse(okJson.path("verification").path("timedOut").asBoolean());
        byte[] newJavaBytes = Files.readAllBytes(javaFile);
        assertHasUtf8Bom(newJavaBytes);
        String javaText = new String(newJavaBytes, 3, newJavaBytes.length - 3, StandardCharsets.UTF_8);
        assertTrue(javaText.contains("\r\n"), "CRLF must be preserved");
        assertTrue(javaText.contains("private int   gap  =  1;"), javaText);
        assertTrue(javaText.contains("private final String tag = \"ok\";"), javaText);
        byte[] newPropsBytes = Files.readAllBytes(propsFile);
        assertHasUtf8Bom(newPropsBytes);
        String propsText = new String(newPropsBytes, 3, newPropsBytes.length - 3, StandardCharsets.UTF_8);
        assertTrue(propsText.contains("# comment\r\n"), propsText);
        assertTrue(propsText.contains("app.status=ready\r\n"), propsText);
        byte[] newReadmeBytes = Files.readAllBytes(readmeFile);
        assertHasUtf8Bom(newReadmeBytes);
        String readmeText = new String(newReadmeBytes, 3, newReadmeBytes.length - 3, StandardCharsets.UTF_8);
        assertEquals("Bom readme\nverified\n", readmeText);
    }

    private static byte[] withUtf8Bom(String text) {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[3 + body.length];
        out[0] = (byte) 0xEF;
        out[1] = (byte) 0xBB;
        out[2] = (byte) 0xBF;
        System.arraycopy(body, 0, out, 3, body.length);
        return out;
    }

    private static void assertHasUtf8Bom(byte[] bytes) {
        assertTrue(bytes.length >= 3);
        assertEquals((byte) 0xEF, bytes[0]);
        assertEquals((byte) 0xBB, bytes[1]);
        assertEquals((byte) 0xBF, bytes[2]);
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

    private Path resourcePath(String resource) throws URISyntaxException {
        URL url = Objects.requireNonNull(getClass().getResource(resource), "Missing resource: " + resource);
        return Path.of(url.toURI());
    }
}
