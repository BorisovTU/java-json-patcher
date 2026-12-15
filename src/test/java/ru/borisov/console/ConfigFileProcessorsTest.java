package ru.borisov.console.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ParserConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.model.PatchModels.ActionType;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TargetType;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ConfigFileProcessorsTest {

    @TempDir
    Path tempRoot;

    private final AstHelper ast = new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper());

    @Test
    void propertiesShouldSupportMultilineContinuationsEscapedKeysAndComments() throws Exception {
        Path file = tempRoot.resolve("app.properties");
        Files.writeString(file, """
                # App config
                app.list=one,\\
                  two,\\
                  three
                escaped\\:key = oldVal
                obsolete=true
                """, StandardCharsets.UTF_8);

        PropertiesFileProcessor proc = new PropertiesFileProcessor(ast);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);

        ChangeOperation op = new ChangeOperation();
        op.action = ActionType.MODIFY;
        op.targetType = TargetType.PROPERTIES_FILE;
        op.filePath = "app.properties";
        op.payload = Map.of(
                "set", Map.of(
                        "app.list", "single",
                        "escaped:key", "newVal",
                        "my key", "value"
                ),
                "remove", List.of("obsolete")
        );

        proc.apply(file, op, ws);
        String out = ws.readString(file);

        assertTrue(out.contains("# App config"));
        assertTrue(out.contains("app.list=single"));
        assertFalse(out.contains("two"));
        assertTrue(out.contains("escaped\\:key = newVal"));
        assertTrue(out.contains("my\\ key=value"));
        assertFalse(out.contains("obsolete"));
    }

    @Test
    void yamlShouldPreserveCommentsOnModify() throws Exception {
        Path file = tempRoot.resolve("application.yaml");
        Files.writeString(file, """
                # Top server comment
                server:
                  port: 8080 # HTTP port
                  host: localhost
                features:
                  - auth # existing item
                legacy:
                  enabled: true
                """, StandardCharsets.UTF_8);

        YamlFileProcessor proc = new YamlFileProcessor(ast);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);

        ChangeOperation op = new ChangeOperation();
        op.action = ActionType.MODIFY;
        op.targetType = TargetType.YAML_FILE;
        op.filePath = "application.yaml";
        op.payload = Map.of(
                "set", Map.of("server.port", 9090),
                "appendToList", Map.of("features", List.of("auth", "metrics")),
                "remove", List.of("legacy")
        );

        proc.apply(file, op, ws);
        String out = ws.readString(file);

        assertTrue(out.contains("# Top server comment"), "Top comment must be preserved:\n" + out);
        assertTrue(out.contains("# HTTP port"), "Inline comment must be preserved:\n" + out);
        assertTrue(out.contains("9090"));
        assertTrue(out.contains("metrics"));
        assertFalse(out.contains("legacy"));
        // "auth" не должен дублироваться
        assertEquals(out.indexOf("auth"), out.lastIndexOf("auth"));
    }

    @Test
    void xmlShouldRejectXxeAndSupportNamespacesAndAttributeRemoval() throws Exception {
        XmlFileProcessor proc = new XmlFileProcessor(ast);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);

        Path xxeFile = tempRoot.resolve("xxe.xml");
        ChangeOperation xxeCreate = new ChangeOperation();
        xxeCreate.action = ActionType.CREATE;
        xxeCreate.targetType = TargetType.XML_FILE;
        xxeCreate.filePath = "xxe.xml";
        xxeCreate.payload = Map.of(
                "content", "<!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><root>&xxe;</root>"
        );
        assertThrows(IllegalArgumentException.class, () -> proc.apply(xxeFile, xxeCreate, ws));

        Path nsFile = tempRoot.resolve("ns.xml");
        Files.writeString(nsFile, """
                <config xmlns="urn:demo:cfg">
                    <entry key="a" temp="1">old</entry>
                </config>
                """, StandardCharsets.UTF_8);

        Map<String, Object> modAttrRemove = new java.util.HashMap<>();
        modAttrRemove.put("xpath", "/cfg:config/cfg:entry[@key='a']");
        modAttrRemove.put("name", "temp");
        modAttrRemove.put("value", null);

        ChangeOperation nsMod = new ChangeOperation();
        nsMod.action = ActionType.MODIFY;
        nsMod.targetType = TargetType.XML_FILE;
        nsMod.filePath = "ns.xml";
        nsMod.payload = Map.of(
                "namespaces", Map.of("cfg", "urn:demo:cfg"),
                "setText", Map.of("/cfg:config/cfg:entry[@key='a']", "updated"),
                "setAttributes", List.of(modAttrRemove),
                "appendXml", List.of(Map.of("parentXpath", "/cfg:config", "xml", "<entry key=\"b\">added</entry>"))
        );

        proc.apply(nsFile, nsMod, ws);
        String out = ws.readString(nsFile);
        assertTrue(out.contains(">updated</entry>"));
        assertFalse(out.contains("temp="));
        assertTrue(out.contains("key=\"b\""));
    }

    @Test
    void tomlCsvAndTextProcessorsShouldHandleEdgeCases() throws Exception {
        ProjectWorkspace ws = new ProjectWorkspace(false, false);

        // TOML
        Path tomlFile = tempRoot.resolve("config.toml");
        TomlFileProcessor tomlProc = new TomlFileProcessor(ast);
        ChangeOperation tomlCreate = new ChangeOperation();
        tomlCreate.action = ActionType.CREATE;
        tomlCreate.targetType = TargetType.TOML_FILE;
        tomlCreate.filePath = "config.toml";
        tomlCreate.payload = Map.of("sections", Map.of("app", Map.of("name", "demo", "retries", 3)));
        tomlProc.apply(tomlFile, tomlCreate, ws);

        ChangeOperation tomlMod = new ChangeOperation();
        tomlMod.action = ActionType.MODIFY;
        tomlMod.targetType = TargetType.TOML_FILE;
        tomlMod.filePath = "config.toml";
        tomlMod.payload = Map.of(
                "set", Map.of("app", Map.of("retries", 5), "db", Map.of("enabled", true)),
                "remove", Map.of("app", List.of("name"))
        );
        tomlProc.apply(tomlFile, tomlMod, ws);
        String tomlOut = ws.readString(tomlFile);
        assertTrue(tomlOut.contains("retries = 5"));
        assertFalse(tomlOut.contains("name = "));
        assertTrue(tomlOut.contains("[db]\nenabled = true"));

        // CSV с разделителем ';' и вставкой колонки по индексу
        Path csvFile = tempRoot.resolve("data.csv");
        CsvFileProcessor csvProc = new CsvFileProcessor(ast);
        ChangeOperation csvCreate = new ChangeOperation();
        csvCreate.action = ActionType.CREATE;
        csvCreate.targetType = TargetType.CSV_FILE;
        csvCreate.filePath = "data.csv";
        csvCreate.payload = Map.of(
                "delimiter", ";",
                "headers", List.of("id", "name"),
                "rows", List.of(List.of("1", "a;b"))
        );
        csvProc.apply(csvFile, csvCreate, ws);

        ChangeOperation csvMod = new ChangeOperation();
        csvMod.action = ActionType.MODIFY;
        csvMod.targetType = TargetType.CSV_FILE;
        csvMod.filePath = "data.csv";
        csvMod.payload = Map.of(
                "delimiter", ";",
                "renameColumns", Map.of("name", "title"),
                "addColumns", List.of(Map.of("name", "status", "defaultValue", "NEW", "index", 1))
        );
        csvProc.apply(csvFile, csvMod, ws);
        String csvOut = ws.readString(csvFile);
        assertTrue(csvOut.contains("id;status;title"));
        assertTrue(csvOut.contains("1;NEW;\"a;b\""));

        // TEXT_FILE regex удаление и вставка
        Path txtFile = tempRoot.resolve("notes.txt");
        TextFileProcessor txtProc = new TextFileProcessor(ast);
        ChangeOperation txtCreate = new ChangeOperation();
        txtCreate.action = ActionType.CREATE;
        txtCreate.targetType = TargetType.TEXT_FILE;
        txtCreate.filePath = "notes.txt";
        txtCreate.payload = Map.of("lines", List.of("# comment", "keep=1", "drop_me=2", "end"));
        txtProc.apply(txtFile, txtCreate, ws);

        ChangeOperation txtMod = new ChangeOperation();
        txtMod.action = ActionType.MODIFY;
        txtMod.targetType = TargetType.TEXT_FILE;
        txtMod.filePath = "notes.txt";
        txtMod.payload = Map.of(
                "removeLinesRegex", List.of("^drop_.*"),
                "insertAfter", Map.of("anchor", "keep=1", "content", "inserted=true"),
                "prepend", "// header"
        );
        txtProc.apply(txtFile, txtMod, ws);
        String txtOut = ws.readString(txtFile);
        assertTrue(txtOut.startsWith("// header\n"));
        assertFalse(txtOut.contains("drop_me"));
        assertTrue(txtOut.contains("keep=1\ninserted=true\nend"));
    }
}
