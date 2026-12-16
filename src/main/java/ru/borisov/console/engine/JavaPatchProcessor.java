package ru.borisov.console.engine;

import com.github.javaparser.Range;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.PackageDeclaration;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.ReferenceType;
import com.github.javaparser.ast.type.TypeParameter;
import com.github.javaparser.ast.type.UnionType;
import ru.borisov.console.engine.JavaFormattingSupport.TransformResult;
import ru.borisov.console.model.PatchModels.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

public class JavaPatchProcessor {

    public record MemberContainer(String label, TypeDeclaration<?> typeDeclaration, NodeList<BodyDeclaration<?>> members) {
    }

    private record UnitApplyResult(
            String summary,
            String oldPkg,
            String newPkg,
            String oldPrimaryName,
            String newPrimaryName,
            String oldTargetTypeFqn,
            String newTargetTypeFqn,
            Path targetPath,
            String[] memberSnapshot
    ) {
    }

    private static final List<String> SOURCE_ROOT_MARKERS = List.of(
            "src/main/java", "src/test/java", "src/main/kotlin", "src/test/kotlin", "src", "java");

    private final AstHelper ast;
    private final PlacementResolver placementResolver;
    private final ProjectReferenceUpdater referenceUpdater;
    private final JavaFormattingSupport formattingSupport;

    public JavaPatchProcessor(AstHelper ast, PlacementResolver placementResolver) {
        this(ast, placementResolver, new ProjectReferenceUpdater(ast), new JavaFormattingSupport(ast));
    }

    public JavaPatchProcessor(
            AstHelper ast, PlacementResolver placementResolver, ProjectReferenceUpdater referenceUpdater) {
        this(ast, placementResolver, referenceUpdater, new JavaFormattingSupport(ast));
    }

    public JavaPatchProcessor(
            AstHelper ast,
            PlacementResolver placementResolver,
            ProjectReferenceUpdater referenceUpdater,
            JavaFormattingSupport formattingSupport) {
        this.ast = ast;
        this.placementResolver = placementResolver;
        this.referenceUpdater = referenceUpdater;
        this.formattingSupport = formattingSupport;
    }

    public String apply(Path file, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        return apply(null, file, op, workspace, false, List.of());
    }

    public String apply(
            Path projectRoot, Path file, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        return apply(projectRoot, file, op, workspace, false, List.of());
    }

    public String apply(
            Path projectRoot,
            Path file,
            ChangeOperation op,
            ProjectWorkspace workspace,
            boolean defaultPreserveFormatting,
            List<Path> classpathEntries) throws IOException {
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();
        TargetSpec target = op.target != null ? op.target : new TargetSpec();

        if (op.targetType == TargetType.JAVA_TYPE && isTopLevelFileOp(target, op.action, file, payload, workspace)) {
            return handleTopLevelType(file, op, payload, workspace);
        }
        if (!workspace.exists(file)) {
            throw new IllegalStateException("Java file does not exist: " + file);
        }

        String source = workspace.readString(file);
        String originalFileNameNoExt = stripJavaExtension(file);
        boolean preserveFormatting = payload.containsKey("preserveFormatting")
                ? Boolean.TRUE.equals(ast.asBoolean(payload.get("preserveFormatting")))
                : defaultPreserveFormatting;
        boolean refPreserveFormatting = !payload.containsKey("preserveFormatting")
                || Boolean.TRUE.equals(ast.asBoolean(payload.get("preserveFormatting")));

        TransformResult<UnitApplyResult> res = formattingSupport.transform(
                file.toString(),
                () -> ast.parseCompilationUnit(source, file.toString()),
                preserveFormatting,
                cu -> {
                    String oldPkg = cu.getPackageDeclaration().map(PackageDeclaration::getNameAsString).orElse("");
                    String oldPrimaryName = findPrimaryTypeName(cu, originalFileNameNoExt);
                    TypeDeclaration<?> targetTypeBefore = resolveTargetTypeSnapshot(cu, op, target);
                    String oldTargetTypeFqn = targetTypeBefore != null
                            ? targetTypeBefore.getFullyQualifiedName().orElse(targetTypeBefore.getNameAsString())
                            : null;
                    String[] memberSnapshot = captureMemberSnapshot(cu, op, target);

                    String summary = dispatchOperation(cu, op, target, payload, source);
                    applyFinalUnitTransforms(cu, payload);
                    cu.findAll(TypeDeclaration.class).forEach(ast::validateJavaTypeConstraints);

                    String newPkg = cu.getPackageDeclaration().map(PackageDeclaration::getNameAsString).orElse("");
                    String newPrimaryName = resolveNewPrimaryTypeName(
                            cu, op, target, payload, oldPrimaryName, originalFileNameNoExt);
                    String newTargetTypeFqn = targetTypeBefore != null
                            ? targetTypeBefore.getFullyQualifiedName().orElse(targetTypeBefore.getNameAsString())
                            : null;
                    Path targetPath = computeTargetPath(
                            file, cu, op, target, payload, oldPkg, newPrimaryName, originalFileNameNoExt);

                    return new UnitApplyResult(
                            summary, oldPkg, newPkg, oldPrimaryName, newPrimaryName,
                            oldTargetTypeFqn, newTargetTypeFqn, targetPath, memberSnapshot);
                }
        );

        UnitApplyResult u = res.result();
        workspace.move(file, u.targetPath(), res.rendered());

        String summary = maybeUpdateProjectReferences(
                projectRoot, workspace, payload, u, refPreserveFormatting, classpathEntries);
        summary = maybeUpdateMemberReferences(
                projectRoot, workspace, payload, op, u.memberSnapshot(), summary,
                refPreserveFormatting, classpathEntries);
        return res.fallbackWarning() == null ? summary : summary + res.fallbackWarning();
    }

    private TypeDeclaration<?> resolveTargetTypeSnapshot(CompilationUnit cu, ChangeOperation op, TargetSpec target) {
        if (op.targetType != TargetType.JAVA_TYPE || op.action != ActionType.MODIFY || hasNestedTarget(target)) {
            return null;
        }
        try {
            return resolveTargetTypeForModifyOrDelete(cu, target);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private String maybeUpdateProjectReferences(
            Path projectRoot,
            ProjectWorkspace workspace,
            Map<String, Object> payload,
            UnitApplyResult u,
            boolean refPreserveFormatting,
            List<Path> classpathEntries) throws IOException {
        String summary = u.summary();
        if (projectRoot == null || referenceUpdater == null
                || Boolean.FALSE.equals(ast.asBoolean(payload.get("updateReferences")))) {
            return summary;
        }

        Set<Path> updatedFiles = new LinkedHashSet<>();

        String oldPrimaryFqn = null;
        String newPrimaryFqn = null;
        if (u.oldPrimaryName() != null && u.newPrimaryName() != null) {
            oldPrimaryFqn = u.oldPkg().isBlank() ? u.oldPrimaryName() : u.oldPkg() + "." + u.oldPrimaryName();
            newPrimaryFqn = u.newPkg().isBlank() ? u.newPrimaryName() : u.newPkg() + "." + u.newPrimaryName();
            if (!oldPrimaryFqn.equals(newPrimaryFqn)) {
                updatedFiles.addAll(referenceUpdater.updateReferences(
                        projectRoot, workspace, oldPrimaryFqn, newPrimaryFqn,
                        true, refPreserveFormatting, classpathEntries));
            }
        }

        if (u.oldTargetTypeFqn() != null && u.newTargetTypeFqn() != null
                && !u.oldTargetTypeFqn().equals(u.newTargetTypeFqn())) {
            String effectiveOldTargetFqn = u.oldTargetTypeFqn();
            if (oldPrimaryFqn != null && newPrimaryFqn != null
                    && !oldPrimaryFqn.equals(newPrimaryFqn)
                    && effectiveOldTargetFqn.startsWith(oldPrimaryFqn + ".")) {
                effectiveOldTargetFqn = newPrimaryFqn + effectiveOldTargetFqn.substring(oldPrimaryFqn.length());
            }
            if (!effectiveOldTargetFqn.equals(u.newTargetTypeFqn())
                    && !(Objects.equals(effectiveOldTargetFqn, oldPrimaryFqn)
                    && Objects.equals(u.newTargetTypeFqn(), newPrimaryFqn))) {
                updatedFiles.addAll(referenceUpdater.updateReferences(
                        projectRoot, workspace, effectiveOldTargetFqn, u.newTargetTypeFqn(),
                        true, refPreserveFormatting, classpathEntries));
            }
        }

        if (updatedFiles.isEmpty()) {
            return summary;
        }
        return summary + " (updated references in " + updatedFiles.size() + " file(s))";
    }

    private String dispatchOperation(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload, String source) {
        return switch (op.targetType) {
            case JAVA_IMPORT -> handleImport(cu, op.action, payload);
            case JAVA_TYPE -> handleNestedOrExistingType(cu, op, target, payload);
            case JAVA_FIELD -> handleField(cu, op, target, payload);
            case JAVA_RECORD_COMPONENT -> handleRecordComponent(cu, op, target, payload);
            case JAVA_ENUM_CONSTANT -> handleEnumConstant(cu, op, target, payload);
            case JAVA_ANNOTATION_MEMBER -> handleAnnotationMember(cu, op, target, payload);
            case JAVA_INITIALIZER -> handleInitializer(cu, op, target, payload, source);
            case JAVA_CONSTRUCTOR -> handleConstructor(cu, op, target, payload, source);
            case JAVA_METHOD -> handleMethod(cu, op, target, payload, source);
            case JAVA_PARAMETER -> handleParameter(cu, op, target, payload);
            case JAVA_LOCAL_VARIABLE -> handleLocalVariable(cu, op, target, payload);
            case JAVA_CATCH_CLAUSE -> handleCatchClause(cu, op, target, payload);
            case JAVA_SWITCH_ENTRY -> handleSwitchEntry(cu, op, target, payload);
            case JAVA_LAMBDA -> handleLambda(cu, op, target, payload);
            case JAVA_LOCAL_TYPE -> handleLocalType(cu, op, target, payload);
            default -> throw new UnsupportedOperationException("Unsupported Java targetType: " + op.targetType);
        };
    }

    private void applyFinalUnitTransforms(CompilationUnit cu, Map<String, Object> payload) {
        if (Boolean.TRUE.equals(ast.asBoolean(payload.get("removeUnusedImports")))) {
            ast.removeUnusedImports(cu);
        }
        if (payload.containsKey("moveToPackage")) {
            String newPkg = ast.asString(payload.get("moveToPackage"));
            if (newPkg == null || newPkg.isBlank()) {
                cu.removePackageDeclaration();
            } else {
                cu.setPackageDeclaration(newPkg);
            }
        }
    }

    private String stripJavaExtension(Path file) {
        String name = file.getFileName() != null ? file.getFileName().toString() : "";
        return name.endsWith(".java") ? name.substring(0, name.length() - ".java".length()) : name;
    }

    private String findPrimaryTypeName(CompilationUnit cu, String fileNameNoExt) {
        for (TypeDeclaration<?> td : cu.getTypes()) {
            if (td.getNameAsString().equals(fileNameNoExt)) {
                return td.getNameAsString();
            }
        }
        if (cu.getTypes().size() == 1) {
            return cu.getTypes().get(0).getNameAsString();
        }
        return cu.getPrimaryType().map(TypeDeclaration::getNameAsString).orElse(null);
    }

    private String resolveNewPrimaryTypeName(
            CompilationUnit cu,
            ChangeOperation op,
            TargetSpec target,
            Map<String, Object> payload,
            String oldPrimaryName,
            String fileNameNoExt) {
        String newName = ast.asString(payload.get("newName"));
        if (op.targetType == TargetType.JAVA_TYPE
                && op.action == ActionType.MODIFY
                && newName != null
                && !newName.isBlank()
                && !hasNestedTarget(target)) {
            boolean wasPrimary = oldPrimaryName != null && oldPrimaryName.equals(fileNameNoExt);
            boolean singleTopLevelMatch = cu.getTypes().size() == 1
                    && cu.getTypes().get(0).getNameAsString().equals(newName)
                    && !isNestedTargetTypeSpec(target, oldPrimaryName);
            boolean topMatch = Objects.equals(target.name, oldPrimaryName)
                    || (Objects.equals(target.enclosingType, oldPrimaryName)
                    && (target.name == null || target.name.isBlank()))
                    || ((target.name == null || target.name.isBlank())
                    && (target.enclosingType == null || target.enclosingType.isBlank()));
            if ((wasPrimary && topMatch) || singleTopLevelMatch) {
                return newName;
            }
        }
        return oldPrimaryName;
    }

    private boolean isNestedTargetTypeSpec(TargetSpec target, String oldPrimaryName) {
        if (target.enclosingType == null || target.enclosingType.isBlank()) {
            return false;
        }
        if (target.enclosingType.contains(".")) {
            return true;
        }
        return target.name != null
                && !target.name.isBlank()
                && !Objects.equals(target.name, oldPrimaryName)
                && Objects.equals(target.enclosingType, oldPrimaryName);
    }

    private Path computeTargetPath(
            Path originalFile,
            CompilationUnit cu,
            ChangeOperation op,
            TargetSpec target,
            Map<String, Object> payload,
            String oldPkg,
            String newPrimaryName,
            String originalFileNameNoExt) {
        Path targetFile = originalFile;
        if (payload.containsKey("moveToPackage")) {
            String newPkg = ast.asString(payload.get("moveToPackage"));
            targetFile = resolveMovedPackagePath(targetFile, oldPkg, newPkg != null ? newPkg.trim() : "");
        }
        String newName = ast.asString(payload.get("newName"));
        if (op.targetType == TargetType.JAVA_TYPE
                && op.action == ActionType.MODIFY
                && newName != null
                && !newName.isBlank()
                && !hasNestedTarget(target)) {
            boolean isPrimaryRenamed = newName.equals(newPrimaryName) && !newName.equals(originalFileNameNoExt);
            boolean singleTypeRenamed = cu.getTypes().size() == 1
                    && cu.getTypes().get(0).getNameAsString().equals(newName)
                    && newName.equals(newPrimaryName);
            if ((isPrimaryRenamed || singleTypeRenamed) && originalFile.getFileName().toString().endsWith(".java")) {
                targetFile = targetFile.resolveSibling(newName + ".java");
            }
        }
        return targetFile;
    }

    private Path resolveMovedPackagePath(Path file, String oldPkg, String newPkg) {
        Path dir = file.getParent();
        if (dir == null) {
            return file;
        }
        Path sourceRoot = null;
        if (oldPkg != null && !oldPkg.isBlank()) {
            String[] segments = oldPkg.split("\\.");
            Path candidate = dir;
            boolean matchedAll = true;
            for (int i = segments.length - 1; i >= 0; i--) {
                if (candidate == null
                        || candidate.getFileName() == null
                        || !candidate.getFileName().toString().equals(segments[i])) {
                    matchedAll = false;
                    break;
                }
                candidate = candidate.getParent();
            }
            if (matchedAll && candidate != null) {
                sourceRoot = candidate;
            }
        }
        if (sourceRoot == null) {
            sourceRoot = findSourceRoot(dir);
        }
        if (sourceRoot == null) {
            sourceRoot = dir;
        }
        Path newDir = (newPkg == null || newPkg.isBlank())
                ? sourceRoot
                : sourceRoot.resolve(newPkg.replace('.', '/'));
        return newDir.resolve(file.getFileName());
    }

    private Path findSourceRoot(Path dir) {
        String norm = dir.toString().replace('\\', '/');
        for (String marker : SOURCE_ROOT_MARKERS) {
            String token = "/" + marker;
            int idx = norm.lastIndexOf(token);
            if (idx >= 0) {
                int end = idx + token.length();
                if (end == norm.length() || norm.charAt(end) == '/') {
                    return Path.of(norm.substring(0, end));
                }
            }
        }
        return null;
    }

    private boolean hasNestedTarget(TargetSpec target) {
        return (target.enumConstant != null && !target.enumConstant.isBlank())
                || (target.localType != null && !target.localType.isBlank())
                || target.anonymousClassIndex != null;
    }

    private boolean isTopLevelFileOp(
            TargetSpec target, ActionType action, Path file, Map<String, Object> payload, ProjectWorkspace workspace) {
        if ((target.enclosingType != null && !target.enclosingType.isBlank()) || hasNestedTarget(target)) {
            return false;
        }
        if (action == ActionType.CREATE) {
            if (Boolean.TRUE.equals(ast.asBoolean(payload.get("topLevel"))) && workspace.exists(file)) {
                return Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")));
            }
            return !workspace.exists(file) || Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")));
        }
        return action == ActionType.DELETE && (target.name == null || target.name.isBlank());
    }

    private String handleTopLevelType(
            Path file, ChangeOperation op, Map<String, Object> payload, ProjectWorkspace workspace) {
        if (op.action == ActionType.DELETE) {
            if (!workspace.exists(file)) {
                throw new IllegalStateException("Java file not found for deletion: " + file);
            }
            workspace.delete(file);
            return "DELETED Java file: " + op.filePath;
        }
        boolean overwrite = Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")));
        if (workspace.exists(file) && !overwrite) {
            throw new IllegalStateException("Java file already exists (overwrite=false): " + file);
        }
        CompilationUnit cu = new CompilationUnit();
        String pkg = ast.asString(payload.get("packageName"));
        if (pkg != null && !pkg.isBlank()) {
            cu.setPackageDeclaration(pkg);
        }
        for (ImportSpec imp : ast.parseImportSpecs(payload.get("imports"))) {
            addImportIfAbsent(cu, imp.name, imp.isStatic, imp.wildcard, imp.isModule);
        }
        TypeDeclaration<?> typeDecl = buildTypeDeclaration(payload);
        cu.addType(typeDecl);
        ast.validateJavaTypeConstraints(typeDecl);
        workspace.writeString(file, formattingSupport.print(cu));
        return "CREATED Java " + typeKindLabel(typeDecl) + " file: " + op.filePath;
    }

    private String handleImport(CompilationUnit cu, ActionType action, Map<String, Object> payload) {
        if (action == ActionType.DELETE && Boolean.TRUE.equals(ast.asBoolean(payload.get("removeUnused")))) {
            int before = cu.getImports().size();
            ast.removeUnusedImports(cu);
            int removed = before - cu.getImports().size();
            return "REMOVED " + removed + " unused imports";
        }
        String importName = ast.asString(payload.get("importName"));
        if (importName == null || importName.isBlank()) {
            throw new IllegalArgumentException("JAVA_IMPORT requires payload.importName");
        }
        String trimmed = importName.trim();
        if (trimmed.startsWith("import ")) {
            trimmed = trimmed.substring("import ".length()).trim();
        }
        if (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        boolean isStatic = Boolean.TRUE.equals(ast.asBoolean(payload.get("isStatic")));
        if (trimmed.startsWith("static ")) {
            isStatic = true;
            trimmed = trimmed.substring("static ".length()).trim();
        }
        boolean isModule = Boolean.TRUE.equals(ast.asBoolean(payload.get("isModule")));
        if (trimmed.startsWith("module ")) {
            isModule = true;
            trimmed = trimmed.substring("module ".length()).trim();
        }
        boolean wildcard = Boolean.TRUE.equals(ast.asBoolean(payload.get("wildcard"))) || trimmed.endsWith(".*");
        if (isModule && (isStatic || wildcard)) {
            throw new IllegalArgumentException("Module import cannot be static or wildcard: " + importName);
        }
        String cleanName = trimmed.endsWith(".*") ? trimmed.substring(0, trimmed.length() - 2) : trimmed;
        if (action == ActionType.CREATE) {
            addImportIfAbsent(cu, cleanName, isStatic, wildcard, isModule);
            String prefix = isModule ? "module " : (isStatic ? "static " : "");
            return "ADDED import " + prefix + cleanName + (wildcard ? ".*" : "");
        } else if (action == ActionType.DELETE) {
            boolean finalIsStatic = isStatic;
            boolean finalIsModule = isModule;
            boolean removed = cu.getImports().removeIf(i ->
                    i.getNameAsString().equals(cleanName)
                            && i.isStatic() == finalIsStatic
                            && i.isAsterisk() == wildcard
                            && i.isModule() == finalIsModule);
            if (!removed) {
                throw new IllegalStateException("Import not found: " + importName);
            }
            return "DELETED import " + importName;
        }
        throw new UnsupportedOperationException("JAVA_IMPORT supports only CREATE or DELETE");
    }

    private void addImportIfAbsent(
            CompilationUnit cu, String rawName, boolean isStatic, boolean wildcard, boolean isModule) {
        String clean = rawName.endsWith(".*") ? rawName.substring(0, rawName.length() - 2) : rawName;
        boolean exists = cu.getImports().stream().anyMatch(i ->
                i.getNameAsString().equals(clean)
                        && i.isStatic() == isStatic
                        && i.isAsterisk() == wildcard
                        && i.isModule() == isModule);
        if (!exists) {
            cu.addImport(clean, isStatic, wildcard, isModule);
        }
    }

    private String handleNestedOrExistingType(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        switch (op.action) {
            case CREATE -> {
                if (Boolean.TRUE.equals(ast.asBoolean(payload.get("topLevel")))
                        && (target.enclosingType == null || target.enclosingType.isBlank())
                        && !hasNestedTarget(target)) {
                    TypeDeclaration<?> extraTop = buildTypeDeclaration(payload);
                    boolean exists = cu.getTypes().stream()
                            .anyMatch(t -> t.getNameAsString().equals(extraTop.getNameAsString()));
                    if (exists) {
                        if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifNotExists")))) {
                            return "SKIPPED existing top-level type " + extraTop.getNameAsString();
                        }
                        throw new IllegalStateException("Top-level type already exists: " + extraTop.getNameAsString());
                    }
                    cu.addType(extraTop);
                    return "CREATED top-level " + typeKindLabel(extraTop) + " " + extraTop.getNameAsString();
                }
                MemberContainer owner = resolveMemberContainer(cu, target);
                TypeDeclaration<?> nested = buildTypeDeclaration(payload);
                boolean exists = owner.members().stream()
                        .anyMatch(m -> m instanceof TypeDeclaration<?> td
                                && td.getNameAsString().equals(nested.getNameAsString()));
                if (exists) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifNotExists")))) {
                        return "SKIPPED existing nested type " + nested.getNameAsString();
                    }
                    throw new IllegalStateException(
                            "Nested type already exists: " + nested.getNameAsString() + " in " + owner.label());
                }
                placementResolver.insertMember(owner.members(), nested, op.placement);
                return "CREATED nested " + typeKindLabel(nested) + " "
                        + nested.getNameAsString() + " in " + owner.label();
            }
            case MODIFY -> {
                TypeDeclaration<?> typeDecl = resolveTargetTypeForModifyOrDelete(cu, target);
                modifyTypeDeclaration(typeDecl, payload);
                return "MODIFIED type " + typeDecl.getNameAsString();
            }
            case DELETE -> {
                TypeDeclaration<?> typeDecl = resolveTargetTypeForModifyOrDelete(cu, target);
                if (!typeDecl.remove()) {
                    throw new IllegalStateException("Failed to remove type: " + typeDecl.getNameAsString());
                }
                return "DELETED type " + typeDecl.getNameAsString();
            }
            default -> throw new UnsupportedOperationException("Unsupported action: " + op.action);
        }
    }

    private String handleField(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        MemberContainer owner = resolveMemberContainer(cu, target);
        switch (op.action) {
            case CREATE -> {
                String type = ast.asString(payload.get("type"));
                String name = ast.asString(payload.get("name"));
                if (type == null || name == null) {
                    throw new IllegalArgumentException("JAVA_FIELD CREATE requires 'type' and 'name'");
                }
                boolean exists = hasField(owner.members(), name);
                if (exists) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifNotExists")))) {
                        return "SKIPPED existing field " + name + " in " + owner.label();
                    }
                    throw new IllegalStateException("Field '" + name + "' already exists in " + owner.label());
                }
                VariableDeclarator vd = new VariableDeclarator(ast.parseType(type), name);
                String init = ast.asString(payload.get("initializer"));
                if (init != null && !init.isBlank()) {
                    vd.setInitializer(ast.parseInitializerExpression(init));
                }
                FieldDeclaration fd = new FieldDeclaration(new NodeList<>(), vd);
                ast.setModifiers(fd, ast.asStringList(payload.get("modifiers")));
                ast.setAnnotations(fd, ast.asStringList(payload.get("annotations")));
                if (payload.containsKey("javadoc")) {
                    ast.applyJavadoc(
                            fd,
                            ast.asString(payload.get("javadoc")),
                            Boolean.TRUE.equals(ast.asBoolean(payload.get("markdownJavadoc"))));
                }
                if (owner.typeDeclaration() instanceof RecordDeclaration && !fd.isStatic()) {
                    throw new IllegalArgumentException(
                            "Cannot add non-static field '" + name + "' to record "
                                    + owner.label() + "; use JAVA_RECORD_COMPONENT instead");
                }
                placementResolver.insertMember(owner.members(), fd, op.placement);
                return "CREATED field " + name + " in " + owner.label();
            }
            case MODIFY -> {
                String fieldName = Objects.requireNonNull(target.name, "JAVA_FIELD MODIFY requires target.name");
                FieldDeclaration fd = findField(owner.members(), owner.label(), fieldName);
                VariableDeclarator vd = fd.getVariables().stream()
                        .filter(v -> v.getNameAsString().equals(fieldName))
                        .findFirst()
                        .orElseThrow();
                boolean needsSplit = fd.getVariables().size() > 1
                        && (payload.containsKey("type")
                        || payload.containsKey("modifiers")
                        || payload.containsKey("addModifiers")
                        || payload.containsKey("removeModifiers")
                        || payload.containsKey("annotations")
                        || payload.containsKey("addAnnotations")
                        || payload.containsKey("removeAnnotations")
                        || payload.containsKey("javadoc"));
                if (needsSplit) {
                    fd = splitVariableIntoOwnField(owner.members(), fd, vd);
                    vd = fd.getVariable(0);
                }
                if (payload.containsKey("newName")) {
                    vd.setName(ast.asString(payload.get("newName")));
                }
                if (payload.containsKey("type")) {
                    vd.setType(ast.parseType(ast.asString(payload.get("type"))));
                }
                if (Boolean.TRUE.equals(ast.asBoolean(payload.get("removeInitializer")))) {
                    vd.removeInitializer();
                } else if (payload.containsKey("initializer")) {
                    vd.setInitializer(ast.parseInitializerExpression(ast.asString(payload.get("initializer"))));
                }
                ast.updateModifiers(
                        fd,
                        payload.containsKey("modifiers") ? ast.asStringList(payload.get("modifiers")) : null,
                        ast.asStringList(payload.get("addModifiers")),
                        ast.asStringList(payload.get("removeModifiers")));
                ast.updateAnnotations(
                        fd,
                        payload.containsKey("annotations") ? ast.asStringList(payload.get("annotations")) : null,
                        ast.asStringList(payload.get("addAnnotations")),
                        ast.asStringList(payload.get("removeAnnotations")));
                if (payload.containsKey("javadoc")) {
                    ast.applyJavadoc(
                            fd,
                            ast.asString(payload.get("javadoc")),
                            Boolean.TRUE.equals(ast.asBoolean(payload.get("markdownJavadoc"))));
                }
                return "MODIFIED field " + fieldName + " in " + owner.label();
            }
            case DELETE -> {
                String fieldName = Objects.requireNonNull(target.name, "JAVA_FIELD DELETE requires target.name");
                FieldDeclaration fd = findField(owner.members(), owner.label(), fieldName);
                if (fd.getVariables().size() == 1) {
                    fd.remove();
                } else {
                    fd.getVariables().removeIf(v -> v.getNameAsString().equals(fieldName));
                }
                return "DELETED field " + fieldName + " in " + owner.label();
            }
            default -> throw new UnsupportedOperationException("Unsupported action: " + op.action);
        }
    }

    private FieldDeclaration splitVariableIntoOwnField(
            NodeList<BodyDeclaration<?>> members, FieldDeclaration original, VariableDeclarator targetVar) {
        NodeList<Modifier> mods = new NodeList<>();
        original.getModifiers().forEach(m -> mods.add(m.clone()));
        VariableDeclarator clonedVar = targetVar.clone();
        original.getVariables().remove(targetVar);
        FieldDeclaration isolated = new FieldDeclaration(mods, clonedVar);
        for (AnnotationExpr ann : original.getAnnotations()) {
            isolated.addAnnotation(ann.clone());
        }
        original.getComment().ifPresent(c -> isolated.setComment(c.clone()));
        int idx = members.indexOf(original);
        members.add(idx + 1, isolated);
        return isolated;
    }

    private String handleRecordComponent(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        TypeDeclaration<?> owner = resolveRecordOrLocalRecord(cu, target);
        if (!(owner instanceof RecordDeclaration rd)) {
            throw new IllegalArgumentException(owner.getNameAsString() + " is not a record");
        }
        NodeList<Parameter> components = rd.getParameters();
        switch (op.action) {
            case CREATE -> {
                ParameterSpec spec = ast.convertPayload(payload, ParameterSpec.class);
                boolean exists = components.stream().anyMatch(c -> c.getNameAsString().equals(spec.name));
                if (exists) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifNotExists")))) {
                        return "SKIPPED existing record component " + spec.name + " in " + rd.getNameAsString();
                    }
                    throw new IllegalStateException("Record component already exists: " + spec.name);
                }
                Parameter p = ast.buildParameter(spec);
                placementResolver.insertByName(components, p, op.placement, Parameter::getNameAsString);
                return "CREATED record component " + p.getNameAsString() + " in " + rd.getNameAsString();
            }
            case MODIFY -> {
                Parameter p = findParameter(components, target.name, target.index);
                modifyParameterNode(p, payload);
                return "MODIFIED record component " + p.getNameAsString() + " in " + rd.getNameAsString();
            }
            case DELETE -> {
                Parameter p = findParameter(components, target.name, target.index);
                components.remove(p);
                return "DELETED record component " + p.getNameAsString() + " in " + rd.getNameAsString();
            }
            default -> throw new UnsupportedOperationException("Unsupported action: " + op.action);
        }
    }

    private TypeDeclaration<?> resolveRecordOrLocalRecord(CompilationUnit cu, TargetSpec target) {
        if (target.localType != null && !target.localType.isBlank()) {
            return resolveMemberContainer(cu, target).typeDeclaration();
        }
        return resolveType(cu, target.enclosingType);
    }

    private String handleEnumConstant(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        TypeDeclaration<?> owner = (target.localType != null && !target.localType.isBlank())
                ? resolveMemberContainer(cu, target).typeDeclaration()
                : resolveType(cu, target.enclosingType);
        if (!(owner instanceof EnumDeclaration ed)) {
            throw new IllegalArgumentException(owner.getNameAsString() + " is not an enum");
        }
        NodeList<EnumConstantDeclaration> entries = ed.getEntries();
        switch (op.action) {
            case CREATE -> {
                EnumConstantSpec spec = ast.convertPayload(payload, EnumConstantSpec.class);
                boolean exists = entries.stream().anyMatch(e -> e.getNameAsString().equals(spec.name));
                if (exists) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifNotExists")))) {
                        return "SKIPPED existing enum constant " + spec.name + " in " + ed.getNameAsString();
                    }
                    throw new IllegalStateException("Enum constant already exists: " + spec.name);
                }
                EnumConstantDeclaration ec = ast.buildEnumConstant(spec);
                placementResolver.insertByName(entries, ec, op.placement, EnumConstantDeclaration::getNameAsString);
                return "CREATED enum constant " + ec.getNameAsString() + " in " + ed.getNameAsString();
            }
            case MODIFY -> {
                String constName = Objects.requireNonNull(
                        target.name, "JAVA_ENUM_CONSTANT MODIFY requires target.name");
                EnumConstantDeclaration ec = entries.stream()
                        .filter(e -> e.getNameAsString().equals(constName))
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException("Enum constant not found: " + constName));
                if (payload.containsKey("newName")) {
                    ec.setName(ast.asString(payload.get("newName")));
                }
                if (payload.containsKey("arguments")) {
                    ec.getArguments().clear();
                    for (String arg : ast.asStringList(payload.get("arguments"))) {
                        ec.getArguments().add(ast.parseExpression(arg));
                    }
                }
                ast.updateAnnotations(
                        ec,
                        payload.containsKey("annotations") ? ast.asStringList(payload.get("annotations")) : null,
                        ast.asStringList(payload.get("addAnnotations")),
                        ast.asStringList(payload.get("removeAnnotations")));
                if (payload.containsKey("classBody")) {
                    ec.getClassBody().clear();
                    String classBody = ast.asString(payload.get("classBody"));
                    if (classBody != null && !classBody.isBlank()) {
                        EnumConstantSpec tmp = new EnumConstantSpec();
                        tmp.name = ec.getNameAsString();
                        tmp.classBody = classBody;
                        ec.getClassBody().addAll(ast.buildEnumConstant(tmp).getClassBody());
                    }
                }
                if (payload.containsKey("javadoc")) {
                    ast.applyJavadoc(
                            ec,
                            ast.asString(payload.get("javadoc")),
                            Boolean.TRUE.equals(ast.asBoolean(payload.get("markdownJavadoc"))));
                }
                return "MODIFIED enum constant " + constName + " in " + ed.getNameAsString();
            }
            case DELETE -> {
                String constName = Objects.requireNonNull(
                        target.name, "JAVA_ENUM_CONSTANT DELETE requires target.name");
                boolean removed = entries.removeIf(e -> e.getNameAsString().equals(constName));
                if (!removed) {
                    throw new IllegalStateException("Enum constant not found: " + constName);
                }
                return "DELETED enum constant " + constName + " in " + ed.getNameAsString();
            }
            default -> throw new UnsupportedOperationException("Unsupported action: " + op.action);
        }
    }

    private String handleAnnotationMember(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        TypeDeclaration<?> owner = resolveType(cu, target.enclosingType);
        if (!(owner instanceof AnnotationDeclaration ad)) {
            throw new IllegalArgumentException(owner.getNameAsString() + " is not an @interface");
        }
        switch (op.action) {
            case CREATE -> {
                String type = Objects.requireNonNull(
                        ast.asString(payload.get("type")), "Annotation member requires 'type'");
                String name = Objects.requireNonNull(
                        ast.asString(payload.get("name")), "Annotation member requires 'name'");
                boolean exists = ad.getMembers().stream()
                        .anyMatch(m -> m instanceof AnnotationMemberDeclaration amd
                                && amd.getNameAsString().equals(name));
                if (exists) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifNotExists")))) {
                        return "SKIPPED existing annotation member " + name + " in @" + ad.getNameAsString();
                    }
                    throw new IllegalStateException("Annotation member already exists: " + name);
                }
                AnnotationMemberDeclaration amd = new AnnotationMemberDeclaration();
                amd.setType(ast.parseType(type));
                amd.setName(name);
                ast.setModifiers(amd, ast.asStringList(payload.get("modifiers")));
                ast.setAnnotations(amd, ast.asStringList(payload.get("annotations")));
                if (payload.containsKey("defaultValue")) {
                    amd.setDefaultValue(ast.parseInitializerExpression(ast.asString(payload.get("defaultValue"))));
                }
                if (payload.containsKey("javadoc")) {
                    ast.applyJavadoc(
                            amd,
                            ast.asString(payload.get("javadoc")),
                            Boolean.TRUE.equals(ast.asBoolean(payload.get("markdownJavadoc"))));
                }
                placementResolver.insertMember(ad.getMembers(), amd, op.placement);
                return "CREATED annotation member " + name + " in @" + ad.getNameAsString();
            }
            case MODIFY -> {
                String memberName = Objects.requireNonNull(
                        target.name, "JAVA_ANNOTATION_MEMBER MODIFY requires target.name");
                AnnotationMemberDeclaration amd = findAnnotationMember(ad, memberName);
                if (payload.containsKey("newName")) {
                    amd.setName(ast.asString(payload.get("newName")));
                }
                if (payload.containsKey("type")) {
                    amd.setType(ast.parseType(ast.asString(payload.get("type"))));
                }
                if (Boolean.TRUE.equals(ast.asBoolean(payload.get("removeDefault")))) {
                    amd.removeDefaultValue();
                } else if (payload.containsKey("defaultValue")) {
                    amd.setDefaultValue(ast.parseInitializerExpression(ast.asString(payload.get("defaultValue"))));
                }
                ast.updateAnnotations(
                        amd,
                        payload.containsKey("annotations") ? ast.asStringList(payload.get("annotations")) : null,
                        ast.asStringList(payload.get("addAnnotations")),
                        ast.asStringList(payload.get("removeAnnotations")));
                if (payload.containsKey("javadoc")) {
                    ast.applyJavadoc(
                            amd,
                            ast.asString(payload.get("javadoc")),
                            Boolean.TRUE.equals(ast.asBoolean(payload.get("markdownJavadoc"))));
                }
                return "MODIFIED annotation member " + memberName + " in @" + ad.getNameAsString();
            }
            case DELETE -> {
                String memberName = Objects.requireNonNull(
                        target.name, "JAVA_ANNOTATION_MEMBER DELETE requires target.name");
                AnnotationMemberDeclaration amd = findAnnotationMember(ad, memberName);
                amd.remove();
                return "DELETED annotation member " + memberName + " in @" + ad.getNameAsString();
            }
            default -> throw new UnsupportedOperationException("Unsupported action: " + op.action);
        }
    }

    private String handleInitializer(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload, String source) {
        MemberContainer owner = resolveMemberContainer(cu, target);
        boolean isStatic = !Boolean.FALSE.equals(ast.asBoolean(payload.get("static")));
        switch (op.action) {
            case CREATE -> {
                InitializerDeclaration id = new InitializerDeclaration(
                        isStatic, ast.parseBlock(ast.asString(payload.getOrDefault("body", "{}"))));
                placementResolver.insertMember(owner.members(), id, op.placement);
                return "CREATED " + (isStatic ? "static " : "instance ") + "initializer in " + owner.label();
            }
            case MODIFY -> {
                int idx = target.index != null ? target.index : 0;
                List<InitializerDeclaration> inits = findInitializers(owner.members(), isStatic);
                if (idx < 0 || idx >= inits.size()) {
                    throw new IllegalStateException("Initializer not found at index " + idx);
                }
                InitializerDeclaration id = inits.get(idx);
                updateBlockBody(source, id::getBody, id::setBody, payload);
                return "MODIFIED initializer in " + owner.label();
            }
            case DELETE -> {
                int idx = target.index != null ? target.index : 0;
                List<InitializerDeclaration> inits = findInitializers(owner.members(), isStatic);
                if (idx < 0 || idx >= inits.size()) {
                    throw new IllegalStateException("Initializer not found at index " + idx);
                }
                inits.get(idx).remove();
                return "DELETED initializer in " + owner.label();
            }
            default -> throw new UnsupportedOperationException("Unsupported action: " + op.action);
        }
    }

    private String handleConstructor(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload, String source) {
        MemberContainer owner = resolveMemberContainer(cu, target);
        String ownerSimpleName = owner.typeDeclaration() != null
                ? owner.typeDeclaration().getNameAsString()
                : owner.label();
        boolean isCompact = Boolean.TRUE.equals(ast.asBoolean(payload.get("compact")));
        switch (op.action) {
            case CREATE -> {
                if (isCompact) {
                    if (!(owner.typeDeclaration() instanceof RecordDeclaration)) {
                        throw new IllegalArgumentException("Compact constructor is only allowed in a record");
                    }
                    boolean compactExists = owner.members().stream()
                            .anyMatch(m -> m instanceof CompactConstructorDeclaration);
                    if (compactExists) {
                        if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifNotExists")))) {
                            return "SKIPPED existing compact constructor in " + owner.label();
                        }
                        throw new IllegalStateException("Compact constructor already exists in " + owner.label());
                    }
                    CompactConstructorDeclaration ccd = new CompactConstructorDeclaration();
                    ccd.setName(ownerSimpleName);
                    ast.setModifiers(ccd, ast.asStringList(payload.get("modifiers")));
                    ast.setAnnotations(ccd, ast.asStringList(payload.get("annotations")));
                    String body = ast.asString(payload.get("body"));
                    ccd.setBody(ast.parseBlock(body != null ? body : "{}"));
                    if (payload.containsKey("javadoc")) {
                        ast.applyJavadoc(
                                ccd,
                                ast.asString(payload.get("javadoc")),
                                Boolean.TRUE.equals(ast.asBoolean(payload.get("markdownJavadoc"))));
                    }
                    placementResolver.insertMember(owner.members(), ccd, op.placement);
                    return "CREATED compact constructor in " + owner.label();
                } else {
                    ConstructorDeclaration cd = new ConstructorDeclaration();
                    cd.setName(ownerSimpleName);
                    ast.setModifiers(cd, ast.asStringList(payload.get("modifiers")));
                    ast.setAnnotations(cd, ast.asStringList(payload.get("annotations")));
                    for (String tp : ast.asStringList(payload.get("typeParameters"))) {
                        cd.getTypeParameters().add(ast.parseTypeParameter(tp));
                    }
                    applyParameterSpecs(cd, ast.convertList(payload.get("parameters"), ParameterSpec.class));
                    for (String ex : ast.asStringList(payload.get("thrownExceptions"))) {
                        cd.addThrownException(ast.parseClassOrInterfaceType(ex));
                    }
                    String sig = ast.callableSignature(cd);
                    boolean exists = owner.members().stream()
                            .anyMatch(m -> m instanceof ConstructorDeclaration existing
                                    && ast.matchesSignatureExact(existing, null, sig));
                    if (exists) {
                        if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifNotExists")))) {
                            return "SKIPPED existing constructor " + sig + " in " + owner.label();
                        }
                        throw new IllegalStateException("Constructor " + sig + " already exists in " + owner.label());
                    }
                    String body = ast.asString(payload.get("body"));
                    cd.setBody(ast.parseBlock(body != null ? body : "{}"));
                    if (payload.containsKey("javadoc")) {
                        ast.applyJavadoc(
                                cd,
                                ast.asString(payload.get("javadoc")),
                                Boolean.TRUE.equals(ast.asBoolean(payload.get("markdownJavadoc"))));
                    }
                    placementResolver.insertMember(owner.members(), cd, op.placement);
                    return "CREATED constructor " + sig + " in " + owner.label();
                }
            }
            case MODIFY -> {
                if (isCompact) {
                    CompactConstructorDeclaration ccd = owner.members().stream()
                            .filter(m -> m instanceof CompactConstructorDeclaration)
                            .map(m -> (CompactConstructorDeclaration) m)
                            .findFirst()
                            .orElseThrow(() -> new IllegalStateException("Compact constructor not found"));
                    ast.updateModifiers(
                            ccd,
                            payload.containsKey("modifiers") ? ast.asStringList(payload.get("modifiers")) : null,
                            ast.asStringList(payload.get("addModifiers")),
                            ast.asStringList(payload.get("removeModifiers")));
                    ast.updateAnnotations(
                            ccd,
                            payload.containsKey("annotations") ? ast.asStringList(payload.get("annotations")) : null,
                            ast.asStringList(payload.get("addAnnotations")),
                            ast.asStringList(payload.get("removeAnnotations")));
                    updateBlockBody(source, ccd::getBody, ccd::setBody, payload);
                    if (payload.containsKey("javadoc")) {
                        ast.applyJavadoc(
                                ccd,
                                ast.asString(payload.get("javadoc")),
                                Boolean.TRUE.equals(ast.asBoolean(payload.get("markdownJavadoc"))));
                    }
                    return "MODIFIED compact constructor in " + owner.label();
                } else {
                    ConstructorDeclaration cd = findConstructor(owner.members(), owner.label(), target.signature);
                    ast.updateModifiers(
                            cd,
                            payload.containsKey("modifiers") ? ast.asStringList(payload.get("modifiers")) : null,
                            ast.asStringList(payload.get("addModifiers")),
                            ast.asStringList(payload.get("removeModifiers")));
                    ast.updateAnnotations(
                            cd,
                            payload.containsKey("annotations") ? ast.asStringList(payload.get("annotations")) : null,
                            ast.asStringList(payload.get("addAnnotations")),
                            ast.asStringList(payload.get("removeAnnotations")));
                    updateTypeParameters(cd.getTypeParameters(), payload);
                    if (payload.containsKey("parameters")) {
                        cd.getParameters().clear();
                        cd.setReceiverParameter(null);
                        applyParameterSpecs(cd, ast.convertList(payload.get("parameters"), ParameterSpec.class));
                    }
                    updateTypeList(
                            cd.getThrownExceptions(), payload,
                            "thrownExceptions", "addThrownExceptions", "removeThrownExceptions",
                            ast::parseClassOrInterfaceType);
                    updateReceiverParameter(cd, payload);
                    updateBlockBody(source, cd::getBody, cd::setBody, payload);
                    if (payload.containsKey("javadoc")) {
                        ast.applyJavadoc(
                                cd,
                                ast.asString(payload.get("javadoc")),
                                Boolean.TRUE.equals(ast.asBoolean(payload.get("markdownJavadoc"))));
                    }
                    return "MODIFIED constructor in " + owner.label();
                }
            }
            case DELETE -> {
                if (isCompact) {
                    boolean removed = owner.members().removeIf(m -> m instanceof CompactConstructorDeclaration);
                    if (!removed) {
                        throw new IllegalStateException("Compact constructor not found");
                    }
                    return "DELETED compact constructor in " + owner.label();
                } else {
                    ConstructorDeclaration cd = findConstructor(owner.members(), owner.label(), target.signature);
                    cd.remove();
                    return "DELETED constructor in " + owner.label();
                }
            }
            default -> throw new UnsupportedOperationException("Unsupported action: " + op.action);
        }
    }

    private String handleMethod(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload, String source) {
        MemberContainer owner = resolveMemberContainer(cu, target);
        switch (op.action) {
            case CREATE -> {
                String name = Objects.requireNonNull(ast.asString(payload.get("name")), "Method requires 'name'");
                String returnType = ast.asString(payload.getOrDefault("returnType", "void"));
                MethodDeclaration md = new MethodDeclaration();
                md.setName(name);
                md.setType(ast.parseType(returnType));
                ast.setModifiers(md, ast.asStringList(payload.get("modifiers")));
                ast.setAnnotations(md, ast.asStringList(payload.get("annotations")));
                for (String tp : ast.asStringList(payload.get("typeParameters"))) {
                    md.getTypeParameters().add(ast.parseTypeParameter(tp));
                }
                applyParameterSpecs(md, ast.convertList(payload.get("parameters"), ParameterSpec.class));
                for (String ex : ast.asStringList(payload.get("thrownExceptions"))) {
                    md.addThrownException(ast.parseClassOrInterfaceType(ex));
                }
                String sig = ast.callableSignature(md);
                boolean exists = owner.members().stream()
                        .anyMatch(m -> m instanceof MethodDeclaration existing
                                && ast.matchesSignatureExact(existing, name, sig));
                if (exists) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifNotExists")))) {
                        return "SKIPPED existing method " + sig + " in " + owner.label();
                    }
                    throw new IllegalStateException("Method " + sig + " already exists in " + owner.label());
                }
                boolean isAbstract = Boolean.TRUE.equals(ast.asBoolean(payload.get("abstract")))
                        || md.hasModifier(Modifier.Keyword.ABSTRACT);
                boolean isNative = md.hasModifier(Modifier.Keyword.NATIVE);
                String body = ast.asString(payload.get("body"));
                boolean interfaceAbstract = owner.typeDeclaration() instanceof ClassOrInterfaceDeclaration coi
                        && coi.isInterface()
                        && body == null
                        && !md.isDefault()
                        && !md.isStatic()
                        && !md.isPrivate();
                if (isAbstract || (isNative && body == null) || interfaceAbstract) {
                    md.removeBody();
                } else {
                    md.setBody(ast.parseBlock(body != null ? body : "{}"));
                }
                if (payload.containsKey("javadoc")) {
                    ast.applyJavadoc(
                            md,
                            ast.asString(payload.get("javadoc")),
                            Boolean.TRUE.equals(ast.asBoolean(payload.get("markdownJavadoc"))));
                }
                placementResolver.insertMember(owner.members(), md, op.placement);
                return "CREATED method " + sig + " in " + owner.label();
            }
            case MODIFY -> {
                MethodDeclaration md = findMethod(owner.members(), owner.label(), target.name, target.signature);
                if (payload.containsKey("newName")) {
                    md.setName(ast.asString(payload.get("newName")));
                }
                if (payload.containsKey("returnType")) {
                    md.setType(ast.parseType(ast.asString(payload.get("returnType"))));
                }
                ast.updateModifiers(
                        md,
                        payload.containsKey("modifiers") ? ast.asStringList(payload.get("modifiers")) : null,
                        ast.asStringList(payload.get("addModifiers")),
                        ast.asStringList(payload.get("removeModifiers")));
                ast.updateAnnotations(
                        md,
                        payload.containsKey("annotations") ? ast.asStringList(payload.get("annotations")) : null,
                        ast.asStringList(payload.get("addAnnotations")),
                        ast.asStringList(payload.get("removeAnnotations")));
                updateTypeParameters(md.getTypeParameters(), payload);
                if (payload.containsKey("parameters")) {
                    md.getParameters().clear();
                    md.setReceiverParameter(null);
                    applyParameterSpecs(md, ast.convertList(payload.get("parameters"), ParameterSpec.class));
                }
                updateTypeList(
                        md.getThrownExceptions(), payload,
                        "thrownExceptions", "addThrownExceptions", "removeThrownExceptions",
                        ast::parseClassOrInterfaceType);
                updateReceiverParameter(md, payload);
                if (Boolean.TRUE.equals(ast.asBoolean(payload.get("removeBody")))) {
                    md.removeBody();
                } else if (payload.containsKey("body") || payload.containsKey("bodyReplacements")) {
                    BlockStmt currentBody = md.getBody().orElseGet(BlockStmt::new);
                    updateBlockBody(source, () -> currentBody, md::setBody, payload);
                }
                if (payload.containsKey("javadoc")) {
                    ast.applyJavadoc(
                            md,
                            ast.asString(payload.get("javadoc")),
                            Boolean.TRUE.equals(ast.asBoolean(payload.get("markdownJavadoc"))));
                }
                return "MODIFIED method " + ast.callableSignature(md) + " in " + owner.label();
            }
            case DELETE -> {
                MethodDeclaration md = findMethod(owner.members(), owner.label(), target.name, target.signature);
                String sig = ast.callableSignature(md);
                md.remove();
                return "DELETED method " + sig + " in " + owner.label();
            }
            default -> throw new UnsupportedOperationException("Unsupported action: " + op.action);
        }
    }

    private void applyParameterSpecs(CallableDeclaration<?> callable, List<ParameterSpec> specs) {
        for (ParameterSpec ps : specs) {
            if (ps.receiver) {
                callable.setReceiverParameter(ast.buildReceiverParameter(ps));
            } else {
                callable.getParameters().add(ast.buildParameter(ps));
            }
        }
    }

    private String handleParameter(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        MemberContainer owner = resolveMemberContainer(cu, target);
        CallableDeclaration<?> callable = findCallable(owner, target.name, target.signature);
        NodeList<Parameter> params = callable.getParameters();
        switch (op.action) {
            case CREATE -> {
                ParameterSpec spec = ast.convertPayload(payload, ParameterSpec.class);
                if (spec.receiver) {
                    if (callable.getReceiverParameter().isPresent()
                            && Boolean.TRUE.equals(ast.asBoolean(payload.get("ifNotExists")))) {
                        return "SKIPPED existing receiver parameter in " + ast.callableSignature(callable);
                    }
                    callable.setReceiverParameter(ast.buildReceiverParameter(spec));
                    return "CREATED receiver parameter in " + ast.callableSignature(callable);
                }
                boolean exists = params.stream().anyMatch(p -> p.getNameAsString().equals(spec.name));
                if (exists) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifNotExists")))) {
                        return "SKIPPED existing parameter " + spec.name + " in " + ast.callableSignature(callable);
                    }
                    throw new IllegalStateException(
                            "Parameter '" + spec.name + "' already exists in " + ast.callableSignature(callable));
                }
                Parameter p = ast.buildParameter(spec);
                placementResolver.insertByName(params, p, op.placement, Parameter::getNameAsString);
                return "CREATED parameter " + p.getNameAsString() + " in " + ast.callableSignature(callable);
            }
            case MODIFY -> {
                if (Boolean.TRUE.equals(ast.asBoolean(payload.get("receiver")))) {
                    ReceiverParameter rp = callable.getReceiverParameter()
                            .orElseThrow(() -> new IllegalStateException("Receiver parameter not found"));
                    if (payload.containsKey("type")) {
                        rp.setType(ast.parseType(ast.asString(payload.get("type"))));
                    }
                    if (payload.containsKey("newName")) {
                        rp.setName(ast.buildQualifiedName(ast.asString(payload.get("newName"))));
                    }
                    ast.updateAnnotations(
                            rp,
                            payload.containsKey("annotations") ? ast.asStringList(payload.get("annotations")) : null,
                            ast.asStringList(payload.get("addAnnotations")),
                            ast.asStringList(payload.get("removeAnnotations")));
                    return "MODIFIED receiver parameter in " + ast.callableSignature(callable);
                }
                String pName = target.parameterName != null ? target.parameterName : ast.asString(payload.get("targetName"));
                Parameter p = findParameter(params, pName, target.index);
                modifyParameterNode(p, payload);
                return "MODIFIED parameter " + p.getNameAsString() + " in " + ast.callableSignature(callable);
            }
            case DELETE -> {
                if (Boolean.TRUE.equals(ast.asBoolean(payload.get("receiver")))) {
                    if (callable.getReceiverParameter().isEmpty()) {
                        throw new IllegalStateException("Receiver parameter not found");
                    }
                    callable.setReceiverParameter(null);
                    return "DELETED receiver parameter in " + ast.callableSignature(callable);
                }
                String pName = target.parameterName != null ? target.parameterName : ast.asString(payload.get("targetName"));
                Parameter p = findParameter(params, pName, target.index);
                params.remove(p);
                return "DELETED parameter " + p.getNameAsString() + " in " + ast.callableSignature(callable);
            }
            default -> throw new UnsupportedOperationException("Unsupported action: " + op.action);
        }
    }

    private TypeDeclaration<?> buildTypeDeclaration(Map<String, Object> payload) {
        if (payload.containsKey("rawCode")) {
            String rawCode = ast.asString(payload.get("rawCode"));
            CompilationUnit tmp = ast.parseCompilationUnit(rawCode, "rawType");
            return tmp.getTypes().stream().findFirst().orElseThrow();
        }
        String kindStr = ast.asString(payload.getOrDefault("kind", "CLASS")).toUpperCase(Locale.ROOT);
        JavaTypeKind kind = JavaTypeKind.valueOf(kindStr);
        String name = Objects.requireNonNull(ast.asString(payload.get("name")), "JAVA_TYPE requires 'name'");
        TypeDeclaration<?> td;
        switch (kind) {
            case CLASS, INTERFACE -> {
                ClassOrInterfaceDeclaration coi = new ClassOrInterfaceDeclaration();
                coi.setInterface(kind == JavaTypeKind.INTERFACE);
                coi.setName(name);
                for (String tp : ast.asStringList(payload.get("typeParameters"))) {
                    coi.getTypeParameters().add(ast.parseTypeParameter(tp));
                }
                for (String ext : ast.asStringList(payload.get("extendsTypes"))) {
                    coi.getExtendedTypes().add(ast.parseClassOrInterfaceType(ext));
                }
                for (String imp : ast.asStringList(payload.get("implementsTypes"))) {
                    coi.getImplementedTypes().add(ast.parseClassOrInterfaceType(imp));
                }
                for (String perm : ast.asStringList(payload.get("permitsTypes"))) {
                    coi.getPermittedTypes().add(ast.parseClassOrInterfaceType(perm));
                }
                td = coi;
            }
            case RECORD -> {
                RecordDeclaration rd = new RecordDeclaration();
                rd.setName(name);
                for (String tp : ast.asStringList(payload.get("typeParameters"))) {
                    rd.getTypeParameters().add(ast.parseTypeParameter(tp));
                }
                for (ParameterSpec rc : ast.convertList(payload.get("recordComponents"), ParameterSpec.class)) {
                    rd.getParameters().add(ast.buildParameter(rc));
                }
                for (String imp : ast.asStringList(payload.get("implementsTypes"))) {
                    rd.getImplementedTypes().add(ast.parseClassOrInterfaceType(imp));
                }
                td = rd;
            }
            case ENUM -> {
                EnumDeclaration ed = new EnumDeclaration();
                ed.setName(name);
                for (String imp : ast.asStringList(payload.get("implementsTypes"))) {
                    ed.getImplementedTypes().add(ast.parseClassOrInterfaceType(imp));
                }
                for (EnumConstantSpec ec : ast.convertList(payload.get("enumConstants"), EnumConstantSpec.class)) {
                    ed.getEntries().add(ast.buildEnumConstant(ec));
                }
                td = ed;
            }
            case ANNOTATION -> {
                AnnotationDeclaration ad = new AnnotationDeclaration();
                ad.setName(name);
                td = ad;
            }
            default -> throw new IllegalArgumentException("Unsupported type kind: " + kind);
        }
        ast.setModifiers(td, ast.asStringList(payload.get("modifiers")));
        ast.setAnnotations(td, ast.asStringList(payload.get("annotations")));
        if (payload.containsKey("javadoc")) {
            ast.applyJavadoc(
                    td,
                    ast.asString(payload.get("javadoc")),
                    Boolean.TRUE.equals(ast.asBoolean(payload.get("markdownJavadoc"))));
        }
        for (MemberSpec m : ast.convertList(payload.get("members"), MemberSpec.class)) {
            td.getMembers().add(buildMemberFromSpec(td, m));
        }
        ast.validateJavaTypeConstraints(td);
        return td;
    }

    private BodyDeclaration<?> buildMemberFromSpec(TypeDeclaration<?> owner, MemberSpec m) {
        if (m.rawCode != null && !m.rawCode.isBlank()) {
            return ast.parseBodyDeclaration(m.rawCode);
        }
        String mt = Objects.requireNonNull(m.memberType, "MemberSpec requires memberType").toUpperCase(Locale.ROOT);
        boolean mdJavadoc = Boolean.TRUE.equals(m.markdownJavadoc);
        switch (mt) {
            case "FIELD" -> {
                VariableDeclarator vd = new VariableDeclarator(ast.parseType(m.type), m.name);
                if (m.initializer != null && !m.initializer.isBlank()) {
                    vd.setInitializer(ast.parseInitializerExpression(m.initializer));
                }
                FieldDeclaration fd = new FieldDeclaration(new NodeList<>(), vd);
                if (m.modifiers != null) {
                    ast.setModifiers(fd, m.modifiers);
                }
                if (m.annotations != null) {
                    ast.setAnnotations(fd, m.annotations);
                }
                if (m.javadoc != null) {
                    ast.applyJavadoc(fd, m.javadoc, mdJavadoc);
                }
                return fd;
            }
            case "ANNOTATION_MEMBER" -> {
                AnnotationMemberDeclaration amd = new AnnotationMemberDeclaration();
                amd.setType(ast.parseType(m.type));
                amd.setName(m.name);
                if (m.modifiers != null) {
                    ast.setModifiers(amd, m.modifiers);
                }
                if (m.annotations != null) {
                    ast.setAnnotations(amd, m.annotations);
                }
                if (m.defaultValue != null && !m.defaultValue.isBlank()) {
                    amd.setDefaultValue(ast.parseInitializerExpression(m.defaultValue));
                }
                if (m.javadoc != null) {
                    ast.applyJavadoc(amd, m.javadoc, mdJavadoc);
                }
                return amd;
            }
            case "INITIALIZER" -> {
                boolean isStatic = !Boolean.FALSE.equals(m.staticInitializer);
                return new InitializerDeclaration(isStatic, ast.parseBlock(m.body != null ? m.body : "{}"));
            }
            case "COMPACT_CONSTRUCTOR" -> {
                CompactConstructorDeclaration ccd = new CompactConstructorDeclaration();
                ccd.setName(owner.getNameAsString());
                if (m.modifiers != null) {
                    ast.setModifiers(ccd, m.modifiers);
                }
                if (m.annotations != null) {
                    ast.setAnnotations(ccd, m.annotations);
                }
                ccd.setBody(ast.parseBlock(m.body != null ? m.body : "{}"));
                if (m.javadoc != null) {
                    ast.applyJavadoc(ccd, m.javadoc, mdJavadoc);
                }
                return ccd;
            }
            case "CONSTRUCTOR" -> {
                ConstructorDeclaration cd = new ConstructorDeclaration();
                cd.setName(owner.getNameAsString());
                if (m.modifiers != null) {
                    ast.setModifiers(cd, m.modifiers);
                }
                if (m.annotations != null) {
                    ast.setAnnotations(cd, m.annotations);
                }
                if (m.typeParameters != null) {
                    m.typeParameters.forEach(tp -> cd.getTypeParameters().add(ast.parseTypeParameter(tp)));
                }
                if (m.parameters != null) {
                    applyParameterSpecs(cd, m.parameters);
                }
                if (m.thrownExceptions != null) {
                    m.thrownExceptions.forEach(ex -> cd.addThrownException(ast.parseClassOrInterfaceType(ex)));
                }
                cd.setBody(ast.parseBlock(m.body != null ? m.body : "{}"));
                if (m.javadoc != null) {
                    ast.applyJavadoc(cd, m.javadoc, mdJavadoc);
                }
                return cd;
            }
            case "METHOD" -> {
                MethodDeclaration md = new MethodDeclaration();
                md.setName(m.name);
                md.setType(ast.parseType(m.returnType != null ? m.returnType : "void"));
                if (m.modifiers != null) {
                    ast.setModifiers(md, m.modifiers);
                }
                if (m.annotations != null) {
                    ast.setAnnotations(md, m.annotations);
                }
                if (m.typeParameters != null) {
                    m.typeParameters.forEach(tp -> md.getTypeParameters().add(ast.parseTypeParameter(tp)));
                }
                if (m.parameters != null) {
                    applyParameterSpecs(md, m.parameters);
                }
                if (m.thrownExceptions != null) {
                    m.thrownExceptions.forEach(ex -> md.addThrownException(ast.parseClassOrInterfaceType(ex)));
                }
                boolean isInterfaceAbstract = owner instanceof ClassOrInterfaceDeclaration coi
                        && coi.isInterface()
                        && m.body == null
                        && !md.isDefault()
                        && !md.isStatic()
                        && !md.isPrivate();
                boolean isNative = md.hasModifier(Modifier.Keyword.NATIVE) && m.body == null;
                if (Boolean.TRUE.equals(m.isAbstract)
                        || md.hasModifier(Modifier.Keyword.ABSTRACT)
                        || isNative
                        || isInterfaceAbstract) {
                    md.removeBody();
                } else {
                    md.setBody(ast.parseBlock(m.body != null ? m.body : "{}"));
                }
                if (m.javadoc != null) {
                    ast.applyJavadoc(md, m.javadoc, mdJavadoc);
                }
                return md;
            }
            case "NESTED_TYPE" -> {
                Map<String, Object> nestedMap = new LinkedHashMap<>();
                nestedMap.put("kind", m.kind != null ? m.kind.name() : "CLASS");
                nestedMap.put("name", m.name);
                nestedMap.put("modifiers", m.modifiers);
                nestedMap.put("annotations", m.annotations);
                nestedMap.put("typeParameters", m.typeParameters);
                nestedMap.put("extendsTypes", m.extendsTypes);
                nestedMap.put("implementsTypes", m.implementsTypes);
                nestedMap.put("permitsTypes", m.permitsTypes);
                nestedMap.put("recordComponents", m.recordComponents);
                nestedMap.put("enumConstants", m.enumConstants);
                nestedMap.put("members", m.members);
                nestedMap.put("javadoc", m.javadoc);
                nestedMap.put("markdownJavadoc", m.markdownJavadoc);
                return buildTypeDeclaration(nestedMap);
            }
            default -> throw new IllegalArgumentException("Unknown memberType: " + m.memberType);
        }
    }

    private void modifyTypeDeclaration(TypeDeclaration<?> td, Map<String, Object> payload) {
        if (payload.containsKey("newName")) {
            String newName = ast.asString(payload.get("newName"));
            td.setName(newName);
            td.getMembers().forEach(m -> {
                if (m instanceof ConstructorDeclaration cd) {
                    cd.setName(newName);
                }
                if (m instanceof CompactConstructorDeclaration ccd) {
                    ccd.setName(newName);
                }
            });
        }
        ast.updateModifiers(
                td,
                payload.containsKey("modifiers") ? ast.asStringList(payload.get("modifiers")) : null,
                ast.asStringList(payload.get("addModifiers")),
                ast.asStringList(payload.get("removeModifiers")));
        ast.updateAnnotations(
                td,
                payload.containsKey("annotations") ? ast.asStringList(payload.get("annotations")) : null,
                ast.asStringList(payload.get("addAnnotations")),
                ast.asStringList(payload.get("removeAnnotations")));
        if (td instanceof ClassOrInterfaceDeclaration coi) {
            updateTypeList(coi.getExtendedTypes(), payload, "extendsTypes", "addExtendsTypes", "removeExtendsTypes", ast::parseClassOrInterfaceType);
            updateTypeList(coi.getImplementedTypes(), payload, "implementsTypes", "addImplementsTypes", "removeImplementsTypes", ast::parseClassOrInterfaceType);
            updateTypeList(coi.getPermittedTypes(), payload, "permitsTypes", "addPermitsTypes", "removePermitsTypes", ast::parseClassOrInterfaceType);
            updateTypeParameters(coi.getTypeParameters(), payload);
        } else if (td instanceof RecordDeclaration rd) {
            updateTypeList(rd.getImplementedTypes(), payload, "implementsTypes", "addImplementsTypes", "removeImplementsTypes", ast::parseClassOrInterfaceType);
            updateTypeParameters(rd.getTypeParameters(), payload);
        } else if (td instanceof EnumDeclaration ed) {
            updateTypeList(ed.getImplementedTypes(), payload, "implementsTypes", "addImplementsTypes", "removeImplementsTypes", ast::parseClassOrInterfaceType);
        }
        if (payload.containsKey("javadoc")) {
            ast.applyJavadoc(
                    td,
                    ast.asString(payload.get("javadoc")),
                    Boolean.TRUE.equals(ast.asBoolean(payload.get("markdownJavadoc"))));
        }
    }

    private <T extends ReferenceType> void updateTypeList(
            NodeList<T> list,
            Map<String, Object> payload,
            String fullKey,
            String addKey,
            String removeKey,
            Function<String, ? extends T> parser) {
        if (payload.containsKey(fullKey)) {
            list.clear();
            ast.asStringList(payload.get(fullKey)).forEach(t -> list.add(parser.apply(t)));
            return;
        }
        if (payload.containsKey(removeKey)) {
            Set<String> toRemove = new HashSet<>();
            for (String rm : ast.asStringList(payload.get(removeKey))) {
                toRemove.add(ast.normalizeSig(parser.apply(rm).asString()));
            }
            list.removeIf(t -> toRemove.contains(ast.normalizeSig(t.asString()))
                    || (t instanceof ClassOrInterfaceType cit && toRemove.contains(cit.getNameAsString())));
        }
        if (payload.containsKey(addKey)) {
            for (String add : ast.asStringList(payload.get(addKey))) {
                T parsed = parser.apply(add);
                String norm = ast.normalizeSig(parsed.asString());
                boolean exists = list.stream().anyMatch(t -> ast.normalizeSig(t.asString()).equals(norm));
                if (!exists) {
                    list.add(parsed);
                }
            }
        }
    }

    private void updateTypeParameters(NodeList<TypeParameter> list, Map<String, Object> payload) {
        if (payload.containsKey("typeParameters")) {
            list.clear();
            ast.asStringList(payload.get("typeParameters")).forEach(tp -> list.add(ast.parseTypeParameter(tp)));
            return;
        }
        if (payload.containsKey("removeTypeParameters")) {
            Set<String> rmNames = new HashSet<>(ast.asStringList(payload.get("removeTypeParameters")));
            list.removeIf(tp -> rmNames.contains(tp.getNameAsString()));
        }
        if (payload.containsKey("addTypeParameters")) {
            for (String add : ast.asStringList(payload.get("addTypeParameters"))) {
                TypeParameter parsed = ast.parseTypeParameter(add);
                boolean exists = list.stream().anyMatch(tp -> tp.getNameAsString().equals(parsed.getNameAsString()));
                if (!exists) {
                    list.add(parsed);
                }
            }
        }
    }

    private void updateReceiverParameter(CallableDeclaration<?> callable, Map<String, Object> payload) {
        if (Boolean.TRUE.equals(ast.asBoolean(payload.get("removeReceiverParameter")))) {
            callable.setReceiverParameter(null);
            return;
        }
        Object rawRp = payload.get("receiverParameter");
        if (rawRp instanceof Map<?, ?>) {
            @SuppressWarnings("unchecked")
            ParameterSpec spec = ast.convertPayload((Map<String, Object>) rawRp, ParameterSpec.class);
            callable.setReceiverParameter(ast.buildReceiverParameter(spec));
        }
    }

    private void modifyParameterNode(Parameter p, Map<String, Object> payload) {
        if (payload.containsKey("newName")) {
            p.setName(ast.asString(payload.get("newName")));
        }
        if (payload.containsKey("type")) {
            p.setType(ast.parseType(ast.asString(payload.get("type"))));
        }
        if (payload.containsKey("varArgs")) {
            p.setVarArgs(Boolean.TRUE.equals(ast.asBoolean(payload.get("varArgs"))));
        }
        if (payload.containsKey("varArgsAnnotations")) {
            NodeList<AnnotationExpr> anns = new NodeList<>();
            for (String a : ast.asStringList(payload.get("varArgsAnnotations"))) {
                anns.add(ast.parseAnnotation(a));
            }
            p.setVarArgsAnnotations(anns);
        }
        if (payload.containsKey("finalModifier")) {
            boolean isFinal = Boolean.TRUE.equals(ast.asBoolean(payload.get("finalModifier")));
            if (isFinal && !p.isFinal()) {
                p.addModifier(Modifier.Keyword.FINAL);
            }
            if (!isFinal) {
                p.removeModifier(Modifier.Keyword.FINAL);
            }
        }
        ast.updateAnnotations(
                p,
                payload.containsKey("annotations") ? ast.asStringList(payload.get("annotations")) : null,
                ast.asStringList(payload.get("addAnnotations")),
                ast.asStringList(payload.get("removeAnnotations")));
    }

    private void updateBlockBody(
            String originalSource, Supplier<BlockStmt> getter, Consumer<BlockStmt> setter, Map<String, Object> payload) {
        if (payload.containsKey("body")) {
            setter.accept(ast.parseBlock(ast.asString(payload.get("body"))));
        } else if (payload.containsKey("bodyReplacements")) {
            BlockStmt block = getter.get();
            String current = block.getRange()
                    .filter(r -> originalSource != null)
                    .map(r -> extractByRange(originalSource, r, block))
                    .orElseGet(() -> formattingSupport.getPrinter().print(block));
            List<TextReplacement> reps = ast.convertList(payload.get("bodyReplacements"), TextReplacement.class);
            String updated = ast.applyReplacements(current, reps);
            setter.accept(ast.parseBlock(updated));
        }
    }

    private String extractByRange(String source, Range range, BlockStmt fallbackBlock) {
        try {
            String[] lines = source.split("\n", -1);
            int bLine = range.begin.line - 1;
            int eLine = range.end.line - 1;
            if (bLine < 0 || eLine >= lines.length) {
                return formattingSupport.getPrinter().print(fallbackBlock);
            }
            if (bLine == eLine) {
                return lines[bLine].substring(range.begin.column - 1, range.end.column);
            }
            StringBuilder sb = new StringBuilder();
            sb.append(lines[bLine].substring(range.begin.column - 1)).append("\n");
            for (int i = bLine + 1; i < eLine; i++) {
                sb.append(lines[i]).append("\n");
            }
            sb.append(lines[eLine], 0, range.end.column);
            return sb.toString();
        } catch (RuntimeException e) {
            return formattingSupport.getPrinter().print(fallbackBlock);
        }
    }

    public MemberContainer resolveMemberContainerPublic(CompilationUnit cu, TargetSpec target) {
        return resolveMemberContainer(cu, target);
    }

    public TypeDeclaration<?> resolveTypePublic(CompilationUnit cu, String enclosingType) {
        return resolveType(cu, enclosingType);
    }

    public FieldDeclaration findFieldPublic(TypeDeclaration<?> owner, String fieldName) {
        return findField(owner.getMembers(), owner.getNameAsString(), fieldName);
    }

    public MethodDeclaration findMethodPublic(TypeDeclaration<?> owner, String name, String signature) {
        return findMethod(owner.getMembers(), owner.getNameAsString(), name, signature);
    }

    public ConstructorDeclaration findConstructorPublic(TypeDeclaration<?> owner, String signature) {
        return findConstructor(owner.getMembers(), owner.getNameAsString(), signature);
    }

    public List<InitializerDeclaration> findInitializersPublic(TypeDeclaration<?> owner, boolean isStatic) {
        return findInitializers(owner.getMembers(), isStatic);
    }

    public FieldDeclaration findFieldPublic(MemberContainer owner, String fieldName) {
        return findField(owner.members(), owner.label(), fieldName);
    }

    public MethodDeclaration findMethodPublic(MemberContainer owner, String name, String signature) {
        return findMethod(owner.members(), owner.label(), name, signature);
    }

    public ConstructorDeclaration findConstructorPublic(MemberContainer owner, String signature) {
        return findConstructor(owner.members(), owner.label(), signature);
    }

    public List<InitializerDeclaration> findInitializersPublic(MemberContainer owner, boolean isStatic) {
        return findInitializers(owner.members(), isStatic);
    }

    private MemberContainer resolveMemberContainer(CompilationUnit cu, TargetSpec target) {
        TypeDeclaration<?> base = resolveType(cu, target.enclosingType);
        MemberContainer current = new MemberContainer(base.getNameAsString(), base, base.getMembers());
        if (target.enumConstant != null && !target.enumConstant.isBlank()) {
            if (!(base instanceof EnumDeclaration ed)) {
                throw new IllegalArgumentException(base.getNameAsString() + " is not an enum");
            }
            EnumConstantDeclaration ec = ed.getEntries().stream()
                    .filter(e -> e.getNameAsString().equals(target.enumConstant))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("Enum constant not found: " + target.enumConstant));
            current = new MemberContainer(base.getNameAsString() + "." + ec.getNameAsString(), null, ec.getClassBody());
        }
        if (target.localType != null && !target.localType.isBlank()) {
            TypeDeclaration<?> localTd = findLocalTypeInMembers(current.members(), target.localType);
            current = new MemberContainer(
                    current.label() + "." + localTd.getNameAsString(), localTd, localTd.getMembers());
        }
        if (target.anonymousClassIndex != null) {
            List<NodeList<BodyDeclaration<?>>> anonBodies = new ArrayList<>();
            for (BodyDeclaration<?> member : current.members()) {
                member.findAll(ObjectCreationExpr.class).stream()
                        .filter(oce -> oce.getAnonymousClassBody().isPresent())
                        .forEach(oce -> anonBodies.add(oce.getAnonymousClassBody().get()));
            }
            int idx = target.anonymousClassIndex;
            if (idx < 0 || idx >= anonBodies.size()) {
                throw new IllegalStateException(
                        "Anonymous class index " + idx + " out of bounds (found=" + anonBodies.size() + ")");
            }
            current = new MemberContainer(current.label() + "$anon[" + idx + "]", null, anonBodies.get(idx));
        }
        return current;
    }

    private TypeDeclaration<?> findLocalTypeInMembers(NodeList<BodyDeclaration<?>> members, String localTypeName) {
        for (BodyDeclaration<?> member : members) {
            for (TypeDeclaration<?> td : member.findAll(TypeDeclaration.class)) {
                boolean isDirectLocal = td.getParentNode().map(p -> p instanceof Statement).orElse(false);
                if (isDirectLocal && td.getNameAsString().equals(localTypeName)) {
                    return td;
                }
            }
        }
        throw new IllegalStateException("Local type not found: " + localTypeName);
    }

    private List<InitializerDeclaration> findInitializers(NodeList<BodyDeclaration<?>> members, boolean isStatic) {
        return members.stream()
                .filter(m -> m instanceof InitializerDeclaration id && id.isStatic() == isStatic)
                .map(m -> (InitializerDeclaration) m)
                .toList();
    }

    private TypeDeclaration<?> resolveType(CompilationUnit cu, String enclosingType) {
        if (enclosingType == null || enclosingType.isBlank()) {
            return cu.getPrimaryType().orElseGet(() -> cu.getTypes().stream().findFirst()
                    .orElseThrow(() -> new IllegalStateException("CompilationUnit contains no types")));
        }
        if ("<compact>".equals(enclosingType)) {
            return cu.getTypes().stream()
                    .filter(t -> t instanceof ClassOrInterfaceDeclaration coi && coi.isCompact())
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("Compact class not found in compilation unit"));
        }
        String[] parts = enclosingType.split("\\.");
        TypeDeclaration<?> current = cu.getTypes().stream()
                .filter(t -> t.getNameAsString().equals(parts[0]))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Top-level type not found: " + parts[0]));
        for (int i = 1; i < parts.length; i++) {
            String seg = parts[i];
            current = current.getMembers().stream()
                    .filter(m -> m instanceof TypeDeclaration<?> td && td.getNameAsString().equals(seg))
                    .map(m -> (TypeDeclaration<?>) m)
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("Nested type not found: " + seg));
        }
        return current;
    }

    private TypeDeclaration<?> resolveTargetTypeForModifyOrDelete(CompilationUnit cu, TargetSpec target) {
        if (target.localType != null && !target.localType.isBlank()) {
            return resolveMemberContainer(cu, target).typeDeclaration();
        }
        if (target.enclosingType != null && !target.enclosingType.isBlank()) {
            TypeDeclaration<?> enc = resolveType(cu, target.enclosingType);
            if (target.name == null || target.name.isBlank() || enc.getNameAsString().equals(target.name)) {
                return enc;
            }
            return enc.getMembers().stream()
                    .filter(m -> m instanceof TypeDeclaration<?> td && td.getNameAsString().equals(target.name))
                    .map(m -> (TypeDeclaration<?>) m)
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("Nested type not found: " + target.name));
        }
        if (target.name != null && !target.name.isBlank()) {
            return cu.getTypes().stream()
                    .filter(t -> t.getNameAsString().equals(target.name))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("Type not found: " + target.name));
        }
        return resolveType(cu, null);
    }

    private boolean hasField(NodeList<BodyDeclaration<?>> members, String fieldName) {
        return members.stream()
                .anyMatch(m -> m instanceof FieldDeclaration fd
                        && fd.getVariables().stream().anyMatch(v -> v.getNameAsString().equals(fieldName)));
    }

    private FieldDeclaration findField(NodeList<BodyDeclaration<?>> members, String ownerLabel, String fieldName) {
        return members.stream()
                .filter(m -> m instanceof FieldDeclaration fd
                        && fd.getVariables().stream().anyMatch(v -> v.getNameAsString().equals(fieldName)))
                .map(m -> (FieldDeclaration) m)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Field '" + fieldName + "' not found in " + ownerLabel));
    }

    private AnnotationMemberDeclaration findAnnotationMember(AnnotationDeclaration ad, String name) {
        return ad.getMembers().stream()
                .filter(m -> m instanceof AnnotationMemberDeclaration amd && amd.getNameAsString().equals(name))
                .map(m -> (AnnotationMemberDeclaration) m)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Annotation member not found: " + name));
    }

    private MethodDeclaration findMethod(
            NodeList<BodyDeclaration<?>> members, String ownerLabel, String name, String signature) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Method target requires 'name'");
        }
        List<MethodDeclaration> exact = members.stream()
                .filter(m -> m instanceof MethodDeclaration md && ast.matchesSignatureExact(md, name, signature))
                .map(m -> (MethodDeclaration) m)
                .toList();
        List<MethodDeclaration> matches = !exact.isEmpty()
                ? exact
                : members.stream()
                .filter(m -> m instanceof MethodDeclaration md && ast.matchesSignature(md, name, signature))
                .map(m -> (MethodDeclaration) m)
                .toList();
        if (matches.isEmpty()) {
            throw new IllegalStateException("Method '" + name + "' not found in " + ownerLabel);
        }
        if (matches.size() > 1) {
            throw new IllegalStateException(
                    "Ambiguous overloaded method '" + name + "' in " + ownerLabel + "; specify target.signature");
        }
        return matches.get(0);
    }

    private ConstructorDeclaration findConstructor(
            NodeList<BodyDeclaration<?>> members, String ownerLabel, String signature) {
        List<ConstructorDeclaration> exact = members.stream()
                .filter(m -> m instanceof ConstructorDeclaration cd && ast.matchesSignatureExact(cd, null, signature))
                .map(m -> (ConstructorDeclaration) m)
                .toList();
        List<ConstructorDeclaration> matches = !exact.isEmpty()
                ? exact
                : members.stream()
                .filter(m -> m instanceof ConstructorDeclaration cd
                        && ast.matchesSignature(cd, null, signature))
                .map(m -> (ConstructorDeclaration) m)
                .toList();
        if (matches.isEmpty()) {
            throw new IllegalStateException("Constructor not found in " + ownerLabel);
        }
        if (matches.size() > 1) {
            throw new IllegalStateException(
                    "Ambiguous overloaded constructor in " + ownerLabel + "; specify target.signature");
        }
        return matches.get(0);
    }

    private CallableDeclaration<?> findCallable(MemberContainer owner, String name, String signature) {
        String simpleName = owner.typeDeclaration() != null ? owner.typeDeclaration().getNameAsString() : null;
        if (name == null || name.isBlank() || "<init>".equals(name) || (simpleName != null && name.equals(simpleName))) {
            List<ConstructorDeclaration> exact = owner.members().stream()
                    .filter(m -> m instanceof ConstructorDeclaration cd
                            && ast.matchesSignatureExact(cd, null, signature))
                    .map(m -> (ConstructorDeclaration) m)
                    .toList();
            List<ConstructorDeclaration> ctors = !exact.isEmpty()
                    ? exact
                    : owner.members().stream()
                    .filter(m -> m instanceof ConstructorDeclaration cd
                            && ast.matchesSignature(cd, null, signature))
                    .map(m -> (ConstructorDeclaration) m)
                    .toList();
            if (!ctors.isEmpty()) {
                if (ctors.size() > 1) {
                    throw new IllegalStateException("Ambiguous constructor; specify signature");
                }
                return ctors.get(0);
            }
        }
        return findMethod(owner.members(), owner.label(), name, signature);
    }

    private Parameter findParameter(NodeList<Parameter> params, String paramName, Integer index) {
        if (paramName != null && !paramName.isBlank()) {
            return params.stream()
                    .filter(p -> p.getNameAsString().equals(paramName))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("Parameter not found: " + paramName));
        }
        if (index != null && index >= 0 && index < params.size()) {
            return params.get(index);
        }
        throw new IllegalArgumentException("Specify parameterName or valid index");
    }

    private String typeKindLabel(TypeDeclaration<?> td) {
        if (td instanceof RecordDeclaration) {
            return "record";
        }
        if (td instanceof EnumDeclaration) {
            return "enum";
        }
        if (td instanceof AnnotationDeclaration) {
            return "@interface";
        }
        if (td instanceof ClassOrInterfaceDeclaration coi) {
            return coi.isInterface() ? "interface" : "class";
        }
        return "type";
    }

    private String handleLocalVariable(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        MemberContainer owner = resolveMemberContainer(cu, target);
        BlockStmt body = resolveCallableOrInitializerBody(owner, target, payload);
        if (op.action == ActionType.CREATE) {
            String type = Objects.requireNonNull(
                    ast.asString(payload.get("type")), "JAVA_LOCAL_VARIABLE CREATE requires payload.type");
            String name = Objects.requireNonNull(
                    ast.asString(payload.get("name")), "JAVA_LOCAL_VARIABLE CREATE requires payload.name");
            VariableDeclarator vd = new VariableDeclarator(ast.parseType(type), name);
            String init = ast.asString(payload.get("initializer"));
            if (init != null && !init.isBlank()) {
                vd.setInitializer(ast.parseInitializerExpression(init));
            }
            VariableDeclarationExpr vde = new VariableDeclarationExpr(vd);
            if (Boolean.TRUE.equals(ast.asBoolean(payload.get("finalModifier")))) {
                vde.addModifier(Modifier.Keyword.FINAL);
            }
            ast.setAnnotations(vde, ast.asStringList(payload.get("annotations")));
            insertStatementIntoBody(body, new ExpressionStmt(vde), op.placement, target.statementMatch);
            return "CREATED local variable " + name;
        }
        String varName = target.variableName != null ? target.variableName : ast.asString(payload.get("targetName"));
        if (varName == null || varName.isBlank()) {
            throw new IllegalArgumentException(
                    "JAVA_LOCAL_VARIABLE requires target.variableName or payload.targetName");
        }
        List<VariableDeclarator> candidates = body.findAll(VariableDeclarator.class).stream()
                .filter(v -> v.getNameAsString().equals(varName))
                .filter(v -> target.statementMatch == null
                        || target.statementMatch.isBlank()
                        || v.findAncestor(Statement.class)
                        .map(s -> s.toString().contains(target.statementMatch))
                        .orElse(false))
                .toList();
        if (candidates.isEmpty()) {
            throw new IllegalStateException("Local variable '" + varName + "' not found");
        }
        int idx = target.index != null ? target.index : 0;
        if (idx < 0 || idx >= candidates.size()) {
            throw new IllegalStateException(
                    "Local variable '" + varName + "' index " + idx + " out of bounds (matches=" + candidates.size() + ")");
        }
        VariableDeclarator vd = candidates.get(idx);
        if (op.action == ActionType.DELETE) {
            VariableDeclarationExpr vde = vd.findAncestor(VariableDeclarationExpr.class).orElse(null);
            if (vde != null && vde.getVariables().size() == 1) {
                vde.findAncestor(ExpressionStmt.class).ifPresentOrElse(Node::remove, vde::remove);
            } else {
                vd.remove();
            }
            return "DELETED local variable " + varName;
        }
        if (op.action != ActionType.MODIFY) {
            throw new UnsupportedOperationException("Unsupported action for JAVA_LOCAL_VARIABLE: " + op.action);
        }
        if (payload.containsKey("type")) {
            vd.setType(ast.parseType(ast.asString(payload.get("type"))));
        }
        if (Boolean.TRUE.equals(ast.asBoolean(payload.get("removeInitializer")))) {
            vd.removeInitializer();
        } else if (payload.containsKey("initializer")) {
            vd.setInitializer(ast.parseInitializerExpression(ast.asString(payload.get("initializer"))));
        }
        if (payload.containsKey("newName")) {
            vd.setName(ast.asString(payload.get("newName")));
        }
        boolean modifyDeclExpr = payload.containsKey("finalModifier")
                || payload.containsKey("annotations")
                || payload.containsKey("addAnnotations")
                || payload.containsKey("removeAnnotations");
        if (modifyDeclExpr) {
            vd.findAncestor(VariableDeclarationExpr.class).ifPresent(vde -> {
                if (payload.containsKey("finalModifier")) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("finalModifier")))) {
                        if (!vde.isFinal()) {
                            vde.addModifier(Modifier.Keyword.FINAL);
                        }
                    } else {
                        vde.removeModifier(Modifier.Keyword.FINAL);
                    }
                }
                ast.updateAnnotations(
                        vde,
                        payload.containsKey("annotations") ? ast.asStringList(payload.get("annotations")) : null,
                        ast.asStringList(payload.get("addAnnotations")),
                        ast.asStringList(payload.get("removeAnnotations")));
            });
        }
        return "MODIFIED local variable " + varName;
    }

    private String handleCatchClause(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        MemberContainer owner = resolveMemberContainer(cu, target);
        BlockStmt body = resolveCallableOrInitializerBody(owner, target, payload);
        if (op.action == ActionType.CREATE) {
            List<TryStmt> tries = body.findAll(TryStmt.class).stream()
                    .filter(t -> target.statementMatch == null
                            || target.statementMatch.isBlank()
                            || t.toString().contains(target.statementMatch))
                    .toList();
            if (tries.isEmpty()) {
                throw new IllegalStateException("No try statement found");
            }
            int tryIdx = target.index != null ? target.index : 0;
            if (tryIdx < 0 || tryIdx >= tries.size()) {
                throw new IllegalStateException(
                        "Try statement index " + tryIdx + " out of bounds (found=" + tries.size() + ")");
            }
            TryStmt tryStmt = tries.get(tryIdx);
            List<String> rawTypes = ast.asStringList(payload.get("types"));
            if (rawTypes.isEmpty()) {
                rawTypes = List.of("Exception");
            }
            com.github.javaparser.ast.type.Type catchType;
            if (rawTypes.size() == 1) {
                catchType = ast.parseType(rawTypes.get(0));
            } else {
                NodeList<ReferenceType> unionElems = new NodeList<>();
                for (String rtStr : rawTypes) {
                    com.github.javaparser.ast.type.Type parsed = ast.parseType(rtStr);
                    if (!(parsed instanceof ReferenceType rt)) {
                        throw new IllegalArgumentException("Catch type must be a reference type: " + rtStr);
                    }
                    unionElems.add(rt);
                }
                catchType = new UnionType(unionElems);
            }
            String exVar = target.exceptionVariable != null
                    ? target.exceptionVariable
                    : ast.asString(payload.get("exceptionVariable"));
            if (exVar == null || exVar.isBlank()) {
                exVar = ast.asString(payload.get("variable"));
            }
            if (exVar == null || exVar.isBlank()) {
                exVar = "e";
            }
            Parameter param = new Parameter(catchType, exVar);
            if (Boolean.TRUE.equals(ast.asBoolean(payload.get("finalModifier")))) {
                param.addModifier(Modifier.Keyword.FINAL);
            }
            ast.setAnnotations(param, ast.asStringList(payload.get("annotations")));
            String catchBodyStr = ast.asString(payload.get("body"));
            CatchClause cc = new CatchClause(
                    param, ast.parseBlock(catchBodyStr != null && !catchBodyStr.isBlank() ? catchBodyStr : "{}"));
            NodeList<CatchClause> clauses = tryStmt.getCatchClauses();
            if (op.placement != null && op.placement.strategy == PlacementStrategy.START) {
                clauses.add(0, cc);
            } else if (op.placement != null
                    && op.placement.strategy == PlacementStrategy.AT_INDEX
                    && op.placement.index != null) {
                int pos = Math.max(0, Math.min(op.placement.index, clauses.size()));
                clauses.add(pos, cc);
            } else {
                clauses.add(cc);
            }
            return "CREATED catch clause for " + exVar;
        }
        String exVar = target.exceptionVariable != null
                ? target.exceptionVariable
                : ast.asString(payload.get("exceptionVariable"));
        if (exVar == null || exVar.isBlank()) {
            throw new IllegalArgumentException(
                    "JAVA_CATCH_CLAUSE requires target.exceptionVariable or payload.exceptionVariable");
        }
        List<CatchClause> candidates = body.findAll(CatchClause.class).stream()
                .filter(c -> c.getParameter().getNameAsString().equals(exVar))
                .filter(c -> target.statementMatch == null
                        || target.statementMatch.isBlank()
                        || c.toString().contains(target.statementMatch))
                .toList();
        if (candidates.isEmpty()) {
            throw new IllegalStateException("Catch clause for variable '" + exVar + "' not found");
        }
        int idx = target.index != null ? target.index : 0;
        if (idx < 0 || idx >= candidates.size()) {
            throw new IllegalStateException(
                    "Catch clause index " + idx + " out of bounds (matches=" + candidates.size() + ")");
        }
        CatchClause cc = candidates.get(idx);
        if (op.action == ActionType.DELETE) {
            TryStmt parentTry = cc.findAncestor(TryStmt.class).orElseThrow();
            if (parentTry.getCatchClauses().size() == 1
                    && parentTry.getFinallyBlock().isEmpty()
                    && parentTry.getResources().isEmpty()) {
                throw new IllegalStateException(
                        "Cannot delete the only catch clause of try block without resources or finally");
            }
            cc.remove();
            return "DELETED catch clause for " + exVar;
        }
        if (op.action != ActionType.MODIFY) {
            throw new UnsupportedOperationException("Unsupported action for JAVA_CATCH_CLAUSE: " + op.action);
        }
        if (payload.containsKey("types")) {
            List<String> types = ast.asStringList(payload.get("types"));
            if (types.size() == 1) {
                cc.getParameter().setType(ast.parseType(types.get(0)));
            } else {
                NodeList<ReferenceType> unionElems = new NodeList<>();
                for (String t : types) {
                    com.github.javaparser.ast.type.Type parsed = ast.parseType(t);
                    if (parsed instanceof ReferenceType rt) {
                        unionElems.add(rt);
                    }
                }
                cc.getParameter().setType(new UnionType(unionElems));
            }
        }
        if (payload.containsKey("addExceptionTypes") || payload.containsKey("removeExceptionTypes")) {
            com.github.javaparser.ast.type.Type currentType = cc.getParameter().getType();
            NodeList<ReferenceType> unionElements = new NodeList<>();
            if (currentType instanceof UnionType ut) {
                unionElements.addAll(ut.getElements());
            } else if (currentType instanceof ReferenceType rt) {
                unionElements.add(rt);
            }
            if (payload.containsKey("removeExceptionTypes")) {
                Set<String> toRemove = new HashSet<>();
                for (String rm : ast.asStringList(payload.get("removeExceptionTypes"))) {
                    toRemove.add(ast.normalizeSig(ast.parseType(rm).asString()));
                }
                unionElements.removeIf(e -> toRemove.contains(ast.normalizeSig(e.asString()))
                        || (e instanceof ClassOrInterfaceType cit && toRemove.contains(cit.getNameAsString())));
            }
            if (payload.containsKey("addExceptionTypes")) {
                for (String t : ast.asStringList(payload.get("addExceptionTypes"))) {
                    com.github.javaparser.ast.type.Type parsed = ast.parseType(t);
                    if (parsed instanceof ReferenceType rt) {
                        String norm = ast.normalizeSig(rt.asString());
                        boolean exists = unionElements.stream()
                                .anyMatch(e -> ast.normalizeSig(e.asString()).equals(norm));
                        if (!exists) {
                            unionElements.add(rt);
                        }
                    }
                }
            }
            if (!unionElements.isEmpty()) {
                cc.getParameter().setType(
                        unionElements.size() == 1 ? unionElements.get(0) : new UnionType(unionElements));
            }
        }
        if (payload.containsKey("newVariable")) {
            cc.getParameter().setName(ast.asString(payload.get("newVariable")));
        }
        if (payload.containsKey("finalModifier")) {
            boolean isFinal = Boolean.TRUE.equals(ast.asBoolean(payload.get("finalModifier")));
            if (isFinal && !cc.getParameter().isFinal()) {
                cc.getParameter().addModifier(Modifier.Keyword.FINAL);
            }
            if (!isFinal) {
                cc.getParameter().removeModifier(Modifier.Keyword.FINAL);
            }
        }
        ast.updateAnnotations(
                cc.getParameter(),
                payload.containsKey("annotations") ? ast.asStringList(payload.get("annotations")) : null,
                ast.asStringList(payload.get("addAnnotations")),
                ast.asStringList(payload.get("removeAnnotations")));
        if (payload.containsKey("body")) {
            cc.setBody(ast.parseBlock(ast.asString(payload.get("body"))));
        } else if (payload.containsKey("bodyReplacements")) {
            String updated = ast.applyReplacements(
                    formattingSupport.getPrinter().print(cc.getBody()),
                    ast.convertList(payload.get("bodyReplacements"), TextReplacement.class));
            cc.setBody(ast.parseBlock(updated));
        }
        return "MODIFIED catch clause for " + exVar;
    }

    private String handleSwitchEntry(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        MemberContainer owner = resolveMemberContainer(cu, target);
        BlockStmt body = resolveCallableOrInitializerBody(owner, target, payload);
        String label = target.switchLabel != null ? target.switchLabel : ast.asString(payload.get("label"));
        List<Node> switches = body.findAll(Node.class).stream()
                .filter(n -> n instanceof SwitchStmt || n instanceof SwitchExpr)
                .toList();
        if (switches.isEmpty()) {
            throw new IllegalStateException("No switch statement or expression found");
        }
        int switchIdx = target.index != null ? target.index : 0;
        if (switchIdx < 0 || switchIdx >= switches.size()) {
            throw new IllegalStateException(
                    "Switch index " + switchIdx + " out of bounds (found=" + switches.size() + ")");
        }
        Node sw = switches.get(switchIdx);
        NodeList<SwitchEntry> entries = (sw instanceof SwitchStmt ss)
                ? ss.getEntries()
                : ((SwitchExpr) sw).getEntries();
        boolean arrowStyle = sw instanceof SwitchExpr
                || entries.stream().anyMatch(e -> e.getType() != SwitchEntry.Type.STATEMENT_GROUP);

        if (op.action == ActionType.CREATE) {
            String guard = ast.asString(payload.get("guard"));
            SwitchEntry newEntry = parseSwitchEntryTemplate(label, guard, arrowStyle);
            String code = ast.asString(payload.get("code"));
            if (arrowStyle) {
                newEntry.setType(SwitchEntry.Type.BLOCK);
                newEntry.getStatements().clear();
                if (code != null && !code.isBlank()) {
                    newEntry.getStatements().add(ast.parseBlock(code));
                } else {
                    newEntry.getStatements().add(new BlockStmt());
                }
            } else {
                newEntry.setType(SwitchEntry.Type.STATEMENT_GROUP);
                newEntry.getStatements().clear();
                if (code != null && !code.isBlank()) {
                    BlockStmt parsed = ast.parseBlock(code);
                    newEntry.getStatements().addAll(parsed.getStatements());
                }
            }
            if (op.placement != null && op.placement.strategy == PlacementStrategy.START) {
                entries.add(0, newEntry);
            } else if (op.placement != null
                    && op.placement.strategy == PlacementStrategy.AT_INDEX
                    && op.placement.index != null) {
                int pos = Math.max(0, Math.min(op.placement.index, entries.size()));
                entries.add(pos, newEntry);
            } else if (!newEntry.getLabels().isEmpty()
                    && !entries.isEmpty()
                    && entries.get(entries.size() - 1).getLabels().isEmpty()) {
                entries.add(entries.size() - 1, newEntry);
            } else {
                entries.add(newEntry);
            }
            return "CREATED switch entry for label " + (label != null ? label : "default");
        }

        SwitchEntry matched;
        if (label != null && !label.isBlank()) {
            matched = entries.stream()
                    .filter(e -> switchEntryMatchesLabel(e, label))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("Switch entry with label '" + label + "' not found"));
        } else if (target.statementIndex != null) {
            int eIdx = target.statementIndex;
            if (eIdx < 0 || eIdx >= entries.size()) {
                throw new IllegalStateException(
                        "Switch entry index " + eIdx + " out of bounds (entries=" + entries.size() + ")");
            }
            matched = entries.get(eIdx);
        } else {
            throw new IllegalArgumentException(
                    "JAVA_SWITCH_ENTRY " + op.action + " requires label or target.statementIndex");
        }

        if (op.action == ActionType.DELETE) {
            entries.remove(matched);
            return "DELETED switch entry";
        }
        if (op.action == ActionType.MODIFY) {
            boolean updateHeader = payload.containsKey("newLabel")
                    || payload.containsKey("guard")
                    || Boolean.TRUE.equals(ast.asBoolean(payload.get("removeGuard")));
            if (updateHeader) {
                String targetLbl = payload.containsKey("newLabel")
                        ? ast.asString(payload.get("newLabel"))
                        : (matched.getLabels().isEmpty()
                        ? "default"
                        : matched.getLabels().stream().map(Node::toString).collect(Collectors.joining(", ")));
                String guardStr = Boolean.TRUE.equals(ast.asBoolean(payload.get("removeGuard")))
                        ? null
                        : (payload.containsKey("guard")
                        ? ast.asString(payload.get("guard"))
                        : matched.getGuard().map(Node::toString).orElse(null));
                SwitchEntry headerEntry = parseSwitchEntryTemplate(targetLbl, guardStr, arrowStyle);
                matched.setLabels(headerEntry.getLabels());
                matched.setDefault(headerEntry.isDefault());
                matched.setGuard(headerEntry.getGuard().orElse(null));
            }
            if (payload.containsKey("code")) {
                String code = ast.asString(payload.get("code"));
                matched.getStatements().clear();
                if (arrowStyle) {
                    matched.setType(SwitchEntry.Type.BLOCK);
                    matched.getStatements().add(
                            code != null && !code.isBlank() ? ast.parseBlock(code) : new BlockStmt());
                } else if (code != null && !code.isBlank()) {
                    matched.setType(SwitchEntry.Type.STATEMENT_GROUP);
                    matched.getStatements().addAll(ast.parseBlock(code).getStatements());
                }
            }
            return "MODIFIED switch entry";
        }
        throw new UnsupportedOperationException("Unsupported action for JAVA_SWITCH_ENTRY: " + op.action);
    }

    private String handleLambda(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        MemberContainer owner = resolveMemberContainer(cu, target);
        BlockStmt body = resolveCallableOrInitializerBody(owner, target, payload);
        if (op.action == ActionType.CREATE) {
            LambdaExpr lambda = new LambdaExpr();
            for (ParameterSpec ps : ast.convertList(payload.get("parameters"), ParameterSpec.class)) {
                lambda.getParameters().add(ast.buildParameter(ps));
            }
            lambda.setEnclosingParameters(true);
            String bodyCode = Objects.requireNonNull(
                    ast.asString(payload.get("body")), "JAVA_LAMBDA CREATE requires payload.body").trim();
            if (bodyCode.startsWith("{")) {
                lambda.setBody(ast.parseBlock(bodyCode));
            } else {
                String exprCode = bodyCode.endsWith(";")
                        ? bodyCode.substring(0, bodyCode.length() - 1).trim()
                        : bodyCode;
                lambda.setBody(new ExpressionStmt(ast.parseExpression(exprCode)));
            }
            if (target.variableName != null && !target.variableName.isBlank()) {
                List<VariableDeclarator> vars = body.findAll(VariableDeclarator.class).stream()
                        .filter(v -> v.getNameAsString().equals(target.variableName))
                        .toList();
                if (!vars.isEmpty()) {
                    int vIdx = target.index != null ? target.index : 0;
                    vars.get(Math.max(0, Math.min(vIdx, vars.size() - 1))).setInitializer(lambda);
                    return "CREATED lambda for variable " + target.variableName;
                }
                if (payload.containsKey("type")) {
                    VariableDeclarator vd = new VariableDeclarator(
                            ast.parseType(ast.asString(payload.get("type"))), target.variableName, lambda);
                    insertStatementIntoBody(
                            body, new ExpressionStmt(new VariableDeclarationExpr(vd)), op.placement, target.statementMatch);
                    return "CREATED lambda variable " + target.variableName;
                }
                throw new IllegalStateException("Variable not found for lambda: " + target.variableName);
            }
            if (target.statementMatch != null && !target.statementMatch.isBlank()) {
                Statement targetStmt = body.findAll(Statement.class).stream()
                        .filter(s -> !(s instanceof BlockStmt) && s.toString().contains(target.statementMatch))
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException(
                                "Statement matching '" + target.statementMatch + "' not found"));
                String replaceExpr = ast.asString(payload.get("replaceExpression"));
                if (replaceExpr != null && !replaceExpr.isBlank()) {
                    Expression found = targetStmt.findAll(Expression.class).stream()
                            .filter(e -> e.toString().equals(replaceExpr))
                            .findFirst()
                            .orElseThrow(() -> new IllegalStateException(
                                    "Expression '" + replaceExpr + "' not found in statement"));
                    found.replace(lambda);
                } else {
                    Optional<NullLiteralExpr> nullExpr = targetStmt.findFirst(NullLiteralExpr.class);
                    if (nullExpr.isPresent()) {
                        nullExpr.get().replace(lambda);
                    } else {
                        MethodCallExpr mce = targetStmt.findFirst(MethodCallExpr.class)
                                .orElseThrow(() -> new IllegalStateException(
                                        "No replaceExpression, null literal, or method call found in statement"));
                        mce.addArgument(lambda);
                    }
                }
                return "CREATED lambda expression";
            }
            throw new IllegalArgumentException("JAVA_LAMBDA CREATE requires target.variableName or target.statementMatch");
        }

        List<LambdaExpr> lambdas = body.findAll(LambdaExpr.class);
        if (target.lambdaContext != null && !target.lambdaContext.isBlank()) {
            lambdas = lambdas.stream()
                    .filter(l -> l.toString().contains(target.lambdaContext)
                            || l.findAncestor(Statement.class)
                            .map(s -> s.toString().contains(target.lambdaContext))
                            .orElse(false))
                    .toList();
        }
        if (lambdas.isEmpty()) {
            throw new IllegalStateException("No matching lambda expression found");
        }
        int idx = target.index != null ? target.index : 0;
        if (idx < 0 || idx >= lambdas.size()) {
            throw new IllegalStateException(
                    "Lambda index " + idx + " out of bounds (matches=" + lambdas.size() + ")");
        }
        LambdaExpr lambda = lambdas.get(idx);

        if (op.action == ActionType.DELETE) {
            if (Boolean.TRUE.equals(ast.asBoolean(payload.get("removeStatement")))) {
                lambda.findAncestor(Statement.class).filter(s -> !(s instanceof BlockStmt)).ifPresent(Node::remove);
            } else if (lambda.getParentNode().orElse(null) instanceof VariableDeclarator vd) {
                vd.removeInitializer();
            } else if (lambda.getParentNode().orElse(null) instanceof MethodCallExpr mce) {
                mce.getArguments().remove(lambda);
            } else {
                lambda.replace(new NullLiteralExpr());
            }
            return "DELETED lambda expression";
        }
        if (op.action != ActionType.MODIFY) {
            throw new UnsupportedOperationException("Unsupported action for JAVA_LAMBDA: " + op.action);
        }
        if (payload.containsKey("parameters")) {
            lambda.getParameters().clear();
            for (ParameterSpec ps : ast.convertList(payload.get("parameters"), ParameterSpec.class)) {
                lambda.getParameters().add(ast.buildParameter(ps));
            }
            lambda.setEnclosingParameters(true);
        }
        if (payload.containsKey("body")) {
            String bodyCode = ast.asString(payload.get("body")).trim();
            if (bodyCode.startsWith("{")) {
                lambda.setBody(ast.parseBlock(bodyCode));
            } else {
                String exprCode = bodyCode.endsWith(";")
                        ? bodyCode.substring(0, bodyCode.length() - 1).trim()
                        : bodyCode;
                lambda.setBody(new ExpressionStmt(ast.parseExpression(exprCode)));
            }
        } else if (payload.containsKey("bodyReplacements")) {
            String current = formattingSupport.getPrinter().print(lambda.getBody());
            String updated = ast.applyReplacements(
                    current, ast.convertList(payload.get("bodyReplacements"), TextReplacement.class)).trim();
            if (updated.startsWith("{")) {
                lambda.setBody(ast.parseBlock(updated));
            } else {
                String exprCode = updated.endsWith(";")
                        ? updated.substring(0, updated.length() - 1).trim()
                        : updated;
                lambda.setBody(new ExpressionStmt(ast.parseExpression(exprCode)));
            }
        }
        if (Boolean.TRUE.equals(ast.asBoolean(payload.get("convertToBlock")))
                && lambda.getBody() instanceof ExpressionStmt es) {
            BlockStmt block = new BlockStmt();
            if (Boolean.TRUE.equals(ast.asBoolean(payload.get("voidReturn")))) {
                block.addStatement(es.clone());
            } else {
                block.addStatement(new ReturnStmt(es.getExpression().clone()));
            }
            lambda.setBody(block);
        } else if (Boolean.TRUE.equals(ast.asBoolean(payload.get("convertToExpression")))
                && lambda.getBody() instanceof BlockStmt bs
                && bs.getStatements().size() == 1) {
            Statement only = bs.getStatement(0);
            if (only instanceof ReturnStmt rs && rs.getExpression().isPresent()) {
                lambda.setBody(new ExpressionStmt(rs.getExpression().get().clone()));
            } else if (only instanceof ExpressionStmt es) {
                lambda.setBody(es.clone());
            }
        }
        return "MODIFIED lambda expression";
    }

    private String handleLocalType(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        MemberContainer owner = resolveMemberContainer(cu, target);
        BlockStmt body = resolveCallableOrInitializerBody(owner, target, payload);
        String rawCode = ast.asString(payload.get("rawCode"));
        if (rawCode == null || rawCode.isBlank()) {
            throw new IllegalArgumentException("JAVA_LOCAL_TYPE requires payload.rawCode");
        }
        BlockStmt parsed = ast.parseBlock("{\n" + rawCode + "\n}");
        if (parsed.getStatements().isEmpty()) {
            throw new IllegalArgumentException("No local type declaration found in rawCode");
        }
        Statement stmt = parsed.getStatement(0).clone();
        TypeDeclaration<?> localTd = stmt.findAll(TypeDeclaration.class).stream()
                .filter(td -> td.getParentNode().map(p -> p == stmt).orElse(false))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "JAVA_LOCAL_TYPE rawCode must declare a local class, interface, record, or enum"));
        if (op.placement != null && op.placement.strategy == PlacementStrategy.START) {
            body.getStatements().add(0, stmt);
        } else if (op.placement != null
                && op.placement.strategy == PlacementStrategy.AT_INDEX
                && op.placement.index != null) {
            int idx = Math.max(0, Math.min(op.placement.index, body.getStatements().size()));
            body.getStatements().add(idx, stmt);
        } else {
            body.addStatement(stmt);
        }
        return "CREATED local type " + localTd.getNameAsString();
    }

    private BlockStmt resolveCallableOrInitializerBody(
            MemberContainer owner, TargetSpec target, Map<String, Object> payload) {
        if ("<clinit>".equals(target.name)) {
            List<InitializerDeclaration> inits = findInitializers(owner.members(), true);
            int idx = target.index != null ? target.index : 0;
            if (idx < 0 || idx >= inits.size()) {
                throw new IllegalStateException("Static initializer not found at index " + idx);
            }
            return inits.get(idx).getBody();
        }
        if ("<init-block>".equals(target.name)) {
            List<InitializerDeclaration> inits = findInitializers(owner.members(), false);
            int idx = target.index != null ? target.index : 0;
            if (idx < 0 || idx >= inits.size()) {
                throw new IllegalStateException("Instance initializer not found at index " + idx);
            }
            return inits.get(idx).getBody();
        }
        String ownerSimple = owner.typeDeclaration() != null ? owner.typeDeclaration().getNameAsString() : null;
        if ("<init>".equals(target.name) || (target.name != null && target.name.equals(ownerSimple))) {
            if (Boolean.TRUE.equals(ast.asBoolean(payload.get("compact")))) {
                return owner.members().stream()
                        .filter(m -> m instanceof CompactConstructorDeclaration)
                        .map(m -> ((CompactConstructorDeclaration) m).getBody())
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException("Compact constructor not found"));
            }
            return findConstructor(owner.members(), owner.label(), target.signature).getBody();
        }
        MethodDeclaration md = findMethod(owner.members(), owner.label(), target.name, target.signature);
        return md.getBody().orElseThrow(() -> new IllegalStateException("Method has no body"));
    }

    private String[] captureMemberSnapshot(CompilationUnit cu, ChangeOperation op, TargetSpec target) {
        if (op.action != ActionType.MODIFY) {
            return null;
        }
        if (op.targetType != TargetType.JAVA_METHOD
                && op.targetType != TargetType.JAVA_FIELD
                && op.targetType != TargetType.JAVA_ENUM_CONSTANT
                && op.targetType != TargetType.JAVA_RECORD_COMPONENT) {
            return null;
        }
        try {
            MemberContainer owner = resolveMemberContainer(cu, target);
            String ownerFqn = owner.typeDeclaration() != null
                    ? owner.typeDeclaration().getFullyQualifiedName().orElse(owner.typeDeclaration().getNameAsString())
                    : owner.label();
            String oldName = target.name;
            String oldSig = target.signature;
            if (op.targetType == TargetType.JAVA_METHOD && oldName != null) {
                MethodDeclaration md = findMethod(owner.members(), owner.label(), oldName, oldSig);
                oldSig = ast.callableSignature(md);
            } else if (op.targetType == TargetType.JAVA_RECORD_COMPONENT
                    && owner.typeDeclaration() instanceof RecordDeclaration rd) {
                Parameter p = findParameter(rd.getParameters(), target.name, target.index);
                oldName = p.getNameAsString();
            }
            return new String[]{ownerFqn, oldName, oldSig};
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private String maybeUpdateMemberReferences(
            Path projectRoot,
            ProjectWorkspace workspace,
            Map<String, Object> payload,
            ChangeOperation op,
            String[] snapshot,
            String summary,
            boolean refPreserveFormatting,
            List<Path> classpathEntries) throws IOException {
        if (projectRoot == null
                || referenceUpdater == null
                || snapshot == null
                || Boolean.FALSE.equals(ast.asBoolean(payload.get("updateReferences")))) {
            return summary;
        }
        String ownerFqn = snapshot[0];
        String oldName = snapshot[1];
        String oldSig = snapshot[2];
        String newName = ast.asString(payload.get("newName"));
        List<Path> updated = List.of();

        if (op.targetType == TargetType.JAVA_METHOD) {
            boolean hasNewName = newName != null && !newName.isBlank() && !newName.equals(oldName);
            boolean explicitSigRef = Boolean.TRUE.equals(ast.asBoolean(payload.get("updateReferences")))
                    && payload.containsKey("parameters");
            if (hasNewName || explicitSigRef) {
                List<ParameterSpec> newParams = payload.containsKey("parameters")
                        ? ast.convertList(payload.get("parameters"), ParameterSpec.class)
                        : null;
                updated = referenceUpdater.updateMethodReferences(
                        projectRoot, workspace, ownerFqn, oldName, newName,
                        oldSig, newParams, null, refPreserveFormatting, classpathEntries);
            }
        } else if (op.targetType == TargetType.JAVA_FIELD
                && newName != null && !newName.isBlank() && !newName.equals(oldName)) {
            updated = referenceUpdater.updateFieldOrEnumConstantReferences(
                    projectRoot, workspace, ownerFqn, oldName, newName,
                    false, refPreserveFormatting, classpathEntries);
        } else if (op.targetType == TargetType.JAVA_ENUM_CONSTANT
                && newName != null && !newName.isBlank() && !newName.equals(oldName)) {
            updated = referenceUpdater.updateFieldOrEnumConstantReferences(
                    projectRoot, workspace, ownerFqn, oldName, newName,
                    true, refPreserveFormatting, classpathEntries);
        } else if (op.targetType == TargetType.JAVA_RECORD_COMPONENT
                && newName != null && !newName.isBlank() && !newName.equals(oldName)) {
            updated = referenceUpdater.updateMethodReferences(
                    projectRoot, workspace, ownerFqn, oldName, newName,
                    "()", null, null, refPreserveFormatting, classpathEntries);
        }
        return updated.isEmpty()
                ? summary
                : summary + " (updated member references in " + updated.size() + " file(s))";
    }

    private void insertStatementIntoBody(
            BlockStmt body, Statement stmt, PlacementSpec placement, String statementMatch) {
        if (placement == null || placement.strategy == null || placement.strategy == PlacementStrategy.END) {
            body.addStatement(stmt);
            return;
        }
        switch (placement.strategy) {
            case START -> body.getStatements().add(0, stmt);
            case AT_INDEX -> {
                int idx = Math.max(0, Math.min(
                        placement.index != null ? placement.index : body.getStatements().size(),
                        body.getStatements().size()));
                body.getStatements().add(idx, stmt);
            }
            case BEFORE_MEMBER, AFTER_MEMBER -> {
                String anchor = (placement.anchor != null && !placement.anchor.isBlank())
                        ? placement.anchor
                        : statementMatch;
                if (anchor == null || anchor.isBlank()) {
                    throw new IllegalArgumentException("Placement requires anchor or target.statementMatch");
                }
                Statement anchorStmt = body.findAll(Statement.class).stream()
                        .filter(s -> !(s instanceof BlockStmt) && s.toString().contains(anchor))
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException("Anchor statement not found: " + anchor));
                BlockStmt parentBlock = anchorStmt.findAncestor(BlockStmt.class)
                        .filter(b -> b.getStatements().contains(anchorStmt))
                        .orElse(body);
                int pos = parentBlock.getStatements().indexOf(anchorStmt);
                if (pos < 0) {
                    body.addStatement(stmt);
                } else {
                    parentBlock.getStatements().add(
                            placement.strategy == PlacementStrategy.BEFORE_MEMBER ? pos : pos + 1, stmt);
                }
            }
            default -> body.addStatement(stmt);
        }
    }

    private SwitchEntry parseSwitchEntryTemplate(String label, String guard, boolean arrowStyle) {
        String suffix = arrowStyle ? " -> {}" : " : {}";
        String header;
        if (label == null || label.isBlank() || "default".equalsIgnoreCase(label.trim())) {
            header = "default" + suffix;
        } else {
            String clean = label.trim();
            if (clean.startsWith("case ")) {
                clean = clean.substring("case ".length()).trim();
            }
            String guardClause = (guard != null && !guard.isBlank()) ? " when " + guard.trim() : "";
            header = "case " + clean + guardClause + suffix;
        }
        SwitchStmt dummy = (SwitchStmt) ast.parseStatement("switch (__x) { " + header + " }");
        return dummy.getEntry(0).clone();
    }

    private boolean switchEntryMatchesLabel(SwitchEntry entry, String label) {
        String clean = label.trim();
        if (clean.startsWith("case ")) {
            clean = clean.substring("case ".length()).trim();
        }
        if ("default".equalsIgnoreCase(clean)) {
            return entry.getLabels().isEmpty();
        }
        String normTarget = ast.normalizeSig(clean);
        String labelsJoined = entry.getLabels().stream().map(Node::toString).collect(Collectors.joining(","));
        if (entry.getLabels().isEmpty() && entry.isDefault()) {
            labelsJoined = "default";
        }
        if (ast.normalizeSig(labelsJoined).equals(normTarget)) {
            return true;
        }
        if (entry.getGuard().isPresent()) {
            String withGuard = labelsJoined + "when" + entry.getGuard().get().toString();
            if (ast.normalizeSig(withGuard).equals(normTarget)) {
                return true;
            }
        }
        return entry.getLabels().stream().anyMatch(l -> ast.normalizeSig(l.toString()).equals(normTarget));
    }
}
