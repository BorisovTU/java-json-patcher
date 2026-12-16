package ru.borisov.console.engine;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.PackageDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.printer.DefaultPrettyPrinter;
import com.github.javaparser.printer.configuration.DefaultConfigurationOption;
import com.github.javaparser.printer.configuration.DefaultPrinterConfiguration;
import com.github.javaparser.printer.configuration.Indentation;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TargetType;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

public class FileOperationProcessor {

    private static final List<String> JAVA_SOURCE_ROOTS = List.of("src/main/java", "src/test/java", "src/main/kotlin", "src/test/kotlin", "src", "java");

    private final AstHelper ast;

    private final ProjectReferenceUpdater referenceUpdater;

    private final DefaultPrettyPrinter printer;

    public FileOperationProcessor(AstHelper ast, ProjectReferenceUpdater referenceUpdater) {
        this.ast = ast;
        this.referenceUpdater = referenceUpdater;
        DefaultPrinterConfiguration cfg = new DefaultPrinterConfiguration();
        cfg.addOption(new DefaultConfigurationOption(DefaultPrinterConfiguration.ConfigOption.INDENTATION, new Indentation(Indentation.IndentType.SPACES, 4)));
        this.printer = new DefaultPrettyPrinter(cfg);
    }

    public String apply(Path projectRoot, Path sourcePath, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();
        String destRaw = ast.asString(payload.get("destination"));
        if (destRaw == null || destRaw.isBlank()) {
            throw new IllegalArgumentException(op.targetType + " requires payload.destination");
        }
        Path destPath = projectRoot.resolve(destRaw).normalize();
        if (!destPath.startsWith(projectRoot)) {
            throw new SecurityException("Path traversal blocked for destination: " + destRaw);
        }
        boolean overwrite = Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")));
        boolean isMove = op.targetType == TargetType.FILE_MOVE;
        boolean updatePackage = !Boolean.FALSE.equals(ast.asBoolean(payload.get("updatePackage")));
        boolean updateReferences = !Boolean.FALSE.equals(ast.asBoolean(payload.get("updateReferences")));
        if (Files.isDirectory(sourcePath)) {
            List<Path> files;
            try (Stream<Path> walk = Files.walk(sourcePath)) {
                files = walk.filter(Files::isRegularFile).toList();
            }
            if (files.isEmpty()) {
                throw new IllegalStateException("Source directory has no files: " + sourcePath);
            }
            for (Path srcFile : files) {
                Path rel = sourcePath.relativize(srcFile);
                Path target = destPath.resolve(rel).normalize();
                transferSingleFile(projectRoot, srcFile, target, isMove, overwrite, updatePackage, updateReferences, workspace);
            }
            return (isMove ? "MOVED directory " : "COPIED directory ") + op.filePath + " -> " + destRaw + " (" + files.size() + " files)";
        }
        if (!workspace.exists(sourcePath)) {
            throw new IllegalStateException("Source file not found: " + sourcePath);
        }
        transferSingleFile(projectRoot, sourcePath, destPath, isMove, overwrite, updatePackage, updateReferences, workspace);
        return (isMove ? "MOVED file " : "COPIED file ") + op.filePath + " -> " + destRaw;
    }

    private void transferSingleFile(Path projectRoot, Path srcFile, Path destFile, boolean isMove, boolean overwrite, boolean updatePackage, boolean updateReferences, ProjectWorkspace workspace) throws IOException {
        if (workspace.exists(destFile) && !overwrite && !srcFile.toAbsolutePath().normalize().equals(destFile.toAbsolutePath().normalize())) {
            throw new IllegalStateException("Destination file already exists (overwrite=false): " + destFile);
        }
        String content = workspace.readString(srcFile);
        String oldFqn = null;
        String newFqn = null;
        if (updatePackage && srcFile.toString().endsWith(".java") && destFile.toString().endsWith(".java")) {
            try {
                CompilationUnit cu = ast.parseCompilationUnit(content, srcFile.toString());
                String oldPkg = cu.getPackageDeclaration().map(PackageDeclaration::getNameAsString).orElse("");
                String primaryName = cu.getPrimaryType().map(TypeDeclaration::getNameAsString).orElseGet(() -> cu.getTypes().isEmpty() ? null : cu.getType(0).getNameAsString());
                String inferredPkg = inferPackageFromPath(destFile);
                if (inferredPkg != null && !Objects.equals(oldPkg, inferredPkg)) {
                    if (inferredPkg.isBlank()) {
                        cu.removePackageDeclaration();
                    } else {
                        cu.setPackageDeclaration(inferredPkg);
                    }
                    content = printer.print(cu);
                    if (primaryName != null) {
                        oldFqn = oldPkg.isBlank() ? primaryName : oldPkg + "." + primaryName;
                        newFqn = inferredPkg.isBlank() ? primaryName : inferredPkg + "." + primaryName;
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        if (isMove) {
            workspace.move(srcFile, destFile, content);
            if (updateReferences && referenceUpdater != null && oldFqn != null && newFqn != null && !oldFqn.equals(newFqn)) {
                referenceUpdater.updateReferences(projectRoot, workspace, oldFqn, newFqn);
            }
        } else {
            workspace.writeString(destFile, content);
        }
    }

    private String inferPackageFromPath(Path javaFile) {
        Path parent = javaFile.getParent();
        if (parent == null) {
            return null;
        }
        String norm = parent.toString().replace('\\', '/');
        for (String rootMarker : JAVA_SOURCE_ROOTS) {
            String token = "/" + rootMarker;
            int idx = norm.lastIndexOf(token);
            if (idx >= 0) {
                int after = idx + token.length();
                if (after == norm.length()) {
                    return "";
                }
                if (norm.charAt(after) == '/') {
                    return norm.substring(after + 1).replace('/', '.');
                }
            }
        }
        return null;
    }
}
