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
import com.github.javaparser.resolution.declarations.ResolvedTypeDeclaration;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.modules.ModuleExportsDirective;
import com.github.javaparser.ast.modules.ModuleOpensDirective;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.printer.lexicalpreservation.LexicalPreservingPrinter;
import com.github.javaparser.resolution.declarations.ResolvedEnumConstantDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedFieldDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedValueDeclaration;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import ru.borisov.console.model.PatchModels.ParameterSpec;
import java.util.function.Function;
import java.nio.charset.StandardCharsets;

public class ProjectReferenceUpdater {

    private final AstHelper ast;

    private final DefaultPrettyPrinter printer;

    public ProjectReferenceUpdater(AstHelper ast) {
        this.ast = ast;
        DefaultPrinterConfiguration cfg = new DefaultPrinterConfiguration();
        cfg.addOption(new DefaultConfigurationOption(DefaultPrinterConfiguration.ConfigOption.INDENTATION, new Indentation(Indentation.IndentType.SPACES, 4)));
        this.printer = new DefaultPrettyPrinter(cfg);
    }

    public List<Path> updateReferences(Path projectRoot, ProjectWorkspace workspace, String oldFqn, String newFqn) throws IOException {
        return updateReferences(projectRoot, workspace, oldFqn, newFqn, true);
    }

    public List<Path> updateReferences(Path projectRoot, ProjectWorkspace workspace, String oldFqn, String newFqn, boolean updateConfigs) throws IOException {
        Objects.requireNonNull(oldFqn, "oldFqn must not be null");
        Objects.requireNonNull(newFqn, "newFqn must not be null");
        if (oldFqn.equals(newFqn)) {
            return List.of();
        }
        String oldPkg = packageOf(oldFqn);
        String oldSimple = simpleNameOf(oldFqn);
        String newPkg = packageOf(newFqn);
        String newSimple = simpleNameOf(newFqn);
        Set<Path> javaFiles = collectJavaFiles(projectRoot, workspace);
        List<Path> updatedFiles = new ArrayList<>();
        JavaParser solverParser = createSolverParserSafe(projectRoot);
        try {
            for (Path file : javaFiles) {
                if (!workspace.exists(file)) {
                    continue;
                }
                String src = workspace.readString(file);
                boolean modified = applyCuTransform(file, src, workspace, solverParser, cu -> updateCompilationUnit(cu, oldFqn, newFqn, oldPkg, oldSimple, newPkg, newSimple));
                if (modified) {
                    updatedFiles.add(file);
                }
            }
        } finally {
            SymbolSolverSupport.clearCaches();
        }
        if (updateConfigs) {
            updatedFiles.addAll(updateNonJavaReferences(projectRoot, workspace, oldFqn, newFqn, false));
        }
        return updatedFiles;
    }

    public List<Path> updateMethodReferences(Path projectRoot, ProjectWorkspace workspace, String ownerFqn, String oldMethodName, String newMethodName, String oldSignature, List<ParameterSpec> newParameters, List<String> defaultArgs) throws IOException {
        if (ownerFqn == null || ownerFqn.isBlank() || oldMethodName == null || oldMethodName.isBlank()) {
            return List.of();
        }
        String effectiveNewName = (newMethodName != null && !newMethodName.isBlank()) ? newMethodName : oldMethodName;
        boolean rename = !effectiveNewName.equals(oldMethodName);
        boolean addDefaultArgs = defaultArgs != null && !defaultArgs.isEmpty();
        if (!rename && !addDefaultArgs && newParameters == null) {
            return List.of();
        }
        Integer expectedOldArgCount = countSignatureParams(oldSignature);
        String ownerSimple = simpleNameOf(ownerFqn);
        Set<Path> javaFiles = collectJavaFiles(projectRoot, workspace);
        List<Path> updated = new ArrayList<>();
        JavaParser solverParser = createSolverParserSafe(projectRoot);
        try {
            for (Path file : javaFiles) {
                if (!workspace.exists(file)) {
                    continue;
                }
                String src = workspace.readString(file);
                boolean changed = applyCuTransform(file, src, workspace, solverParser, cu -> {
                    boolean mod = false;
                    boolean insideOwnerCu = cuDeclaresType(cu, ownerFqn);
                    boolean hasStaticImport = cu.getImports().stream().anyMatch(i -> i.isStatic() && (i.getNameAsString().equals(ownerFqn + "." + oldMethodName) || i.getNameAsString().equals(ownerFqn)));
                    if (rename) {
                        for (ImportDeclaration imp : cu.getImports()) {
                            if (imp.isStatic() && !imp.isAsterisk() && imp.getNameAsString().equals(ownerFqn + "." + oldMethodName)) {
                                imp.setName(ownerFqn + "." + effectiveNewName);
                                mod = true;
                            }
                        }
                    }
                    for (MethodCallExpr mce : cu.findAll(MethodCallExpr.class)) {
                        if (!mce.getNameAsString().equals(oldMethodName)) {
                            continue;
                        }
                        boolean matched = false;
                        try {
                            ResolvedMethodDeclaration rmd = mce.resolve();
                            matched = isMethodMatch(rmd, ownerFqn, oldMethodName, expectedOldArgCount);
                        } catch (RuntimeException ignored) {
                            boolean argOk = expectedOldArgCount == null || mce.getArguments().size() == expectedOldArgCount;
                            boolean scopeOk = (mce.getScope().isEmpty() && (insideOwnerCu || hasStaticImport)) || mce.getScope().map(s -> s.toString().equals(ownerSimple) || s.toString().equals(ownerFqn) || "this".equals(s.toString()) && insideOwnerCu).orElse(false);
                            matched = argOk && scopeOk;
                        }
                        if (!matched) {
                            continue;
                        }
                        if (rename) {
                            mce.setName(effectiveNewName);
                            mod = true;
                        }
                        if (addDefaultArgs) {
                            int targetArgCount = newParameters != null ? newParameters.size() : mce.getArguments().size() + defaultArgs.size();
                            int argIdx = 0;
                            while (mce.getArguments().size() < targetArgCount && argIdx < defaultArgs.size()) {
                                mce.addArgument(ast.parseExpression(defaultArgs.get(argIdx++)));
                                mod = true;
                            }
                        }
                    }
                    if (rename) {
                        for (MethodReferenceExpr mre : cu.findAll(MethodReferenceExpr.class)) {
                            if (!mre.getIdentifier().equals(oldMethodName)) {
                                continue;
                            }
                            boolean matched = false;
                            try {
                                ResolvedMethodDeclaration rmd = mre.resolve();
                                matched = isMethodMatch(rmd, ownerFqn, oldMethodName, expectedOldArgCount);
                            } catch (RuntimeException ignored) {
                                String sc = mre.getScope().toString();
                                matched = sc.equals(ownerSimple) || sc.equals(ownerFqn) || ("this".equals(sc) && insideOwnerCu);
                            }
                            if (matched) {
                                mre.setIdentifier(effectiveNewName);
                                mod = true;
                            }
                        }
                        for (MethodDeclaration md : cu.findAll(MethodDeclaration.class)) {
                            if (!md.getNameAsString().equals(oldMethodName)) {
                                continue;
                            }
                            if (expectedOldArgCount != null && md.getParameters().size() != expectedOldArgCount) {
                                continue;
                            }
                            Optional<TypeDeclaration> enc = md.findAncestor(TypeDeclaration.class);
                            if (enc.isPresent()) {
                                TypeDeclaration<?> td = enc.get();
                                String encFqn = td.getFullyQualifiedName().orElse(td.getNameAsString());
                                if (!encFqn.equals(ownerFqn) && isSubtypeOf(td, ownerFqn)) {
                                    md.setName(effectiveNewName);
                                    mod = true;
                                }
                            }
                        }
                        mod |= updateMemberDocComments(cu, oldMethodName, effectiveNewName);
                    }
                    return mod;
                });
                if (changed) {
                    updated.add(file);
                }
            }
        } finally {
            SymbolSolverSupport.clearCaches();
        }
        return updated;
    }

    public List<Path> updateFieldOrEnumConstantReferences(Path projectRoot, ProjectWorkspace workspace, String ownerFqn, String oldName, String newName, boolean isEnumConstant) throws IOException {
        if (ownerFqn == null || ownerFqn.isBlank() || oldName == null || newName == null || oldName.equals(newName)) {
            return List.of();
        }
        String ownerSimple = simpleNameOf(ownerFqn);
        Set<Path> javaFiles = collectJavaFiles(projectRoot, workspace);
        List<Path> updated = new ArrayList<>();
        JavaParser solverParser = createSolverParserSafe(projectRoot);
        try {
            for (Path file : javaFiles) {
                if (!workspace.exists(file)) {
                    continue;
                }
                String src = workspace.readString(file);
                boolean changed = applyCuTransform(file, src, workspace, solverParser, cu -> {
                    boolean mod = false;
                    boolean insideOwnerCu = cuDeclaresType(cu, ownerFqn);
                    boolean hasStaticImport = cu.getImports().stream().anyMatch(i -> i.isStatic() && (i.getNameAsString().equals(ownerFqn + "." + oldName) || i.getNameAsString().equals(ownerFqn)));
                    for (ImportDeclaration imp : cu.getImports()) {
                        if (imp.isStatic() && !imp.isAsterisk() && imp.getNameAsString().equals(ownerFqn + "." + oldName)) {
                            imp.setName(ownerFqn + "." + newName);
                            mod = true;
                        }
                    }
                    for (FieldAccessExpr fae : cu.findAll(FieldAccessExpr.class)) {
                        if (!fae.getNameAsString().equals(oldName)) {
                            continue;
                        }
                        boolean matched = false;
                        try {
                            ResolvedValueDeclaration rvd = fae.resolve();
                            matched = isFieldOrEnumMatch(rvd, ownerFqn, oldName);
                        } catch (RuntimeException ignored) {
                            String sc = fae.getScope().toString();
                            matched = sc.equals(ownerSimple) || sc.equals(ownerFqn) || ("this".equals(sc) && insideOwnerCu);
                        }
                        if (matched) {
                            fae.setName(newName);
                            mod = true;
                        }
                    }
                    for (NameExpr ne : cu.findAll(NameExpr.class)) {
                        if (!ne.getNameAsString().equals(oldName)) {
                            continue;
                        }
                        boolean matched = false;
                        if (isEnumConstant && isEnumSwitchCaseLabel(ne, ownerFqn, ownerSimple)) {
                            matched = true;
                        } else {
                            try {
                                ResolvedValueDeclaration rvd = ne.resolve();
                                matched = isFieldOrEnumMatch(rvd, ownerFqn, oldName);
                            } catch (RuntimeException ignored) {
                                matched = hasStaticImport || (insideOwnerCu && !isShadowedLocalOrParam(ne, oldName));
                            }
                        }
                        if (matched) {
                            ne.setName(newName);
                            mod = true;
                        }
                    }
                    mod |= updateMemberDocComments(cu, oldName, newName);
                    return mod;
                });
                if (changed) {
                    updated.add(file);
                }
            }
        } finally {
            SymbolSolverSupport.clearCaches();
        }
        return updated;
    }

    public List<Path> updatePackageReferences(Path projectRoot, ProjectWorkspace workspace, String oldPkg, String newPkg, boolean recursive, boolean updateConfigs) throws IOException {
        if (oldPkg == null || oldPkg.isBlank() || newPkg == null || oldPkg.equals(newPkg)) {
            return List.of();
        }
        Set<Path> javaFiles = collectJavaFiles(projectRoot, workspace);
        List<Path> updated = new ArrayList<>();
        Pattern strPkgPattern = Pattern.compile("(?<![\\w$.])" + Pattern.quote(oldPkg) + "(?=[.\\w$]|$)");
        for (Path file : javaFiles) {
            if (!workspace.exists(file)) {
                continue;
            }
            String src = workspace.readString(file);
            boolean changed = applyCuTransform(file, src, workspace, null, cu -> {
                boolean mod = false;
                for (ImportDeclaration imp : cu.getImports()) {
                    if (imp.isModule()) {
                        continue;
                    }
                    String impName = imp.getNameAsString();
                    if (imp.isAsterisk() && matchesPackage(impName, oldPkg, recursive)) {
                        imp.setName(replacePackagePrefix(impName, oldPkg, newPkg));
                        mod = true;
                    } else if (!imp.isAsterisk() && matchesQualifiedInPackage(impName, oldPkg, recursive)) {
                        imp.setName(replacePackagePrefix(impName, oldPkg, newPkg));
                        mod = true;
                    }
                }
                if (cu.getModule().isPresent()) {
                    ModuleDeclaration md = cu.getModule().get();
                    for (ModuleDirective d : md.getDirectives()) {
                        if (d instanceof ModuleExportsDirective exp && matchesPackage(exp.getNameAsString(), oldPkg, recursive)) {
                            exp.setName(ast.buildQualifiedName(replacePackagePrefix(exp.getNameAsString(), oldPkg, newPkg)));
                            mod = true;
                        } else if (d instanceof ModuleOpensDirective op && matchesPackage(op.getNameAsString(), oldPkg, recursive)) {
                            op.setName(ast.buildQualifiedName(replacePackagePrefix(op.getNameAsString(), oldPkg, newPkg)));
                            mod = true;
                        } else if (d instanceof ModuleUsesDirective uses && matchesQualifiedInPackage(uses.getNameAsString(), oldPkg, recursive)) {
                            uses.setName(ast.buildQualifiedName(replacePackagePrefix(uses.getNameAsString(), oldPkg, newPkg)));
                            mod = true;
                        } else if (d instanceof ModuleProvidesDirective prov) {
                            if (matchesQualifiedInPackage(prov.getNameAsString(), oldPkg, recursive)) {
                                prov.setName(ast.buildQualifiedName(replacePackagePrefix(prov.getNameAsString(), oldPkg, newPkg)));
                                mod = true;
                            }
                            for (int i = 0; i < prov.getWith().size(); i++) {
                                String impl = prov.getWith().get(i).asString();
                                if (matchesQualifiedInPackage(impl, oldPkg, recursive)) {
                                    prov.getWith().set(i, ast.buildQualifiedName(replacePackagePrefix(impl, oldPkg, newPkg)));
                                    mod = true;
                                }
                            }
                        }
                    }
                }
                for (ClassOrInterfaceType t : cu.findAll(ClassOrInterfaceType.class)) {
                    if (t.getScope().isPresent()) {
                        String qName = qualifiedTypeNameWithoutArgs(t);
                        if (matchesQualifiedInPackage(qName, oldPkg, recursive)) {
                            ClassOrInterfaceType rep = ast.parseClassOrInterfaceType(replacePackagePrefix(qName, oldPkg, newPkg));
                            t.setName(rep.getName());
                            t.setScope(rep.getScope().orElse(null));
                            mod = true;
                        }
                    }
                }
                for (AnnotationExpr a : cu.findAll(AnnotationExpr.class)) {
                    String an = a.getNameAsString();
                    if (matchesQualifiedInPackage(an, oldPkg, recursive)) {
                        a.setName(replacePackagePrefix(an, oldPkg, newPkg));
                        mod = true;
                    }
                }
                for (FieldAccessExpr fa : cu.findAll(FieldAccessExpr.class).stream().filter(f -> matchesPackage(f.toString(), oldPkg, recursive)).toList()) {
                    if (fa.getParentNode().isPresent()) {
                        fa.replace(ast.parseExpression(replacePackagePrefix(fa.toString(), oldPkg, newPkg)));
                        mod = true;
                    }
                }
                for (StringLiteralExpr str : cu.findAll(StringLiteralExpr.class)) {
                    String val = str.getValue();
                    String upd = strPkgPattern.matcher(val).replaceAll(Matcher.quoteReplacement(newPkg));
                    if (!upd.equals(val)) {
                        str.setValue(upd);
                        mod = true;
                    }
                }
                return mod;
            });
            if (changed) {
                updated.add(file);
            }
        }
        if (updateConfigs) {
            updated.addAll(updateNonJavaReferences(projectRoot, workspace, oldPkg, newPkg, true));
        }
        return updated;
    }

    public List<Path> updateNonJavaReferences(Path projectRoot, ProjectWorkspace workspace, String oldRef, String newRef, boolean isPackageRename) throws IOException {
        if (projectRoot == null || oldRef == null || oldRef.isBlank() || newRef == null || oldRef.equals(newRef)) {
            return List.of();
        }
        Set<Path> candidates = new TreeSet<>();
        if (Files.isDirectory(projectRoot)) {
            try (Stream<Path> walk = Files.walk(projectRoot)) {
                walk.filter(Files::isRegularFile).filter(p -> !isIgnoredBuildOrVcsPath(p)).filter(this::isSupportedConfigOrSpiFile).map(p -> p.toAbsolutePath().normalize()).forEach(candidates::add);
            }
        }
        for (ProjectWorkspace.FileChange change : workspace.collectChanges()) {
            if (change.kind() != ProjectWorkspace.ChangeKind.DELETE && isSupportedConfigOrSpiFile(change.path())) {
                candidates.add(change.path().toAbsolutePath().normalize());
            }
        }
        Pattern fqnPattern = Pattern.compile("(?<![\\w$.])" + Pattern.quote(oldRef) + "(?![\\w$])");
        Pattern pkgConfigPattern = Pattern.compile("(?<![\\w$])" + Pattern.quote(oldRef) + "(?![\\w$])");
        Pattern pkgDotPattern = Pattern.compile("(?<![\\w$.])" + Pattern.quote(oldRef) + "(?=\\.[A-Za-z_$*])");
        List<Path> updated = new ArrayList<>();
        for (Path file : candidates) {
            if (!workspace.exists(file)) {
                continue;
            }
            String content = workspace.readString(file);
            String norm = file.toString().replace('\\', '/');
            String fileName = file.getFileName() != null ? file.getFileName().toString() : "";
            boolean isBuildScript = fileName.equals("pom.xml") || fileName.endsWith(".gradle") || fileName.endsWith(".gradle.kts");
            Pattern activePattern = !isPackageRename ? fqnPattern : (isBuildScript ? pkgDotPattern : pkgConfigPattern);
            String updatedContent = activePattern.matcher(content).replaceAll(Matcher.quoteReplacement(newRef));
            boolean renamedSpi = norm.contains("/META-INF/services/") && ((!isPackageRename && fileName.equals(oldRef)) || (isPackageRename && (fileName.equals(oldRef) || fileName.startsWith(oldRef + "."))));
            if (renamedSpi) {
                String newSpiName = isPackageRename ? replacePackagePrefix(fileName, oldRef, newRef) : newRef;
                Path newSpiPath = file.resolveSibling(newSpiName);
                workspace.move(file, newSpiPath, updatedContent);
                updated.add(newSpiPath);
            } else if (!updatedContent.equals(content)) {
                workspace.writeString(file, updatedContent);
                updated.add(file);
            }
        }
        return updated;
    }

    private boolean updateCompilationUnit(CompilationUnit cu, String oldFqn, String newFqn, String oldPkg, String oldSimple, String newPkg, String newSimple) {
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
        boolean wildcardImportedOldPkg = !oldPkg.isBlank() && cu.getImports().stream().anyMatch(i -> !i.isStatic() && !i.isModule() && i.isAsterisk() && i.getNameAsString().equals(oldPkg));
        boolean explicitOtherSameSimple = cu.getImports().stream().anyMatch(i -> !i.isStatic() && !i.isAsterisk() && !i.isModule() && !i.getNameAsString().equals(oldFqn) && !i.getNameAsString().equals(newFqn) && simpleNameOf(i.getNameAsString()).equals(oldSimple));
        boolean implicitOldTypeScope = sameOldPackage || (wildcardImportedOldPkg && !explicitOtherSameSimple);
        if (cu.getModule().isPresent()) {
            changed |= updateModuleDirectives(cu.getModule().get(), oldFqn, newFqn);
        }
        boolean declaresSameSimpleName = cu.findAll(TypeDeclaration.class).stream().anyMatch(t -> t.getNameAsString().equals(oldSimple));
        boolean canMatchSimple = importedOldType || (implicitOldTypeScope && !declaresSameSimpleName);
        boolean updateSimpleRefs = canMatchSimple && !oldSimple.equals(newSimple);
        if (updateSimpleRefs) {
            for (ClassOrInterfaceType t : cu.findAll(ClassOrInterfaceType.class)) {
                if (t.getScope().isEmpty() && t.getNameAsString().equals(oldSimple) && !resolvesToDifferentType(t, oldFqn)) {
                    t.setName(newSimple);
                    changed = true;
                }
            }
            for (NameExpr n : cu.findAll(NameExpr.class)) {
                if (n.getNameAsString().equals(oldSimple) && !resolvesToNonTypeValue(n)) {
                    n.setName(newSimple);
                    changed = true;
                }
            }
            for (AnnotationExpr a : cu.findAll(AnnotationExpr.class)) {
                String an = a.getNameAsString();
                if (an.equals(oldSimple)) {
                    a.setName(newSimple);
                    changed = true;
                } else if (an.startsWith(oldSimple + ".")) {
                    a.setName(newSimple + an.substring(oldSimple.length()));
                    changed = true;
                }
            }
        }
        if (!oldPkg.isBlank()) {
            for (ClassOrInterfaceType t : cu.findAll(ClassOrInterfaceType.class)) {
                if (t.getScope().isPresent() && qualifiedTypeNameWithoutArgs(t).equals(oldFqn)) {
                    ClassOrInterfaceType replacement = ast.parseClassOrInterfaceType(newFqn);
                    t.setName(replacement.getName());
                    t.setScope(replacement.getScope().orElse(null));
                    changed = true;
                }
            }
            for (AnnotationExpr a : cu.findAll(AnnotationExpr.class)) {
                String an = a.getNameAsString();
                if (an.equals(oldFqn)) {
                    a.setName(newFqn);
                    changed = true;
                } else if (an.startsWith(oldFqn + ".")) {
                    a.setName(newFqn + an.substring(oldFqn.length()));
                    changed = true;
                }
            }
            List<FieldAccessExpr> fqnFieldAccesses = cu.findAll(FieldAccessExpr.class).stream().filter(fa -> fa.toString().equals(oldFqn)).toList();
            for (FieldAccessExpr fa : fqnFieldAccesses) {
                if (fa.getParentNode().isPresent()) {
                    fa.replace(ast.parseExpression(newFqn));
                    changed = true;
                }
            }
        }
        changed |= updateDocComments(cu, oldFqn, newFqn, oldSimple, newSimple, canMatchSimple);
        if (implicitOldTypeScope && !declaresSameSimpleName && !oldPkg.equals(newPkg) && !newPkg.isBlank()) {
            String targetSimple = oldSimple.equals(newSimple) ? oldSimple : newSimple;
            boolean usesSimple = cu.findAll(ClassOrInterfaceType.class).stream().anyMatch(t -> t.getScope().isEmpty() && t.getNameAsString().equals(targetSimple)) || cu.findAll(NameExpr.class).stream().anyMatch(n -> n.getNameAsString().equals(targetSimple)) || cu.findAll(AnnotationExpr.class).stream().anyMatch(a -> a.getNameAsString().equals(targetSimple) || a.getNameAsString().startsWith(targetSimple + "."));
            if (usesSimple) {
                boolean alreadyImported = cu.getImports().stream().anyMatch(i -> !i.isStatic() && !i.isAsterisk() && !i.isModule() && i.getNameAsString().equals(newFqn));
                if (!alreadyImported) {
                    cu.addImport(newFqn);
                    changed = true;
                }
            }
        }
        if (!oldPkg.isBlank()) {
            Pattern strFqnPattern = Pattern.compile("(?<![\\w$.])" + Pattern.quote(oldFqn) + "(?![\\w$])");
            for (StringLiteralExpr str : cu.findAll(StringLiteralExpr.class)) {
                String val = str.getValue();
                String updatedVal = strFqnPattern.matcher(val).replaceAll(Matcher.quoteReplacement(newFqn));
                if (!updatedVal.equals(val)) {
                    str.setValue(updatedVal);
                    changed = true;
                }
            }
        }
        if (currentPkg.equals(newPkg)) {
            changed |= cu.getImports().removeIf(i -> !i.isStatic() && !i.isAsterisk() && !i.isModule() && i.getNameAsString().equals(newFqn));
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

    private boolean updateDocComments(CompilationUnit cu, String oldFqn, String newFqn, String oldSimple, String newSimple, boolean canMatchSimpleName) {
        boolean changed = false;
        Set<Comment> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Comment> comments = new ArrayList<>();
        cu.getComment().ifPresent(comments::add);
        comments.addAll(cu.getAllContainedComments());
        Pattern fqnPattern = oldFqn.contains(".") ? Pattern.compile("(?<![\\w$.])" + Pattern.quote(oldFqn) + "(?![\\w$])") : null;
        Pattern tagSimplePattern = (canMatchSimpleName && !oldSimple.equals(newSimple)) ? Pattern.compile("((?:@throws|@exception|@see)\\s+|\\{@(?:link|linkplain|value)\\s+#?)" + Pattern.quote(oldSimple) + "(?![\\w$])") : null;
        Pattern mdSimplePattern = (canMatchSimpleName && !oldSimple.equals(newSimple)) ? Pattern.compile("(\\[(?:[^\\]]*\\]\\[)?\\s*)" + Pattern.quote(oldSimple) + "(?=(?:\\.[A-Z][\\w$]*)*(?:#[^\\]\\s]*)?\\s*])") : null;
        for (Comment comment : comments) {
            if (!visited.add(comment))
                continue;
            if (!(comment instanceof JavadocComment || comment instanceof TraditionalJavadocComment || comment instanceof MarkdownComment)) {
                continue;
            }
            String content = comment.getContent();
            String updated = content;
            if (fqnPattern != null) {
                updated = fqnPattern.matcher(updated).replaceAll(Matcher.quoteReplacement(newFqn));
            }
            if (tagSimplePattern != null) {
                updated = tagSimplePattern.matcher(updated).replaceAll("$1" + Matcher.quoteReplacement(newSimple));
            }
            if (comment instanceof MarkdownComment && mdSimplePattern != null) {
                updated = mdSimplePattern.matcher(updated).replaceAll("$1" + Matcher.quoteReplacement(newSimple));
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

    private String qualifiedTypeNameWithoutArgs(ClassOrInterfaceType t) {
        String name = t.getNameAsString();
        if (t.getScope().isEmpty()) {
            return name;
        }
        return qualifiedTypeNameWithoutArgs(t.getScope().get()) + "." + name;
    }

    private boolean resolvesToDifferentType(ClassOrInterfaceType t, String expectedFqn) {
        try {
            ResolvedType rt = t.resolve();
            if (rt.isReferenceType()) {
                return !rt.asReferenceType().getQualifiedName().equals(expectedFqn);
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    private boolean resolvesToNonTypeValue(NameExpr n) {
        try {
            ResolvedValueDeclaration rvd = n.resolve();
            return rvd != null;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private Set<Path> collectJavaFiles(Path projectRoot, ProjectWorkspace workspace) throws IOException {
        Set<Path> javaFiles = new TreeSet<>();
        if (projectRoot != null && Files.isDirectory(projectRoot)) {
            try (Stream<Path> walk = Files.walk(projectRoot)) {
                walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".java")).filter(p -> !isIgnoredBuildOrVcsPath(p)).map(p -> p.toAbsolutePath().normalize()).forEach(javaFiles::add);
            }
        }
        for (ProjectWorkspace.FileChange change : workspace.collectChanges()) {
            if (change.kind() != ProjectWorkspace.ChangeKind.DELETE && change.path().toString().endsWith(".java")) {
                javaFiles.add(change.path().toAbsolutePath().normalize());
            }
        }
        return javaFiles;
    }

    private JavaParser createSolverParserSafe(Path projectRoot) {
        try {
            return SymbolSolverSupport.createParserWithSymbolSolver(projectRoot, ast.getLanguageLevel());
        } catch (Exception ignored) {
            return null;
        }
    }

    private boolean applyCuTransform(Path file, String src, ProjectWorkspace workspace, JavaParser solverParser, Function<CompilationUnit, Boolean> mutator) {
        CompilationUnit cu;
        try {
            cu = (solverParser != null ? SymbolSolverSupport.parseQuietly(solverParser, src) : Optional.<CompilationUnit>empty()).orElseGet(() -> ast.parseCompilationUnit(src, file.toString()));
        } catch (RuntimeException ignored) {
            return false;
        }
        if (!Boolean.TRUE.equals(mutator.apply(cu))) {
            return false;
        }
        workspace.writeString(file, printer.print(cu));
        return true;
    }

    private boolean isSupportedConfigOrSpiFile(Path path) {
        String norm = path.toString().replace('\\', '/');
        if (norm.contains("/META-INF/services/")) {
            return true;
        }
        String lower = norm.toLowerCase(Locale.ROOT);
        return lower.endsWith(".yaml") || lower.endsWith(".yml") || lower.endsWith(".properties") || lower.endsWith(".xml") || lower.endsWith(".toml") || lower.endsWith(".gradle") || lower.endsWith(".gradle.kts");
    }

    private boolean isIgnoredBuildOrVcsPath(Path path) {
        String norm = path.toString().replace('\\', '/');
        return norm.contains("/.git/") || norm.contains("/target/") || norm.contains("/build/") || norm.contains("/.idea/") || norm.contains("/node_modules/") || norm.endsWith(".bak") || norm.endsWith(".class") || norm.endsWith(".jar");
    }

    private Integer countSignatureParams(String signature) {
        if (signature == null || signature.isBlank()) {
            return null;
        }
        int open = signature.indexOf('(');
        int close = signature.lastIndexOf(')');
        if (open < 0 || close <= open) {
            return null;
        }
        String inside = signature.substring(open + 1, close).trim();
        if (inside.isEmpty()) {
            return 0;
        }
        int depth = 0;
        int count = 1;
        for (int i = 0; i < inside.length(); i++) {
            char c = inside.charAt(i);
            if (c == '<')
                depth++;
            else if (c == '>')
                depth--;
            else if (c == ',' && depth == 0)
                count++;
        }
        return count;
    }

    private boolean isMethodMatch(ResolvedMethodDeclaration rmd, String ownerFqn, String methodName, Integer expectedArgCount) {
        if (!rmd.getName().equals(methodName)) {
            return false;
        }
        if (expectedArgCount != null && rmd.getNumberOfParams() != expectedArgCount) {
            return false;
        }
        ResolvedReferenceTypeDeclaration decl = rmd.declaringType();
        if (decl.getQualifiedName().equals(ownerFqn)) {
            return true;
        }
        try {
            for (ResolvedReferenceType anc : decl.getAllAncestors()) {
                if (anc.getQualifiedName().equals(ownerFqn)) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    private boolean isSubtypeOf(TypeDeclaration<?> td, String ownerFqn) {
        try {
            ResolvedTypeDeclaration resolved = td.resolve();
            if (resolved instanceof ResolvedReferenceTypeDeclaration rtd) {
                for (ResolvedReferenceType anc : rtd.getAllAncestors()) {
                    if (anc.getQualifiedName().equals(ownerFqn)) {
                        return true;
                    }
                }
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    private boolean isShadowedLocalOrParam(NameExpr ne, String name) {
        Optional<com.github.javaparser.ast.body.CallableDeclaration> opt = ne.findAncestor(com.github.javaparser.ast.body.CallableDeclaration.class);
        if (opt.isEmpty()) {
            return false;
        }
        com.github.javaparser.ast.body.CallableDeclaration<?> c = opt.get();
        return c.getParameters().stream().anyMatch(p -> p.getNameAsString().equals(name)) || c.findAll(VariableDeclarator.class).stream().anyMatch(v -> v.getNameAsString().equals(name));
    }

    private boolean cuDeclaresType(CompilationUnit cu, String ownerFqn) {
        for (TypeDeclaration<?> td : cu.findAll(TypeDeclaration.class)) {
            if (td.getFullyQualifiedName().map(ownerFqn::equals).orElse(false)) {
                return true;
            }
        }
        return false;
    }

    private boolean isFieldOrEnumMatch(ResolvedValueDeclaration rvd, String ownerFqn, String expectedName) {
        if (rvd == null || !rvd.getName().equals(expectedName)) {
            return false;
        }
        if (rvd instanceof ResolvedFieldDeclaration rfd) {
            ResolvedTypeDeclaration decl = rfd.declaringType();
            if (decl.getQualifiedName().equals(ownerFqn)) {
                return true;
            }
            if (decl instanceof ResolvedReferenceTypeDeclaration refDecl) {
                try {
                    return refDecl.getAllAncestors().stream().anyMatch(a -> a.getQualifiedName().equals(ownerFqn));
                } catch (RuntimeException ignored) {
                    return false;
                }
            }
            return false;
        }
        if (rvd instanceof ResolvedEnumConstantDeclaration recd) {
            try {
                ResolvedType rt = recd.getType();
                return rt.isReferenceType() && rt.asReferenceType().getQualifiedName().equals(ownerFqn);
            } catch (RuntimeException ignored) {
                return false;
            }
        }
        return false;
    }

    private boolean isEnumSwitchCaseLabel(NameExpr ne, String ownerFqn, String ownerSimple) {
        Optional<SwitchEntry> entryOpt = ne.findAncestor(SwitchEntry.class);
        if (entryOpt.isEmpty() || !entryOpt.get().getLabels().contains(ne)) {
            return false;
        }
        Expression selector = entryOpt.get().findAncestor(SwitchStmt.class).map(SwitchStmt::getSelector).or(() -> entryOpt.get().findAncestor(SwitchExpr.class).map(SwitchExpr::getSelector)).orElse(null);
        if (selector == null) {
            return false;
        }
        try {
            ResolvedType selType = selector.calculateResolvedType();
            return selType.isReferenceType() && selType.asReferenceType().getQualifiedName().equals(ownerFqn);
        } catch (RuntimeException ignored) {
            return selector.toString().contains(ownerSimple);
        }
    }

    private boolean updateMemberDocComments(CompilationUnit cu, String oldName, String newName) {
        boolean changed = false;
        Pattern refPat = Pattern.compile("(#)" + Pattern.quote(oldName) + "(?![\\w$])");
        List<Comment> comments = new ArrayList<>();
        cu.getComment().ifPresent(comments::add);
        comments.addAll(cu.getAllContainedComments());
        for (Comment c : comments) {
            if (!(c instanceof JavadocComment || c instanceof TraditionalJavadocComment || c instanceof MarkdownComment)) {
                continue;
            }
            String orig = c.getContent();
            String upd = refPat.matcher(orig).replaceAll("$1" + Matcher.quoteReplacement(newName));
            if (!upd.equals(orig)) {
                c.setContent(upd);
                changed = true;
            }
        }
        return changed;
    }

    private boolean matchesPackage(String candidate, String oldPkg, boolean recursive) {
        return candidate.equals(oldPkg) || (recursive && candidate.startsWith(oldPkg + "."));
    }

    private boolean matchesQualifiedInPackage(String fqn, String oldPkg, boolean recursive) {
        if (!fqn.startsWith(oldPkg + ".")) {
            return false;
        }
        if (recursive) {
            return true;
        }
        String rest = fqn.substring(oldPkg.length() + 1);
        return !rest.contains(".") || Character.isUpperCase(rest.charAt(0));
    }

    private String replacePackagePrefix(String value, String oldPkg, String newPkg) {
        if (value.equals(oldPkg)) {
            return newPkg;
        }
        if (value.startsWith(oldPkg + ".")) {
            return newPkg + value.substring(oldPkg.length());
        }
        return value;
    }
}
