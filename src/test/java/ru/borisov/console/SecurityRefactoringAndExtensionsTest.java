package ru.borisov.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ParserConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.engine.*;
import ru.borisov.console.model.PatchModels.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SecurityRefactoringAndExtensionsTest {

    @TempDir
    Path tempRoot;

    private final ObjectMapper mapper = new ObjectMapper();
    private final AstHelper ast = new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, mapper);

    private PrintStream originalOut;
    private PrintStream originalErr;
    private InputStream originalIn;
    private ByteArrayOutputStream outBuf;
    private ByteArrayOutputStream errBuf;

    @BeforeEach
    void captureIo() {
        originalOut = System.out;
        originalErr = System.err;
        originalIn = System.in;
        outBuf = new ByteArrayOutputStream();
        errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void restoreIo() {
        System.setOut(originalOut);
        System.setErr(originalErr);
        System.setIn(originalIn);
    }

    @Test
    void payloadValidatorShouldEnforceStrictNestedKeysEnumsAndFixedAllowedKeys() {
        PayloadValidator validator = new PayloadValidator();

        // JAVA_COMMENT now accepts "static"
        ChangeOperation commentStatic = new ChangeOperation();
        commentStatic.action = ActionType.CREATE;
        commentStatic.targetType = TargetType.JAVA_COMMENT;
        commentStatic.filePath = "A.java";
        commentStatic.payload = Map.of("scope", "INITIALIZER", "static", true, "text", "Init doc");
        assertDoesNotThrow(() -> validator.validate(commentStatic, "c-static"));

        // JAVA_STATEMENT rejects moveToPackage
        ChangeOperation badStmt = new ChangeOperation();
        badStmt.action = ActionType.MODIFY;
        badStmt.targetType = TargetType.JAVA_STATEMENT;
        badStmt.filePath = "A.java";
        badStmt.payload = Map.of("operation", "APPEND", "code", "return;", "moveToPackage", "com.other");
        assertThrows(IllegalArgumentException.class, () -> validator.validate(badStmt, "stmt-pkg"));

        // Strict nested key validation rejects typo in TextReplacement
        ChangeOperation badNestedRep = new ChangeOperation();
        badNestedRep.action = ActionType.MODIFY;
        badNestedRep.targetType = TargetType.TEXT_FILE;
        badNestedRep.filePath = "a.txt";
        badNestedRep.payload = Map.of("replacements", List.of(Map.of("find", "a", "replace", "b", "regexx", true)));
        IllegalArgumentException nestedEx = assertThrows(
                IllegalArgumentException.class, () -> validator.validate(badNestedRep, "bad-nested"));
        assertTrue(nestedEx.getMessage().contains("Unknown nested key 'regexx'"));

        // Strict enum validation rejects invalid kind
        ChangeOperation badEnum = new ChangeOperation();
        badEnum.action = ActionType.CREATE;
        badEnum.targetType = TargetType.JAVA_TYPE;
        badEnum.filePath = "A.java";
        badEnum.payload = Map.of("name", "A", "kind", "STRUCT");
        assertThrows(IllegalArgumentException.class, () -> validator.validate(badEnum, "bad-enum"));
    }

    @Test
    void shouldHandleTopLevelIfNotExistsParameterLocalVarCatchRenameDefaultArgsAndLocalTypeCrud() throws Exception {
        Path projectDir = tempRoot.resolve("java-fixes");
        Path svcFile = projectDir.resolve("src/main/java/demo/Service.java");
        Path callerFile = projectDir.resolve("src/main/java/demo/Caller.java");
        Files.createDirectories(svcFile.getParent());
        Files.writeString(svcFile, """
                package demo;
                import java.util.function.IntUnaryOperator;
                public class Service {
                    public int compute(int val) {
                        int acc = val + 1;
                        IntUnaryOperator shadowed = val2 -> {
                            int acc2 = val2;
                            return acc2;
                        };
                        try {
                            acc = acc + val;
                        } catch (RuntimeException ex) {
                            throw new IllegalStateException(ex);
                        }
                        class Helper {
                            int run() { return 1; }
                        }
                        return acc + shadowed.applyAsInt(val);
                    }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(callerFile, """
                package demo;
                public class Caller {
                    public int call(Service s) {
                        return s.compute(5);
                    }
                }
                """, StandardCharsets.UTF_8);

        Path patch = tempRoot.resolve("java-fixes.json");
        Files.writeString(patch, """
                {
                  "schemaVersion": "1.0",
                  "changes": [
                    {
                      "id": "skip-existing-top",
                      "action": "CREATE",
                      "targetType": "JAVA_TYPE",
                      "filePath": "src/main/java/demo/Service.java",
                      "payload": { "name": "Service", "packageName": "demo", "ifNotExists": true }
                    },
                    {
                      "id": "rename-param",
                      "action": "MODIFY",
                      "targetType": "JAVA_PARAMETER",
                      "filePath": "src/main/java/demo/Service.java",
                      "target": { "enclosingType": "Service", "name": "compute", "parameterName": "val" },
                      "payload": { "newName": "input" }
                    },
                    {
                      "id": "rename-local",
                      "action": "MODIFY",
                      "targetType": "JAVA_LOCAL_VARIABLE",
                      "filePath": "src/main/java/demo/Service.java",
                      "target": { "enclosingType": "Service", "name": "compute", "variableName": "acc" },
                      "payload": { "newName": "total" }
                    },
                    {
                      "id": "rename-catch-var",
                      "action": "MODIFY",
                      "targetType": "JAVA_CATCH_CLAUSE",
                      "filePath": "src/main/java/demo/Service.java",
                      "target": { "enclosingType": "Service", "name": "compute", "exceptionVariable": "ex" },
                      "payload": { "newVariable": "err" }
                    },
                    {
                      "id": "modify-local-type",
                      "action": "MODIFY",
                      "targetType": "JAVA_LOCAL_TYPE",
                      "filePath": "src/main/java/demo/Service.java",
                      "target": { "enclosingType": "Service", "name": "compute", "localType": "Helper" },
                      "payload": { "newName": "RenamedHelper" }
                    },
                    {
                      "id": "delete-local-type",
                      "action": "DELETE",
                      "targetType": "JAVA_LOCAL_TYPE",
                      "filePath": "src/main/java/demo/Service.java",
                      "target": { "enclosingType": "Service", "name": "compute", "localType": "RenamedHelper" }
                    },
                    {
                      "id": "method-default-args",
                      "action": "MODIFY",
                      "targetType": "JAVA_METHOD",
                      "filePath": "src/main/java/demo/Service.java",
                      "target": { "enclosingType": "Service", "name": "compute", "signature": "(int)" },
                      "payload": {
                        "newName": "computeWithBias",
                        "parameters": [
                          { "type": "int", "name": "input" },
                          { "type": "int", "name": "bias" }
                        ],
                        "defaultArgs": ["10"],
                        "updateReferences": true
                      }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);
        List<String> log = executor.execute(projectDir, patch, false, false);
        assertTrue(log.get(0).contains("SKIPPED existing Java file"));

        String svcOut = Files.readString(svcFile, StandardCharsets.UTF_8);
        assertTrue(svcOut.contains("int total = input + 1;"), svcOut);
        assertTrue(svcOut.contains("total = total + input;"), svcOut);
        assertTrue(svcOut.contains("catch (RuntimeException err)"), svcOut);
        assertTrue(svcOut.contains("new IllegalStateException(err)"), svcOut);
        assertTrue(svcOut.contains("return total + shadowed.applyAsInt(input);"), svcOut);
        assertFalse(svcOut.contains("RenamedHelper"), svcOut);
        assertTrue(svcOut.contains("computeWithBias(int input, int bias)"), svcOut);

        String callerOut = Files.readString(callerFile, StandardCharsets.UTF_8);
        assertTrue(callerOut.contains("s.computeWithBias(5, 10)"), callerOut);
    }

    @Test
    void referenceUpdaterShouldNotCorruptUnrelatedJavadocOrSiblingPackageStrings() throws Exception {
        Path projectDir = tempRoot.resolve("ref-safety");
        Path orderFile = projectDir.resolve("src/main/java/com/acme/pay/Order.java");
        Path userFile = projectDir.resolve("src/main/java/com/acme/user/User.java");
        Path siblingFile = projectDir.resolve("src/main/java/com/acme/payment/PaymentService.java");
        Files.createDirectories(orderFile.getParent());
        Files.createDirectories(userFile.getParent());
        Files.createDirectories(siblingFile.getParent());

        Files.writeString(orderFile, """
                package com.acme.pay;
                /** See {@link #getId} and {@link Order#getId}. */
                public class Order {
                    public String getId() { return "1"; }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(userFile, """
                package com.acme.user;
                /** Unrelated {@link User#getId} and {@link #getId}. */
                public class User {
                    public String getId() { return "u"; }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(siblingFile, """
                package com.acme.payment;
                public class PaymentService {
                    public static final String SIBLING = "com.acme.payment.PaymentService";
                    public static final String TARGET = "com.acme.pay.Order";
                }
                """, StandardCharsets.UTF_8);

        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ProjectReferenceUpdater updater = new ProjectReferenceUpdater(ast);

        updater.updateMethodReferences(projectDir, ws, "com.acme.pay.Order", "getId", "getOrderId", "()", null, null);
        String orderAfter = ws.readString(orderFile);
        String userAfter = ws.readString(userFile);
        assertTrue(orderAfter.contains("{@link #getOrderId}") && orderAfter.contains("{@link Order#getOrderId}"), orderAfter);
        assertTrue(userAfter.contains("{@link User#getId}") && userAfter.contains("{@link #getId}"),
                "Unrelated User Javadoc must NOT be modified:\n" + userAfter);

        updater.updatePackageReferences(projectDir, ws, "com.acme.pay", "com.acme.billing", false, false);
        String siblingAfter = ws.readString(siblingFile);
        assertTrue(siblingAfter.contains("\"com.acme.payment.PaymentService\""),
                "Sibling package prefix must NOT be corrupted:\n" + siblingAfter);
        assertTrue(siblingAfter.contains("\"com.acme.billing.Order\""), siblingAfter);
    }

    @Test
    void mavenProcessorShouldBlockXxePreserveClassifierDependenciesAndSupportExtendedModify() throws Exception {
        MavenProjectProcessor maven = new MavenProjectProcessor(ast);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        Path pom = tempRoot.resolve("pom.xml");
        Files.writeString(pom, """
                <!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.demo</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                </project>
                """, StandardCharsets.UTF_8);

        ChangeOperation xxeOp = new ChangeOperation();
        xxeOp.action = ActionType.MODIFY;
        xxeOp.targetType = TargetType.MAVEN_PROJECT;
        xxeOp.filePath = "pom.xml";
        xxeOp.payload = Map.of("version", "2.0.0");
        assertThrows(IllegalArgumentException.class, () -> maven.apply(pom, xxeOp, ws));

        // Classifier preservation + parent/repositories/dependencyManagement on MODIFY
        Path cleanPom = tempRoot.resolve("clean-pom.xml");
        Files.writeString(cleanPom, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.demo</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>com.foo</groupId>
                            <artifactId>lib</artifactId>
                            <version>1.0</version>
                        </dependency>
                        <dependency>
                            <groupId>com.foo</groupId>
                            <artifactId>lib</artifactId>
                            <version>1.0</version>
                            <classifier>tests</classifier>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>
                </project>
                """, StandardCharsets.UTF_8);

        ChangeOperation modOp = new ChangeOperation();
        modOp.action = ActionType.MODIFY;
        modOp.targetType = TargetType.MAVEN_PROJECT;
        modOp.filePath = "clean-pom.xml";
        modOp.payload = Map.of(
                "groupId", "com.demo.v2",
                "addDependencies", List.of(Map.of("groupId", "com.foo", "artifactId", "lib", "version", "2.0")),
                "addRepositories", List.of(Map.of("id", "internal", "url", "https://repo.example.com")),
                "addDependencyManagement", List.of(Map.of("groupId", "org.junit", "artifactId", "junit-bom", "version", "5.11.4", "type", "pom", "scope", "import"))
        );
        maven.apply(cleanPom, modOp, ws);
        String out = ws.readString(cleanPom);
        assertTrue(out.contains("<groupId>com.demo.v2</groupId>"), out);
        assertTrue(out.contains("<version>2.0</version>"), out);
        assertTrue(out.contains("<classifier>tests</classifier>"), "Classifier dependency must not be wiped:\n" + out);
        assertTrue(out.contains("<url>https://repo.example.com</url>"), out);
        assertTrue(out.contains("<dependencyManagement>"), out);
    }

    @Test
    void workspaceShouldBlockSymlinkEscapeSupportCaseOnlyRenameAndBackupDir() throws Exception {
        Path outside = tempRoot.resolve("outside");
        Files.createDirectories(outside);
        Path secret = outside.resolve("secret.txt");
        Files.writeString(secret, "secret", StandardCharsets.UTF_8);

        Path projectDir = tempRoot.resolve("proj-sec");
        Files.createDirectories(projectDir);
        Path link = projectDir.resolve("escape");
        Files.createSymbolicLink(link, outside);

        Path escapePatch = tempRoot.resolve("escape-patch.json");
        Files.writeString(escapePatch, """
                {
                  "schemaVersion": "1.0",
                  "changes": [
                    {
                      "id": "evil",
                      "action": "MODIFY",
                      "targetType": "TEXT_FILE",
                      "filePath": "escape/secret.txt",
                      "payload": { "content": "pwned" }
                    }
                  ]
                }
                """, StandardCharsets.UTF_8);

        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);
        assertThrows(SecurityException.class, () -> executor.execute(projectDir, escapePatch, false, false));
        assertEquals("secret", Files.readString(secret, StandardCharsets.UTF_8));

        // Case-only rename + backupDir
        Path lower = projectDir.resolve("foo.txt");
        Path upper = projectDir.resolve("Foo.txt");
        Path bakDir = tempRoot.resolve("backups");
        Files.writeString(lower, "hello\n", StandardCharsets.UTF_8);

        ProjectWorkspace ws = new ProjectWorkspace(false, true, StandardCharsets.UTF_8, bakDir);
        ws.setProjectRoot(projectDir);
        ws.move(lower, upper, "HELLO\n");
        ws.commit();
        assertTrue(Files.exists(upper));
        assertEquals("HELLO\n", Files.readString(upper, StandardCharsets.UTF_8));
        assertTrue(Files.exists(bakDir.resolve("foo.txt.bak")));
        assertFalse(Files.exists(projectDir.resolve("foo.txt.bak")));

        ws.rollback();
        assertTrue(Files.exists(lower));
        assertEquals("hello\n", Files.readString(lower, StandardCharsets.UTF_8));
        assertFalse(Files.exists(bakDir.resolve("foo.txt.bak")));
    }

    @Test
    void shouldSupportJsonFileMultiDocYamlEnhancedTomlGradleBracesLookaroundRegexAndDiff() throws Exception {
        ProjectWorkspace ws = new ProjectWorkspace(false, false);

        // JSON_FILE
        Path jsonFile = tempRoot.resolve("config.json");
        JsonFileProcessor jsonProc = new JsonFileProcessor(ast);
        ChangeOperation jCreate = new ChangeOperation();
        jCreate.action = ActionType.CREATE;
        jCreate.targetType = TargetType.JSON_FILE;
        jCreate.filePath = "config.json";
        jCreate.payload = Map.of("data", Map.of("app", Map.of("name", "demo"), "tags", List.of("a")));
        jsonProc.apply(jsonFile, jCreate, ws);

        ChangeOperation jMod = new ChangeOperation();
        jMod.action = ActionType.MODIFY;
        jMod.targetType = TargetType.JSON_FILE;
        jMod.filePath = "config.json";
        jMod.payload = Map.of(
                "set", Map.of("/app/a~1b", 42, "app.version", "1.2"),
                "appendToList", Map.of("tags", List.of("a", "b")),
                "allowDuplicates", true
        );
        jsonProc.apply(jsonFile, jMod, ws);
        JsonNode parsedJson = mapper.readTree(ws.readString(jsonFile));
        assertEquals(42, parsedJson.path("app").path("a/b").asInt());
        assertEquals(3, parsedJson.path("tags").size());

        // Multi-document YAML
        Path yamlFile = tempRoot.resolve("multi.yml");
        Files.writeString(yamlFile, """
                server:
                  port: 8080
                ---
                spring:
                  config:
                    activate:
                      on-profile: prod
                server:
                  port: 9000
                """, StandardCharsets.UTF_8);
        YamlFileProcessor yamlProc = new YamlFileProcessor(ast);
        ChangeOperation yMod = new ChangeOperation();
        yMod.action = ActionType.MODIFY;
        yMod.targetType = TargetType.YAML_FILE;
        yMod.filePath = "multi.yml";
        yMod.payload = Map.of("documentIndex", 1, "set", Map.of("server.port", 9443));
        yamlProc.apply(yamlFile, yMod, ws);
        String yamlOut = ws.readString(yamlFile);
        assertTrue(yamlOut.contains("8080") && yamlOut.contains("9443") && yamlOut.contains("---"), yamlOut);

        // Enhanced TOML (inline comment preservation, multiline array, [[array_of_tables]])
        Path tomlFile = tempRoot.resolve("cargo.toml");
        Files.writeString(tomlFile, """
                [app]
                name = "old" # keep comment
                items = [
                  "a",
                  "b"
                ]

                [[plugins]]
                name = "keep-in-array-table"
                """, StandardCharsets.UTF_8);
        TomlFileProcessor tomlProc = new TomlFileProcessor(ast);
        ChangeOperation tMod = new ChangeOperation();
        tMod.action = ActionType.MODIFY;
        tMod.targetType = TargetType.TOML_FILE;
        tMod.filePath = "cargo.toml";
        tMod.payload = Map.of(
                "set", Map.of("app", Map.of("name", "new")),
                "remove", Map.of("app", List.of("items"))
        );
        tomlProc.apply(tomlFile, tMod, ws);
        String tomlOut = ws.readString(tomlFile);
        assertTrue(tomlOut.contains("name = \"new\" # keep comment"), tomlOut);
        assertFalse(tomlOut.contains("\"a\""), "Multiline array lines must be removed:\n" + tomlOut);
        assertTrue(tomlOut.contains("[[plugins]]\nname = \"keep-in-array-table\""), tomlOut);

        // Gradle brace-in-comment/string & comment-preserving gradle.properties
        Path gradleFile = tempRoot.resolve("build.gradle.kts");
        Path gradleProps = tempRoot.resolve("gradle.properties");
        Files.writeString(gradleFile, """
                dependencies {
                    // ignore stray brace } in comment
                    implementation("com.demo:lib:${ver}")
                    testImplementation("junit:junit:4.13.2")
                    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(gradleProps, "# Gradle tuning\norg.gradle.daemon=true\n", StandardCharsets.UTF_8);
        GradleProjectProcessor gradleProc = new GradleProjectProcessor(ast);
        ChangeOperation gMod = new ChangeOperation();
        gMod.action = ActionType.MODIFY;
        gMod.targetType = TargetType.GRADLE_PROJECT;
        gMod.filePath = "build.gradle.kts";
        gMod.payload = Map.of(
                "removeDependencies", List.of("junit:junit"),
                "addDependencies", List.of(Map.of("notation", "org.slf4j:slf4j-api:2.0.16")),
                "setGradleProperties", Map.of("org.gradle.caching", "true")
        );
        gradleProc.apply(gradleFile, gMod, ws);
        String gradleOut = ws.readString(gradleFile);
        assertFalse(gradleOut.contains("junit:junit:4.13.2"), gradleOut);
        assertTrue(gradleOut.contains("junit-jupiter:5.11.4"), gradleOut);
        assertTrue(gradleOut.contains("slf4j-api:2.0.16"), gradleOut);
        assertTrue(ws.readString(gradleProps).contains("# Gradle tuning"));

        // Lookbehind regex on Nth occurrence + fail-fast on non-matching regex
        TextReplacement lookbehind = new TextReplacement();
        lookbehind.find = "(?<=key=)val";
        lookbehind.replace = "NEW";
        lookbehind.regex = true;
        lookbehind.occurrence = 2;
        assertEquals("key=val; key=NEW", ast.applyReplacements("key=val; key=val", List.of(lookbehind)));

        TextReplacement noMatch = new TextReplacement();
        noMatch.find = "zzz+";
        noMatch.replace = "x";
        noMatch.regex = true;
        assertThrows(IllegalArgumentException.class, () -> ast.applyReplacements("abc", List.of(noMatch)));

        // DiffFormatter trailing newline & empty file
        DiffFormatter diff = new DiffFormatter();
        List<String> nlDiff = diff.format(tempRoot, List.of(
                new ProjectWorkspace.FileChange(tempRoot.resolve("a.txt"), "hello", "hello\n", ProjectWorkspace.ChangeKind.MODIFY),
                new ProjectWorkspace.FileChange(tempRoot.resolve("empty.txt"), null, "", ProjectWorkspace.ChangeKind.CREATE)
        ));
        String joined = String.join("\n", nlDiff);
        assertTrue(joined.contains("\\ No newline at end of file"), joined);
        assertTrue(joined.contains("@@ -0,0 +0,0 @@"), joined);
    }

    @Test
    void cliShouldSupportPrintSchemaVersionStdinAndStructuredVerifyFailureJson() throws Exception {
        // --print-schema
        assertEquals(0, Main.run(new String[]{"--print-schema"}));
        JsonNode schema = mapper.readTree(outBuf.toString(StandardCharsets.UTF_8));
        assertEquals("https://json-schema.org/draft/2020-12/schema", schema.path("$schema").asText());
        assertTrue(schema.path("$defs").path("AllowedPayloadKeysByOperation").has("JSON_FILE"));

        // --version --json
        outBuf.reset();
        assertEquals(0, Main.run(new String[]{"--version", "--json"}));
        JsonNode ver = mapper.readTree(outBuf.toString(StandardCharsets.UTF_8));
        assertEquals("java-json-patcher", ver.path("name").asText());
        assertFalse(ver.path("version").asText().isBlank());

        // --patch - (stdin) + --verify-cmd structured JSON failure report
        Path projectDir = tempRoot.resolve("stdin-proj");
        Files.createDirectories(projectDir);
        String patchJson = """
                {
                  "schemaVersion": "1.0",
                  "changes": [
                    {
                      "id": "s1",
                      "action": "CREATE",
                      "targetType": "JSON_FILE",
                      "filePath": "data.json",
                      "payload": { "data": { "ok": true } }
                    }
                  ]
                }
                """;
        System.setIn(new ByteArrayInputStream(patchJson.getBytes(StandardCharsets.UTF_8)));
        outBuf.reset();
        int exit = Main.run(new String[]{
                "-p", projectDir.toString(),
                "-f", "-",
                "--verify-cmd", "exit 7",
                "--json"
        });
        assertEquals(2, exit);
        JsonNode failReport = mapper.readTree(outBuf.toString(StandardCharsets.UTF_8));
        assertFalse(failReport.path("success").asBoolean());
        assertEquals(7, failReport.path("verification").path("exitCode").asInt());
        assertEquals("s1", failReport.path("operations").get(0).path("id").asText());
        assertEquals("data.json", failReport.path("changedFiles").get(0).path("path").asText());
        assertFalse(Files.exists(projectDir.resolve("data.json")), "Failed verification must roll back");
    }
}
