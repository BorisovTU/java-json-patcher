package ru.borisov.console.engine;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.PackageDeclaration;
import com.github.javaparser.printer.DefaultPrettyPrinter;
import com.github.javaparser.printer.configuration.DefaultConfigurationOption;
import com.github.javaparser.printer.configuration.DefaultPrinterConfiguration;
import com.github.javaparser.printer.configuration.Indentation;
import com.github.javaparser.printer.lexicalpreservation.LexicalPreservingPrinter;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.ImportSpec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public class JavaPackageInfoProcessor {

    private final AstHelper ast;
    private final DefaultPrettyPrinter printer;

    public JavaPackageInfoProcessor(AstHelper ast) {
        this.ast = ast;
        DefaultPrinterConfiguration cfg = new DefaultPrinterConfiguration();
        cfg.addOption(new DefaultConfigurationOption(
                DefaultPrinterConfiguration.ConfigOption.INDENTATION,
                new Indentation(Indentation.IndentType.SPACES, 4)));
        this.printer = new DefaultPrettyPrinter(cfg);
    }

    public String apply(Path targetFile, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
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
                    addImportIfAbsent(cu, imp);
                }
                cu.setPackageDeclaration(pkg);
                PackageDeclaration pd = cu.getPackageDeclaration().orElseThrow();
                ast.setAnnotations(pd, ast.asStringList(payload.get("annotations")));
                if (payload.containsKey("javadoc")) {
                    ast.applyJavadoc(pd, ast.asString(payload.get("javadoc")), markdownJavadoc);
                }
                workspace.writeString(targetFile, printer.print(cu));
                yield "CREATED package-info.java: " + op.filePath;
            }
            case MODIFY -> {
                if (!workspace.exists(targetFile)) {
                    throw new IllegalStateException("package-info.java not found: " + targetFile);
                }
                String source = workspace.readString(targetFile);
                boolean preserveFormatting = Boolean.TRUE.equals(ast.asBoolean(payload.get("preserveFormatting")));
                String fallbackWarning = null;

                if (preserveFormatting) {
                    try {
                        CompilationUnit lppCu = ast.parseCompilationUnit(source, op.filePath);
                        LexicalPreservingPrinter.setup(lppCu);
                        applyModify(lppCu, op.filePath, payload, markdownJavadoc);
                        String rendered = LexicalPreservingPrinter.print(lppCu);
                        ast.parseCompilationUnit(rendered, op.filePath + " (LPP verification)");
                        workspace.writeString(targetFile, rendered);
                        yield "MODIFIED package-info.java: " + op.filePath;
                    } catch (RuntimeException ex) {
                        fallbackWarning = " [warning: LexicalPreservingPrinter fallback to DefaultPrettyPrinter: "
                                + ex.getMessage() + "]";
                    }
                }

                CompilationUnit cu = ast.parseCompilationUnit(source, op.filePath);
                applyModify(cu, op.filePath, payload, markdownJavadoc);
                workspace.writeString(targetFile, printer.print(cu));
                String msg = "MODIFIED package-info.java: " + op.filePath;
                yield fallbackWarning == null ? msg : msg + fallbackWarning;
            }
            case DELETE -> {
                if (!workspace.exists(targetFile)) {
                    throw new IllegalStateException("package-info.java not found: " + targetFile);
                }
                workspace.delete(targetFile);
                yield "DELETED package-info.java: " + op.filePath;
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
            addImportIfAbsent(cu, imp);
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

    private void addImportIfAbsent(CompilationUnit cu, ImportSpec imp) {
        boolean exists = cu.getImports().stream().anyMatch(i ->
                i.getNameAsString().equals(imp.name)
                        && i.isStatic() == imp.isStatic
                        && i.isAsterisk() == imp.wildcard
                        && i.isModule() == imp.isModule);
        if (!exists) {
            cu.addImport(imp.name, imp.isStatic, imp.wildcard, imp.isModule);
        }
    }
}
