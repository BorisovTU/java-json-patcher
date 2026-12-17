package ru.borisov.console.engine;

import com.github.javaparser.Range;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.PackageDeclaration;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.ReferenceType;
import com.github.javaparser.ast.type.TypeParameter;
import ru.borisov.console.engine.JavaFormattingSupport.TransformResult;
import ru.borisov.console.model.PatchModels.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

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

    private final AstHelper ast;
    private final PlacementResolver placementResolver;
    private final ProjectReferenceUpdater referenceUpdater;
    private final JavaFormattingSupport formattingSupport;
    private final JavaBodyConstructProcessor bodyConstructProcessor;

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
        this.bodyConstructProcessor = new JavaBodyConstructProcessor(ast, this, formattingSupport);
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
        return applyResult(projectRoot, file, op, workspace, defaultPreserveFormatting, classpathEntries)
                .toLegacyString();
    }

    public OperationResult applyResult(
            Path projectRoot,
            Path file,
            ChangeOperation op,
            ProjectWorkspace workspace,
            boolean defaultPreserveFormatting,
            List<Path> classpathEntries) throws IOException {
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();
        TargetSpec target = op.target != null ? op.target : new TargetSpec();

        if (op.targetType == TargetType.JAVA_TYPE && isTopLevelFileOp(target, op.action, file, payload, workspace)) {
            return OperationResult.of(handleTopLevelType(file, op, payload, workspace));
        }
        if (!workspace.exists(file)) {
            if (op.action == ActionType.DELETE && Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                return OperationResult.of("SKIPPED missing Java file: " + op.filePath);
            }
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

        List<String> warnings = new ArrayList<>();
        if (res.fallbackWarning() != null) {
            warnings.addAll(OperationResult.fromLegacyMessage(res.fallbackWarning()).warnings());
        }
        String summary = maybeUpdateProjectReferences(
                projectRoot, workspace, payload, u, refPreserveFormatting, classpathEntries);
        summary = maybeUpdateMemberReferences(
                projectRoot, workspace, payload, op, u.memberSnapshot(), summary,
                refPreserveFormatting, classpathEntries);
        if (referenceUpdater != null) {
            warnings.addAll(referenceUpdater.consumeWarnings());
        }
        return OperationResult.of(summary, warnings);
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
            case JAVA_LOCAL_VARIABLE -> bodyConstructProcessor.handleLocalVariable(cu, op, target, payload);
            case JAVA_CATCH_CLAUSE -> bodyConstructProcessor.handleCatchClause(cu, op, target, payload);
            case JAVA_SWITCH_ENTRY -> bodyConstructProcessor.handleSwitchEntry(cu, op, target, payload);
            case JAVA_LAMBDA -> bodyConstructProcessor.handleLambda(cu, op, target, payload);
            case JAVA_LOCAL_TYPE -> bodyConstructProcessor.handleLocalType(cu, op, target, payload);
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
            targetFile = JavaSourcePathResolver.resolveMovedPackagePath(
                    targetFile, oldPkg, newPkg != null ? newPkg.trim() : "");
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
            return !workspace.exists(file)
                    || Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")))
                    || Boolean.TRUE.equals(ast.asBoolean(payload.get("ifNotExists")));
        }
        return action == ActionType.DELETE && (target.name == null || target.name.isBlank());
    }

    private String handleTopLevelType(
            Path file, ChangeOperation op, Map<String, Object> payload, ProjectWorkspace workspace) {
        if (op.action == ActionType.DELETE) {
            if (!workspace.exists(file)) {
                if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                    return "SKIPPED missing Java file: " + op.filePath;
                }
                throw new IllegalStateException("Java file not found for deletion: " + file);
            }
            workspace.delete(file);
            return "DELETED Java file: " + op.filePath;
        }
        boolean overwrite = Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")));
        if (workspace.exists(file) && !overwrite) {
            if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifNotExists")))) {
                return "SKIPPED existing Java file: " + op.filePath;
            }
            throw new IllegalStateException("Java file already exists (overwrite=false): " + file);
        }
        CompilationUnit cu = new CompilationUnit();
        String pkg = ast.asString(payload.get("packageName"));
        if (pkg != null && !pkg.isBlank()) {
            cu.setPackageDeclaration(pkg);
        }
        for (ImportSpec imp : ast.parseImportSpecs(payload.get("imports"))) {
            ast.addImportIfAbsent(cu, imp);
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
            ast.addImportIfAbsent(cu, cleanName, isStatic, wildcard, isModule);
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
                if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                    return "SKIPPED missing import " + importName;
                }
                throw new IllegalStateException("Import not found: " + importName);
            }
            return "DELETED import " + importName;
        }
        throw new UnsupportedOperationException("JAVA_IMPORT supports only CREATE or DELETE");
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
                TypeDeclaration<?> typeDecl;
                try {
                    typeDecl = resolveTargetTypeForModifyOrDelete(cu, target);
                } catch (IllegalStateException e) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                        return "SKIPPED missing type " + (target.name != null ? target.name : target.enclosingType);
                    }
                    throw e;
                }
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
                if (!hasField(owner.members(), fieldName)) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                        return "SKIPPED missing field " + fieldName + " in " + owner.label();
                    }
                }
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
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                        return "SKIPPED missing enum constant " + constName + " in " + ed.getNameAsString();
                    }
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
                MethodDeclaration md;
                try {
                    md = findMethod(owner.members(), owner.label(), target.name, target.signature);
                } catch (IllegalStateException e) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))
                            && e.getMessage() != null && e.getMessage().contains("not found")) {
                        return "SKIPPED missing method " + target.name + " in " + owner.label();
                    }
                    throw e;
                }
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
                String oldParamName = p.getNameAsString();
                modifyParameterNode(p, payload);
                if (payload.containsKey("newName")
                        && !Boolean.FALSE.equals(ast.asBoolean(payload.get("updateReferences")))) {
                    String newParamName = p.getNameAsString();
                    if (!oldParamName.equals(newParamName)) {
                        if (callable instanceof MethodDeclaration md) {
                            md.getBody().ifPresent(body -> JavaBodyResolver.renameIdentifierInScope(
                                    body, oldParamName, newParamName));
                        } else if (callable instanceof ConstructorDeclaration cd) {
                            JavaBodyResolver.renameIdentifierInScope(cd.getBody(), oldParamName, newParamName);
                        }
                    }
                }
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

    public void modifyTypeDeclarationPublic(TypeDeclaration<?> td, Map<String, Object> payload) {
        modifyTypeDeclaration(td, payload);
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
            List<String> defaultArgs = payload.containsKey("defaultArgs")
                    ? ast.asStringList(payload.get("defaultArgs"))
                    : null;
            boolean hasDefaultArgs = defaultArgs != null && !defaultArgs.isEmpty();
            boolean explicitSigRef = Boolean.TRUE.equals(ast.asBoolean(payload.get("updateReferences")))
                    && payload.containsKey("parameters");
            if (hasNewName || hasDefaultArgs || explicitSigRef) {
                List<ParameterSpec> newParams = payload.containsKey("parameters")
                        ? ast.convertList(payload.get("parameters"), ParameterSpec.class)
                        : null;
                updated = referenceUpdater.updateMethodReferences(
                        projectRoot, workspace, ownerFqn, oldName, newName,
                        oldSig, newParams, defaultArgs, refPreserveFormatting, classpathEntries);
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

}
