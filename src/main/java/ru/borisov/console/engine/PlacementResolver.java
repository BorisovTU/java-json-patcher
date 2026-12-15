package ru.borisov.console.engine;

import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.nodeTypes.NodeWithModifiers;
import ru.borisov.console.model.PatchModels;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

public class PlacementResolver {

    private final AstHelper astHelper;

    public PlacementResolver(AstHelper astHelper) {
        this.astHelper = astHelper;
    }

    public void insertMember(TypeDeclaration<?> owner, BodyDeclaration<?> newMember, PatchModels.PlacementSpec placement) {
        insertMember(owner.getMembers(), newMember, placement);
    }

    public void insertMember(
            NodeList<BodyDeclaration<?>> members,
            BodyDeclaration<?> newMember,
            PatchModels.PlacementSpec placement) {
        if (placement == null || placement.strategy == null) {
            PatchModels.BlockType inferred = inferBlock(newMember);
            int idx = findBlockEndOrCanonicalIndex(members, inferred, List.of());
            members.add(idx, newMember);
            return;
        }

        switch (placement.strategy) {
            case START -> members.add(0, newMember);
            case END -> members.add(newMember);
            case AT_INDEX -> {
                int idx = clamp(placement.index != null ? placement.index : members.size(), 0, members.size());
                members.add(idx, newMember);
            }
            case AFTER_MEMBER -> {
                int anchorIdx = findMemberAnchorIndex(members, placement.anchor);
                members.add(anchorIdx + 1, newMember);
            }
            case BEFORE_MEMBER -> {
                int anchorIdx = findMemberAnchorIndex(members, placement.anchor);
                members.add(anchorIdx, newMember);
            }
            case FIRST_IN_BLOCK -> {
                PatchModels.BlockType block = placement.block != null ? placement.block : inferBlock(newMember);
                int idx = findBlockStartOrCanonicalIndex(members, block, placement.blockModifiers);
                members.add(idx, newMember);
            }
            case LAST_IN_BLOCK -> {
                PatchModels.BlockType block = placement.block != null ? placement.block : inferBlock(newMember);
                int idx = findBlockEndOrCanonicalIndex(members, block, placement.blockModifiers);
                members.add(idx, newMember);
            }
        }
    }

    public <T extends Node> void insertByName(
            NodeList<T> list,
            T item,
            PatchModels.PlacementSpec placement,
            Function<T, String> nameExtractor) {
        if (placement == null || placement.strategy == null || placement.strategy == PatchModels.PlacementStrategy.END) {
            list.add(item);
            return;
        }
        switch (placement.strategy) {
            case START -> list.add(0, item);
            case AT_INDEX -> {
                int idx = clamp(placement.index != null ? placement.index : list.size(), 0, list.size());
                list.add(idx, item);
            }
            case AFTER_MEMBER -> {
                int idx = findByName(list, placement.anchor, nameExtractor);
                list.add(idx + 1, item);
            }
            case BEFORE_MEMBER -> {
                int idx = findByName(list, placement.anchor, nameExtractor);
                list.add(idx, item);
            }
            default -> list.add(item);
        }
    }

    private <T extends Node> int findByName(NodeList<T> list, String anchor, Function<T, String> nameExtractor) {
        if (anchor == null || anchor.isBlank()) {
            throw new IllegalArgumentException("Placement strategy requires 'anchor'");
        }
        for (int i = 0; i < list.size(); i++) {
            if (anchor.equals(nameExtractor.apply(list.get(i)))) {
                return i;
            }
        }
        throw new IllegalArgumentException("Anchor element not found: " + anchor);
    }

    private int findMemberAnchorIndex(NodeList<BodyDeclaration<?>> members, String anchor) {
        if (anchor == null || anchor.isBlank()) {
            throw new IllegalArgumentException("Placement AFTER_MEMBER / BEFORE_MEMBER requires 'anchor'");
        }
        String normAnchor = astHelper.normalizeSig(anchor);
        long ctorCount = members.stream().filter(m -> m instanceof ConstructorDeclaration).count();

        Integer initAnchorIdx = tryMatchInitializerAnchor(members, normAnchor);
        if (initAnchorIdx != null) {
            return initAnchorIdx;
        }

        for (int i = 0; i < members.size(); i++) {
            BodyDeclaration<?> m = members.get(i);
            if (m instanceof FieldDeclaration fd) {
                boolean match = fd.getVariables().stream().anyMatch(v -> v.getNameAsString().equals(anchor));
                if (match) return i;
            } else if (m instanceof MethodDeclaration md) {
                if (astHelper.matchesSignature(md, md.getNameAsString(), anchor)
                        && (anchor.contains("(") || md.getNameAsString().equals(anchor))) {
                    return i;
                }
                if (astHelper.normalizeSig(astHelper.callableSignature(md)).equals(normAnchor)
                        || md.getNameAsString().equals(anchor)) {
                    return i;
                }
            } else if (m instanceof ConstructorDeclaration cd) {
                if ("<init>".equals(normAnchor)) {
                    if (ctorCount == 1) return i;
                } else if (anchor.contains("(")) {
                    if (astHelper.matchesSignature(cd, null, anchor)) {
                        return i;
                    }
                } else if (cd.getNameAsString().equals(anchor)) {
                    return i;
                }
            } else if (m instanceof CompactConstructorDeclaration ccd) {
                if ("<compact>".equals(anchor) || ccd.getNameAsString().equals(anchor)) {
                    return i;
                }
            } else if (m instanceof TypeDeclaration<?> td) {
                if (td.getNameAsString().equals(anchor)) {
                    return i;
                }
            } else if (m instanceof AnnotationMemberDeclaration amd) {
                if (amd.getNameAsString().equals(anchor)) {
                    return i;
                }
            }
        }
        throw new IllegalArgumentException("Anchor member not found in type: " + anchor);
    }

    private Integer tryMatchInitializerAnchor(NodeList<BodyDeclaration<?>> members, String normAnchor) {
        String lower = normAnchor.toLowerCase(Locale.ROOT);
        boolean wantStatic;
        String suffix;
        if (lower.startsWith("<clinit>")) {
            wantStatic = true;
            suffix = lower.substring("<clinit>".length());
        } else if (lower.startsWith("<init-block>")) {
            wantStatic = false;
            suffix = lower.substring("<init-block>".length());
        } else {
            return null;
        }

        int targetOccurrence = 0;
        if (!suffix.isEmpty()) {
            if (!suffix.startsWith("[") || !suffix.endsWith("]")) {
                return null;
            }
            targetOccurrence = Integer.parseInt(suffix.substring(1, suffix.length() - 1));
        }

        int seen = 0;
        for (int i = 0; i < members.size(); i++) {
            if (members.get(i) instanceof InitializerDeclaration id && id.isStatic() == wantStatic) {
                if (seen == targetOccurrence) {
                    return i;
                }
                seen++;
            }
        }
        return null;
    }

    private int findBlockStartOrCanonicalIndex(
            NodeList<BodyDeclaration<?>> members, PatchModels.BlockType block, List<String> customMods) {
        for (int i = 0; i < members.size(); i++) {
            if (matchesBlock(members.get(i), block, customMods)) {
                return i;
            }
        }
        return findCanonicalInsertionIndex(members, block);
    }

    private int findBlockEndOrCanonicalIndex(
            NodeList<BodyDeclaration<?>> members, PatchModels.BlockType block, List<String> customMods) {
        int lastMatch = -1;
        for (int i = 0; i < members.size(); i++) {
            if (matchesBlock(members.get(i), block, customMods)) {
                lastMatch = i;
            }
        }
        if (lastMatch != -1) {
            return lastMatch + 1;
        }
        return findCanonicalInsertionIndex(members, block);
    }

    private int findCanonicalInsertionIndex(NodeList<BodyDeclaration<?>> members, PatchModels.BlockType targetBlock) {
        int targetRank = canonicalRank(targetBlock);
        for (int i = 0; i < members.size(); i++) {
            int memberRank = canonicalRank(inferBlock(members.get(i)));
            if (memberRank > targetRank) {
                return i;
            }
        }
        return members.size();
    }

    private boolean matchesBlock(BodyDeclaration<?> m, PatchModels.BlockType block, List<String> customMods) {
        return switch (block) {
            case PUBLIC_STATIC_FIELDS -> m instanceof FieldDeclaration fd
                    && fd.isPublic() && fd.isStatic();
            case STATIC_FIELDS -> m instanceof FieldDeclaration fd && fd.isStatic();
            case STATIC_INITIALIZERS -> m instanceof InitializerDeclaration id && id.isStatic();
            case INSTANCE_FIELDS -> m instanceof FieldDeclaration fd && !fd.isStatic();
            case INSTANCE_INITIALIZERS -> m instanceof InitializerDeclaration id && !id.isStatic();
            case CONSTRUCTORS -> m instanceof ConstructorDeclaration || m instanceof CompactConstructorDeclaration;
            case PUBLIC_STATIC_METHODS -> m instanceof MethodDeclaration md
                    && md.isPublic() && md.isStatic();
            case STATIC_METHODS -> m instanceof MethodDeclaration md && md.isStatic();
            case PUBLIC_METHODS -> (m instanceof MethodDeclaration md && md.isPublic() && !md.isStatic())
                    || m instanceof AnnotationMemberDeclaration;
            case PROTECTED_METHODS -> m instanceof MethodDeclaration md && md.isProtected() && !md.isStatic();
            case PACKAGE_PRIVATE_METHODS -> m instanceof MethodDeclaration md
                    && !md.isPublic() && !md.isProtected() && !md.isPrivate() && !md.isStatic();
            case PRIVATE_METHODS -> m instanceof MethodDeclaration md && md.isPrivate() && !md.isStatic();
            case NESTED_PUBLIC_STATIC -> m instanceof TypeDeclaration<?> td
                    && td.isPublic() && td.isStatic();
            case NESTED_TYPES -> m instanceof TypeDeclaration<?>;
            case CUSTOM_MODIFIERS -> hasAllModifiers(m, customMods);
            case ENUM_CONSTANTS -> false;
        };
    }

    private boolean hasAllModifiers(BodyDeclaration<?> m, List<String> customMods) {
        if (customMods == null || customMods.isEmpty() || !(m instanceof NodeWithModifiers<?> nwm)) {
            return false;
        }
        Set<Modifier.Keyword> required = customMods.stream()
                .map(astHelper::parseModifier)
                .collect(Collectors.toSet());
        Set<Modifier.Keyword> actual = nwm.getModifiers().stream()
                .map(Modifier::getKeyword)
                .collect(Collectors.toSet());
        return actual.containsAll(required);
    }

    private PatchModels.BlockType inferBlock(BodyDeclaration<?> m) {
        if (m instanceof FieldDeclaration fd) {
            if (fd.isPublic() && fd.isStatic()) return PatchModels.BlockType.PUBLIC_STATIC_FIELDS;
            if (fd.isStatic()) return PatchModels.BlockType.STATIC_FIELDS;
            return PatchModels.BlockType.INSTANCE_FIELDS;
        }
        if (m instanceof InitializerDeclaration id) {
            return id.isStatic()
                    ? PatchModels.BlockType.STATIC_INITIALIZERS
                    : PatchModels.BlockType.INSTANCE_INITIALIZERS;
        }
        if (m instanceof ConstructorDeclaration || m instanceof CompactConstructorDeclaration) {
            return PatchModels.BlockType.CONSTRUCTORS;
        }
        if (m instanceof MethodDeclaration md) {
            if (md.isPublic() && md.isStatic()) return PatchModels.BlockType.PUBLIC_STATIC_METHODS;
            if (md.isStatic()) return PatchModels.BlockType.STATIC_METHODS;
            if (md.isPublic()) return PatchModels.BlockType.PUBLIC_METHODS;
            if (md.isProtected()) return PatchModels.BlockType.PROTECTED_METHODS;
            if (md.isPrivate()) return PatchModels.BlockType.PRIVATE_METHODS;
            return PatchModels.BlockType.PACKAGE_PRIVATE_METHODS;
        }
        if (m instanceof AnnotationMemberDeclaration) {
            return PatchModels.BlockType.PUBLIC_METHODS;
        }
        if (m instanceof TypeDeclaration<?> td) {
            if (td.isPublic() && td.isStatic()) return PatchModels.BlockType.NESTED_PUBLIC_STATIC;
            return PatchModels.BlockType.NESTED_TYPES;
        }
        return PatchModels.BlockType.PUBLIC_METHODS;
    }

    private int canonicalRank(PatchModels.BlockType block) {
        return switch (block) {
            case ENUM_CONSTANTS -> 0;
            case PUBLIC_STATIC_FIELDS -> 10;
            case STATIC_FIELDS -> 20;
            case STATIC_INITIALIZERS -> 30;
            case INSTANCE_FIELDS -> 40;
            case INSTANCE_INITIALIZERS -> 45;
            case CONSTRUCTORS -> 50;
            case PUBLIC_STATIC_METHODS -> 60;
            case STATIC_METHODS -> 65;
            case PUBLIC_METHODS -> 70;
            case PROTECTED_METHODS -> 80;
            case PACKAGE_PRIVATE_METHODS -> 85;
            case PRIVATE_METHODS -> 90;
            case CUSTOM_MODIFIERS -> 95;
            case NESTED_PUBLIC_STATIC -> 100;
            case NESTED_TYPES -> 110;
        };
    }

    private int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }
}
