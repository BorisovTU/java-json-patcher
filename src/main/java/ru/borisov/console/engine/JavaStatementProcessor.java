package ru.borisov.console.engine;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.stmt.YieldStmt;
import com.github.javaparser.ast.type.ReferenceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.UnionType;
import ru.borisov.console.engine.JavaBodyResolver.CallableBody;
import ru.borisov.console.engine.JavaFormattingSupport.TransformResult;
import ru.borisov.console.engine.JavaPatchProcessor.MemberContainer;
import ru.borisov.console.model.PatchModels.CatchClauseSpec;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.StatementAction;
import ru.borisov.console.model.PatchModels.StatementPatchSpec;
import ru.borisov.console.model.PatchModels.TargetSpec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public class JavaStatementProcessor {

    private final AstHelper ast;
    private final JavaPatchProcessor javaPatchProcessor;
    private final JavaFormattingSupport formattingSupport;

    public JavaStatementProcessor(AstHelper ast, JavaPatchProcessor javaPatchProcessor) {
        this(ast, javaPatchProcessor, new JavaFormattingSupport(ast));
    }

    public JavaStatementProcessor(
            AstHelper ast, JavaPatchProcessor javaPatchProcessor, JavaFormattingSupport formattingSupport) {
        this.ast = ast;
        this.javaPatchProcessor = javaPatchProcessor;
        this.formattingSupport = formattingSupport;
    }

    public String apply(Path file, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        return apply(file, op, workspace, false);
    }

    public String apply(
            Path file, ChangeOperation op, ProjectWorkspace workspace, boolean defaultPreserveFormatting)
            throws IOException {
        return applyResult(file, op, workspace, defaultPreserveFormatting).toLegacyString();
    }

    public OperationResult applyResult(
            Path file, ChangeOperation op, ProjectWorkspace workspace, boolean defaultPreserveFormatting)
            throws IOException {
        if (!workspace.exists(file)) {
            throw new IllegalStateException("Java file does not exist: " + file);
        }
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();
        TargetSpec target = op.target != null ? op.target : new TargetSpec();
        StatementPatchSpec spec = ast.convertPayload(payload, StatementPatchSpec.class);
        if (spec.operation == null) {
            throw new IllegalArgumentException("JAVA_STATEMENT requires payload.operation");
        }
        String source = workspace.readString(file);
        boolean preserveFormatting = payload.containsKey("preserveFormatting")
                ? Boolean.TRUE.equals(ast.asBoolean(payload.get("preserveFormatting")))
                : defaultPreserveFormatting;

        TransformResult<String> result = formattingSupport.transform(
                file.toString(),
                () -> ast.parseCompilationUnit(source, file.toString()),
                preserveFormatting,
                cu -> applyOnUnit(cu, target, spec, payload)
        );

        workspace.writeString(file, result.rendered());
        String full = result.result() + " in " + op.filePath;
        return OperationResult.ofWarning(full, result.fallbackWarning());
    }

    private String applyOnUnit(
            CompilationUnit cu, TargetSpec target, StatementPatchSpec spec, Map<String, Object> payload) {
        MemberContainer owner = javaPatchProcessor.resolveMemberContainerPublic(cu, target);
        CallableBody callableBody = JavaBodyResolver.resolveCallableOrInitializerBody(
                ast, javaPatchProcessor, owner, target, payload);
        BlockStmt body = callableBody.body();

        String summary = switch (spec.operation) {
            case PREPEND -> {
                NodeList<Statement> newStmts = parseStatements(spec.code);
                int insertPos = 0;
                if (!Boolean.TRUE.equals(spec.allowBeforeSuper)
                        && callableBody.isConstructor()
                        && !body.getStatements().isEmpty()
                        && body.getStatement(0) instanceof ExplicitConstructorInvocationStmt) {
                    insertPos = 1;
                }
                for (int i = 0; i < newStmts.size(); i++) {
                    body.getStatements().add(insertPos + i, newStmts.get(i));
                }
                yield "PREPEND " + newStmts.size() + " statement(s)";
            }
            case APPEND -> {
                NodeList<Statement> newStmts = parseStatements(spec.code);
                body.getStatements().addAll(newStmts);
                yield "APPEND " + newStmts.size() + " statement(s)";
            }
            case INSERT_BEFORE, INSERT_AFTER, REPLACE, DELETE, WRAP_TRY_CATCH -> {
                Statement targetStmt = resolveStatementTarget(body, target, spec);
                yield applyRelativeToStatement(targetStmt, spec);
            }
        };

        if (Boolean.TRUE.equals(ast.asBoolean(payload.get("removeUnusedImports")))) {
            ast.removeUnusedImports(cu);
        }
        return summary;
    }

    private String applyRelativeToStatement(Statement targetStmt, StatementPatchSpec spec) {
        Node parent = targetStmt.getParentNode()
                .orElseThrow(() -> new IllegalStateException("Target statement has no parent"));
        if (parent instanceof BlockStmt parentBlock) {
            return applyInStatementList(parentBlock.getStatements(), targetStmt, spec);
        }
        if (parent instanceof SwitchEntry switchEntry) {
            return applyInSwitchEntry(switchEntry, targetStmt, spec);
        }
        if (parent instanceof LambdaExpr && Boolean.TRUE.equals(spec.convertExpressionToBlock)) {
            return applyInExpressionLambda(targetStmt, spec);
        }
        // Одиночный statement без фигурных скобок (например, тело if/for без BlockStmt)
        return switch (spec.operation) {
            case INSERT_BEFORE -> {
                BlockStmt wrapped = new BlockStmt();
                wrapped.getStatements().addAll(parseStatements(spec.code));
                wrapped.addStatement(targetStmt.clone());
                targetStmt.replace(wrapped);
                yield "INSERT_BEFORE statement";
            }
            case INSERT_AFTER -> {
                BlockStmt wrapped = new BlockStmt();
                wrapped.addStatement(targetStmt.clone());
                wrapped.getStatements().addAll(parseStatements(spec.code));
                targetStmt.replace(wrapped);
                yield "INSERT_AFTER statement";
            }
            case REPLACE -> {
                NodeList<Statement> stmts = parseStatements(spec.code);
                if (stmts.size() == 1) {
                    targetStmt.replace(stmts.get(0));
                } else {
                    BlockStmt wrapped = new BlockStmt();
                    wrapped.getStatements().addAll(stmts);
                    targetStmt.replace(wrapped);
                }
                yield "REPLACE statement";
            }
            case DELETE -> {
                if (!targetStmt.remove()) {
                    targetStmt.replace(new BlockStmt());
                }
                yield "DELETE statement";
            }
            case WRAP_TRY_CATCH -> {
                targetStmt.replace(buildTryCatch(targetStmt.clone(), spec));
                yield "WRAP_TRY_CATCH statement";
            }
            default -> throw new UnsupportedOperationException("Unsupported operation: " + spec.operation);
        };
    }

    private String applyInStatementList(
            NodeList<Statement> statements, Statement targetStmt, StatementPatchSpec spec) {
        int idx = statements.indexOf(targetStmt);
        return switch (spec.operation) {
            case INSERT_BEFORE -> {
                NodeList<Statement> stmts = parseStatements(spec.code);
                for (int i = 0; i < stmts.size(); i++) {
                    statements.add(idx + i, stmts.get(i));
                }
                yield "INSERT_BEFORE statement (" + stmts.size() + " added)";
            }
            case INSERT_AFTER -> {
                NodeList<Statement> stmts = parseStatements(spec.code);
                for (int i = 0; i < stmts.size(); i++) {
                    statements.add(idx + 1 + i, stmts.get(i));
                }
                yield "INSERT_AFTER statement (" + stmts.size() + " added)";
            }
            case REPLACE -> {
                NodeList<Statement> stmts = parseStatements(spec.code);
                statements.remove(idx);
                for (int i = 0; i < stmts.size(); i++) {
                    statements.add(idx + i, stmts.get(i));
                }
                yield "REPLACE statement";
            }
            case DELETE -> {
                statements.remove(idx);
                yield "DELETE statement";
            }
            case WRAP_TRY_CATCH -> {
                TryStmt tryStmt = buildTryCatch(targetStmt.clone(), spec);
                statements.set(idx, tryStmt);
                yield "WRAP_TRY_CATCH statement";
            }
            default -> throw new UnsupportedOperationException("Unsupported operation: " + spec.operation);
        };
    }

    private String applyInSwitchEntry(SwitchEntry entry, Statement targetStmt, StatementPatchSpec spec) {
        if (entry.getType() == SwitchEntry.Type.STATEMENT_GROUP) {
            return applyInStatementList(entry.getStatements(), targetStmt, spec);
        }
        if (entry.getType() == SwitchEntry.Type.EXPRESSION
                || entry.getType() == SwitchEntry.Type.THROWS_STATEMENT) {
            if (spec.operation == StatementAction.DELETE) {
                entry.getStatements().remove(targetStmt);
                if (entry.getStatements().isEmpty()) {
                    entry.setType(SwitchEntry.Type.BLOCK);
                    entry.getStatements().add(new BlockStmt());
                }
                return "DELETE statement";
            }
            if (spec.operation == StatementAction.REPLACE) {
                NodeList<Statement> stmts = parseStatements(spec.code);
                if (stmts.size() == 1 && !(stmts.get(0) instanceof BlockStmt)) {
                    entry.getStatements().set(0, stmts.get(0));
                    return "REPLACE statement";
                }
                BlockStmt block = new BlockStmt();
                block.getStatements().addAll(stmts);
                entry.setType(SwitchEntry.Type.BLOCK);
                entry.getStatements().clear();
                entry.getStatements().add(block);
                return "REPLACE statement";
            }
            boolean insideSwitchExpr = entry.getParentNode().map(p -> p instanceof SwitchExpr).orElse(false);
            Statement preservedTarget = targetStmt.clone();
            if (insideSwitchExpr && preservedTarget instanceof ExpressionStmt es) {
                preservedTarget = new YieldStmt(es.getExpression().clone());
            }
            BlockStmt block = new BlockStmt();
            switch (spec.operation) {
                case INSERT_BEFORE -> {
                    block.getStatements().addAll(parseStatements(spec.code));
                    block.addStatement(preservedTarget);
                }
                case INSERT_AFTER -> {
                    block.addStatement(preservedTarget);
                    block.getStatements().addAll(parseStatements(spec.code));
                }
                case WRAP_TRY_CATCH -> block.addStatement(buildTryCatch(preservedTarget, spec));
                default -> throw new UnsupportedOperationException("Unsupported operation: " + spec.operation);
            }
            entry.setType(SwitchEntry.Type.BLOCK);
            entry.getStatements().clear();
            entry.getStatements().add(block);
            return spec.operation + " statement in switch rule";
        }
        return applyInStatementList(entry.getStatements(), targetStmt, spec);
    }

    private String applyInExpressionLambda(Statement targetStmt, StatementPatchSpec spec) {
        Statement preserved = targetStmt.clone();
        if (preserved instanceof ExpressionStmt es) {
            preserved = new ReturnStmt(es.getExpression().clone());
        }
        BlockStmt block = new BlockStmt();
        switch (spec.operation) {
            case INSERT_BEFORE -> {
                block.getStatements().addAll(parseStatements(spec.code));
                block.addStatement(preserved);
                targetStmt.replace(block);
                return "INSERT_BEFORE statement in lambda";
            }
            case INSERT_AFTER -> {
                block.addStatement(targetStmt.clone());
                block.getStatements().addAll(parseStatements(spec.code));
                targetStmt.replace(block);
                return "INSERT_AFTER statement in lambda";
            }
            case WRAP_TRY_CATCH -> {
                block.addStatement(buildTryCatch(preserved, spec));
                targetStmt.replace(block);
                return "WRAP_TRY_CATCH statement in lambda";
            }
            case REPLACE -> {
                NodeList<Statement> stmts = parseStatements(spec.code);
                if (stmts.size() == 1) {
                    targetStmt.replace(stmts.get(0));
                } else {
                    block.getStatements().addAll(stmts);
                    targetStmt.replace(block);
                }
                return "REPLACE statement in lambda";
            }
            case DELETE -> {
                targetStmt.replace(new BlockStmt());
                return "DELETE statement in lambda";
            }
            default -> throw new UnsupportedOperationException("Unsupported operation: " + spec.operation);
        }
    }

    private TryStmt buildTryCatch(Statement wrappedStmt, StatementPatchSpec spec) {
        BlockStmt tryBlock = new BlockStmt();
        tryBlock.addStatement(wrappedStmt);
        TryStmt tryStmt = new TryStmt();
        if (spec.resources != null && !spec.resources.isEmpty()) {
            NodeList<Expression> resourceExprs = new NodeList<>();
            for (String res : spec.resources) {
                if (res == null || res.isBlank()) {
                    throw new IllegalArgumentException("Try-with-resources entry must not be blank");
                }
                Statement parsedTry = ast.parseStatement("try (" + res.trim() + ") {}");
                if (!(parsedTry instanceof TryStmt ts) || ts.getResources().isEmpty()) {
                    throw new IllegalArgumentException("Invalid try-with-resources declaration: " + res);
                }
                resourceExprs.add(ts.getResources().get(0).clone());
            }
            tryStmt.setResources(resourceExprs);
        }
        tryStmt.setTryBlock(tryBlock);
        NodeList<CatchClause> clauses = new NodeList<>();
        if (spec.catchClauses != null && !spec.catchClauses.isEmpty()) {
            for (CatchClauseSpec clauseSpec : spec.catchClauses) {
                clauses.add(buildCatchClause(clauseSpec.types, clauseSpec.variable, clauseSpec.body));
            }
        } else if (spec.resources == null
                || spec.resources.isEmpty()
                || (spec.catchTypes != null && !spec.catchTypes.isEmpty())
                || (spec.catchBody != null && !spec.catchBody.isBlank())) {
            clauses.add(buildCatchClause(spec.catchTypes, spec.catchVariable, spec.catchBody));
        }
        tryStmt.setCatchClauses(clauses);
        if (spec.finallyBody != null && !spec.finallyBody.isBlank()) {
            tryStmt.setFinallyBlock(ast.parseBlock(spec.finallyBody));
        }
        return tryStmt;
    }

    private CatchClause buildCatchClause(List<String> rawTypes, String rawVar, String rawBody) {
        List<String> catchTypes = (rawTypes == null || rawTypes.isEmpty()) ? List.of("Exception") : rawTypes;
        String catchVar = (rawVar == null || rawVar.isBlank()) ? "e" : rawVar.trim();
        Type catchType;
        if (catchTypes.size() == 1) {
            catchType = ast.parseType(catchTypes.get(0));
        } else {
            NodeList<ReferenceType> unionElements = new NodeList<>();
            for (String ct : catchTypes) {
                Type parsed = ast.parseType(ct);
                if (!(parsed instanceof ReferenceType rt)) {
                    throw new IllegalArgumentException("Catch type must be a reference type: " + ct);
                }
                unionElements.add(rt);
            }
            catchType = new UnionType(unionElements);
        }
        BlockStmt catchBlock = ast.parseBlock(
                rawBody != null && !rawBody.isBlank()
                        ? rawBody
                        : "{ throw new RuntimeException(" + catchVar + "); }");
        return new CatchClause(new Parameter(catchType, catchVar), catchBlock);
    }

    private NodeList<Statement> parseStatements(String code) {
        Objects.requireNonNull(code, "JAVA_STATEMENT requires payload.code");
        if (code.isBlank()) {
            throw new IllegalArgumentException("JAVA_STATEMENT payload.code must not be blank");
        }
        BlockStmt parsed = ast.parseBlock(code);
        NodeList<Statement> stmts = new NodeList<>();
        parsed.getStatements().forEach(s -> stmts.add(s.clone()));
        if (stmts.isEmpty()) {
            throw new IllegalArgumentException("No statements parsed from payload.code");
        }
        return stmts;
    }

    private Statement resolveStatementTarget(BlockStmt body, TargetSpec target, StatementPatchSpec spec) {
        String anchor = (spec.statementMatch != null && !spec.statementMatch.isBlank())
                ? spec.statementMatch
                : target.statementMatch;
        if (anchor == null || anchor.isBlank()) {
            throw new IllegalArgumentException(
                    "Operation " + spec.operation + " requires payload.statementMatch or target.statementMatch");
        }
        Integer stmtIdx = spec.statementIndex != null ? spec.statementIndex : target.statementIndex;
        return JavaBodyResolver.resolveStatementTarget(body, anchor, stmtIdx);
    }
}
