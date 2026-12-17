package ru.borisov.console.engine;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.PackageDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.Name;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.expr.TypeExpr;
import com.github.javaparser.ast.modules.ModuleDeclaration;
import com.github.javaparser.ast.modules.ModuleDirective;
import com.github.javaparser.ast.modules.ModuleExportsDirective;
import com.github.javaparser.ast.modules.ModuleOpensDirective;
import com.github.javaparser.ast.modules.ModuleProvidesDirective;
import com.github.javaparser.ast.modules.ModuleUsesDirective;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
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
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ProjectReferenceUpdater {

    private static final Pattern PKG_PREFIX_PATTERN =
            Pattern.compile("(?<![\\w$])([a-z_][a-zA-Z0-9_]*\\.)+([A-Z][\\w$]*)");

    private static final Pattern PARAM_ANNOTATION_PATTERN =
            Pattern.compile("@[\\w$.]+(?:\\([^)]*\\))?\\s*");

    private record FqnParts(String packageName, String typeChain, String enclosingFqn, String simpleName) {
    }

    private final AstHelper ast;
    private final JavaFormattingSupport formattingSupport;
    private final AstTypeRewriter typeRewriter;
    private final JavadocReferenceUpdater javadocUpdater;
    private final NonJavaReferenceUpdater nonJavaUpdater;
    private final List<String> lastWarnings = new ArrayList<>();

    public ProjectReferenceUpdater(AstHelper ast) {
        this(ast, new JavaFormattingSupport(ast));
    }

    public ProjectReferenceUpdater(AstHelper ast, JavaFormattingSupport formattingSupport) {
        this.ast = ast;
        this.formattingSupport = formattingSupport;
        this.typeRewriter = new AstTypeRewriter(ast);
        this.javadocUpdater = new JavadocReferenceUpdater();
        this.nonJavaUpdater = new NonJavaReferenceUpdater();
    }

    public List<String> consumeWarnings() {
        if (lastWarnings.isEmpty()) {
            return List.of();
        }
        List<String> copy = List.copyOf(lastWarnings);
        lastWarnings.clear();
        return copy;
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

        Set<Path> javaFiles = JavaSourcePathResolver.collectProjectJavaFiles(projectRoot, workspace);
        List<Path> updatedFiles = new ArrayList<>();

        try (SolverSession session = openSolverSessionSafe(projectRoot, workspace, classpathEntries)) {
            JavaParser solverParser = session != null ? session.parser() : null;
            for (Path file : javaFiles) {
                if (!workspace.exists(file)) {
                    continue;
                }
                String src = workspace.readString(file);
                if (!mightReferenceType(src, oldParts)) {
                    continue;
                }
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
            updatedFiles.addAll(nonJavaUpdater.updateNonJavaReferences(
                    projectRoot, workspace, oldFqn, newFqn, false, true));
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
        FqnParts ownerParts = splitFqn(ownerFqn);
        String ownerSimple = ownerParts.simpleName();
        Set<Path> javaFiles = JavaSourcePathResolver.collectProjectJavaFiles(projectRoot, workspace);
        List<Path> updated = new ArrayList<>();

        try (SolverSession session = openSolverSessionSafe(projectRoot, workspace, classpathEntries)) {
            JavaParser solverParser = session != null ? session.parser() : null;
            for (Path file : javaFiles) {
                if (!workspace.exists(file)) {
                    continue;
                }
                String src = workspace.readString(file);
                if (!src.contains(oldMethodName)) {
                    continue;
                }
                boolean changed = applyCuTransform(file, src, workspace, solverParser, preserveFormatting, cu -> {
                    boolean mod = false;
                    boolean insideOwnerCu = cuDeclaresType(cu, ownerFqn);
                    boolean importsOwner = cuImportsOrSamePackage(cu, ownerFqn);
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

                        mod |= javadocUpdater.updateMemberDocComments(
                                cu, ownerFqn, ownerSimple, ownerParts.typeChain(),
                                insideOwnerCu, importsOwner, oldMethodName, effectiveNewName);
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
        FqnParts ownerParts = splitFqn(ownerFqn);
        String ownerSimple = ownerParts.simpleName();
        Set<Path> javaFiles = JavaSourcePathResolver.collectProjectJavaFiles(projectRoot, workspace);
        List<Path> updated = new ArrayList<>();

        try (SolverSession session = openSolverSessionSafe(projectRoot, workspace, classpathEntries)) {
            JavaParser solverParser = session != null ? session.parser() : null;
            for (Path file : javaFiles) {
                if (!workspace.exists(file)) {
                    continue;
                }
                String src = workspace.readString(file);
                if (!src.contains(oldName)) {
                    continue;
                }
                boolean changed = applyCuTransform(file, src, workspace, solverParser, preserveFormatting, cu -> {
                    boolean mod = false;
                    boolean insideOwnerCu = cuDeclaresType(cu, ownerFqn);
                    boolean importsOwner = cuImportsOrSamePackage(cu, ownerFqn);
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

                    mod |= javadocUpdater.updateMemberDocComments(
                            cu, ownerFqn, ownerSimple, ownerParts.typeChain(),
                            insideOwnerCu, importsOwner, oldName, newName);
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
        Set<Path> javaFiles = JavaSourcePathResolver.collectProjectJavaFiles(projectRoot, workspace);
        List<Path> updated = new ArrayList<>();
        // Prevent matching sibling prefixes like com.acme.payment when renaming com.acme.pay,
        // and honor recursive=false by only rewriting direct types/exact package strings.
        Pattern strPkgPattern = recursive
                ? Pattern.compile("(?<![\\w$.])" + Pattern.quote(oldPkg) + "(?![\\w$])")
                : Pattern.compile("(?<![\\w$.])" + Pattern.quote(oldPkg) + "(?=(?:\\.[A-Z_$][\\w$.]*)?(?![\\w$.]))");

        for (Path file : javaFiles) {
            if (!workspace.exists(file)) {
                continue;
            }
            String src = workspace.readString(file);
            if (!src.contains(oldPkg)) {
                continue;
            }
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

                mod |= typeRewriter.rewriteClassOrInterfaceTypes(cu, (orig, target) -> {
                    if (orig.getScope().isPresent()) {
                        String qName = typeRewriter.qualifiedTypeNameWithoutArgs(orig);
                        boolean scopeAlsoMatches = orig.getScope()
                                .map(s -> s.getScope().isPresent()
                                        && matchesQualifiedInPackage(typeRewriter.qualifiedTypeNameWithoutArgs(s), oldPkg, recursive))
                                .orElse(false);
                        if (!scopeAlsoMatches && matchesQualifiedInPackage(qName, oldPkg, recursive)) {
                            typeRewriter.applyQualifiedTypeReplacement(target, replacePackagePrefix(qName, oldPkg, newPkg));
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
            updated.addAll(nonJavaUpdater.updateNonJavaReferences(
                    projectRoot, workspace, oldPkg, newPkg, true, recursive));
        }
        return updated;
    }

    public List<Path> updateNonJavaReferences(
            Path projectRoot, ProjectWorkspace workspace, String oldRef, String newRef, boolean isPackageRename)
            throws IOException {
        return nonJavaUpdater.updateNonJavaReferences(projectRoot, workspace, oldRef, newRef, isPackageRename, true);
    }

    private boolean mightReferenceType(String src, FqnParts oldParts) {
        if (src.contains(oldParts.simpleName())) {
            return true;
        }
        if (!oldParts.packageName().isBlank() && src.contains(oldParts.packageName())) {
            return true;
        }
        return !oldParts.enclosingFqn().isBlank() && src.contains(oldParts.enclosingFqn());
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
            changed |= typeRewriter.rewriteClassOrInterfaceTypes(cu, (orig, target) -> {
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

        boolean canMatchTypeChain = isNestedTarget
                && !oldTypeChain.equals(newTypeChain)
                && (importedEnclosingType || sameOldPackage || wildcardImportedOldPkg || insideEnclosingCu);
        if (canMatchTypeChain) {
            changed |= typeRewriter.rewriteClassOrInterfaceTypes(cu, (orig, target) -> {
                if (orig.getScope().isPresent()
                        && typeRewriter.qualifiedTypeNameWithoutArgs(orig).equals(oldTypeChain)
                        && !resolvesToDifferentType(orig, oldFqn)) {
                    typeRewriter.applyQualifiedTypeReplacement(target, newTypeChain);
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
            changed |= typeRewriter.rewriteClassOrInterfaceTypes(cu, (orig, target) -> {
                if (orig.getScope().isPresent() && typeRewriter.qualifiedTypeNameWithoutArgs(orig).equals(oldFqn)) {
                    typeRewriter.applyQualifiedTypeReplacement(target, newFqn);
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

        changed |= javadocUpdater.updateTypeDocComments(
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

    private SolverSession openSolverSessionSafe(
            Path projectRoot, ProjectWorkspace workspace, List<Path> classpathEntries) {
        try {
            return SymbolSolverSupport.createSolverSession(
                    projectRoot, ast.getLanguageLevel(), workspace, classpathEntries);
        } catch (Exception e) {
            lastWarnings.add("warning: SymbolSolver unavailable (" + e.getMessage() + "), using AST fallback");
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
        } catch (RuntimeException ex) {
            lastWarnings.add("warning: skipped reference update in " + file.getFileName() + ": " + ex.getMessage());
            return false;
        }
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
