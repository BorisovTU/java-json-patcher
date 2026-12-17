package ru.borisov.console.engine;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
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
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.UnionType;
import ru.borisov.console.engine.JavaPatchProcessor.MemberContainer;
import ru.borisov.console.model.PatchModels.*;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Handles method/constructor/initializer body constructs:
 * {@code JAVA_LOCAL_VARIABLE}, {@code JAVA_CATCH_CLAUSE}, {@code JAVA_SWITCH_ENTRY},
 * {@code JAVA_LAMBDA}, and {@code JAVA_LOCAL_TYPE}.
 */
final class JavaBodyConstructProcessor {

    private final AstHelper ast;
    private final JavaPatchProcessor parent;
    private final JavaFormattingSupport formattingSupport;

    JavaBodyConstructProcessor(
            AstHelper ast, JavaPatchProcessor parent, JavaFormattingSupport formattingSupport) {
        this.ast = ast;
        this.parent = parent;
        this.formattingSupport = formattingSupport;
    }

    String handleLocalVariable(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        MemberContainer owner = parent.resolveMemberContainerPublic(cu, target);
        BlockStmt body = JavaBodyResolver.resolveCallableOrInitializerBody(ast, parent, owner, target, payload).body();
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
            if (op.action == ActionType.DELETE && Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                return "SKIPPED missing local variable " + varName;
            }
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
            String newName = ast.asString(payload.get("newName"));
            String oldName = vd.getNameAsString();
            vd.setName(newName);
            if (!Boolean.FALSE.equals(ast.asBoolean(payload.get("updateReferences")))) {
                JavaBodyResolver.renameLocalVariableUsages(vd, oldName, newName);
            }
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

    String handleCatchClause(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        MemberContainer owner = parent.resolveMemberContainerPublic(cu, target);
        BlockStmt body = JavaBodyResolver.resolveCallableOrInitializerBody(ast, parent, owner, target, payload).body();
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
            Type catchType;
            if (rawTypes.size() == 1) {
                catchType = ast.parseType(rawTypes.get(0));
            } else {
                NodeList<ReferenceType> unionElems = new NodeList<>();
                for (String rtStr : rawTypes) {
                    Type parsed = ast.parseType(rtStr);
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
            if (op.action == ActionType.DELETE && Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                return "SKIPPED missing catch clause for " + exVar;
            }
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
                    Type parsed = ast.parseType(t);
                    if (parsed instanceof ReferenceType rt) {
                        unionElems.add(rt);
                    }
                }
                cc.getParameter().setType(new UnionType(unionElems));
            }
        }
        if (payload.containsKey("addExceptionTypes") || payload.containsKey("removeExceptionTypes")) {
            Type currentType = cc.getParameter().getType();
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
                    Type parsed = ast.parseType(t);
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
        if (payload.containsKey("newVariable")) {
            String oldVar = cc.getParameter().getNameAsString();
            String newVar = ast.asString(payload.get("newVariable"));
            cc.getParameter().setName(newVar);
            if (!payload.containsKey("body") && !Boolean.FALSE.equals(ast.asBoolean(payload.get("updateReferences")))) {
                JavaBodyResolver.renameIdentifierInScope(cc.getBody(), oldVar, newVar);
            }
        }
        return "MODIFIED catch clause for " + exVar;
    }

    String handleSwitchEntry(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        MemberContainer owner = parent.resolveMemberContainerPublic(cu, target);
        BlockStmt body = JavaBodyResolver.resolveCallableOrInitializerBody(ast, parent, owner, target, payload).body();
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
            Optional<SwitchEntry> opt = entries.stream()
                    .filter(e -> switchEntryMatchesLabel(e, label))
                    .findFirst();
            if (opt.isEmpty()) {
                if (op.action == ActionType.DELETE && Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                    return "SKIPPED missing switch entry for label " + label;
                }
                throw new IllegalStateException("Switch entry with label '" + label + "' not found");
            }
            matched = opt.get();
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

    String handleLambda(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        MemberContainer owner = parent.resolveMemberContainerPublic(cu, target);
        BlockStmt body = JavaBodyResolver.resolveCallableOrInitializerBody(ast, parent, owner, target, payload).body();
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
            if (op.action == ActionType.DELETE && Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                return "SKIPPED missing lambda expression";
            }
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

    String handleLocalType(
            CompilationUnit cu, ChangeOperation op, TargetSpec target, Map<String, Object> payload) {
        if (op.action == ActionType.CREATE) {
            MemberContainer owner = parent.resolveMemberContainerPublic(cu, target);
            BlockStmt body = JavaBodyResolver.resolveCallableOrInitializerBody(ast, parent, owner, target, payload).body();
            String rawCode = ast.asString(payload.get("rawCode"));
            if (rawCode == null || rawCode.isBlank()) {
                throw new IllegalArgumentException("JAVA_LOCAL_TYPE CREATE requires payload.rawCode");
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
            boolean exists = body.findAll(TypeDeclaration.class).stream()
                    .anyMatch(td -> td.getParentNode().map(p -> p instanceof Statement).orElse(false)
                            && td.getNameAsString().equals(localTd.getNameAsString()));
            if (exists) {
                if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifNotExists")))) {
                    return "SKIPPED existing local type " + localTd.getNameAsString();
                }
                throw new IllegalStateException("Local type already exists: " + localTd.getNameAsString());
            }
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

        // MODIFY / DELETE local type inside enclosing callable body or type
        String localName = (target.localType != null && !target.localType.isBlank())
                ? target.localType
                : ast.asString(payload.get("name"));
        if (localName == null || localName.isBlank()) {
            throw new IllegalArgumentException("JAVA_LOCAL_TYPE " + op.action + " requires target.localType or payload.name");
        }
        TargetSpec baseTarget = new TargetSpec();
        baseTarget.enclosingType = target.enclosingType;
        baseTarget.enumConstant = target.enumConstant;
        baseTarget.anonymousClassIndex = target.anonymousClassIndex;
        baseTarget.name = target.name;
        baseTarget.signature = target.signature;
        baseTarget.index = target.index;

        MemberContainer owner = parent.resolveMemberContainerPublic(cu, baseTarget);
        Node searchRoot = (target.name != null && !target.name.isBlank())
                ? JavaBodyResolver.resolveCallableOrInitializerBody(ast, parent, owner, baseTarget, payload).body()
                : owner.typeDeclaration();
        if (searchRoot == null) {
            throw new IllegalStateException("Cannot resolve search scope for local type " + localName);
        }

        TypeDeclaration<?> localTd = searchRoot.findAll(TypeDeclaration.class).stream()
                .filter(td -> td.getParentNode().map(p -> p instanceof Statement).orElse(false)
                        && td.getNameAsString().equals(localName))
                .findFirst()
                .orElse(null);
        if (localTd == null) {
            if (op.action == ActionType.DELETE && Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                return "SKIPPED missing local type " + localName;
            }
            throw new IllegalStateException("Local type not found: " + localName);
        }
        Statement parentStmt = (Statement) localTd.getParentNode().orElseThrow();

        if (op.action == ActionType.DELETE) {
            parentStmt.remove();
            return "DELETED local type " + localName;
        }
        if (op.action == ActionType.MODIFY) {
            if (payload.containsKey("rawCode")) {
                BlockStmt parsed = ast.parseBlock("{\n" + ast.asString(payload.get("rawCode")) + "\n}");
                if (parsed.getStatements().isEmpty()) {
                    throw new IllegalArgumentException("No local type declaration found in rawCode");
                }
                parentStmt.replace(parsed.getStatement(0).clone());
                return "MODIFIED local type " + localName;
            }
            parent.modifyTypeDeclarationPublic(localTd, payload);
            return "MODIFIED local type " + localName;
        }
        throw new UnsupportedOperationException("Unsupported action for JAVA_LOCAL_TYPE: " + op.action);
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
