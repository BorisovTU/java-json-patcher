package ru.borisov.console.engine;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.comments.Comment;
import com.github.javaparser.ast.comments.JavadocComment;
import com.github.javaparser.ast.comments.MarkdownComment;
import com.github.javaparser.ast.comments.TraditionalJavadocComment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Updates Javadoc and Java 23+ Markdown doc comments during type and member refactorings.
 */
final class JavadocReferenceUpdater {

    boolean updateTypeDocComments(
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
        List<Comment> comments = collectAllComments(cu);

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
            if (!visited.add(comment) || !isDocComment(comment)) {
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

    /**
     * Scoped member doc-comment updater: avoids corrupting unrelated {@code OtherClass#member} references.
     */
    boolean updateMemberDocComments(
            CompilationUnit cu,
            String ownerFqn,
            String ownerSimple,
            String ownerTypeChain,
            boolean insideOwnerCu,
            boolean importsOrSamePackage,
            String oldName,
            String newName) {
        boolean changed = false;
        Set<Comment> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Comment> comments = collectAllComments(cu);

        Pattern fqnMemberPattern = Pattern.compile(
                "((?<![\\w$.])" + Pattern.quote(ownerFqn) + "#)" + Pattern.quote(oldName) + "(?![\\w$])");
        Pattern chainMemberPattern = (importsOrSamePackage && ownerTypeChain != null && !ownerTypeChain.equals(ownerSimple))
                ? Pattern.compile("((?<![\\w$.])" + Pattern.quote(ownerTypeChain) + "#)" + Pattern.quote(oldName) + "(?![\\w$])")
                : null;
        Pattern simpleMemberPattern = (insideOwnerCu || importsOrSamePackage)
                ? Pattern.compile("((?<![\\w$.])" + Pattern.quote(ownerSimple) + "#)" + Pattern.quote(oldName) + "(?![\\w$])")
                : null;
        // Unqualified #member is only valid inside the owner compilation unit (or subtype in same file)
        Pattern unqualifiedMemberPattern = insideOwnerCu
                ? Pattern.compile("((?<![\\w$.])#)" + Pattern.quote(oldName) + "(?![\\w$])")
                : null;

        for (Comment c : comments) {
            if (!visited.add(c) || !isDocComment(c)) {
                continue;
            }
            String orig = c.getContent();
            String upd = fqnMemberPattern.matcher(orig).replaceAll("$1" + Matcher.quoteReplacement(newName));
            if (chainMemberPattern != null) {
                upd = chainMemberPattern.matcher(upd).replaceAll("$1" + Matcher.quoteReplacement(newName));
            }
            if (simpleMemberPattern != null) {
                upd = simpleMemberPattern.matcher(upd).replaceAll("$1" + Matcher.quoteReplacement(newName));
            }
            if (unqualifiedMemberPattern != null) {
                upd = unqualifiedMemberPattern.matcher(upd).replaceAll("$1" + Matcher.quoteReplacement(newName));
            }
            if (!upd.equals(orig)) {
                replaceCommentContent(c, upd);
                changed = true;
            }
        }
        return changed;
    }

    private List<Comment> collectAllComments(CompilationUnit cu) {
        List<Comment> comments = new ArrayList<>();
        cu.getComment().ifPresent(comments::add);
        comments.addAll(cu.getAllContainedComments());
        return comments;
    }

    private boolean isDocComment(Comment c) {
        return c instanceof JavadocComment
                || c instanceof TraditionalJavadocComment
                || c instanceof MarkdownComment;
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
}
