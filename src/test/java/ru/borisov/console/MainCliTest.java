package ru.borisov.console;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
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

        int missingCode = Main.run(new String[]{"--project", tempRoot.toString()});
        assertEquals(1, missingCode);

        int unknownFlagCode = Main.run(new String[]{"--unknown-flag"});
        assertEquals(1, unknownFlagCode);
        assertTrue(errBuf.toString(StandardCharsets.UTF_8).contains("Unknown argument"));

        int badLevelCode = Main.run(new String[]{"--java-level", "JAVA_99", "--patch", "p.json"});
        assertEquals(1, badLevelCode);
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
}
