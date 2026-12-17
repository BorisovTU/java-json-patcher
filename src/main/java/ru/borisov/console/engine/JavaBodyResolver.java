package ru.borisov.console.engine;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.borisov.console.engine.JavaPatchProcessor.MemberContainer;
import ru.borisov.console.model.PatchModels.TargetSpec;

import java.util.List;
import java.util.Map;

/**
 * Shared AST helpers for locating callable/initializer bodies, targeting statements,
 * and safely renaming local/parameter identifier references within lexical scope.
 */
public final class JavaBodyResolver {

    public record CallableBody(BlockStmt body, boolean isConstructor) {
    }

    private JavaBodyResolver() {
    }

    public static CallableBody resolveCallableOrInitializerBody(
            AstHelper ast,
            JavaPatchProcessor javaPatchProcessor,
            MemberContainer owner,
            TargetSpec target,
            Map<String, Object> payload) {
        if ("<clinit>".equals(target.name)) {
            List<InitializerDeclaration> inits = javaPatchProcessor.findInitializersPublic(owner, true);
            int idx = target.index != null ? target.index : 0;
            if (idx < 0 || idx >= inits.size()) {
                throw new IllegalStateException("Static initializer not found at index " + idx);
            }
            return new CallableBody(inits.get(idx).getBody(), false);
        }
        if ("<init-block>".equals(target.name)) {
            List<InitializerDeclaration> inits = javaPatchProcessor.findInitializersPublic(owner, false);
            int idx = target.index != null ? target.index : 0;
            if (idx < 0 || idx >= inits.size()) {
                throw new IllegalStateException("Instance initializer not found at index " + idx);
            }
            return new CallableBody(inits.get(idx).getBody(), false);
        }
        String ownerSimple = owner.typeDeclaration() != null ? owner.typeDeclaration().getNameAsString() : null;
        if ("<init>".equals(target.name) || (target.name != null && target.name.equals(ownerSimple))) {
            if (Boolean.TRUE.equals(ast.asBoolean(payload.get("compact")))) {
                BlockStmt compactBody = owner.members().stream()
                        .filter(m -> m instanceof CompactConstructorDeclaration)
                        .map(m -> ((CompactConstructorDeclaration) m).getBody())
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException("Compact constructor not found"));
                return new CallableBody(compactBody, true);
            }
            return new CallableBody(
                    javaPatchProcessor.findConstructorPublic(owner, target.signature).getBody(), true);
        }
        MethodDeclaration md = javaPatchProcessor.findMethodPublic(owner, target.name, target.signature);
        BlockStmt body = md.getBody().orElseThrow(() -> new IllegalStateException("Method has no body"));
        return new CallableBody(body, false);
    }

    public static Statement resolveStatementTarget(BlockStmt body, String anchor, Integer statementIndex) {
        List<Statement> candidates = body.findAll(Statement.class).stream()
                .filter(s -> !(s instanceof BlockStmt))
                .filter(s -> s.toString().contains(anchor))
                .filter(s -> s.getChildNodes().stream()
                        .noneMatch(child -> hasMatchingStatementDescendant(child, anchor)))
                .toList();
        if (candidates.isEmpty()) {
            throw new IllegalStateException("Statement matching '" + anchor + "' not found");
        }
        int idx = statementIndex != null ? statementIndex : 0;
        if (idx < 0 || idx >= candidates.size()) {
            throw new IllegalStateException(
                    "Statement index " + idx + " out of bounds for '" + anchor + "' (matches=" + candidates.size() + ")");
        }
        return candidates.get(idx);
    }

    public static boolean hasMatchingStatementDescendant(Node node, String anchor) {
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

    /**
     * Renames references to a parameter or exception variable within the given body/scope,
     * respecting inner shadowing declarations.
     */
    public static void renameIdentifierInScope(Node scopeRoot, String oldName, String newName) {
        if (scopeRoot == null || oldName == null || newName == null
                || oldName.isBlank() || newName.isBlank() || oldName.equals(newName)) {
            return;
        }
        renameNodeRecursive(scopeRoot, oldName, newName, true);
    }

    /**
     * Renames references to a local variable declarator in its enclosing lexical scope
     * (remaining statements of the enclosing block, or the body/clauses of a for/for-each/try-with-resources).
     */
    public static void renameLocalVariableUsages(VariableDeclarator vd, String oldName, String newName) {
        if (vd == null || oldName == null || newName == null
                || oldName.isBlank() || newName.isBlank() || oldName.equals(newName)) {
            return;
        }
        Node declExpr = vd.getParentNode().orElse(null);
        if (!(declExpr instanceof VariableDeclarationExpr vde)) {
            return;
        }
        // Check siblings declared after this variable in the same VariableDeclarationExpr (e.g., int a = 1, b = a + 1;)
        int varIdx = vde.getVariables().indexOf(vd);
        for (int i = varIdx + 1; i < vde.getVariables().size(); i++) {
            vde.getVariables().get(i).getInitializer()
                    .ifPresent(init -> renameNodeRecursive(init, oldName, newName, false));
        }

        Node vdeParent = vde.getParentNode().orElse(null);
        if (vdeParent instanceof ForStmt forStmt) {
            forStmt.getCompare().ifPresent(c -> renameNodeRecursive(c, oldName, newName, false));
            forStmt.getUpdate().forEach(u -> renameNodeRecursive(u, oldName, newName, false));
            renameNodeRecursive(forStmt.getBody(), oldName, newName, false);
            return;
        }
        if (vdeParent instanceof ForEachStmt forEachStmt) {
            renameNodeRecursive(forEachStmt.getBody(), oldName, newName, false);
            return;
        }
        if (vdeParent instanceof TryStmt tryStmt) {
            int resIdx = tryStmt.getResources().indexOf(vde);
            for (int i = resIdx + 1; i < tryStmt.getResources().size(); i++) {
                renameNodeRecursive(tryStmt.getResources().get(i), oldName, newName, false);
            }
            renameNodeRecursive(tryStmt.getTryBlock(), oldName, newName, false);
            return;
        }
        if (vdeParent instanceof Statement declStmt) {
            Node blockParent = declStmt.getParentNode().orElse(null);
            if (blockParent instanceof BlockStmt block) {
                int stmtIdx = block.getStatements().indexOf(declStmt);
                for (int i = stmtIdx + 1; i < block.getStatements().size(); i++) {
                    renameNodeRecursive(block.getStatements().get(i), oldName, newName, false);
                }
            } else if (blockParent instanceof SwitchEntry switchEntry) {
                int stmtIdx = switchEntry.getStatements().indexOf(declStmt);
                for (int i = stmtIdx + 1; i < switchEntry.getStatements().size(); i++) {
                    renameNodeRecursive(switchEntry.getStatements().get(i), oldName, newName, false);
                }
            }
        }
    }

    private static void renameNodeRecursive(Node node, String oldName, String newName, boolean isRoot) {
        if (!isRoot) {
            if (node instanceof LambdaExpr le) {
                boolean shadowed = le.getParameters().stream()
                        .anyMatch(p -> p.getNameAsString().equals(oldName));
                if (shadowed) {
                    return;
                }
            } else if (node instanceof CatchClause cc) {
                if (cc.getParameter().getNameAsString().equals(oldName)) {
                    return;
                }
            } else if (node instanceof CallableDeclaration<?> cd) {
                boolean shadowed = cd.getParameters().stream()
                        .anyMatch(p -> p.getNameAsString().equals(oldName));
                if (shadowed) {
                    return;
                }
            } else if (node instanceof TypeDeclaration<?> td) {
                if (declaresFieldNamed(td.getMembers(), oldName)) {
                    return;
                }
            } else if (node instanceof ObjectCreationExpr oce && oce.getAnonymousClassBody().isPresent()) {
                if (declaresFieldNamed(oce.getAnonymousClassBody().get(), oldName)) {
                    return;
                }
            }
        }

        if (node instanceof NameExpr ne && ne.getNameAsString().equals(oldName)) {
            boolean isSwitchLabel = ne.getParentNode()
                    .filter(p -> p instanceof SwitchEntry)
                    .map(p -> ((SwitchEntry) p).getLabels().contains(ne))
                    .orElse(false);
            if (!isSwitchLabel) {
                ne.setName(newName);
            }
            return;
        }

        for (Node child : node.getChildNodes()) {
            renameNodeRecursive(child, oldName, newName, false);
        }
    }

    private static boolean declaresFieldNamed(List<BodyDeclaration<?>> members, String name) {
        for (BodyDeclaration<?> m : members) {
            if (m instanceof FieldDeclaration fd
                    && fd.getVariables().stream().anyMatch(v -> v.getNameAsString().equals(name))) {
                return true;
            }
        }
        return false;
    }
}
