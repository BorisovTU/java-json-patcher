package ru.borisov.console.engine;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.AnnotationMemberDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.PatternExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.ReferenceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.TypeParameter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * Rewrites {@link ClassOrInterfaceType} nodes across a {@link CompilationUnit} in a way
 * that stays compatible with JavaParser's LexicalPreservingPrinter.
 */
final class AstTypeRewriter {

    private final AstHelper ast;

    AstTypeRewriter(AstHelper ast) {
        this.ast = ast;
    }

    String qualifiedTypeNameWithoutArgs(ClassOrInterfaceType t) {
        String name = t.getNameAsString();
        if (t.getScope().isEmpty()) {
            return name;
        }
        return qualifiedTypeNameWithoutArgs(t.getScope().get()) + "." + name;
    }

    void applyQualifiedTypeReplacement(ClassOrInterfaceType target, String replaceFqn) {
        ClassOrInterfaceType replacement = ast.parseClassOrInterfaceType(replaceFqn);
        target.setName(replacement.getName().clone());
        target.setScope(replacement.getScope().map(ClassOrInterfaceType::clone).orElse(null));
    }

    boolean rewriteClassOrInterfaceTypes(
            CompilationUnit cu, BiPredicate<ClassOrInterfaceType, ClassOrInterfaceType> mutator) {
        boolean changed = false;
        Set<Node> updatedSubtrees = Collections.newSetFromMap(new IdentityHashMap<>());

        for (VariableDeclarator vd : cu.findAll(VariableDeclarator.class)) {
            Type orig = vd.getType();
            Type clone = orig.clone();
            if (rewriteSubtreeTypes(orig, clone, mutator)) {
                Type parsed = ast.parseType(clone.toString());
                vd.setType(parsed);
                updatedSubtrees.add(parsed);
                changed = true;
            }
        }

        for (Parameter p : cu.findAll(Parameter.class)) {
            if (p.getParentNode().orElse(null) instanceof CatchClause) {
                continue;
            }
            Type orig = p.getType();
            Type clone = orig.clone();
            if (rewriteSubtreeTypes(orig, clone, mutator)) {
                Type parsed = ast.parseType(clone.toString());
                p.setType(parsed);
                updatedSubtrees.add(parsed);
                changed = true;
            }
        }

        for (CatchClause cc : cu.findAll(CatchClause.class)) {
            Parameter p = cc.getParameter();
            Type orig = p.getType();
            Type clone = orig.clone();
            if (rewriteSubtreeTypes(orig, clone, mutator)) {
                Statement parsedTry = ast.parseStatement("try {} catch (" + clone + " __e) {}");
                if (parsedTry instanceof TryStmt ts && !ts.getCatchClauses().isEmpty()) {
                    Type parsedType = ts.getCatchClauses().get(0).getParameter().getType().clone();
                    p.setType(parsedType);
                    updatedSubtrees.add(parsedType);
                    changed = true;
                }
            }
        }

        for (MethodDeclaration md : cu.findAll(MethodDeclaration.class)) {
            Type orig = md.getType();
            Type clone = orig.clone();
            if (rewriteSubtreeTypes(orig, clone, mutator)) {
                Type parsed = ast.parseType(clone.toString());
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
            Type orig = amd.getType();
            Type clone = orig.clone();
            if (rewriteSubtreeTypes(orig, clone, mutator)) {
                Type parsed = ast.parseType(clone.toString());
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
            Type orig = cast.getType();
            Type clone = orig.clone();
            if (rewriteSubtreeTypes(orig, clone, mutator)) {
                Type parsed = ast.parseType(clone.toString());
                cast.setType(parsed);
                updatedSubtrees.add(parsed);
                changed = true;
            }
        }

        for (MethodCallExpr mce : cu.findAll(MethodCallExpr.class)) {
            if (mce.getTypeArguments().isPresent()) {
                Optional<NodeList<Type>> updated =
                        rewriteTypeArgumentList(mce.getTypeArguments().get(), mutator, updatedSubtrees);
                if (updated.isPresent()) {
                    mce.setTypeArguments(updated.get());
                    changed = true;
                }
            }
        }

        for (ExplicitConstructorInvocationStmt ecis : cu.findAll(ExplicitConstructorInvocationStmt.class)) {
            if (ecis.getTypeArguments().isPresent()) {
                Optional<NodeList<Type>> updated =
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

    private Optional<NodeList<Type>> rewriteTypeArgumentList(
            NodeList<Type> origArgs,
            BiPredicate<ClassOrInterfaceType, ClassOrInterfaceType> mutator,
            Set<Node> updatedSubtrees) {
        NodeList<Type> newArgs = new NodeList<>();
        boolean argsChanged = false;
        for (Type origArg : origArgs) {
            Type clone = origArg.clone();
            if (rewriteSubtreeTypes(origArg, clone, mutator)) {
                Type parsed = ast.parseType(clone.toString());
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
}
