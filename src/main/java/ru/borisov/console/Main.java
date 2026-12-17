package ru.borisov.console;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.github.javaparser.ParserConfiguration;
import ru.borisov.console.engine.PatchExecutor;
import ru.borisov.console.engine.PatchExecutor.VerificationFailedException;
import ru.borisov.console.engine.SchemaGenerator;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.OperationReport;
import ru.borisov.console.model.PatchModels.PatchExecutionReport;

import java.io.File;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class Main {

    private static final int DEFAULT_VERIFY_TIMEOUT_SECONDS = 300;
    private static final String DEFAULT_VERSION = "1.0-SNAPSHOT";

    public static void main(String[] args) {
        System.exit(run(args));
    }

    public static int run(String[] args) {
        Path projectRoot = null;
        String patchArg = null;
        boolean dryRun = false;
        boolean showDiff = false;
        boolean backup = false;
        Path backupDir = null;
        boolean listFiles = false;
        boolean validateOnly = false;
        boolean printSchema = false;
        boolean preserveFormatting = false;
        boolean jsonOutput = Arrays.asList(args).contains("--json");
        String verifyCmd = null;
        int verifyTimeoutSeconds = DEFAULT_VERIFY_TIMEOUT_SECONDS;
        Charset encoding = StandardCharsets.UTF_8;
        List<Path> classpathEntries = new ArrayList<>();
        ParserConfiguration.LanguageLevel level = ParserConfiguration.LanguageLevel.JAVA_25;

        try {
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--project", "-p" -> projectRoot = Path.of(requireNext(args, ++i, arg));
                    case "--patch", "-f" -> patchArg = requireNext(args, ++i, arg);
                    case "--dry-run" -> dryRun = true;
                    case "--diff" -> showDiff = true;
                    case "--backup" -> backup = true;
                    case "--backup-dir" -> {
                        backup = true;
                        backupDir = Path.of(requireNext(args, ++i, arg));
                    }
                    case "--list-files" -> listFiles = true;
                    case "--validate-only" -> validateOnly = true;
                    case "--print-schema" -> printSchema = true;
                    case "--preserve-formatting" -> preserveFormatting = true;
                    case "--json" -> jsonOutput = true;
                    case "--verify-cmd" -> verifyCmd = requireNext(args, ++i, arg);
                    case "--verify-timeout" -> {
                        int parsed = Integer.parseInt(requireNext(args, ++i, arg).trim());
                        if (parsed < 0) {
                            throw new IllegalArgumentException("--verify-timeout must be >= 0");
                        }
                        verifyTimeoutSeconds = parsed;
                    }
                    case "--classpath", "-cp" -> {
                        String rawCp = requireNext(args, ++i, arg);
                        for (String entry : rawCp.split(Pattern.quote(File.pathSeparator))) {
                            String trimmed = entry.trim();
                            if (!trimmed.isEmpty()) {
                                classpathEntries.add(Path.of(trimmed));
                            }
                        }
                    }
                    case "--encoding" -> encoding = Charset.forName(requireNext(args, ++i, arg).trim());
                    case "--java-level" -> level = ParserConfiguration.LanguageLevel.valueOf(
                            requireNext(args, ++i, arg).toUpperCase());
                    case "--version", "-v" -> {
                        String ver = resolveVersion();
                        if (jsonOutput) {
                            printJson(Map.of("name", "java-json-patcher", "version", ver));
                        } else {
                            System.out.println("java-json-patcher " + ver);
                        }
                        return 0;
                    }
                    case "--help", "-h" -> {
                        printHelp();
                        return 0;
                    }
                    default -> {
                        String msg = "Unknown argument: " + arg;
                        if (jsonOutput) {
                            printJsonError(msg);
                        } else {
                            System.err.println(msg);
                            printHelp();
                        }
                        return 1;
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            if (jsonOutput) {
                printJsonError(e.getMessage());
            } else {
                System.err.println("ERROR: " + e.getMessage());
                printHelp();
            }
            return 1;
        }

        if (printSchema) {
            printJson(SchemaGenerator.generatePatchJsonSchema());
            return 0;
        }

        if (patchArg == null || (!listFiles && !validateOnly && projectRoot == null)) {
            if (jsonOutput) {
                printJsonError("Missing required --patch or --project argument");
            } else {
                printHelp();
            }
            return 1;
        }

        try {
            PatchExecutor executor = new PatchExecutor(level);
            boolean readFromStdin = "-".equals(patchArg);
            String stdinJson = readFromStdin ? new String(System.in.readAllBytes(), StandardCharsets.UTF_8) : null;
            Path patchFile = readFromStdin ? null : Path.of(patchArg);
            String patchLabel = readFromStdin ? "<stdin>" : patchFile.toString();

            if (validateOnly) {
                List<String> validationReport = readFromStdin
                        ? executor.validateJson(stdinJson)
                        : executor.validate(patchFile);
                if (jsonOutput) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("success", true);
                    out.put("mode", "validate");
                    out.put("patchFile", patchLabel);
                    out.put("operationCount", validationReport.size());
                    out.put("operations", validationReport);
                    printJson(out);
                } else {
                    System.out.println("=== PATCH VALIDATION PASSED (" + validationReport.size() + " operations) ===");
                    validationReport.forEach(System.out::println);
                }
                return 0;
            }

            if (listFiles) {
                Map<String, List<ChangeOperation>> grouped = readFromStdin
                        ? executor.groupByFileJson(stdinJson)
                        : executor.groupByFile(patchFile);
                if (jsonOutput) {
                    Map<String, Object> filesJson = new LinkedHashMap<>();
                    grouped.forEach((filePath, ops) -> filesJson.put(filePath, ops.stream().map(o -> {
                        Map<String, Object> item = new LinkedHashMap<>();
                        if (o.id != null) {
                            item.put("id", o.id);
                        }
                        item.put("action", o.action);
                        item.put("targetType", o.targetType);
                        return item;
                    }).toList()));
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("success", true);
                    out.put("mode", "list-files");
                    out.put("patchFile", patchLabel);
                    out.put("fileCount", grouped.size());
                    out.put("files", filesJson);
                    printJson(out);
                } else {
                    System.out.println("=== FILES IN PATCH (" + grouped.size() + ") ===");
                    grouped.forEach((filePath, ops) -> {
                        String opsDesc = ops.stream()
                                .map(o -> (o.id != null ? o.id + ":" : "") + o.action + "/" + o.targetType)
                                .collect(Collectors.joining(", "));
                        System.out.printf("%s  [%s]%n", filePath, opsDesc);
                    });
                }
                return 0;
            }

            PatchExecutor.ExecutionOptions options = new PatchExecutor.ExecutionOptions(
                    dryRun,
                    backup,
                    verifyCmd,
                    verifyTimeoutSeconds,
                    showDiff,
                    preserveFormatting,
                    List.copyOf(classpathEntries),
                    encoding,
                    backupDir
            );
            PatchExecutionReport report = readFromStdin
                    ? executor.executeDetailedJson(projectRoot, stdinJson, patchLabel, options)
                    : executor.executeDetailed(projectRoot, patchFile, options);

            if (jsonOutput) {
                printJson(report);
            } else {
                System.out.println(dryRun ? "=== DRY RUN COMPLETED ===" : "=== PATCH APPLIED ===");
                if (report.operations != null) {
                    for (OperationReport op : report.operations) {
                        String warnSuffix = (op.warnings != null && !op.warnings.isEmpty())
                                ? " [" + String.join("] [", op.warnings) + "]"
                                : "";
                        System.out.println("[" + op.id + "] " + op.summary + warnSuffix);
                    }
                }
                if (report.verification != null) {
                    System.out.println("[verify] Command succeeded: " + report.verification.command);
                }
                if (report.diffLines != null && !report.diffLines.isEmpty()) {
                    report.diffLines.forEach(System.out::println);
                }
            }
            return 0;
        } catch (VerificationFailedException vfe) {
            if (jsonOutput && vfe.getReport() != null) {
                printJson(vfe.getReport());
            } else if (jsonOutput) {
                printJsonError(vfe.getMessage());
            } else {
                System.err.println("ERROR: " + vfe.getMessage());
            }
            return 2;
        } catch (Exception e) {
            if (jsonOutput) {
                printJsonError(e.getMessage());
            } else {
                System.err.println("ERROR: " + e.getMessage());
            }
            return 2;
        }
    }

    private static String resolveVersion() {
        Package pkg = Main.class.getPackage();
        String impl = pkg != null ? pkg.getImplementationVersion() : null;
        return (impl != null && !impl.isBlank()) ? impl : DEFAULT_VERSION;
    }

    private static String requireNext(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }

    private static void printJson(Object value) {
        try {
            ObjectMapper mapper = new ObjectMapper()
                    .setSerializationInclusion(JsonInclude.Include.NON_NULL)
                    .enable(SerializationFeature.INDENT_OUTPUT);
            System.out.println(mapper.writeValueAsString(value));
        } catch (Exception ex) {
            System.err.println("ERROR: Failed to serialize JSON output: " + ex.getMessage());
        }
    }

    private static void printJsonError(String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("success", false);
        err.put("error", message);
        printJson(err);
    }

    private static void printHelp() {
        System.out.println("""
                Usage: java -jar java-json-patcher.jar --project <path> --patch <patch.json|-> [options]
                Options:
                  -p, --project <path>       Root directory of target Java project (required unless --list-files / --validate-only / --print-schema)
                  -f, --patch <file.json|->  JSON patch generated by AI, or '-' to read from stdin (required)
                  --dry-run                  Validate and simulate without writing files
                  --diff                     Print unified diff of planned/applied changes
                  --backup                   Create .bak copies before modifying/deleting files
                  --backup-dir <dir>         Write .bak copies into a dedicated directory (implies --backup)
                  --list-files               Print all affected files from JSON patch and exit
                  --validate-only            Validate patch JSON structure and payloads without project access
                  --print-schema             Print JSON Schema (Draft 2020-12) for patch documents and exit
                  --preserve-formatting      Enable LexicalPreservingPrinter by default for Java operations
                  -cp, --classpath <paths>   Extra JARs or class directories for SymbolSolver (OS path separator)
                  --encoding <charset>       Default charset for files without BOM (default: UTF-8)
                  --verify-cmd <command>     Run build/test command after commit; rollback on failure
                  --verify-timeout <seconds> Timeout for --verify-cmd in seconds, 0 = no limit (default: 300)
                  --json                     Print machine-readable JSON output
                  --java-level <LEVEL>       JavaParser language level (default: JAVA_25)
                  -v, --version              Print application version and exit
                  -h, --help                 Print this help message and exit
                """);
    }
}
