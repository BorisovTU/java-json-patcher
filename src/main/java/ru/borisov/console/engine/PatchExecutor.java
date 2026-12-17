package ru.borisov.console.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ParserConfiguration;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.FileChangeSummary;
import ru.borisov.console.model.PatchModels.OperationReport;
import ru.borisov.console.model.PatchModels.PatchDocument;
import ru.borisov.console.model.PatchModels.PatchExecutionReport;
import ru.borisov.console.model.PatchModels.VerifyResult;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public class PatchExecutor {

    private static final int DEFAULT_VERIFY_TIMEOUT_SECONDS = 300;
    private static final int MAX_VERIFY_OUTPUT_BYTES = 512 * 1024;

    public static final class VerificationFailedException extends RuntimeException {
        private final PatchExecutionReport report;

        public VerificationFailedException(String message, PatchExecutionReport report) {
            super(message);
            this.report = report;
        }

        public VerificationFailedException(String message, PatchExecutionReport report, Throwable cause) {
            super(message, cause);
            this.report = report;
        }

        public PatchExecutionReport getReport() {
            return report;
        }
    }

    public record ExecutionOptions(
            boolean dryRun,
            boolean backup,
            String verifyCommand,
            int verifyTimeoutSeconds,
            boolean showDiff,
            boolean preserveFormatting,
            List<Path> classpathEntries,
            Charset encoding,
            Path backupDir
    ) {
        public ExecutionOptions(
                boolean dryRun,
                boolean backup,
                String verifyCommand,
                int verifyTimeoutSeconds,
                boolean showDiff,
                boolean preserveFormatting,
                List<Path> classpathEntries,
                Charset encoding) {
            this(dryRun, backup, verifyCommand, verifyTimeoutSeconds, showDiff,
                    preserveFormatting, classpathEntries, encoding, null);
        }

        public ExecutionOptions {
            classpathEntries = classpathEntries == null ? List.of() : List.copyOf(classpathEntries);
            encoding = encoding == null ? StandardCharsets.UTF_8 : encoding;
            if (verifyTimeoutSeconds < 0) {
                throw new IllegalArgumentException("verifyTimeoutSeconds must be >= 0");
            }
        }
    }

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AstHelper astHelper;
    private final JavaFormattingSupport formattingSupport;
    private final PayloadValidator payloadValidator;
    private final DiffFormatter diffFormatter;
    private final ProjectReferenceUpdater referenceUpdater;
    private final SqlFileProcessor sqlProcessor;
    private final YamlFileProcessor yamlProcessor;
    private final JsonFileProcessor jsonProcessor;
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
        this.formattingSupport = new JavaFormattingSupport(astHelper);
        this.payloadValidator = new PayloadValidator();
        this.diffFormatter = new DiffFormatter();
        this.referenceUpdater = new ProjectReferenceUpdater(astHelper, formattingSupport);
        this.sqlProcessor = new SqlFileProcessor(astHelper);
        this.yamlProcessor = new YamlFileProcessor(astHelper);
        this.jsonProcessor = new JsonFileProcessor(astHelper);
        this.propertiesProcessor = new PropertiesFileProcessor(astHelper);
        this.csvProcessor = new CsvFileProcessor(astHelper);
        this.tomlProcessor = new TomlFileProcessor(astHelper);
        this.xmlProcessor = new XmlFileProcessor(astHelper);
        this.textProcessor = new TextFileProcessor(astHelper);
        this.fileOperationProcessor = new FileOperationProcessor(astHelper, referenceUpdater, formattingSupport);
        this.javaPackageProcessor = new JavaPackageProcessor(astHelper, referenceUpdater, formattingSupport);
        this.mavenProcessor = new MavenProjectProcessor(astHelper);
        this.gradleProcessor = new GradleProjectProcessor(astHelper);
        this.javaModuleProcessor = new JavaModuleProcessor(astHelper, formattingSupport);
        this.javaPackageInfoProcessor = new JavaPackageInfoProcessor(astHelper, formattingSupport);
        this.javaProcessor = new JavaPatchProcessor(
                astHelper, new PlacementResolver(astHelper), referenceUpdater, formattingSupport);
        this.javaCommentProcessor = new JavaCommentProcessor(astHelper, javaProcessor, formattingSupport);
        this.javaStatementProcessor = new JavaStatementProcessor(astHelper, javaProcessor, formattingSupport);
    }

    public List<String> validate(Path patchJsonPath) throws IOException {
        PatchDocument doc = objectMapper.readValue(patchJsonPath.toFile(), PatchDocument.class);
        return validateDocument(doc);
    }

    public List<String> validateJson(String patchJsonContent) throws IOException {
        PatchDocument doc = objectMapper.readValue(patchJsonContent, PatchDocument.class);
        return validateDocument(doc);
    }

    private List<String> validateDocument(PatchDocument doc) {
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

    public List<String> execute(
            Path projectRoot, Path patchJsonPath, boolean dryRun, boolean backup, String verifyCommand)
            throws IOException {
        return execute(projectRoot, patchJsonPath, dryRun, backup, verifyCommand, false);
    }

    public List<String> execute(
            Path projectRoot,
            Path patchJsonPath,
            boolean dryRun,
            boolean backup,
            String verifyCommand,
            boolean showDiff) throws IOException {
        ExecutionOptions options = new ExecutionOptions(
                dryRun,
                backup,
                verifyCommand,
                DEFAULT_VERIFY_TIMEOUT_SECONDS,
                showDiff,
                false,
                List.of(),
                StandardCharsets.UTF_8,
                null
        );
        PatchExecutionReport report = executeDetailed(projectRoot, patchJsonPath, options);
        if (report.operations == null || report.operations.isEmpty()) {
            return List.of("No changes found in patch document.");
        }
        List<String> lines = new ArrayList<>();
        for (OperationReport op : report.operations) {
            String warnSuffix = (op.warnings != null && !op.warnings.isEmpty())
                    ? op.warnings.stream().map(w -> " [" + w + "]").collect(Collectors.joining())
                    : "";
            lines.add("[" + op.id + "] " + op.summary + warnSuffix);
        }
        if (report.verification != null) {
            lines.add("[verify] Command succeeded: " + report.verification.command);
        }
        if (report.diffLines != null && !report.diffLines.isEmpty()) {
            lines.addAll(report.diffLines);
        }
        return lines;
    }

    public PatchExecutionReport executeDetailed(
            Path projectRoot, Path patchJsonPath, ExecutionOptions options) throws IOException {
        PatchDocument doc = objectMapper.readValue(patchJsonPath.toFile(), PatchDocument.class);
        return executeDocumentDetailed(projectRoot, doc, patchJsonPath.toString(), options);
    }

    public PatchExecutionReport executeDetailedJson(
            Path projectRoot, String patchJsonContent, String patchLabel, ExecutionOptions options) throws IOException {
        PatchDocument doc = objectMapper.readValue(patchJsonContent, PatchDocument.class);
        return executeDocumentDetailed(projectRoot, doc, patchLabel, options);
    }

    private PatchExecutionReport executeDocumentDetailed(
            Path projectRoot, PatchDocument doc, String patchLabel, ExecutionOptions options) throws IOException {
        Objects.requireNonNull(options, "options must not be null");
        if (!Files.isDirectory(projectRoot)) {
            throw new IllegalArgumentException("Project root is not a directory: " + projectRoot);
        }
        Path normalizedRoot = projectRoot.toAbsolutePath().normalize();

        PatchExecutionReport report = new PatchExecutionReport();
        report.success = true;
        report.dryRun = options.dryRun();
        report.projectRoot = normalizedRoot.toString();
        report.patchFile = patchLabel;

        if (doc.changes == null || doc.changes.isEmpty()) {
            report.operations = List.of();
            report.changedFiles = List.of();
            return report;
        }

        List<OperationReport> operationReports = new ArrayList<>();
        ProjectWorkspace workspace = new ProjectWorkspace(
                options.dryRun(), options.backup(), options.encoding(), options.backupDir());
        workspace.setProjectRoot(normalizedRoot);

        for (int i = 0; i < doc.changes.size(); i++) {
            ChangeOperation op = doc.changes.get(i);
            String stepLabel = (op.id != null ? op.id : "step-" + (i + 1));
            validateOperationBasic(op, stepLabel);
            payloadValidator.validate(op, stepLabel);

            Path targetFile = JavaSourcePathResolver.resolveSafePath(normalizedRoot, op.filePath, "filePath");

            boolean preserveFormatting = resolvePreserveFormatting(op, doc, options.preserveFormatting());
            try {
                OperationResult result = switch (op.targetType) {
                    case SQL_FILE -> OperationResult.of(sqlProcessor.apply(targetFile, op, workspace));
                    case YAML_FILE -> OperationResult.of(yamlProcessor.apply(targetFile, op, workspace));
                    case JSON_FILE -> OperationResult.of(jsonProcessor.apply(targetFile, op, workspace));
                    case PROPERTIES_FILE -> OperationResult.of(propertiesProcessor.apply(targetFile, op, workspace));
                    case CSV_FILE -> OperationResult.of(csvProcessor.apply(targetFile, op, workspace));
                    case TOML_FILE -> OperationResult.of(tomlProcessor.apply(targetFile, op, workspace));
                    case XML_FILE -> OperationResult.of(xmlProcessor.apply(targetFile, op, workspace));
                    case TEXT_FILE -> OperationResult.of(textProcessor.apply(targetFile, op, workspace));
                    case FILE_MOVE, FILE_COPY -> {
                        String summary = fileOperationProcessor.apply(
                                normalizedRoot, targetFile, op, workspace, preserveFormatting, options.classpathEntries());
                        yield OperationResult.of(summary, referenceUpdater.consumeWarnings());
                    }
                    case JAVA_PACKAGE -> {
                        String summary = javaPackageProcessor.apply(
                                normalizedRoot, targetFile, op, workspace, preserveFormatting, options.classpathEntries());
                        yield OperationResult.of(summary, referenceUpdater.consumeWarnings());
                    }
                    case MAVEN_PROJECT -> OperationResult.of(mavenProcessor.apply(targetFile, op, workspace));
                    case GRADLE_PROJECT -> OperationResult.of(gradleProcessor.apply(targetFile, op, workspace));
                    case JAVA_MODULE -> javaModuleProcessor.applyResult(targetFile, op, workspace, preserveFormatting);
                    case JAVA_PACKAGE_INFO -> javaPackageInfoProcessor.applyResult(targetFile, op, workspace, preserveFormatting);
                    case JAVA_COMMENT -> javaCommentProcessor.applyResult(targetFile, op, workspace, preserveFormatting);
                    case JAVA_STATEMENT -> javaStatementProcessor.applyResult(targetFile, op, workspace, preserveFormatting);
                    default -> javaProcessor.applyResult(
                            normalizedRoot, targetFile, op, workspace, preserveFormatting, options.classpathEntries());
                };
                operationReports.add(buildOperationReport(stepLabel, op, result));
            } catch (Exception e) {
                throw new RuntimeException(
                        "Failed at operation [" + stepLabel + "] (" + op.targetType + " " + op.action + " " + op.filePath + "): "
                                + e.getMessage(),
                        e);
            }
        }

        List<ProjectWorkspace.FileChange> changes = workspace.collectChanges();
        report.operations = operationReports;
        report.changedFiles = changes.stream()
                .map(c -> {
                    FileChangeSummary summary = new FileChangeSummary();
                    summary.path = formatRelativePath(normalizedRoot, c.path());
                    summary.kind = c.kind().name();
                    return summary;
                })
                .toList();

        if (options.showDiff()) {
            report.diffLines = diffFormatter.format(normalizedRoot, changes);
        }

        if (!options.dryRun()) {
            workspace.commit();
            if (options.verifyCommand() != null && !options.verifyCommand().isBlank()) {
                report.verification = runVerifyCommand(
                        normalizedRoot, options.verifyCommand(), options.verifyTimeoutSeconds(), workspace, report);
            }
        }

        return report;
    }

    public Map<String, List<ChangeOperation>> groupByFile(Path patchJsonPath) throws IOException {
        PatchDocument doc = objectMapper.readValue(patchJsonPath.toFile(), PatchDocument.class);
        return groupDocumentByFile(doc);
    }

    public Map<String, List<ChangeOperation>> groupByFileJson(String patchJsonContent) throws IOException {
        PatchDocument doc = objectMapper.readValue(patchJsonContent, PatchDocument.class);
        return groupDocumentByFile(doc);
    }

    private Map<String, List<ChangeOperation>> groupDocumentByFile(PatchDocument doc) {
        if (doc.changes == null || doc.changes.isEmpty()) {
            return Map.of();
        }
        return doc.changes.stream()
                .collect(Collectors.groupingBy(op -> op.filePath, LinkedHashMap::new, Collectors.toList()));
    }

    private boolean resolvePreserveFormatting(
            ChangeOperation op, PatchDocument doc, boolean defaultPreserveFormatting) {
        if (op.payload != null && op.payload.containsKey("preserveFormatting")) {
            return Boolean.TRUE.equals(astHelper.asBoolean(op.payload.get("preserveFormatting")));
        }
        if (doc.preserveFormatting != null) {
            return doc.preserveFormatting;
        }
        return defaultPreserveFormatting;
    }

    private OperationReport buildOperationReport(String stepLabel, ChangeOperation op, OperationResult result) {
        OperationReport report = new OperationReport();
        report.id = stepLabel;
        report.action = op.action;
        report.targetType = op.targetType;
        report.filePath = op.filePath;
        report.summary = result.summary();
        if (!result.warnings().isEmpty()) {
            report.warnings = result.warnings();
        }
        return report;
    }

    private String formatRelativePath(Path root, Path target) {
        try {
            return root.relativize(target).toString().replace('\\', '/');
        } catch (IllegalArgumentException e) {
            return target.toString().replace('\\', '/');
        }
    }

    private void validateOperationBasic(ChangeOperation op, String stepLabel) {
        if (op.action == null || op.targetType == null || op.filePath == null || op.filePath.isBlank()) {
            throw new IllegalArgumentException(
                    "Invalid operation at " + stepLabel + ": action, targetType and filePath are required");
        }
        if (op.filePath.contains("..") && Path.of(op.filePath).normalize().startsWith("..")) {
            throw new SecurityException("Path traversal blocked for: " + op.filePath);
        }
    }

    private VerifyResult runVerifyCommand(
            Path projectRoot,
            String command,
            int timeoutSeconds,
            ProjectWorkspace workspace,
            PatchExecutionReport report) throws IOException {
        boolean isWindows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
        ProcessBuilder pb = isWindows
                ? new ProcessBuilder("cmd", "/c", command)
                : new ProcessBuilder("sh", "-c", command);
        pb.directory(projectRoot.toFile());
        pb.redirectErrorStream(true);

        Process process = pb.start();
        CompletableFuture<String> outputFuture = readStreamAsync(process.getInputStream());

        boolean finished;
        try {
            if (timeoutSeconds > 0) {
                finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            } else {
                process.waitFor();
                finished = true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            destroyProcessTree(process);
            workspace.rollback();
            VerifyResult failed = new VerifyResult();
            failed.command = command;
            failed.exitCode = -1;
            failed.timedOut = false;
            failed.output = awaitOutputQuietly(outputFuture);
            report.success = false;
            report.verification = failed;
            report.error = "Verification command interrupted, changes rolled back";
            throw new VerificationFailedException(report.error, report, e);
        }

        if (!finished) {
            destroyProcessTree(process);
            String partialOutput = awaitOutputQuietly(outputFuture);
            workspace.rollback();
            VerifyResult failed = new VerifyResult();
            failed.command = command;
            failed.exitCode = -1;
            failed.timedOut = true;
            failed.output = partialOutput;
            report.success = false;
            report.verification = failed;
            report.error = "Verification command timed out after " + timeoutSeconds + "s, changes rolled back:\n"
                    + partialOutput;
            throw new VerificationFailedException(report.error, report);
        }

        int exitCode = process.exitValue();
        String output = awaitOutputQuietly(outputFuture);
        if (exitCode != 0) {
            workspace.rollback();
            VerifyResult failed = new VerifyResult();
            failed.command = command;
            failed.exitCode = exitCode;
            failed.timedOut = false;
            failed.output = output;
            report.success = false;
            report.verification = failed;
            report.error = "Verification command failed (exit=" + exitCode + "), changes rolled back:\n" + output;
            throw new VerificationFailedException(report.error, report);
        }

        VerifyResult result = new VerifyResult();
        result.command = command;
        result.exitCode = exitCode;
        result.timedOut = false;
        result.output = output;
        return result;
    }

    private CompletableFuture<String> readStreamAsync(InputStream inputStream) {
        CompletableFuture<String> future = new CompletableFuture<>();
        Thread reader = new Thread(() -> {
            try (InputStream in = inputStream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int read;
                boolean truncated = false;
                while ((read = in.read(buffer)) != -1) {
                    int remaining = MAX_VERIFY_OUTPUT_BYTES - out.size();
                    if (remaining > 0) {
                        out.write(buffer, 0, Math.min(read, remaining));
                    }
                    if (read > remaining) {
                        truncated = true;
                    }
                }
                String text = out.toString(StandardCharsets.UTF_8);
                if (truncated) {
                    text += "\n... [output truncated at " + (MAX_VERIFY_OUTPUT_BYTES / 1024) + " KB]";
                }
                future.complete(text);
            } catch (Exception e) {
                future.complete("");
            }
        }, "verify-cmd-output-reader");
        reader.setDaemon(true);
        reader.start();
        return future;
    }

    private String awaitOutputQuietly(CompletableFuture<String> future) {
        try {
            return future.get(2, TimeUnit.SECONDS);
        } catch (Exception e) {
            return "";
        }
    }

    private void destroyProcessTree(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
        }
        process.destroyForcibly();
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
