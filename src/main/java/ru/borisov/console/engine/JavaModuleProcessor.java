package ru.borisov.console.engine;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.modules.*;
import com.github.javaparser.printer.DefaultPrettyPrinter;
import com.github.javaparser.printer.configuration.DefaultConfigurationOption;
import com.github.javaparser.printer.configuration.DefaultPrinterConfiguration;
import com.github.javaparser.printer.configuration.Indentation;
import com.github.javaparser.printer.lexicalpreservation.LexicalPreservingPrinter;
import ru.borisov.console.model.PatchModels.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

public class JavaModuleProcessor {

    private final AstHelper ast;
    private final DefaultPrettyPrinter printer;

    public JavaModuleProcessor(AstHelper ast) {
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
                    throw new IllegalStateException("Module file already exists (overwrite=false): " + targetFile);
                }
                String name = ast.asString(payload.get("name"));
                if (name == null || name.isBlank()) {
                    throw new IllegalArgumentException("JAVA_MODULE CREATE requires payload.name");
                }
                CompilationUnit cu = new CompilationUnit();
                for (ImportSpec imp : ast.parseImportSpecs(payload.get("imports"))) {
                    addImportIfAbsent(cu, imp);
                }
                ModuleDeclaration md = cu.setModule(name);
                md.setOpen(Boolean.TRUE.equals(ast.asBoolean(payload.get("open"))));
                ast.setAnnotations(md, ast.asStringList(payload.get("annotations")));
                if (payload.containsKey("javadoc")) {
                    ast.applyJavadoc(md, ast.asString(payload.get("javadoc")), markdownJavadoc);
                }

                addRequires(md, payload.get("requires"));
                addPackageDirectives(md, payload.get("exports"), "exports");
                addPackageDirectives(md, payload.get("opens"), "opens");
                addUses(md, ast.asStringList(payload.get("uses")));
                addProvides(md, payload.get("provides"));
                for (String rawDir : ast.asStringList(payload.get("directives"))) {
                    addDirectiveIfAbsent(md, parseDirective(rawDir));
                }

                workspace.writeString(targetFile, printer.print(cu));
                yield "CREATED Java module " + name + ": " + op.filePath;
            }
            case MODIFY -> {
                if (!workspace.exists(targetFile)) {
                    throw new IllegalStateException("Module file not found: " + targetFile);
                }
                String source = workspace.readString(targetFile);
                boolean preserveFormatting = Boolean.TRUE.equals(ast.asBoolean(payload.get("preserveFormatting")));
                String fallbackWarning = null;

                if (preserveFormatting) {
                    try {
                        CompilationUnit lppCu = ast.parseCompilationUnit(source, op.filePath);
                        LexicalPreservingPrinter.setup(lppCu);
                        String modName = modifyModuleUnit(lppCu, op.filePath, payload, markdownJavadoc);
                        String rendered = LexicalPreservingPrinter.print(lppCu);
                        ast.parseCompilationUnit(rendered, op.filePath + " (LPP verification)");
                        workspace.writeString(targetFile, rendered);
                        yield "MODIFIED Java module " + modName + ": " + op.filePath;
                    } catch (RuntimeException ex) {
                        fallbackWarning = " [warning: LexicalPreservingPrinter fallback to DefaultPrettyPrinter: "
                                + ex.getMessage() + "]";
                    }
                }

                CompilationUnit cu = ast.parseCompilationUnit(source, op.filePath);
                String modName = modifyModuleUnit(cu, op.filePath, payload, markdownJavadoc);
                workspace.writeString(targetFile, printer.print(cu));
                String msg = "MODIFIED Java module " + modName + ": " + op.filePath;
                yield fallbackWarning == null ? msg : msg + fallbackWarning;
            }
            case DELETE -> {
                if (!workspace.exists(targetFile)) {
                    throw new IllegalStateException("Module file not found for deletion: " + targetFile);
                }
                workspace.delete(targetFile);
                yield "DELETED Java module file: " + op.filePath;
            }
        };
    }

    private String modifyModuleUnit(
            CompilationUnit cu, String filePath, Map<String, Object> payload, boolean markdownJavadoc) {
        ModuleDeclaration md = cu.getModule()
                .orElseThrow(() -> new IllegalStateException("No module declaration found in " + filePath));

        if (payload.containsKey("newName")) {
            md.setName(ast.asString(payload.get("newName")));
        }
        if (payload.containsKey("open")) {
            md.setOpen(Boolean.TRUE.equals(ast.asBoolean(payload.get("open"))));
        }
        ast.updateAnnotations(md,
                payload.containsKey("annotations") ? ast.asStringList(payload.get("annotations")) : null,
                ast.asStringList(payload.get("addAnnotations")),
                ast.asStringList(payload.get("removeAnnotations")));
        if (payload.containsKey("javadoc")) {
            ast.applyJavadoc(md, ast.asString(payload.get("javadoc")), markdownJavadoc);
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

        for (String rawDir : ast.asStringList(payload.get("removeDirectives"))) {
            ModuleDirective parsedRm = parseDirective(rawDir);
            String normRm = normalizeDirective(parsedRm);
            md.getDirectives().removeIf(d -> normalizeDirective(d).equals(normRm));
        }

        removeDirectivesByName(md, ModuleRequiresDirective.class, ast.asStringList(payload.get("removeRequires")));
        removeDirectivesByName(md, ModuleExportsDirective.class, ast.asStringList(payload.get("removeExports")));
        removeDirectivesByName(md, ModuleOpensDirective.class, ast.asStringList(payload.get("removeOpens")));
        removeDirectivesByName(md, ModuleUsesDirective.class, ast.asStringList(payload.get("removeUses")));
        removeDirectivesByName(md, ModuleProvidesDirective.class, ast.asStringList(payload.get("removeProvides")));

        addRequires(md, payload.get("addRequires"));
        addPackageDirectives(md, payload.get("addExports"), "exports");
        addPackageDirectives(md, payload.get("addOpens"), "opens");
        addUses(md, ast.asStringList(payload.get("addUses")));
        addProvides(md, payload.get("addProvides"));

        for (String rawDir : ast.asStringList(payload.get("addDirectives"))) {
            addDirectiveIfAbsent(md, parseDirective(rawDir));
        }
        return md.getNameAsString();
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

    private void addRequires(ModuleDeclaration md, Object raw) {
        if (!(raw instanceof List<?> list)) return;
        for (Object item : list) {
            String stmt;
            if (item instanceof String s) {
                stmt = s.trim().startsWith("requires") ? s : "requires " + s;
            } else {
                @SuppressWarnings("unchecked")
                ModuleRequiresSpec spec = ast.convertPayload((Map<String, Object>) item, ModuleRequiresSpec.class);
                StringBuilder sb = new StringBuilder("requires ");
                if (spec.transitive) sb.append("transitive ");
                if (spec.staticModifier) sb.append("static ");
                sb.append(spec.name);
                stmt = sb.toString();
            }
            addDirectiveIfAbsent(md, parseDirective(stmt));
        }
    }

    private void addPackageDirectives(ModuleDeclaration md, Object raw, String keyword) {
        if (!(raw instanceof List<?> list)) return;
        for (Object item : list) {
            String stmt;
            if (item instanceof String s) {
                stmt = s.trim().startsWith(keyword) ? s : keyword + " " + s;
            } else {
                @SuppressWarnings("unchecked")
                ModulePackageSpec spec = ast.convertPayload((Map<String, Object>) item, ModulePackageSpec.class);
                StringBuilder sb = new StringBuilder(keyword).append(" ").append(spec.packageName);
                if (spec.to != null && !spec.to.isEmpty()) {
                    sb.append(" to ").append(String.join(", ", spec.to));
                }
                stmt = sb.toString();
            }
            addDirectiveIfAbsent(md, parseDirective(stmt));
        }
    }

    private void addUses(ModuleDeclaration md, List<String> services) {
        for (String s : services) {
            String stmt = s.trim().startsWith("uses") ? s : "uses " + s;
            addDirectiveIfAbsent(md, parseDirective(stmt));
        }
    }

    private void addProvides(ModuleDeclaration md, Object raw) {
        if (!(raw instanceof List<?> list)) return;
        for (Object item : list) {
            String stmt;
            if (item instanceof String s) {
                stmt = s.trim().startsWith("provides") ? s : "provides " + s;
            } else {
                @SuppressWarnings("unchecked")
                ModuleProvidesSpec spec = ast.convertPayload((Map<String, Object>) item, ModuleProvidesSpec.class);
                if (spec.with == null || spec.with.isEmpty()) {
                    throw new IllegalArgumentException("provides directive requires 'with' list");
                }
                stmt = "provides " + spec.service + " with " + String.join(", ", spec.with);
            }
            addDirectiveIfAbsent(md, parseDirective(stmt));
        }
    }

    private ModuleDirective parseDirective(String stmt) {
        String clean = stmt.trim();
        if (!clean.endsWith(";")) clean += ";";
        CompilationUnit tmp = ast.parseCompilationUnit("module __dummy__ { " + clean + " }", "module-directive");
        return tmp.getModule()
                .orElseThrow()
                .getDirectives()
                .stream()
                .findFirst()
                .orElseThrow();
    }

    private void addDirectiveIfAbsent(ModuleDeclaration md, ModuleDirective directive) {
        NodeList<ModuleDirective> list = md.getDirectives();
        String norm = normalizeDirective(directive);
        boolean exists = list.stream().anyMatch(d -> normalizeDirective(d).equals(norm));
        if (!exists) {
            list.add(directive);
        }
    }

    private String normalizeDirective(ModuleDirective d) {
        return d.toString().replaceAll("\\s+", " ").trim();
    }

    private <T extends ModuleDirective> void removeDirectivesByName(
            ModuleDeclaration md, Class<T> type, List<String> names) {
        if (names.isEmpty()) return;
        Set<String> targets = new HashSet<>(names);
        md.getDirectives().removeIf(d -> {
            if (!type.isInstance(d)) return false;
            if (d instanceof ModuleRequiresDirective r) return targets.contains(r.getNameAsString());
            if (d instanceof ModuleExportsDirective e) return targets.contains(e.getNameAsString());
            if (d instanceof ModuleOpensDirective o) return targets.contains(o.getNameAsString());
            if (d instanceof ModuleUsesDirective u) return targets.contains(u.getNameAsString());
            if (d instanceof ModuleProvidesDirective p) return targets.contains(p.getNameAsString());
            return false;
        });
    }
}
