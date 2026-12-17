package ru.borisov.console.engine;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.PackageDeclaration;
import ru.borisov.console.engine.JavaFormattingSupport.TransformResult;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TargetSpec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public class JavaPackageProcessor {

    private record PackageMoveInfo(boolean matched, String oldPkg, String targetPkg) {
    }

    private final AstHelper ast;
    private final ProjectReferenceUpdater referenceUpdater;
    private final JavaFormattingSupport formattingSupport;

    public JavaPackageProcessor(AstHelper ast, ProjectReferenceUpdater referenceUpdater) {
        this(ast, referenceUpdater, new JavaFormattingSupport(ast));
    }

    public JavaPackageProcessor(
            AstHelper ast, ProjectReferenceUpdater referenceUpdater, JavaFormattingSupport formattingSupport) {
        this.ast = ast;
        this.referenceUpdater = referenceUpdater;
        this.formattingSupport = formattingSupport;
    }

    public String apply(
            Path projectRoot, Path targetPath, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        return apply(projectRoot, targetPath, op, workspace, false, List.of());
    }

    public String apply(
            Path projectRoot,
            Path targetPath,
            ChangeOperation op,
            ProjectWorkspace workspace,
            boolean defaultPreserveFormatting,
            List<Path> classpathEntries) throws IOException {
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();
        TargetSpec target = op.target != null ? op.target : new TargetSpec();
        return switch (op.action) {
            case CREATE -> createPackage(targetPath, op, payload, workspace);
            case MODIFY -> moveOrRenamePackage(
                    projectRoot, targetPath, target, payload, defaultPreserveFormatting, classpathEntries, workspace);
            case DELETE -> deletePackage(projectRoot, targetPath, target, payload, workspace);
        };
    }

    private String createPackage(
            Path targetPath, ChangeOperation op, Map<String, Object> payload, ProjectWorkspace workspace) {
        String pkg = ast.asString(payload.get("packageName"));
        if (pkg == null || pkg.isBlank()) {
            pkg = JavaSourcePathResolver.inferPackageFromDir(targetPath);
        }
        if (pkg == null || pkg.isBlank()) {
            throw new IllegalArgumentException("JAVA_PACKAGE CREATE requires payload.packageName");
        }
        workspace.createDirectories(targetPath);
        boolean createPkgInfo = Boolean.TRUE.equals(ast.asBoolean(payload.get("createPackageInfo")))
                || payload.containsKey("javadoc")
                || payload.containsKey("annotations");
        if (createPkgInfo) {
            CompilationUnit cu = new CompilationUnit();
            cu.setPackageDeclaration(pkg);
            PackageDeclaration pd = cu.getPackageDeclaration().orElseThrow();
            ast.setAnnotations(pd, ast.asStringList(payload.get("annotations")));
            if (payload.containsKey("javadoc")) {
                ast.applyJavadoc(
                        pd,
                        ast.asString(payload.get("javadoc")),
                        Boolean.TRUE.equals(ast.asBoolean(payload.get("markdownJavadoc"))));
            }
            workspace.writeString(targetPath.resolve("package-info.java"), formattingSupport.print(cu));
        }
        return "CREATED Java package " + pkg + ": " + op.filePath;
    }

    private String moveOrRenamePackage(
            Path projectRoot,
            Path targetPath,
            TargetSpec target,
            Map<String, Object> payload,
            boolean defaultPreserveFormatting,
            List<Path> classpathEntries,
            ProjectWorkspace workspace) throws IOException {
        String oldPkg = ast.asString(payload.get("oldPackage"));
        if ((oldPkg == null || oldPkg.isBlank()) && target.name != null && !target.name.isBlank()) {
            oldPkg = target.name;
        }
        if (oldPkg == null || oldPkg.isBlank()) {
            oldPkg = JavaSourcePathResolver.inferPackageFromDir(targetPath);
        }
        String newPkg = ast.asString(payload.get("newPackage"));
        if (newPkg == null || newPkg.isBlank()) {
            newPkg = ast.asString(payload.get("newName"));
        }
        if (oldPkg == null || oldPkg.isBlank() || newPkg == null || newPkg.isBlank()) {
            throw new IllegalArgumentException("JAVA_PACKAGE MODIFY requires oldPackage and newPackage (or newName)");
        }
        if (oldPkg.equals(newPkg)) {
            return "NO-OP Java package already named " + newPkg;
        }

        boolean recursive = !Boolean.FALSE.equals(ast.asBoolean(payload.get("recursive")));
        boolean includeTests = !Boolean.FALSE.equals(ast.asBoolean(payload.get("includeTests")));
        boolean updateReferences = !Boolean.FALSE.equals(ast.asBoolean(payload.get("updateReferences")));
        boolean updateConfigs = !Boolean.FALSE.equals(ast.asBoolean(payload.get("updateConfigs")));
        boolean preserveFormatting = payload.containsKey("preserveFormatting")
                ? Boolean.TRUE.equals(ast.asBoolean(payload.get("preserveFormatting")))
                : defaultPreserveFormatting;
        boolean refPreserveFormatting = !payload.containsKey("preserveFormatting")
                || Boolean.TRUE.equals(ast.asBoolean(payload.get("preserveFormatting")));

        String effectiveOldPkg = oldPkg;
        String effectiveNewPkg = newPkg;
        int movedCount = 0;

        for (Path javaFile : JavaSourcePathResolver.collectProjectJavaFiles(projectRoot, workspace)) {
            if (!workspace.exists(javaFile)) {
                continue;
            }
            if (!includeTests && javaFile.toString().replace('\\', '/').contains("/src/test/")) {
                continue;
            }
            String src = workspace.readString(javaFile);
            TransformResult<PackageMoveInfo> res;
            try {
                res = formattingSupport.transform(
                        javaFile.toString(),
                        () -> ast.parseCompilationUnit(src, javaFile.toString()),
                        preserveFormatting,
                        cu -> {
                            String pkg = cu.getPackageDeclaration()
                                    .map(PackageDeclaration::getNameAsString)
                                    .orElse("");
                            boolean match = pkg.equals(effectiveOldPkg)
                                    || (recursive && pkg.startsWith(effectiveOldPkg + "."));
                            if (!match) {
                                return new PackageMoveInfo(false, null, null);
                            }
                            String targetPkg = pkg.equals(effectiveOldPkg)
                                    ? effectiveNewPkg
                                    : effectiveNewPkg + pkg.substring(effectiveOldPkg.length());
                            cu.setPackageDeclaration(targetPkg);
                            return new PackageMoveInfo(true, pkg, targetPkg);
                        },
                        PackageMoveInfo::matched
                );
            } catch (RuntimeException ignored) {
                continue;
            }
            if (!res.applied()) {
                continue;
            }
            Path newFile = JavaSourcePathResolver.resolveMovedPackagePath(
                    javaFile, res.result().oldPkg(), res.result().targetPkg());
            workspace.move(javaFile, newFile, res.rendered());
            movedCount++;
        }

        int refCount = 0;
        if (updateReferences && referenceUpdater != null) {
            refCount = referenceUpdater.updatePackageReferences(
                    projectRoot,
                    workspace,
                    oldPkg,
                    newPkg,
                    recursive,
                    updateConfigs,
                    refPreserveFormatting,
                    classpathEntries).size();
        }
        return "MOVED Java package " + oldPkg + " -> " + newPkg
                + " (" + movedCount + " file(s), updated references in " + refCount + " file(s))";
    }

    private String deletePackage(
            Path projectRoot,
            Path targetPath,
            TargetSpec target,
            Map<String, Object> payload,
            ProjectWorkspace workspace) throws IOException {
        String pkgToDelete = ast.asString(payload.get("packageName"));
        if ((pkgToDelete == null || pkgToDelete.isBlank()) && target.name != null && !target.name.isBlank()) {
            pkgToDelete = target.name;
        }
        if (pkgToDelete == null || pkgToDelete.isBlank()) {
            pkgToDelete = JavaSourcePathResolver.inferPackageFromDir(targetPath);
        }
        if (pkgToDelete == null || pkgToDelete.isBlank()) {
            throw new IllegalArgumentException("JAVA_PACKAGE DELETE requires packageName");
        }
        boolean recursive = Boolean.TRUE.equals(ast.asBoolean(payload.get("recursive")));
        boolean includeTests = !Boolean.FALSE.equals(ast.asBoolean(payload.get("includeTests")));
        int deletedCount = 0;
        for (Path javaFile : JavaSourcePathResolver.collectProjectJavaFiles(projectRoot, workspace)) {
            if (!workspace.exists(javaFile)) {
                continue;
            }
            if (!includeTests && javaFile.toString().replace('\\', '/').contains("/src/test/")) {
                continue;
            }
            String src = workspace.readString(javaFile);
            try {
                CompilationUnit cu = ast.parseCompilationUnit(src, javaFile.toString());
                String pkg = cu.getPackageDeclaration().map(PackageDeclaration::getNameAsString).orElse("");
                if (pkg.equals(pkgToDelete) || (recursive && pkg.startsWith(pkgToDelete + "."))) {
                    workspace.delete(javaFile);
                    deletedCount++;
                }
            } catch (RuntimeException ignored) {
            }
        }
        return "DELETED Java package " + pkgToDelete + " (" + deletedCount + " file(s))";
    }
}
