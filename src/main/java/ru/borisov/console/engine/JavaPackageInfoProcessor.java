package ru.borisov.console.engine;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.PackageDeclaration;
import ru.borisov.console.engine.JavaFormattingSupport.TransformResult;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.ImportSpec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public class JavaPackageInfoProcessor {

    private final AstHelper ast;
    private final JavaFormattingSupport formattingSupport;

    public JavaPackageInfoProcessor(AstHelper ast) {
        this(ast, new JavaFormattingSupport(ast));
    }

    public JavaPackageInfoProcessor(AstHelper ast, JavaFormattingSupport formattingSupport) {
        this.ast = ast;
        this.formattingSupport = formattingSupport;
    }

    public String apply(Path targetFile, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        return apply(targetFile, op, workspace, false);
    }

    public String apply(
            Path targetFile, ChangeOperation op, ProjectWorkspace workspace, boolean defaultPreserveFormatting)
            throws IOException {
        return applyResult(targetFile, op, workspace, defaultPreserveFormatting).toLegacyString();
    }

    public OperationResult applyResult(
            Path targetFile, ChangeOperation op, ProjectWorkspace workspace, boolean defaultPreserveFormatting)
            throws IOException {
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();
        boolean markdownJavadoc = Boolean.TRUE.equals(ast.asBoolean(payload.get("markdownJavadoc")));

        return switch (op.action) {
            case CREATE -> {
                boolean overwrite = Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")));
                if (workspace.exists(targetFile) && !overwrite) {
                    throw new IllegalStateException("package-info.java already exists: " + targetFile);
                }
                String pkg = ast.asString(payload.get("packageName"));
                if (pkg == null || pkg.isBlank()) {
                    throw new IllegalArgumentException("JAVA_PACKAGE_INFO CREATE requires payload.packageName");
                }
                CompilationUnit cu = new CompilationUnit();
                for (ImportSpec imp : ast.parseImportSpecs(payload.get("imports"))) {
                    ast.addImportIfAbsent(cu, imp);
                }
                cu.setPackageDeclaration(pkg);
                PackageDeclaration pd = cu.getPackageDeclaration().orElseThrow();
                ast.setAnnotations(pd, ast.asStringList(payload.get("annotations")));
                if (payload.containsKey("javadoc")) {
                    ast.applyJavadoc(pd, ast.asString(payload.get("javadoc")), markdownJavadoc);
                }
                workspace.writeString(targetFile, formattingSupport.print(cu));
                yield OperationResult.of("CREATED package-info.java: " + op.filePath);
            }
            case MODIFY -> {
                if (!workspace.exists(targetFile)) {
                    throw new IllegalStateException("package-info.java not found: " + targetFile);
                }
                String source = workspace.readString(targetFile);
                boolean preserveFormatting = payload.containsKey("preserveFormatting")
                        ? Boolean.TRUE.equals(ast.asBoolean(payload.get("preserveFormatting")))
                        : defaultPreserveFormatting;

                TransformResult<Boolean> result = formattingSupport.transform(
                        op.filePath,
                        () -> ast.parseCompilationUnit(source, op.filePath),
                        preserveFormatting,
                        cu -> {
                            applyModify(cu, op.filePath, payload, markdownJavadoc);
                            return Boolean.TRUE;
                        }
                );

                workspace.writeString(targetFile, result.rendered());
                String msg = "MODIFIED package-info.java: " + op.filePath;
                yield OperationResult.ofWarning(msg, result.fallbackWarning());
            }
            case DELETE -> {
                if (!workspace.exists(targetFile)) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                        yield OperationResult.of("SKIPPED missing package-info.java: " + op.filePath);
                    }
                    throw new IllegalStateException("package-info.java not found: " + targetFile);
                }
                workspace.delete(targetFile);
                yield OperationResult.of("DELETED package-info.java: " + op.filePath);
            }
        };
    }

    private void applyModify(
            CompilationUnit cu, String filePath, Map<String, Object> payload, boolean markdownJavadoc) {
        PackageDeclaration pd = cu.getPackageDeclaration()
                .orElseThrow(() -> new IllegalStateException("No package declaration in " + filePath));

        if (payload.containsKey("packageName")) {
            String newPkg = ast.asString(payload.get("packageName"));
            if (newPkg == null || newPkg.isBlank()) {
                throw new IllegalArgumentException("packageName must not be blank");
            }
            pd.setName(newPkg);
        }

        for (ImportSpec imp : ast.parseImportSpecs(payload.get("addImports"))) {
            ast.addImportIfAbsent(cu, imp);
        }
        List<ImportSpec> rmImports = ast.parseImportSpecs(payload.get("removeImports"));
        if (!rmImports.isEmpty()) {
            cu.getImports().removeIf(existing -> rmImports.stream().anyMatch(rm ->
                    existing.getNameAsString().equals(rm.name)
                            && existing.isStatic() == rm.isStatic
                            && existing.isAsterisk() == rm.wildcard
                            && existing.isModule() == rm.isModule));
        }

        ast.updateAnnotations(pd,
                payload.containsKey("annotations") ? ast.asStringList(payload.get("annotations")) : null,
                ast.asStringList(payload.get("addAnnotations")),
                ast.asStringList(payload.get("removeAnnotations")));

        if (payload.containsKey("javadoc")) {
            ast.applyJavadoc(pd, ast.asString(payload.get("javadoc")), markdownJavadoc);
        }

        if (Boolean.TRUE.equals(ast.asBoolean(payload.get("removeUnusedImports")))) {
            ast.removeUnusedImports(cu);
        }
    }
}
