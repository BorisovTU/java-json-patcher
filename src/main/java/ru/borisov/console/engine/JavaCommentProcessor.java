package ru.borisov.console.engine;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.AnnotationDeclaration;
import com.github.javaparser.ast.body.AnnotationMemberDeclaration;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.comments.BlockComment;
import com.github.javaparser.ast.comments.Comment;
import com.github.javaparser.ast.comments.LineComment;
import com.github.javaparser.ast.comments.MarkdownComment;
import com.github.javaparser.ast.comments.TraditionalJavadocComment;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.printer.DefaultPrettyPrinter;
import com.github.javaparser.printer.configuration.DefaultConfigurationOption;
import com.github.javaparser.printer.configuration.DefaultPrinterConfiguration;
import com.github.javaparser.printer.configuration.Indentation;
import ru.borisov.console.model.PatchModels.ActionType;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TargetSpec;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import ru.borisov.console.engine.JavaPatchProcessor.MemberContainer;
import com.github.javaparser.ast.PackageDeclaration;
import com.github.javaparser.printer.lexicalpreservation.LexicalPreservingPrinter;

public class JavaCommentProcessor {

    private final AstHelper ast;

    private final JavaPatchProcessor javaPatchProcessor;

    private final DefaultPrettyPrinter printer;

    public JavaCommentProcessor(AstHelper ast, JavaPatchProcessor javaPatchProcessor) {
        this.ast = ast;
        this.javaPatchProcessor = javaPatchProcessor;
        DefaultPrinterConfiguration cfg = new DefaultPrinterConfiguration();
        cfg.addOption(new DefaultConfigurationOption(DefaultPrinterConfiguration.ConfigOption.INDENTATION, new Indentation(Indentation.IndentType.SPACES, 4)));
        this.printer = new DefaultPrettyPrinter(cfg);
    }

    public String apply(Path file, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        if (!workspace.exists(file)) {
            throw new IllegalStateException("Java file not found: " + file);
        }
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();
        TargetSpec target = op.target != null ? op.target : new TargetSpec();
        String source = workspace.readString(file);
        String scope = ast.asString(payload.getOrDefault("scope", "MEMBER")).toUpperCase(Locale.ROOT);
        boolean preserveFormatting = Boolean.TRUE.equals(ast.asBoolean(payload.get("preserveFormatting")));
        String fallbackWarning = null;
        if (preserveFormatting) {
            try {
                CompilationUnit lppCu = ast.parseCompilationUnit(source, file.toString());
                LexicalPreservingPrinter.setup(lppCu);
                String summary = applyOnUnit(lppCu, op, target, scope, payload);
                String rendered = LexicalPreservingPrinter.print(lppCu);
                ast.parseCompilationUnit(rendered, file + " (LPP verification)");
                workspace.writeString(file, rendered);
                return summary;
            } catch (RuntimeException ex) {
                fallbackWarning = " [warning: LexicalPreservingPrinter fallback to DefaultPrettyPrinter: " + ex.getMessage() + "]";
            }
        }
        CompilationUnit cu = ast.parseCompilationUnit(source, file.toString());
        String summary = applyOnUnit(cu, op, target, scope, payload);
        workspace.writeString(file, printer.print(cu));
        return fallbackWarning == null ? summary : summary + fallbackWarning;
    }

    private Node resolveCommentTarget(CompilationUnit cu, TargetSpec target, String scope, Map<String, Object> payload) {
        MemberContainer owner = javaPatchProcessor.resolveMemberContainerPublic(cu, target);
        return switch(scope) {
            case "TYPE" ->
                {
                    if (owner.typeDeclaration() == null) {
                        throw new IllegalArgumentException("Comment scope TYPE is not supported on " + owner.label());
                    }
                    yield owner.typeDeclaration();
                }
            case "FIELD" ->
                javaPatchProcessor.findFieldPublic(owner, target.name);
            case "METHOD" ->
                javaPatchProcessor.findMethodPublic(owner, target.name, target.signature);
            case "CONSTRUCTOR" ->
                javaPatchProcessor.findConstructorPublic(owner, target.signature);
            case "COMPACT_CONSTRUCTOR" ->
                owner.members().stream().filter(m -> m instanceof CompactConstructorDeclaration).findFirst().orElseThrow(() -> new IllegalStateException("Compact constructor not found in " + owner.label()));
            case "ANNOTATION_MEMBER" ->
                {
                    if (!(owner.typeDeclaration() instanceof AnnotationDeclaration ad)) {
                        throw new IllegalArgumentException(owner.label() + " is not an @interface");
                    }
                    yield ad.getMembers().stream().filter(m -> m instanceof AnnotationMemberDeclaration amd && amd.getNameAsString().equals(target.name)).findFirst().orElseThrow(() -> new IllegalStateException("Annotation member not found: " + target.name));
                }
            case "ENUM_CONSTANT" ->
                {
                    if (!(owner.typeDeclaration() instanceof EnumDeclaration ed)) {
                        throw new IllegalArgumentException(owner.label() + " is not an enum");
                    }
                    yield ed.getEntries().stream().filter(e -> e.getNameAsString().equals(target.name)).findFirst().orElseThrow(() -> new IllegalStateException("Enum constant not found: " + target.name));
                }
            case "STATEMENT" ->
                resolveStatementTarget(owner, target, payload);
            case "INITIALIZER" ->
                {
                    boolean isStatic = "<clinit>".equals(target.name) || Boolean.TRUE.equals(ast.asBoolean(payload.get("static")));
                    boolean isInstance = "<init-block>".equals(target.name) || Boolean.FALSE.equals(ast.asBoolean(payload.get("static")));
                    int idx = target.index != null ? target.index : 0;
                    if (isStatic) {
                        List<InitializerDeclaration> inits = javaPatchProcessor.findInitializersPublic(owner, true);
                        if (idx < 0 || idx >= inits.size()) {
                            throw new IllegalStateException("Static initializer not found at index " + idx + " in " + owner.label());
                        }
                        yield inits.get(idx);
                    } else if (isInstance) {
                        List<InitializerDeclaration> inits = javaPatchProcessor.findInitializersPublic(owner, false);
                        if (idx < 0 || idx >= inits.size()) {
                            throw new IllegalStateException("Instance initializer not found at index " + idx + " in " + owner.label());
                        }
                        yield inits.get(idx);
                    } else {
                        List<InitializerDeclaration> staticInits = javaPatchProcessor.findInitializersPublic(owner, true);
                        if (idx >= 0 && idx < staticInits.size()) {
                            yield staticInits.get(idx);
                        }
                        List<InitializerDeclaration> instanceInits = javaPatchProcessor.findInitializersPublic(owner, false);
                        if (idx >= 0 && idx < instanceInits.size()) {
                            yield instanceInits.get(idx);
                        }
                        throw new IllegalStateException("Initializer not found at index " + idx + " in " + owner.label());
                    }
                }
            default ->
                throw new IllegalArgumentException("Unsupported JAVA_COMMENT scope: " + scope);
        };
    }

    private Statement resolveStatementTarget(MemberContainer owner, TargetSpec target, Map<String, Object> payload) {
        String anchor = ast.asString(payload.get("statementMatch"));
        if ((anchor == null || anchor.isBlank()) && target.statementMatch != null) {
            anchor = target.statementMatch;
        }
        if (anchor == null || anchor.isBlank()) {
            throw new IllegalArgumentException("scope=STATEMENT requires payload.statementMatch");
        }
        BlockStmt body = resolveCallableOrInitializerBody(owner, target, payload);
        String finalAnchor = anchor;
        List<Statement> candidates = body.findAll(Statement.class).stream().filter(s -> !(s instanceof BlockStmt)).filter(s -> s.toString().contains(finalAnchor)).filter(s -> s.getChildNodes().stream().noneMatch(child -> hasMatchingStatementDescendant(child, finalAnchor))).toList();
        if (candidates.isEmpty()) {
            throw new IllegalStateException("Statement matching '" + anchor + "' not found");
        }
        Integer stmtIdx = payload.containsKey("statementIndex") ? ast.asInteger(payload.get("statementIndex")) : target.statementIndex;
        int idx = stmtIdx != null ? stmtIdx : 0;
        if (idx < 0 || idx >= candidates.size()) {
            throw new IllegalStateException("Statement index " + idx + " out of bounds for '" + anchor + "' (matches=" + candidates.size() + ")");
        }
        return candidates.get(idx);
    }

    private boolean hasMatchingStatementDescendant(Node node, String anchor) {
        if (node instanceof Statement s && !(s instanceof BlockStmt) && s.toString().contains(anchor)) {
            return true;
        }
        for (Node child : node.getChildNodes()) {
            if (hasMatchingStatementDescendant(child, anchor)) {
                return true;
            }
        }
        return false;
    }

    private BlockStmt resolveCallableOrInitializerBody(MemberContainer owner, TargetSpec target, Map<String, Object> payload) {
        if ("<clinit>".equals(target.name)) {
            List<InitializerDeclaration> inits = javaPatchProcessor.findInitializersPublic(owner, true);
            int idx = target.index != null ? target.index : 0;
            if (idx < 0 || idx >= inits.size()) {
                throw new IllegalStateException("Static initializer not found at index " + idx);
            }
            return inits.get(idx).getBody();
        }
        String ownerSimple = owner.typeDeclaration() != null ? owner.typeDeclaration().getNameAsString() : null;
        if ("<init>".equals(target.name) || (target.name != null && target.name.equals(ownerSimple))) {
            if (Boolean.TRUE.equals(ast.asBoolean(payload.get("compact")))) {
                return owner.members().stream().filter(m -> m instanceof CompactConstructorDeclaration).map(m -> ((CompactConstructorDeclaration) m).getBody()).findFirst().orElseThrow(() -> new IllegalStateException("Compact constructor not found"));
            }
            return javaPatchProcessor.findConstructorPublic(owner, target.signature).getBody();
        }
        if ("<init-block>".equals(target.name)) {
            List<InitializerDeclaration> inits = javaPatchProcessor.findInitializersPublic(owner, false);
            int idx = target.index != null ? target.index : 0;
            if (idx < 0 || idx >= inits.size()) {
                throw new IllegalStateException("Instance initializer not found at index " + idx);
            }
            return inits.get(idx).getBody();
        }
        MethodDeclaration md = javaPatchProcessor.findMethodPublic(owner, target.name, target.signature);
        return md.getBody().orElseThrow(() -> new IllegalStateException("Method has no body"));
    }

    private Comment buildComment(Map<String, Object> payload) {
        return buildComment(payload, null);
    }

    private String formatJavadocContent(String text, Node targetNode) {
        String normalized = text.replace("\r\n", "\n");
        if (normalized.startsWith("\n") || normalized.contains("\n *")) {
            return normalized;
        }
        String indent = targetNode != null ? targetNode.getBegin().map(pos -> " ".repeat(Math.max(0, pos.column - 1))).orElse("") : "";
        String[] lines = normalized.split("\n", -1);
        StringBuilder sb = new StringBuilder("\n");
        for (String line : lines) {
            if (line.isEmpty()) {
                sb.append(indent).append(" *\n");
            } else {
                sb.append(indent).append(" * ").append(line).append("\n");
            }
        }
        sb.append(indent).append(" ");
        return sb.toString();
    }

    private Comment buildComment(Map<String, Object> payload, Node targetNode) {
        String text = ast.asString(payload.get("text"));
        if (text == null) {
            throw new IllegalArgumentException("JAVA_COMMENT requires payload.text");
        }
        String kind = ast.asString(payload.getOrDefault("kind", "JAVADOC")).toUpperCase(Locale.ROOT);
        return switch(kind) {
            case "JAVADOC" ->
                new TraditionalJavadocComment(formatJavadocContent(text, targetNode));
            case "MARKDOWN" ->
                new MarkdownComment(ast.formatMarkdownContent(text));
            case "LINE" ->
                new LineComment(" " + text.replace("\n", " "));
            case "BLOCK" ->
                new BlockComment(" " + text + " ");
            default ->
                throw new IllegalArgumentException("Unsupported comment kind: " + kind);
        };
    }

    private String applyOnUnit(CompilationUnit cu, ChangeOperation op, TargetSpec target, String scope, Map<String, Object> payload) {
        if ("FILE_HEADER".equals(scope)) {
            if (op.action == ActionType.DELETE) {
                cu.removeComment();
            } else {
                cu.setComment(buildComment(payload, cu));
            }
            return op.action + " file header comment in " + op.filePath;
        }
        if ("PACKAGE".equals(scope)) {
            PackageDeclaration pd = cu.getPackageDeclaration().orElseThrow(() -> new IllegalStateException("No package declaration in " + op.filePath));
            if (op.action == ActionType.DELETE) {
                pd.removeComment();
            } else {
                pd.setComment(buildComment(payload, pd));
            }
            return op.action + " package comment in " + op.filePath;
        }
        Node targetNode = resolveCommentTarget(cu, target, scope, payload);
        if (op.action == ActionType.DELETE) {
            targetNode.removeComment();
        } else {
            targetNode.setComment(buildComment(payload, targetNode));
        }
        return op.action + " comment on " + scope + " in " + op.filePath;
    }
}
