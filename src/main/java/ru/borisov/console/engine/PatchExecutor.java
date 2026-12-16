package ru.borisov.console.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ParserConfiguration;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.PatchDocument;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

public class PatchExecutor {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private final AstHelper astHelper;

    private final PayloadValidator payloadValidator;

    private final DiffFormatter diffFormatter;

    private final ProjectReferenceUpdater referenceUpdater;

    private final SqlFileProcessor sqlProcessor;

    private final YamlFileProcessor yamlProcessor;

    private final PropertiesFileProcessor propertiesProcessor;

    private final CsvFileProcessor csvProcessor;

    private final TomlFileProcessor tomlProcessor;

    private final XmlFileProcessor xmlProcessor;

    private final TextFileProcessor textProcessor;

    private final MavenProjectProcessor mavenProcessor;

    private final GradleProjectProcessor gradleProcessor;

    private final JavaModuleProcessor javaModuleProcessor;

    private final JavaPackageInfoProcessor javaPackageInfoProcessor;

    private final JavaPatchProcessor javaProcessor;

    private final JavaCommentProcessor javaCommentProcessor;

    private final JavaStatementProcessor javaStatementProcessor;

    private final FileOperationProcessor fileOperationProcessor;

    private final JavaPackageProcessor javaPackageProcessor;

    public PatchExecutor(ParserConfiguration.LanguageLevel languageLevel) {
        this.astHelper = new AstHelper(languageLevel, objectMapper);
        this.payloadValidator = new PayloadValidator();
        this.diffFormatter = new DiffFormatter();
        this.referenceUpdater = new ProjectReferenceUpdater(astHelper);
        this.sqlProcessor = new SqlFileProcessor(astHelper);
        this.yamlProcessor = new YamlFileProcessor(astHelper);
        this.propertiesProcessor = new PropertiesFileProcessor(astHelper);
        this.csvProcessor = new CsvFileProcessor(astHelper);
        this.tomlProcessor = new TomlFileProcessor(astHelper);
        this.xmlProcessor = new XmlFileProcessor(astHelper);
        this.textProcessor = new TextFileProcessor(astHelper);
        this.fileOperationProcessor = new FileOperationProcessor(astHelper, referenceUpdater);
        this.javaPackageProcessor = new JavaPackageProcessor(astHelper, referenceUpdater);
        this.mavenProcessor = new MavenProjectProcessor(astHelper);
        this.gradleProcessor = new GradleProjectProcessor(astHelper);
        this.javaModuleProcessor = new JavaModuleProcessor(astHelper);
        this.javaPackageInfoProcessor = new JavaPackageInfoProcessor(astHelper);
        this.javaProcessor = new JavaPatchProcessor(astHelper, new PlacementResolver(astHelper), referenceUpdater);
        this.javaCommentProcessor = new JavaCommentProcessor(astHelper, javaProcessor);
        this.javaStatementProcessor = new JavaStatementProcessor(astHelper, javaProcessor);
    }

    public List<String> validate(Path patchJsonPath) throws IOException {
        PatchDocument doc = objectMapper.readValue(patchJsonPath.toFile(), PatchDocument.class);
        if (doc.changes == null || doc.changes.isEmpty()) {
            return List.of("No changes found in patch document.");
        }
        List<String> results = new ArrayList<>();
        for (int i = 0; i < doc.changes.size(); i++) {
            ChangeOperation op = doc.changes.get(i);
            String stepLabel = (op.id != null ? op.id : "step-" + (i + 1));
            validateOperationBasic(op, stepLabel);
            payloadValidator.validate(op, stepLabel);
            results.add("[" + stepLabel + "] VALID: " + op.action + " " + op.targetType + " " + op.filePath);
        }
        return results;
    }

    public List<String> execute(Path projectRoot, Path patchJsonPath, boolean dryRun, boolean backup) throws IOException {
        return execute(projectRoot, patchJsonPath, dryRun, backup, null, false);
    }

    public List<String> execute(Path projectRoot, Path patchJsonPath, boolean dryRun, boolean backup, String verifyCommand) throws IOException {
        return execute(projectRoot, patchJsonPath, dryRun, backup, verifyCommand, false);
    }

    public List<String> execute(Path projectRoot, Path patchJsonPath, boolean dryRun, boolean backup, String verifyCommand, boolean showDiff) throws IOException {
        if (!Files.isDirectory(projectRoot)) {
            throw new IllegalArgumentException("Project root is not a directory: " + projectRoot);
        }
        PatchDocument doc = objectMapper.readValue(patchJsonPath.toFile(), PatchDocument.class);
        if (doc.changes == null || doc.changes.isEmpty()) {
            return List.of("No changes found in patch document.");
        }
        List<String> results = new ArrayList<>();
        Path normalizedRoot = projectRoot.toAbsolutePath().normalize();
        ProjectWorkspace workspace = new ProjectWorkspace(dryRun, backup);
        workspace.setProjectRoot(normalizedRoot);
        for (int i = 0; i < doc.changes.size(); i++) {
            ChangeOperation op = doc.changes.get(i);
            String stepLabel = (op.id != null ? op.id : "step-" + (i + 1));
            validateOperationBasic(op, stepLabel);
            payloadValidator.validate(op, stepLabel);
            Path targetFile = normalizedRoot.resolve(op.filePath).normalize();
            if (!targetFile.startsWith(normalizedRoot)) {
                throw new SecurityException("Path traversal blocked for: " + op.filePath);
            }
            try {
                String msg = switch(op.targetType) {
                    case SQL_FILE ->
                        sqlProcessor.apply(targetFile, op, workspace);
                    case YAML_FILE ->
                        yamlProcessor.apply(targetFile, op, workspace);
                    case PROPERTIES_FILE ->
                        propertiesProcessor.apply(targetFile, op, workspace);
                    case CSV_FILE ->
                        csvProcessor.apply(targetFile, op, workspace);
                    case TOML_FILE ->
                        tomlProcessor.apply(targetFile, op, workspace);
                    case XML_FILE ->
                        xmlProcessor.apply(targetFile, op, workspace);
                    case TEXT_FILE ->
                        textProcessor.apply(targetFile, op, workspace);
                    case FILE_MOVE, FILE_COPY ->
                        fileOperationProcessor.apply(normalizedRoot, targetFile, op, workspace);
                    case JAVA_PACKAGE ->
                        javaPackageProcessor.apply(normalizedRoot, targetFile, op, workspace);
                    case MAVEN_PROJECT ->
                        mavenProcessor.apply(targetFile, op, workspace);
                    case GRADLE_PROJECT ->
                        gradleProcessor.apply(targetFile, op, workspace);
                    case JAVA_MODULE ->
                        javaModuleProcessor.apply(targetFile, op, workspace);
                    case JAVA_PACKAGE_INFO ->
                        javaPackageInfoProcessor.apply(targetFile, op, workspace);
                    case JAVA_COMMENT ->
                        javaCommentProcessor.apply(targetFile, op, workspace);
                    case JAVA_STATEMENT ->
                        javaStatementProcessor.apply(targetFile, op, workspace);
                    default ->
                        javaProcessor.apply(normalizedRoot, targetFile, op, workspace);
                };
                results.add("[" + stepLabel + "] " + msg);
            } catch (Exception e) {
                throw new RuntimeException("Failed at operation [" + stepLabel + "] (" + op.targetType + " " + op.action + " " + op.filePath + "): " + e.getMessage(), e);
            }
        }
        List<String> diffLines = showDiff ? diffFormatter.format(normalizedRoot, workspace.collectChanges()) : List.of();
        if (!dryRun) {
            workspace.commit();
            if (verifyCommand != null && !verifyCommand.isBlank()) {
                runVerifyCommand(normalizedRoot, verifyCommand, workspace);
                results.add("[verify] Command succeeded: " + verifyCommand);
            }
        }
        if (!diffLines.isEmpty()) {
            results.addAll(diffLines);
        }
        return results;
    }

    public Map<String, List<ChangeOperation>> groupByFile(Path patchJsonPath) throws IOException {
        PatchDocument doc = objectMapper.readValue(patchJsonPath.toFile(), PatchDocument.class);
        if (doc.changes == null || doc.changes.isEmpty()) {
            return Map.of();
        }
        return doc.changes.stream().collect(Collectors.groupingBy(op -> op.filePath, LinkedHashMap::new, Collectors.toList()));
    }

    private void validateOperationBasic(ChangeOperation op, String stepLabel) {
        if (op.action == null || op.targetType == null || op.filePath == null || op.filePath.isBlank()) {
            throw new IllegalArgumentException("Invalid operation at " + stepLabel + ": action, targetType and filePath are required");
        }
        if (op.filePath.contains("..") && Path.of(op.filePath).normalize().startsWith("..")) {
            throw new SecurityException("Path traversal blocked for: " + op.filePath);
        }
    }

    private void runVerifyCommand(Path projectRoot, String command, ProjectWorkspace workspace) throws IOException {
        boolean isWindows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
        ProcessBuilder pb = isWindows ? new ProcessBuilder("cmd", "/c", command) : new ProcessBuilder("sh", "-c", command);
        pb.directory(projectRoot.toFile());
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                workspace.rollback();
                throw new RuntimeException("Verification command failed (exit=" + exitCode + "), changes rolled back:\n" + output);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            workspace.rollback();
            throw new RuntimeException("Verification command interrupted, changes rolled back", e);
        }
    }
}
