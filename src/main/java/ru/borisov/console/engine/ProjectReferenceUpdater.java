package ru.borisov.console.engine;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.PackageDeclaration;
import com.github.javaparser.ast.body.AnnotationMemberDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.comments.Comment;
import com.github.javaparser.ast.comments.JavadocComment;
import com.github.javaparser.ast.comments.MarkdownComment;
import com.github.javaparser.ast.comments.TraditionalJavadocComment;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.Name;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.PatternExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.expr.TypeExpr;
import com.github.javaparser.ast.modules.ModuleDeclaration;
import com.github.javaparser.ast.modules.ModuleDirective;
import com.github.javaparser.ast.modules.ModuleExportsDirective;
import com.github.javaparser.ast.modules.ModuleOpensDirective;
import com.github.javaparser.ast.modules.ModuleProvidesDirective;
import com.github.javaparser.ast.modules.ModuleUsesDirective;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.ReferenceType;
import com.github.javaparser.ast.type.TypeParameter;
import com.github.javaparser.resolution.declarations.ResolvedEnumConstantDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedFieldDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedParameterDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedTypeDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedValueDeclaration;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import ru.borisov.console.engine.JavaFormattingSupport.TransformResult;
import ru.borisov.console.engine.SymbolSolverSupport.SolverSession;
import ru.borisov.console.model.PatchModels.ParameterSpec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class ProjectReferenceUpdater {

    private static final Pattern PKG_PREFIX_PATTERN =
            Pattern.compile("(?<![\\w$])([a-z_][a-zA-Z0-9_]*\\.)+([A-Z][\\w$]*)");

    private static final Pattern PARAM_ANNOTATION_PATTERN =
            Pattern.compile("@[\\w$.]+(?:\\([^)]*\\))?\\s*");

    private record FqnParts(String packageName, String typeChain, String enclosingFqn, String simpleName) {
    }

    private final AstHelper ast;
    private final JavaFormattingSupport formattingSupport;

    public ProjectReferenceUpdater(AstHelper ast) {
        this(ast, new JavaFormattingSupport(ast));
    }

    public ProjectReferenceUpdater(AstHelper ast, JavaFormattingSupport formattingSupport) {
        this.ast = ast;
        this.formattingSupport = formattingSupport;
    }

    public List<Path> updateReferences(
            Path projectRoot, ProjectWorkspace workspace, String oldFqn, String newFqn) throws IOException {
        return updateReferences(projectRoot, workspace, oldFqn, newFqn, true, true, List.of());
    }

    public List<Path> updateReferences(
            Path projectRoot, ProjectWorkspace workspace, String oldFqn, String newFqn, boolean updateConfigs)
            throws IOException {
        return updateReferences(projectRoot, workspace, oldFqn, newFqn, updateConfigs, true, List.of());
    }

    public List<Path> updateReferences(
            Path projectRoot,
            ProjectWorkspace workspace,
            String oldFqn,
            String newFqn,
            boolean updateConfigs,
            boolean preserveFormatting,
            List<Path> classpathEntries) throws IOException {
        Objects.requireNonNull(oldFqn, "oldFqn must not be null");
        Objects.requireNonNull(newFqn, "newFqn must not be null");
        if (oldFqn.equals(newFqn)) {
            return List.of();
        }
        FqnParts oldParts = splitFqn(oldFqn);
        FqnParts newParts = splitFqn(newFqn);

        Set<Path> javaFiles = collectJavaFiles(projectRoot, workspace);
        List<Path> updatedFiles = new ArrayList<>();

        try (SolverSession session = openSolverSessionSafe(projectRoot, workspace, classpathEntries)) {
            JavaParser solverParser = session != null ? session.parser() : null;
            for (Path file : javaFiles) {
                if (!workspace.exists(file)) {
                    continue;
                }
                String src = workspace.readString(file);
                boolean modified = applyCuTransform(
                        file,
                        src,
                        workspace,
                        solverParser,
                        preserveFormatting,
                        cu -> updateCompilationUnit(cu, oldFqn, newFqn, oldParts, newParts));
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

    public List<Path> updateMethodReferences(
            Path projectRoot,
            ProjectWorkspace workspace,
            String ownerFqn,
            String oldMethodName,
            String newMethodName,
            String oldSignature,
            List<ParameterSpec> newParameters,
            List<String> defaultArgs) throws IOException {
        return updateMethodReferences(
                projectRoot, workspace, ownerFqn, oldMethodName, newMethodName,
                oldSignature, newParameters, defaultArgs, true, List.of());
    }

    public List<Path> updateMethodReferences(
            Path projectRoot,
            ProjectWorkspace workspace,
            String ownerFqn,
            String oldMethodName,
            String newMethodName,
            String oldSignature,
            List<ParameterSpec> newParameters,
            List<String> defaultArgs,
            boolean preserveFormatting,
            List<Path> classpathEntries) throws IOException {
        if (ownerFqn == null || ownerFqn.isBlank() || oldMethodName == null || oldMethodName.isBlank()) {
            return List.of();
        }
        String effectiveNewName = (newMethodName != null && !newMethodName.isBlank()) ? newMethodName : oldMethodName;
        boolean rename = !effectiveNewName.equals(oldMethodName);
        boolean addDefaultArgs = defaultArgs != null && !defaultArgs.isEmpty();
        if (!rename && !addDefaultArgs && newParameters == null) {
            return List.of();
        }

        List<String> expectedParamTypes = parseSignatureParamTypes(oldSignature);
        Integer expectedOldArgCount = expectedParamTypes != null ? expectedParamTypes.size() : null;
        String ownerSimple = simpleNameOf(ownerFqn);
        Set<Path> javaFiles = collectJavaFiles(projectRoot, workspace);
        List<Path> updated = new ArrayList<>();

        try (SolverSession session = openSolverSessionSafe(projectRoot, workspace, classpathEntries)) {
            JavaParser solverParser = session != null ? session.parser() : null;
            for (Path file : javaFiles) {
                if (!workspace.exists(file)) {
                    continue;
                }
                String src = workspace.readString(file);
                boolean changed = applyCuTransform(file, src, workspace, solverParser, preserveFormatting, cu -> {
                    boolean mod = false;
                    boolean insideOwnerCu = cuDeclaresType(cu, ownerFqn);
                    boolean hasStaticImport = cu.getImports().stream().anyMatch(i -> i.isStatic()
                            && (i.getNameAsString().equals(ownerFqn + "." + oldMethodName)
                            || i.getNameAsString().equals(ownerFqn)));
                    if (rename) {
                        for (ImportDeclaration imp : cu.getImports()) {
                            if (imp.isStatic()
                                    && !imp.isAsterisk()
                                    && imp.getNameAsString().equals(ownerFqn + "." + oldMethodName)) {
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
                            matched = isMethodMatch(rmd, ownerFqn, oldMethodName, expectedParamTypes);
                        } catch (RuntimeException ignored) {
                            boolean argOk = expectedOldArgCount == null
                                    || mce.getArguments().size() == expectedOldArgCount;
                            if (argOk) {
                                if (mce.getScope().isPresent()) {
                                    matched = scopeMatchesOwner(
                                            mce.getScope().get(), cu, ownerFqn, ownerSimple, insideOwnerCu);
                                } else {
                                    matched = hasStaticImport || isInsideTypeOrSubtype(mce, ownerFqn);
                                }
                            }
                        }
                        if (!matched) {
                            continue;
                        }
                        if (rename) {
                            mce.setName(effectiveNewName);
                            mod = true;
                        }
                        if (addDefaultArgs) {
                            int targetArgCount = newParameters != null
                                    ? newParameters.size()
                                    : mce.getArguments().size() + defaultArgs.size();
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
                                matched = isMethodMatch(rmd, ownerFqn, oldMethodName, expectedParamTypes);
                            } catch (RuntimeException ignored) {
                                matched = scopeMatchesOwner(mre.getScope(), cu, ownerFqn, ownerSimple, insideOwnerCu);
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
                            if (oldSignature != null && !oldSignature.isBlank()
                                    && !ast.matchesSignature(md, oldMethodName, oldSignature)) {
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

    public List<Path> updateFieldOrEnumConstantReferences(
            Path projectRoot,
            ProjectWorkspace workspace,
            String ownerFqn,
            String oldName,
            String newName,
            boolean isEnumConstant) throws IOException {
        return updateFieldOrEnumConstantReferences(
                projectRoot, workspace, ownerFqn, oldName, newName, isEnumConstant, true, List.of());
    }

    public List<Path> updateFieldOrEnumConstantReferences(
            Path projectRoot,
            ProjectWorkspace workspace,
            String ownerFqn,
            String oldName,
            String newName,
            boolean isEnumConstant,
            boolean preserveFormatting,
            List<Path> classpathEntries) throws IOException {
        if (ownerFqn == null || ownerFqn.isBlank() || oldName == null || newName == null || oldName.equals(newName)) {
            return List.of();
        }
        String ownerSimple = simpleNameOf(ownerFqn);
        Set<Path> javaFiles = collectJavaFiles(projectRoot, workspace);
        List<Path> updated = new ArrayList<>();

        try (SolverSession session = openSolverSessionSafe(projectRoot, workspace, classpathEntries)) {
            JavaParser solverParser = session != null ? session.parser() : null;
            for (Path file : javaFiles) {
                if (!workspace.exists(file)) {
                    continue;
                }
                String src = workspace.readString(file);
                boolean changed = applyCuTransform(file, src, workspace, solverParser, preserveFormatting, cu -> {
                    boolean mod = false;
                    boolean insideOwnerCu = cuDeclaresType(cu, ownerFqn);
                    boolean hasStaticImport = cu.getImports().stream().anyMatch(i -> i.isStatic()
                            && (i.getNameAsString().equals(ownerFqn + "." + oldName)
                            || i.getNameAsString().equals(ownerFqn)));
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
                            matched = scopeMatchesOwner(fae.getScope(), cu, ownerFqn, ownerSimple, insideOwnerCu);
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
                                matched = !isShadowedLocalOrParam(ne, oldName)
                                        && (hasStaticImport || isInsideTypeOrSubtype(ne, ownerFqn));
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

    public List<Path> updatePackageReferences(
            Path projectRoot,
            ProjectWorkspace workspace,
            String oldPkg,
            String newPkg,
            boolean recursive,
            boolean updateConfigs) throws IOException {
        return updatePackageReferences(
                projectRoot, workspace, oldPkg, newPkg, recursive, updateConfigs, true, List.of());
    }

    public List<Path> updatePackageReferences(
            Path projectRoot,
            ProjectWorkspace workspace,
            String oldPkg,
            String newPkg,
            boolean recursive,
            boolean updateConfigs,
            boolean preserveFormatting,
            List<Path> classpathEntries) throws IOException {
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
            boolean changed = applyCuTransform(file, src, workspace, null, preserveFormatting, cu -> {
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

                mod |= rewriteClassOrInterfaceTypes(cu, (orig, target) -> {
                    if (orig.getScope().isPresent()) {
                        String qName = qualifiedTypeNameWithoutArgs(orig);
                        boolean scopeAlsoMatches = orig.getScope()
                                .map(s -> s.getScope().isPresent()
                                        && matchesQualifiedInPackage(qualifiedTypeNameWithoutArgs(s), oldPkg, recursive))
                                .orElse(false);
                        if (!scopeAlsoMatches && matchesQualifiedInPackage(qName, oldPkg, recursive)) {
                            applyQualifiedTypeReplacement(target, replacePackagePrefix(qName, oldPkg, newPkg));
                            return true;
                        }
                    }
                    return false;
                });

                for (AnnotationExpr a : cu.findAll(AnnotationExpr.class)) {
                    String an = a.getNameAsString();
                    if (matchesQualifiedInPackage(an, oldPkg, recursive)) {
                        a.setName(replacePackagePrefix(an, oldPkg, newPkg));
                        mod = true;
                    }
                }
                for (FieldAccessExpr fa : cu.findAll(FieldAccessExpr.class).stream()
                        .filter(f -> matchesPackage(f.toString(), oldPkg, recursive))
                        .toList()) {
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

    public List<Path> updateNonJavaReferences(
            Path projectRoot, ProjectWorkspace workspace, String oldRef, String newRef, boolean isPackageRename)
            throws IOException {
        if (projectRoot == null || oldRef == null || oldRef.isBlank() || newRef == null || oldRef.equals(newRef)) {
            return List.of();
        }
        Set<Path> candidates = new TreeSet<>();
        if (Files.isDirectory(projectRoot)) {
            try (Stream<Path> walk = Files.walk(projectRoot)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> !isIgnoredBuildOrVcsPath(p))
                        .filter(this::isSupportedConfigOrSpiFile)
                        .map(p -> p.toAbsolutePath().normalize())
                        .forEach(candidates::add);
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
            boolean isBuildScript = fileName.equals("pom.xml")
                    || fileName.endsWith(".gradle")
                    || fileName.endsWith(".gradle.kts");
            Pattern activePattern = !isPackageRename
                    ? fqnPattern
                    : (isBuildScript ? pkgDotPattern : pkgConfigPattern);
            String updatedContent = activePattern.matcher(content).replaceAll(Matcher.quoteReplacement(newRef));

            boolean renamedSpi = norm.contains("/META-INF/services/")
                    && ((!isPackageRename && fileName.equals(oldRef))
                    || (isPackageRename && (fileName.equals(oldRef) || fileName.startsWith(oldRef + "."))));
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

    private boolean updateCompilationUnit(
            CompilationUnit cu, String oldFqn, String newFqn, FqnParts oldParts, FqnParts newParts) {
        String oldPkg = oldParts.packageName();
        String oldSimple = oldParts.simpleName();
        String oldEnclosing = oldParts.enclosingFqn();
        String oldTypeChain = oldParts.typeChain();

        String newPkg = newParts.packageName();
        String newSimple = newParts.simpleName();
        String newTypeChain = newParts.typeChain();

        boolean isNestedTarget = !oldEnclosing.isEmpty();
        boolean changed = false;
        boolean importedOldType = false;
        boolean importedEnclosingType = false;
        String currentPkg = cu.getPackageDeclaration().map(PackageDeclaration::getNameAsString).orElse("");
        boolean sameOldPackage = currentPkg.equals(oldPkg);

        for (ImportDeclaration imp : cu.getImports()) {
            if (imp.isModule()) {
                continue;
            }
            String impName = imp.getNameAsString();
            if (!imp.isAsterisk() && !imp.isStatic()) {
                if (impName.equals(oldFqn)) {
                    imp.setName(newFqn);
                    importedOldType = true;
                    changed = true;
                } else if (impName.startsWith(oldFqn + ".")) {
                    imp.setName(newFqn + impName.substring(oldFqn.length()));
                    changed = true;
                } else if (isNestedTarget && impName.equals(oldEnclosing)) {
                    importedEnclosingType = true;
                }
            } else if (imp.isAsterisk() && !imp.isStatic()) {
                if (impName.equals(oldFqn) || impName.startsWith(oldFqn + ".")) {
                    imp.setName(newFqn + impName.substring(oldFqn.length()));
                    changed = true;
                }
            } else if (imp.isStatic() && (impName.equals(oldFqn) || impName.startsWith(oldFqn + "."))) {
                imp.setName(newFqn + impName.substring(oldFqn.length()));
                changed = true;
            }
        }

        boolean wildcardImportedOldPkg = !oldPkg.isBlank() && cu.getImports().stream()
                .anyMatch(i -> !i.isStatic() && !i.isModule() && i.isAsterisk() && i.getNameAsString().equals(oldPkg));
        boolean wildcardImportedEnclosing = isNestedTarget && cu.getImports().stream()
                .anyMatch(i -> !i.isModule() && i.isAsterisk() && i.getNameAsString().equals(oldEnclosing));
        boolean explicitOtherSameSimple = cu.getImports().stream()
                .anyMatch(i -> !i.isStatic() && !i.isAsterisk() && !i.isModule()
                        && !i.getNameAsString().equals(oldFqn)
                        && !i.getNameAsString().equals(newFqn)
                        && simpleNameOf(i.getNameAsString()).equals(oldSimple));

        boolean insideEnclosingCu = isNestedTarget && cuDeclaresType(cu, oldEnclosing);
        boolean implicitOldTypeScope = sameOldPackage || (wildcardImportedOldPkg && !explicitOtherSameSimple);

        if (cu.getModule().isPresent()) {
            changed |= updateModuleDirectives(cu.getModule().get(), oldFqn, newFqn);
        }

        boolean declaresSameSimpleName = cu.findAll(TypeDeclaration.class).stream()
                .map(t -> (TypeDeclaration<?>) t)
                .anyMatch(t -> t.getNameAsString().equals(oldSimple)
                        && !t.getFullyQualifiedName().map(oldFqn::equals).orElse(false));

        boolean canMatchSimple = isNestedTarget
                ? (importedOldType
                || ((wildcardImportedEnclosing || insideEnclosingCu)
                && !explicitOtherSameSimple && !declaresSameSimpleName))
                : (importedOldType || (implicitOldTypeScope && !declaresSameSimpleName));

        if (canMatchSimple && !oldSimple.equals(newSimple)) {
            changed |= rewriteClassOrInterfaceTypes(cu, (orig, target) -> {
                if (orig.getScope().isEmpty()
                        && orig.getNameAsString().equals(oldSimple)
                        && !resolvesToDifferentType(orig, oldFqn)) {
                    target.setName(newSimple);
                    return true;
                }
                return false;
            });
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

        // Ссылки вида Outer.Inner (без пакета), когда импортирован Outer или файл в том же пакете
        boolean canMatchTypeChain = isNestedTarget
                && !oldTypeChain.equals(newTypeChain)
                && (importedEnclosingType || sameOldPackage || wildcardImportedOldPkg || insideEnclosingCu);
        if (canMatchTypeChain) {
            changed |= rewriteClassOrInterfaceTypes(cu, (orig, target) -> {
                if (orig.getScope().isPresent()
                        && qualifiedTypeNameWithoutArgs(orig).equals(oldTypeChain)
                        && !resolvesToDifferentType(orig, oldFqn)) {
                    applyQualifiedTypeReplacement(target, newTypeChain);
                    return true;
                }
                return false;
            });
            for (AnnotationExpr a : cu.findAll(AnnotationExpr.class)) {
                String an = a.getNameAsString();
                if (an.equals(oldTypeChain)) {
                    a.setName(newTypeChain);
                    changed = true;
                } else if (an.startsWith(oldTypeChain + ".")) {
                    a.setName(newTypeChain + an.substring(oldTypeChain.length()));
                    changed = true;
                }
            }
            List<FieldAccessExpr> chainFieldAccesses = cu.findAll(FieldAccessExpr.class).stream()
                    .filter(fa -> fa.toString().equals(oldTypeChain))
                    .toList();
            for (FieldAccessExpr fa : chainFieldAccesses) {
                if (fa.getParentNode().isPresent()) {
                    fa.replace(ast.parseExpression(newTypeChain));
                    changed = true;
                }
            }
        }

        if (!oldPkg.isBlank()) {
            changed |= rewriteClassOrInterfaceTypes(cu, (orig, target) -> {
                if (orig.getScope().isPresent() && qualifiedTypeNameWithoutArgs(orig).equals(oldFqn)) {
                    applyQualifiedTypeReplacement(target, newFqn);
                    return true;
                }
                return false;
            });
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

        changed |= updateDocComments(
                cu, oldFqn, newFqn, oldSimple, newSimple,
                isNestedTarget ? oldTypeChain : null,
                isNestedTarget ? newTypeChain : null,
                canMatchSimple, canMatchTypeChain);

        if (!isNestedTarget && implicitOldTypeScope && !declaresSameSimpleName
                && !oldPkg.equals(newPkg) && !newPkg.isBlank()) {
            String targetSimple = oldSimple.equals(newSimple) ? oldSimple : newSimple;
            boolean usesSimple = cu.findAll(ClassOrInterfaceType.class).stream()
                    .anyMatch(t -> t.getScope().isEmpty() && t.getNameAsString().equals(targetSimple))
                    || cu.findAll(NameExpr.class).stream()
                    .anyMatch(n -> n.getNameAsString().equals(targetSimple))
                    || cu.findAll(AnnotationExpr.class).stream()
                    .anyMatch(a -> a.getNameAsString().equals(targetSimple)
                            || a.getNameAsString().startsWith(targetSimple + "."));
            if (usesSimple) {
                boolean alreadyImported = cu.getImports().stream()
                        .anyMatch(i -> !i.isStatic() && !i.isAsterisk() && !i.isModule()
                                && i.getNameAsString().equals(newFqn));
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
            String oldTypeChain,
            String newTypeChain,
            boolean canMatchSimpleName,
            boolean canMatchTypeChain) {
        boolean changed = false;
        Set<Comment> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Comment> comments = new ArrayList<>();
        cu.getComment().ifPresent(comments::add);
        comments.addAll(cu.getAllContainedComments());

        Pattern fqnPattern = oldFqn.contains(".")
                ? Pattern.compile("(?<![\\w$.])" + Pattern.quote(oldFqn) + "(?![\\w$])")
                : null;
        Pattern chainPattern = (canMatchTypeChain && oldTypeChain != null && !oldTypeChain.equals(newTypeChain))
                ? Pattern.compile("(?<![\\w$.])" + Pattern.quote(oldTypeChain) + "(?![\\w$])")
                : null;
        Pattern tagSimplePattern = (canMatchSimpleName && !oldSimple.equals(newSimple))
                ? Pattern.compile("((?:@throws|@exception|@see)\\s+|\\{@(?:link|linkplain|value)\\s+#?)"
                + Pattern.quote(oldSimple) + "(?![\\w$])")
                : null;
        Pattern mdSimplePattern = (canMatchSimpleName && !oldSimple.equals(newSimple))
                ? Pattern.compile("(\\[(?:[^\\]]*\\]\\[)?\\s*)"
                + Pattern.quote(oldSimple)
                + "(?=(?:\\.[A-Z][\\w$]*)*(?:#[^\\]\\s]*)?\\s*])")
                : null;

        for (Comment comment : comments) {
            if (!visited.add(comment)) {
                continue;
            }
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
            if (chainPattern != null) {
                updated = chainPattern.matcher(updated).replaceAll(Matcher.quoteReplacement(newTypeChain));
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
                replaceCommentContent(comment, updated);
                changed = true;
            }
        }
        return changed;
    }

    private FqnParts splitFqn(String fqn) {
        String[] segments = fqn.split("\\.");
        int typeStartIdx = -1;
        for (int i = 0; i < segments.length; i++) {
            String seg = segments[i];
            if (!seg.isEmpty() && Character.isUpperCase(seg.charAt(0))) {
                typeStartIdx = i;
                break;
            }
        }
        if (typeStartIdx < 0) {
            typeStartIdx = Math.max(0, segments.length - 1);
        }
        String pkg = typeStartIdx == 0 ? "" : String.join(".", Arrays.copyOfRange(segments, 0, typeStartIdx));
        String typeChain = String.join(".", Arrays.copyOfRange(segments, typeStartIdx, segments.length));
        int lastDot = fqn.lastIndexOf('.');
        String simple = lastDot < 0 ? fqn : fqn.substring(lastDot + 1);
        String enclosingFqn = typeStartIdx < segments.length - 1 ? fqn.substring(0, lastDot) : "";
        return new FqnParts(pkg, typeChain, enclosingFqn, simple);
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
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".java"))
                        .filter(p -> !isIgnoredBuildOrVcsPath(p))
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
        return javaFiles;
    }

    private SolverSession openSolverSessionSafe(
            Path projectRoot, ProjectWorkspace workspace, List<Path> classpathEntries) {
        try {
            return SymbolSolverSupport.createSolverSession(
                    projectRoot, ast.getLanguageLevel(), workspace, classpathEntries);
        } catch (Exception ignored) {
            return null;
        }
    }

    private CompilationUnit parseForTransform(Path file, String src, JavaParser solverParser) {
        return (solverParser != null
                ? SymbolSolverSupport.parseQuietly(solverParser, src)
                : Optional.<CompilationUnit>empty())
                .orElseGet(() -> ast.parseCompilationUnit(src, file.toString()));
    }

    private boolean applyCuTransform(
            Path file,
            String src,
            ProjectWorkspace workspace,
            JavaParser solverParser,
            boolean preserveFormatting,
            Function<CompilationUnit, Boolean> mutator) {
        try {
            TransformResult<Boolean> res = formattingSupport.transform(
                    file.toString(),
                    () -> parseForTransform(file, src, solverParser),
                    preserveFormatting,
                    mutator,
                    Boolean.TRUE::equals
            );
            if (!res.applied()) {
                return false;
            }
            workspace.writeString(file, res.rendered());
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean isSupportedConfigOrSpiFile(Path path) {
        String norm = path.toString().replace('\\', '/');
        if (norm.contains("/META-INF/services/")) {
            return true;
        }
        String lower = norm.toLowerCase(Locale.ROOT);
        return lower.endsWith(".yaml")
                || lower.endsWith(".yml")
                || lower.endsWith(".properties")
                || lower.endsWith(".xml")
                || lower.endsWith(".toml")
                || lower.endsWith(".gradle")
                || lower.endsWith(".gradle.kts");
    }

    private boolean isIgnoredBuildOrVcsPath(Path path) {
        String norm = path.toString().replace('\\', '/');
        return norm.contains("/.git/")
                || norm.contains("/target/")
                || norm.contains("/build/")
                || norm.contains("/.idea/")
                || norm.contains("/node_modules/")
                || norm.endsWith(".bak")
                || norm.endsWith(".class")
                || norm.endsWith(".jar");
    }

    private List<String> parseSignatureParamTypes(String signature) {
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
            return List.of();
        }
        List<String> result = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < inside.length(); i++) {
            char c = inside.charAt(i);
            if (c == '<' || c == '(') {
                depth++;
            } else if (c == '>' || c == ')') {
                depth--;
            } else if (c == ',' && depth == 0) {
                result.add(inside.substring(start, i).trim());
                start = i + 1;
            }
        }
        result.add(inside.substring(start).trim());
        return result;
    }

    private String normalizeParamType(String rawType, boolean simplifyFqn) {
        String cleaned = PARAM_ANNOTATION_PATTERN.matcher(rawType).replaceAll("")
                .replaceAll("\\bfinal\\s+", "")
                .replaceAll("\\s+", "")
                .replace("...", "[]");
        return simplifyFqn ? PKG_PREFIX_PATTERN.matcher(cleaned).replaceAll("$2") : cleaned;
    }

    private String stripGenerics(String typeStr) {
        StringBuilder sb = new StringBuilder(typeStr.length());
        int depth = 0;
        for (int i = 0; i < typeStr.length(); i++) {
            char c = typeStr.charAt(i);
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private boolean isMethodMatch(
            ResolvedMethodDeclaration rmd,
            String ownerFqn,
            String methodName,
            List<String> expectedParamTypes) {
        if (!rmd.getName().equals(methodName)) {
            return false;
        }
        if (expectedParamTypes != null) {
            if (rmd.getNumberOfParams() != expectedParamTypes.size()) {
                return false;
            }
            for (int i = 0; i < expectedParamTypes.size(); i++) {
                String expectedFull = normalizeParamType(expectedParamTypes.get(i), false);
                String expectedSimple = normalizeParamType(expectedParamTypes.get(i), true);
                String actualDesc;
                try {
                    ResolvedParameterDeclaration param = rmd.getParam(i);
                    actualDesc = param.getType().describe();
                } catch (RuntimeException ignored) {
                    continue;
                }
                String actualFull = normalizeParamType(actualDesc, false);
                String actualSimple = normalizeParamType(actualDesc, true);
                boolean paramMatches = actualFull.equals(expectedFull)
                        || actualSimple.equals(expectedSimple)
                        || stripGenerics(actualSimple).equals(stripGenerics(expectedSimple));
                if (!paramMatches) {
                    return false;
                }
            }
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
        Optional<CallableDeclaration> opt = ne.findAncestor(CallableDeclaration.class);
        if (opt.isEmpty()) {
            return false;
        }
        CallableDeclaration<?> c = opt.get();
        return c.getParameters().stream().anyMatch(p -> p.getNameAsString().equals(name))
                || c.findAll(VariableDeclarator.class).stream().anyMatch(v -> v.getNameAsString().equals(name));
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
        Expression selector = entryOpt.get().findAncestor(SwitchStmt.class).map(SwitchStmt::getSelector)
                .or(() -> entryOpt.get().findAncestor(SwitchExpr.class).map(SwitchExpr::getSelector))
                .orElse(null);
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
            if (!(c instanceof JavadocComment
                    || c instanceof TraditionalJavadocComment
                    || c instanceof MarkdownComment)) {
                continue;
            }
            String orig = c.getContent();
            String upd = refPat.matcher(orig).replaceAll("$1" + Matcher.quoteReplacement(newName));
            if (!upd.equals(orig)) {
                replaceCommentContent(c, upd);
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

    private void replaceCommentContent(Comment comment, String updatedContent) {
        Optional<Node> owner = comment.getCommentedNode();
        if (owner.isPresent()) {
            Comment updated = comment.clone();
            updated.setContent(updatedContent);
            owner.get().setComment(updated);
        } else {
            comment.setContent(updatedContent);
        }
    }

    private void applyQualifiedTypeReplacement(ClassOrInterfaceType target, String replaceFqn) {
        ClassOrInterfaceType replacement = ast.parseClassOrInterfaceType(replaceFqn);
        target.setName(replacement.getName().clone());
        target.setScope(replacement.getScope().map(ClassOrInterfaceType::clone).orElse(null));
    }

    private boolean rewriteSubtreeTypes(
            Node origRoot, Node clonedRoot, BiPredicate<ClassOrInterfaceType, ClassOrInterfaceType> mutator) {
        List<ClassOrInterfaceType> origCits = origRoot.findAll(ClassOrInterfaceType.class);
        List<ClassOrInterfaceType> clonedCits = clonedRoot.findAll(ClassOrInterfaceType.class);
        if (origCits.isEmpty() || clonedCits.isEmpty()) {
            return false;
        }
        boolean changed = false;
        if (origCits.size() == clonedCits.size()) {
            for (int i = 0; i < origCits.size(); i++) {
                if (mutator.test(origCits.get(i), clonedCits.get(i))) {
                    changed = true;
                }
            }
            return changed;
        }
        for (int i = 0; i < clonedCits.size(); i++) {
            ClassOrInterfaceType target = clonedCits.get(i);
            String targetQName = qualifiedTypeNameWithoutArgs(target);
            ClassOrInterfaceType origMatch = origCits.stream()
                    .filter(o -> qualifiedTypeNameWithoutArgs(o).equals(targetQName))
                    .findFirst()
                    .orElse(origCits.get(Math.min(i, origCits.size() - 1)));
            if (mutator.test(origMatch, target)) {
                changed = true;
            }
        }
        return changed;
    }

    private boolean rewriteClassTypeList(
            NodeList<ClassOrInterfaceType> list,
            BiPredicate<ClassOrInterfaceType, ClassOrInterfaceType> mutator,
            Set<Node> updatedSubtrees) {
        boolean changed = false;
        for (int i = 0; i < list.size(); i++) {
            ClassOrInterfaceType orig = list.get(i);
            ClassOrInterfaceType clone = orig.clone();
            if (rewriteSubtreeTypes(orig, clone, mutator)) {
                ClassOrInterfaceType parsed = ast.parseClassOrInterfaceType(clone.toString());
                list.set(i, parsed);
                updatedSubtrees.add(parsed);
                changed = true;
            }
        }
        return changed;
    }

    private boolean rewriteReferenceTypeList(
            NodeList<ReferenceType> list,
            BiPredicate<ClassOrInterfaceType, ClassOrInterfaceType> mutator,
            Set<Node> updatedSubtrees) {
        boolean changed = false;
        for (int i = 0; i < list.size(); i++) {
            ReferenceType orig = list.get(i);
            ReferenceType clone = orig.clone();
            if (rewriteSubtreeTypes(orig, clone, mutator)) {
                ReferenceType parsed = (ReferenceType) ast.parseType(clone.toString());
                list.set(i, parsed);
                updatedSubtrees.add(parsed);
                changed = true;
            }
        }
        return changed;
    }

    private Optional<NodeList<com.github.javaparser.ast.type.Type>> rewriteTypeArgumentList(
            NodeList<com.github.javaparser.ast.type.Type> origArgs,
            BiPredicate<ClassOrInterfaceType, ClassOrInterfaceType> mutator,
            Set<Node> updatedSubtrees) {
        NodeList<com.github.javaparser.ast.type.Type> newArgs = new NodeList<>();
        boolean argsChanged = false;
        for (com.github.javaparser.ast.type.Type origArg : origArgs) {
            com.github.javaparser.ast.type.Type clone = origArg.clone();
            if (rewriteSubtreeTypes(origArg, clone, mutator)) {
                com.github.javaparser.ast.type.Type parsed = ast.parseType(clone.toString());
                newArgs.add(parsed);
                updatedSubtrees.add(parsed);
                argsChanged = true;
            } else {
                newArgs.add(ast.parseType(origArg.toString()));
            }
        }
        return argsChanged ? Optional.of(newArgs) : Optional.empty();
    }

    private boolean isInsideAnySubtree(Node node, Set<Node> roots) {
        Node cur = node;
        while (cur != null) {
            if (roots.contains(cur)) {
                return true;
            }
            cur = cur.getParentNode().orElse(null);
        }
        return false;
    }

    private boolean rewriteClassOrInterfaceTypes(
            CompilationUnit cu, BiPredicate<ClassOrInterfaceType, ClassOrInterfaceType> mutator) {
        boolean changed = false;
        Set<Node> updatedSubtrees = Collections.newSetFromMap(new IdentityHashMap<>());

        for (VariableDeclarator vd : cu.findAll(VariableDeclarator.class)) {
            com.github.javaparser.ast.type.Type orig = vd.getType();
            com.github.javaparser.ast.type.Type clone = orig.clone();
            if (rewriteSubtreeTypes(orig, clone, mutator)) {
                com.github.javaparser.ast.type.Type parsed = ast.parseType(clone.toString());
                vd.setType(parsed);
                updatedSubtrees.add(parsed);
                changed = true;
            }
        }

        for (Parameter p : cu.findAll(Parameter.class)) {
            if (p.getParentNode().orElse(null) instanceof CatchClause) {
                continue;
            }
            com.github.javaparser.ast.type.Type orig = p.getType();
            com.github.javaparser.ast.type.Type clone = orig.clone();
            if (rewriteSubtreeTypes(orig, clone, mutator)) {
                com.github.javaparser.ast.type.Type parsed = ast.parseType(clone.toString());
                p.setType(parsed);
                updatedSubtrees.add(parsed);
                changed = true;
            }
        }

        for (CatchClause cc : cu.findAll(CatchClause.class)) {
            Parameter p = cc.getParameter();
            com.github.javaparser.ast.type.Type orig = p.getType();
            com.github.javaparser.ast.type.Type clone = orig.clone();
            if (rewriteSubtreeTypes(orig, clone, mutator)) {
                Statement parsedTry = ast.parseStatement("try {} catch (" + clone + " __e) {}");
                if (parsedTry instanceof TryStmt ts && !ts.getCatchClauses().isEmpty()) {
                    com.github.javaparser.ast.type.Type parsedType =
                            ts.getCatchClauses().get(0).getParameter().getType().clone();
                    p.setType(parsedType);
                    updatedSubtrees.add(parsedType);
                    changed = true;
                }
            }
        }

        for (MethodDeclaration md : cu.findAll(MethodDeclaration.class)) {
            com.github.javaparser.ast.type.Type orig = md.getType();
            com.github.javaparser.ast.type.Type clone = orig.clone();
            if (rewriteSubtreeTypes(orig, clone, mutator)) {
                com.github.javaparser.ast.type.Type parsed = ast.parseType(clone.toString());
                md.setType(parsed);
                updatedSubtrees.add(parsed);
                changed = true;
            }
            changed |= rewriteReferenceTypeList(md.getThrownExceptions(), mutator, updatedSubtrees);
        }

        for (ConstructorDeclaration cd : cu.findAll(ConstructorDeclaration.class)) {
            changed |= rewriteReferenceTypeList(cd.getThrownExceptions(), mutator, updatedSubtrees);
        }

        for (AnnotationMemberDeclaration amd : cu.findAll(AnnotationMemberDeclaration.class)) {
            com.github.javaparser.ast.type.Type orig = amd.getType();
            com.github.javaparser.ast.type.Type clone = orig.clone();
            if (rewriteSubtreeTypes(orig, clone, mutator)) {
                com.github.javaparser.ast.type.Type parsed = ast.parseType(clone.toString());
                amd.setType(parsed);
                updatedSubtrees.add(parsed);
                changed = true;
            }
        }

        for (ClassOrInterfaceDeclaration cid : cu.findAll(ClassOrInterfaceDeclaration.class)) {
            changed |= rewriteClassTypeList(cid.getExtendedTypes(), mutator, updatedSubtrees);
            changed |= rewriteClassTypeList(cid.getImplementedTypes(), mutator, updatedSubtrees);
            changed |= rewriteClassTypeList(cid.getPermittedTypes(), mutator, updatedSubtrees);
        }

        for (RecordDeclaration rd : cu.findAll(RecordDeclaration.class)) {
            changed |= rewriteClassTypeList(rd.getImplementedTypes(), mutator, updatedSubtrees);
        }

        for (EnumDeclaration ed : cu.findAll(EnumDeclaration.class)) {
            changed |= rewriteClassTypeList(ed.getImplementedTypes(), mutator, updatedSubtrees);
        }

        for (TypeParameter tp : cu.findAll(TypeParameter.class)) {
            changed |= rewriteClassTypeList(tp.getTypeBound(), mutator, updatedSubtrees);
        }

        for (CastExpr cast : cu.findAll(CastExpr.class)) {
            com.github.javaparser.ast.type.Type orig = cast.getType();
            com.github.javaparser.ast.type.Type clone = orig.clone();
            if (rewriteSubtreeTypes(orig, clone, mutator)) {
                com.github.javaparser.ast.type.Type parsed = ast.parseType(clone.toString());
                cast.setType(parsed);
                updatedSubtrees.add(parsed);
                changed = true;
            }
        }

        for (MethodCallExpr mce : cu.findAll(MethodCallExpr.class)) {
            if (mce.getTypeArguments().isPresent()) {
                Optional<NodeList<com.github.javaparser.ast.type.Type>> updated =
                        rewriteTypeArgumentList(mce.getTypeArguments().get(), mutator, updatedSubtrees);
                if (updated.isPresent()) {
                    mce.setTypeArguments(updated.get());
                    changed = true;
                }
            }
        }

        for (ExplicitConstructorInvocationStmt ecis : cu.findAll(ExplicitConstructorInvocationStmt.class)) {
            if (ecis.getTypeArguments().isPresent()) {
                Optional<NodeList<com.github.javaparser.ast.type.Type>> updated =
                        rewriteTypeArgumentList(ecis.getTypeArguments().get(), mutator, updatedSubtrees);
                if (updated.isPresent()) {
                    ecis.setTypeArguments(updated.get());
                    changed = true;
                }
            }
        }

        for (Expression expr : new ArrayList<>(cu.findAll(Expression.class))) {
            if (!(expr instanceof ObjectCreationExpr
                    || expr instanceof ArrayCreationExpr
                    || expr instanceof ClassExpr
                    || expr instanceof MethodReferenceExpr)) {
                continue;
            }
            if (expr.findAncestor(CompilationUnit.class).isEmpty() || isInsideAnySubtree(expr, updatedSubtrees)) {
                continue;
            }
            Expression clone = expr.clone();
            if (rewriteSubtreeTypes(expr, clone, mutator)) {
                Expression parsed = ast.parseExpression(clone.toString());
                expr.replace(parsed);
                updatedSubtrees.add(parsed);
                changed = true;
            }
        }

        for (SwitchEntry entry : cu.findAll(SwitchEntry.class)) {
            NodeList<Expression> labels = entry.getLabels();
            for (int i = 0; i < labels.size(); i++) {
                Expression origLabel = labels.get(i);
                if (!(origLabel instanceof PatternExpr)) {
                    continue;
                }
                Expression cloneLabel = origLabel.clone();
                if (rewriteSubtreeTypes(origLabel, cloneLabel, mutator)) {
                    String guardClause = entry.getGuard().map(g -> " when " + g).orElse("");
                    Statement parsedSwitch = ast.parseStatement(
                            "switch (__x) { case " + cloneLabel + guardClause + " -> {} }");
                    if (parsedSwitch instanceof SwitchStmt ss
                            && !ss.getEntries().isEmpty()
                            && !ss.getEntry(0).getLabels().isEmpty()) {
                        Expression parsedLabel = ss.getEntry(0).getLabels().get(0).clone();
                        labels.set(i, parsedLabel);
                        updatedSubtrees.add(parsedLabel);
                        changed = true;
                    }
                }
            }
        }

        for (ClassOrInterfaceType t : new ArrayList<>(cu.findAll(ClassOrInterfaceType.class))) {
            if (t.findAncestor(CompilationUnit.class).isEmpty() || isInsideAnySubtree(t, updatedSubtrees)) {
                continue;
            }
            if (mutator.test(t, t)) {
                changed = true;
            }
        }

        return changed;
    }

    private boolean isResolvedTypeOrSubtype(ResolvedType rt, String ownerFqn) {
        if (rt == null || !rt.isReferenceType()) {
            return false;
        }
        ResolvedReferenceType ref = rt.asReferenceType();
        if (ref.getQualifiedName().equals(ownerFqn)) {
            return true;
        }
        try {
            for (ResolvedReferenceType anc : ref.getAllAncestors()) {
                if (anc.getQualifiedName().equals(ownerFqn)) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    private boolean cuImportsOrSamePackage(CompilationUnit cu, String ownerFqn) {
        FqnParts parts = splitFqn(ownerFqn);
        String currentPkg = cu.getPackageDeclaration().map(PackageDeclaration::getNameAsString).orElse("");
        if (currentPkg.equals(parts.packageName())) {
            return true;
        }
        return cu.getImports().stream().anyMatch(i -> !i.isStatic() && !i.isModule() && (
                (!i.isAsterisk() && i.getNameAsString().equals(ownerFqn))
                        || (i.isAsterisk() && i.getNameAsString().equals(parts.packageName()))
                        || (!parts.enclosingFqn().isEmpty() && !i.isAsterisk()
                        && i.getNameAsString().equals(parts.enclosingFqn()))
        ));
    }

    private boolean isInsideTypeOrSubtype(Node node, String ownerFqn) {
        Optional<TypeDeclaration> enc = node.findAncestor(TypeDeclaration.class);
        if (enc.isEmpty()) {
            return false;
        }
        TypeDeclaration<?> td = enc.get();
        String encFqn = td.getFullyQualifiedName().orElse(td.getNameAsString());
        return encFqn.equals(ownerFqn) || isSubtypeOf(td, ownerFqn);
    }

    private boolean scopeMatchesOwner(
            Expression scope, CompilationUnit cu, String ownerFqn, String ownerSimple, boolean insideOwnerCu) {
        if (scope instanceof TypeExpr te) {
            try {
                if (isResolvedTypeOrSubtype(te.getType().resolve(), ownerFqn)) {
                    return true;
                }
            } catch (RuntimeException ignored) {
            }
        }
        try {
            ResolvedType rt = scope.calculateResolvedType();
            return isResolvedTypeOrSubtype(rt, ownerFqn);
        } catch (RuntimeException ignored) {
        }
        String sc = scope.toString();
        if (sc.equals(ownerFqn) || ("this".equals(sc) && insideOwnerCu)) {
            return true;
        }
        if ("super".equals(sc) && isInsideTypeOrSubtype(scope, ownerFqn)) {
            return true;
        }
        FqnParts parts = splitFqn(ownerFqn);
        if (sc.equals(ownerSimple) || (!parts.enclosingFqn().isEmpty() && sc.equals(parts.typeChain()))) {
            return insideOwnerCu || cuImportsOrSamePackage(cu, ownerFqn);
        }
        return false;
    }
}
