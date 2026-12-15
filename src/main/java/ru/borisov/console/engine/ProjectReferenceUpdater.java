package ru.borisov.console.engine;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.PackageDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.comments.Comment;
import com.github.javaparser.ast.comments.JavadocComment;
import com.github.javaparser.ast.comments.MarkdownComment;
import com.github.javaparser.ast.comments.TraditionalJavadocComment;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.Name;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.modules.ModuleDeclaration;
import com.github.javaparser.ast.modules.ModuleDirective;
import com.github.javaparser.ast.modules.ModuleProvidesDirective;
import com.github.javaparser.ast.modules.ModuleUsesDirective;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.printer.DefaultPrettyPrinter;
import com.github.javaparser.printer.configuration.DefaultConfigurationOption;
import com.github.javaparser.printer.configuration.DefaultPrinterConfiguration;
import com.github.javaparser.printer.configuration.Indentation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class ProjectReferenceUpdater {

    private final AstHelper ast;
    private final DefaultPrettyPrinter printer;

    public ProjectReferenceUpdater(AstHelper ast) {
        this.ast = ast;
        DefaultPrinterConfiguration cfg = new DefaultPrinterConfiguration();
        cfg.addOption(new DefaultConfigurationOption(
                DefaultPrinterConfiguration.ConfigOption.INDENTATION,
                new Indentation(Indentation.IndentType.SPACES, 4)));
        this.printer = new DefaultPrettyPrinter(cfg);
    }

    public List<Path> updateReferences(
            Path projectRoot,
            ProjectWorkspace workspace,
            String oldFqn,
            String newFqn) throws IOException {
        Objects.requireNonNull(oldFqn, "oldFqn must not be null");
        Objects.requireNonNull(newFqn, "newFqn must not be null");
        if (oldFqn.equals(newFqn)) {
            return List.of();
        }

        String oldPkg = packageOf(oldFqn);
        String oldSimple = simpleNameOf(oldFqn);
        String newPkg = packageOf(newFqn);
        String newSimple = simpleNameOf(newFqn);

        Set<Path> javaFiles = new TreeSet<>();
        if (Files.isDirectory(projectRoot)) {
            try (Stream<Path> walk = Files.walk(projectRoot)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".java"))
                        .map(p -> p.toAbsolutePath().normalize())
                        .forEach(javaFiles::add);
            }
        }
        for (ProjectWorkspace.FileChange change : workspace.collectChanges()) {
            if (change.kind() != ProjectWorkspace.ChangeKind.DELETE
                    && change.path().toString().endsWith(".java")) {
                javaFiles.add(change.path().toAbsolutePath().normalize());
            }
        }

        List<Path> updatedFiles = new ArrayList<>();
        for (Path file : javaFiles) {
            if (!workspace.exists(file)) {
                continue;
            }
            String src = workspace.readString(file);
            CompilationUnit cu;
            try {
                cu = ast.parseCompilationUnit(src, file.toString());
            } catch (RuntimeException ignored) {
                continue;
            }

            if (updateCompilationUnit(cu, oldFqn, newFqn, oldPkg, oldSimple, newPkg, newSimple)) {
                workspace.writeString(file, printer.print(cu));
                updatedFiles.add(file);
            }
        }
        return updatedFiles;
    }

    private boolean updateCompilationUnit(
            CompilationUnit cu,
            String oldFqn,
            String newFqn,
            String oldPkg,
            String oldSimple,
            String newPkg,
            String newSimple) {
        boolean changed = false;
        boolean importedOldType = false;
        String currentPkg = cu.getPackageDeclaration().map(PackageDeclaration::getNameAsString).orElse("");
        boolean sameOldPackage = currentPkg.equals(oldPkg);

        for (ImportDeclaration imp : cu.getImports()) {
            if (imp.isModule()) {
                continue;
            }
            String impName = imp.getNameAsString();
            if (!imp.isAsterisk() && !imp.isStatic() && impName.equals(oldFqn)) {
                imp.setName(newFqn);
                importedOldType = true;
                changed = true;
            } else if (imp.isStatic() && (impName.equals(oldFqn) || impName.startsWith(oldFqn + "."))) {
                String suffix = impName.substring(oldFqn.length());
                imp.setName(newFqn + suffix);
                changed = true;
            }
        }

        if (cu.getModule().isPresent()) {
            changed |= updateModuleDirectives(cu.getModule().get(), oldFqn, newFqn);
        }

        boolean declaresSameSimpleName = cu.findAll(TypeDeclaration.class).stream()
                .anyMatch(t -> t.getNameAsString().equals(oldSimple));
        boolean updateSimpleRefs = (importedOldType || (sameOldPackage && !declaresSameSimpleName))
                && !oldSimple.equals(newSimple);

        if (updateSimpleRefs) {
            for (ClassOrInterfaceType t : cu.findAll(ClassOrInterfaceType.class)) {
                if (t.getScope().isEmpty() && t.getNameAsString().equals(oldSimple)) {
                    t.setName(newSimple);
                    changed = true;
                }
            }
            for (NameExpr n : cu.findAll(NameExpr.class)) {
                if (n.getNameAsString().equals(oldSimple)) {
                    n.setName(newSimple);
                    changed = true;
                }
            }
            for (AnnotationExpr a : cu.findAll(AnnotationExpr.class)) {
                if (a.getNameAsString().equals(oldSimple)) {
                    a.setName(newSimple);
                    changed = true;
                }
            }
        }

        // Обновление явных FQN-ссылок вида oldPkg.OldName
        if (!oldPkg.isBlank()) {
            for (ClassOrInterfaceType t : cu.findAll(ClassOrInterfaceType.class)) {
                if (t.getScope().isPresent() && t.asString().equals(oldFqn)) {
                    ClassOrInterfaceType replacement = ast.parseClassOrInterfaceType(newFqn);
                    t.setName(replacement.getName());
                    t.setScope(replacement.getScope().orElse(null));
                    changed = true;
                }
            }
            for (AnnotationExpr a : cu.findAll(AnnotationExpr.class)) {
                if (a.getNameAsString().equals(oldFqn)) {
                    a.setName(newFqn);
                    changed = true;
                }
            }
            List<FieldAccessExpr> fqnFieldAccesses = cu.findAll(FieldAccessExpr.class).stream()
                    .filter(fa -> fa.toString().equals(oldFqn))
                    .toList();
            for (FieldAccessExpr fa : fqnFieldAccesses) {
                if (fa.getParentNode().isPresent()) {
                    fa.replace(ast.parseExpression(newFqn));
                    changed = true;
                }
            }
        }

        // Обновление ссылок в Javadoc и Markdown Javadoc
        changed |= updateDocComments(cu, oldFqn, newFqn, oldSimple, newSimple,
                importedOldType || (sameOldPackage && !declaresSameSimpleName));

        // Если класс переехал из oldPkg в другой пакет newPkg и файл в oldPkg ссылался на него без импорта
        if (sameOldPackage && !declaresSameSimpleName && !oldPkg.equals(newPkg) && !newPkg.isBlank()) {
            String targetSimple = oldSimple.equals(newSimple) ? oldSimple : newSimple;
            boolean usesSimple = cu.findAll(ClassOrInterfaceType.class).stream()
                    .anyMatch(t -> t.getScope().isEmpty() && t.getNameAsString().equals(targetSimple))
                    || cu.findAll(NameExpr.class).stream().anyMatch(n -> n.getNameAsString().equals(targetSimple))
                    || cu.findAll(AnnotationExpr.class).stream().anyMatch(a -> a.getNameAsString().equals(targetSimple));
            if (usesSimple) {
                boolean alreadyImported = cu.getImports().stream()
                        .anyMatch(i -> !i.isStatic() && !i.isAsterisk() && !i.isModule() && i.getNameAsString().equals(newFqn));
                if (!alreadyImported) {
                    cu.addImport(newFqn);
                    changed = true;
                }
            }
        }

        // Удалим ставший лишним импорт, если класс перенесли обратно в currentPkg
        if (currentPkg.equals(newPkg)) {
            changed |= cu.getImports().removeIf(i ->
                    !i.isStatic() && !i.isAsterisk() && !i.isModule() && i.getNameAsString().equals(newFqn));
        }

        return changed;
    }

    private boolean updateModuleDirectives(ModuleDeclaration md, String oldFqn, String newFqn) {
        boolean changed = false;
        for (ModuleDirective d : md.getDirectives()) {
            if (d instanceof ModuleUsesDirective uses && uses.getNameAsString().equals(oldFqn)) {
                uses.setName(ast.buildQualifiedName(newFqn));
                changed = true;
            } else if (d instanceof ModuleProvidesDirective provides) {
                if (provides.getNameAsString().equals(oldFqn)) {
                    provides.setName(ast.buildQualifiedName(newFqn));
                    changed = true;
                }
                for (int i = 0; i < provides.getWith().size(); i++) {
                    Name impl = provides.getWith().get(i);
                    if (impl.asString().equals(oldFqn)) {
                        provides.getWith().set(i, ast.buildQualifiedName(newFqn));
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }

    private boolean updateDocComments(
            CompilationUnit cu,
            String oldFqn,
            String newFqn,
            String oldSimple,
            String newSimple,
            boolean canMatchSimpleName) {
        boolean changed = false;
        Set<Comment> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Comment> comments = new ArrayList<>();
        cu.getComment().ifPresent(comments::add);
        comments.addAll(cu.getAllContainedComments());

        Pattern fqnPattern = oldFqn.contains(".")
                ? Pattern.compile("(?<![\\w$.])" + Pattern.quote(oldFqn) + "(?![\\w$])")
                : null;
        Pattern tagSimplePattern = (canMatchSimpleName && !oldSimple.equals(newSimple))
                ? Pattern.compile("((?:@throws|@exception|@see)\\s+|\\{@(?:link|linkplain|value)\\s+#?)"
                + Pattern.quote(oldSimple) + "(?![\\w$])")
                : null;
        Pattern mdSimplePattern = (canMatchSimpleName && !oldSimple.equals(newSimple))
                ? Pattern.compile("(\\[(?:[^\\]]*\\]\\[)?\\s*)" + Pattern.quote(oldSimple) + "(?=(?:\\.[A-Z][\\w$]*)*(?:#[^\\]\\s]*)?\\s*])")
                : null;

        for (Comment comment : comments) {
            if (!visited.add(comment)) continue;
            if (!(comment instanceof JavadocComment
                    || comment instanceof TraditionalJavadocComment
                    || comment instanceof MarkdownComment)) {
                continue;
            }
            String content = comment.getContent();
            String updated = content;
            if (fqnPattern != null) {
                updated = fqnPattern.matcher(updated).replaceAll(Matcher.quoteReplacement(newFqn));
            }
            if (tagSimplePattern != null) {
                updated = tagSimplePattern.matcher(updated)
                        .replaceAll("$1" + Matcher.quoteReplacement(newSimple));
            }
            if (comment instanceof MarkdownComment && mdSimplePattern != null) {
                updated = mdSimplePattern.matcher(updated)
                        .replaceAll("$1" + Matcher.quoteReplacement(newSimple));
            }
            if (!updated.equals(content)) {
                comment.setContent(updated);
                changed = true;
            }
        }
        return changed;
    }

    private String packageOf(String fqn) {
        int idx = fqn.lastIndexOf('.');
        return idx < 0 ? "" : fqn.substring(0, idx);
    }

    private String simpleNameOf(String fqn) {
        int idx = fqn.lastIndexOf('.');
        return idx < 0 ? fqn : fqn.substring(idx + 1);
    }
}
