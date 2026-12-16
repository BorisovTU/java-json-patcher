package ru.borisov.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class MainCliTest {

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
    void shouldPrintHelpAndHandleInvalidCliArguments() {
        int helpCode = Main.run(new String[]{"--help"});
        assertEquals(0, helpCode);
        String helpOut = outBuf.toString(StandardCharsets.UTF_8);
        assertTrue(helpOut.contains("Usage: java -jar java-json-patcher.jar"));
        assertTrue(helpOut.contains("--java-level <LEVEL>       JavaParser language level (default: JAVA_25)"));
        assertTrue(helpOut.contains("--preserve-formatting"));
        assertTrue(helpOut.contains("--verify-timeout"));
        assertTrue(helpOut.contains("--json"));

        int missingCode = Main.run(new String[]{"--project", tempRoot.toString()});
        assertEquals(1, missingCode);

        errBuf.reset();
        int unknownFlagCode = Main.run(new String[]{"--unknown-flag"});
        assertEquals(1, unknownFlagCode);
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("Unknown argument"));

        int badLevelCode = Main.run(new String[]{"--java-level", "JAVA_99", "--patch", "p.json"});
        assertEquals(1, badLevelCode);

        int badTimeoutCode = Main.run(new String[]{"--verify-timeout", "-1", "--patch", "p.json"});
        assertEquals(1, badTimeoutCode);

        int badEncodingCode = Main.run(new String[]{"--encoding", "NO_SUCH_CHARSET_XYZ", "--patch", "p.json"});
        assertEquals(1, badEncodingCode);
    }

    @Test
    void shouldSupportValidateOnlyAndListFilesWithoutProjectRoot() throws Exception {
        Path validPatch = tempRoot.resolve("valid.json");
        Files.writeString(validPatch, """
                {
                  "schemaVersion": "1.0",
                  "changes": [
                    {
                      "id": "c1",
                      "action": "CREATE",
                      "targetType": "JAVA_TYPE",
                      "filePath": "src/main/java/demo/Hello.java",
                      "payload": {
                        "kind": "CLASS",
                        "packageName": "demo",
                        "modifiers": ["public"],
                        "name": "Hello"
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        int validateCode = Main.run(new String[]{"--validate-only", "--patch", validPatch.toString()});
        assertEquals(0, validateCode);
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("PATCH VALIDATION PASSED (1 operations)"));

        outBuf.reset();
        int listCode = Main.run(new String[]{"--list-files", "-f", validPatch.toString()});
        assertEquals(0, listCode);
        String listOut = outBuf.toString(StandardCharsets.UTF_8);
        assertTrue(listOut.contains("FILES IN PATCH (1)"));
        assertTrue(listOut.contains("src/main/java/demo/Hello.java"));
        assertTrue(listOut.contains("c1:CREATE/JAVA_TYPE"));

        Path invalidPatch = tempRoot.resolve("invalid.json");
        Files.writeString(invalidPatch, """
                {
                  "schemaVersion": "1.0",
                  "changes": [
                    {
                      "id": "bad",
                      "action": "CREATE",
                      "targetType": "JAVA_TYPE",
                      "filePath": "src/main/java/demo/Hello.java",
                      "payload": {
                        "name": "Hello",
                        "modifers": ["public"]
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        int invalidCode = Main.run(new String[]{"--validate-only", "-f", invalidPatch.toString()});
        assertEquals(2, invalidCode);
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("Unknown payload key 'modifers'"));
    }

    @Test
    void shouldRunDryRunWithDiffAndThenApplyToProject() throws Exception {
        Path projectDir = tempRoot.resolve("proj");
        Files.createDirectories(projectDir);

        Path patch = tempRoot.resolve("patch.json");
        Files.writeString(patch, """
                {
                  "schemaVersion": "1.0",
                  "changes": [
                    {
                      "id": "mk-text",
                      "action": "CREATE",
                      "targetType": "TEXT_FILE",
                      "filePath": "README.md",
                      "payload": {
                        "lines": ["# Demo", "Hello"]
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        int dryCode = Main.run(new String[]{
                "-p", projectDir.toString(),
                "-f", patch.toString(),
                "--dry-run",
                "--diff"
        });
        assertEquals(0, dryCode);
        String dryOut = outBuf.toString(StandardCharsets.UTF_8);
        assertTrue(dryOut.contains("=== DRY RUN COMPLETED ==="));
        assertTrue(dryOut.contains("=== DIFF ==="));
        assertTrue(dryOut.contains("+# Demo"));
        assertFalse(Files.exists(projectDir.resolve("README.md")));

        outBuf.reset();
        int applyCode = Main.run(new String[]{
                "-p", projectDir.toString(),
                "-f", patch.toString(),
                "--diff"
        });
        assertEquals(0, applyCode);
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("=== PATCH APPLIED ==="));
        assertTrue(Files.exists(projectDir.resolve("README.md")));
        assertEquals("# Demo\nHello\n", Files.readString(projectDir.resolve("README.md"), StandardCharsets.UTF_8));
    }

    @Test
    void shouldSupportJsonOutputAcrossValidateListExecuteAndErrors() throws Exception {
        Path projectDir = tempRoot.resolve("json-proj");
        Files.createDirectories(projectDir);

        Path patch = tempRoot.resolve("json-patch.json");
        Files.writeString(patch, """
                {
                  "schemaVersion": "1.0",
                  "changes": [
                    {
                      "id": "mk-file",
                      "action": "CREATE",
                      "targetType": "TEXT_FILE",
                      "filePath": "notes.txt",
                      "payload": { "lines": ["alpha", "beta"] }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        assertEquals(0, Main.run(new String[]{"--validate-only", "-f", patch.toString(), "--json"}));
        JsonNode validateJson = mapper.readTree(outBuf.toString(StandardCharsets.UTF_8));
        assertTrue(validateJson.path("success").asBoolean());
        assertEquals("validate", validateJson.path("mode").asText());
        assertEquals(1, validateJson.path("operationCount").asInt());

        outBuf.reset();
        assertEquals(0, Main.run(new String[]{"--list-files", "-f", patch.toString(), "--json"}));
        JsonNode listJson = mapper.readTree(outBuf.toString(StandardCharsets.UTF_8));
        assertTrue(listJson.path("success").asBoolean());
        assertEquals("list-files", listJson.path("mode").asText());
        assertEquals(1, listJson.path("fileCount").asInt());
        assertEquals("mk-file", listJson.path("files").path("notes.txt").get(0).path("id").asText());

        outBuf.reset();
        assertEquals(0, Main.run(new String[]{
                "-p", projectDir.toString(),
                "-f", patch.toString(),
                "--dry-run",
                "--diff",
                "--json"
        }));
        JsonNode dryJson = mapper.readTree(outBuf.toString(StandardCharsets.UTF_8));
        assertTrue(dryJson.path("success").asBoolean());
        assertTrue(dryJson.path("dryRun").asBoolean());
        assertEquals("CREATE", dryJson.path("changedFiles").get(0).path("kind").asText());
        assertEquals("notes.txt", dryJson.path("changedFiles").get(0).path("path").asText());
        assertTrue(dryJson.path("diffLines").size() > 0);
        assertFalse(Files.exists(projectDir.resolve("notes.txt")));

        outBuf.reset();
        assertEquals(1, Main.run(new String[]{"--unknown-flag", "--json"}));
        JsonNode argErrJson = mapper.readTree(outBuf.toString(StandardCharsets.UTF_8));
        assertFalse(argErrJson.path("success").asBoolean());
        assertTrue(argErrJson.path("error").asText().contains("Unknown argument"));
    }

    @Test
    void shouldSupportPreserveFormattingAndClasspathAndVerifyTimeoutCliFlags() throws Exception {
        Path projectDir = tempRoot.resolve("cli-flags-proj");
        Path javaFile = projectDir.resolve("src/main/java/demo/Styled.java");
        Files.createDirectories(javaFile.getParent());
        Files.writeString(javaFile, """
                package demo;

                public class Styled {
                    private int   keepSpacing  =  1; // keep
                    public void work() {}
                }
                """, StandardCharsets.UTF_8);

        Path patch = tempRoot.resolve("preserve-cli.json");
        Files.writeString(patch, """
                {
                  "schemaVersion": "1.0",
                  "changes": [
                    {
                      "id": "add-field",
                      "action": "CREATE",
                      "targetType": "JAVA_FIELD",
                      "filePath": "src/main/java/demo/Styled.java",
                      "target": { "enclosingType": "Styled" },
                      "payload": {
                        "modifiers": ["private"],
                        "type": "String",
                        "name": "added"
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        int code = Main.run(new String[]{
                "-p", projectDir.toString(),
                "-f", patch.toString(),
                "--preserve-formatting",
                "-cp", projectDir + File.pathSeparator + tempRoot,
                "--encoding", "UTF-8",
                "--verify-cmd", "java -version",
                "--verify-timeout", "30"
        });
        assertEquals(0, code);

        String updated = Files.readString(javaFile, StandardCharsets.UTF_8);
        assertTrue(updated.contains("private int   keepSpacing  =  1; // keep"), updated);
        assertTrue(updated.contains("private String added;"), updated);
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("[verify] Command succeeded:"));
    }
}
