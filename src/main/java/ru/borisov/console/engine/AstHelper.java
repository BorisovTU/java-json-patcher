package ru.borisov.console.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.comments.Comment;
import com.github.javaparser.ast.comments.JavadocComment;
import com.github.javaparser.ast.comments.MarkdownComment;
import com.github.javaparser.ast.comments.TraditionalJavadocComment;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.nodeTypes.NodeWithJavadoc;
import com.github.javaparser.ast.nodeTypes.NodeWithModifiers;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.TypeParameter;
import ru.borisov.console.model.PatchModels;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class AstHelper {

    private static final Pattern FQN_PREFIX = Pattern.compile("(?<![\\w$])([a-z_][a-zA-Z0-9_]*\\.)+([A-Z][\\w$]*)");

    private static final Pattern JAVADOC_TYPE_REF = Pattern.compile("(?:@throws|@exception|@see)\\s+([A-Za-z_][\\w$]*)|\\{@(?:link|linkplain|value)\\s+#?([A-Za-z_][\\w$]*)");

    private static final Pattern MARKDOWN_LINK_REF = Pattern.compile("\\[(?:[^\\]]*\\]\\[)?\\s*(?:[a-z_][a-zA-Z0-9_]*\\.)*([A-Z][\\w$]*(?:\\.[A-Z][\\w$]*)*)(?:#[^\\]\\s]*)?\\s*]");

    private final JavaParser javaParser;

    private final ObjectMapper objectMapper;

    private final ParserConfiguration.LanguageLevel languageLevel;

    public AstHelper(ParserConfiguration.LanguageLevel languageLevel, ObjectMapper objectMapper) {
        this.languageLevel = languageLevel;
        ParserConfiguration config = new ParserConfiguration().setLanguageLevel(languageLevel);
        config.setTabSize(1);
        this.javaParser = new JavaParser(config);
        this.objectMapper = objectMapper;
    }

    public JavaParser getJavaParser() {
        return javaParser;
    }

    public ParserConfiguration.LanguageLevel getLanguageLevel() {
        return languageLevel;
    }

    public <T> T convertPayload(Map<String, Object> payload, Class<T> clazz) {
        return objectMapper.convertValue(payload == null ? Map.of() : payload, clazz);
    }

    public <T> List<T> convertList(Object raw, Class<T> elementClass) {
        if (raw == null)
            return List.of();
        if (raw instanceof List<?> list) {
            return list.stream().map(item -> objectMapper.convertValue(item, elementClass)).toList();
        }
        throw new IllegalArgumentException("Expected list, got: " + raw.getClass().getSimpleName());
    }

    public List<String> asStringList(Object raw) {
        if (raw == null)
            return List.of();
        if (raw instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        throw new IllegalArgumentException("Expected string list");
    }

    public String asString(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }

    public Boolean asBoolean(Object raw) {
        if (raw == null)
            return null;
        if (raw instanceof Boolean b)
            return b;
        return Boolean.parseBoolean(String.valueOf(raw));
    }

    public Map<String, String> asStringMap(Object raw) {
        if (raw == null) {
            return Map.of();
        }
        if (!(raw instanceof Map<?, ?> m)) {
            throw new IllegalArgumentException("Expected map");
        }
        Map<String, String> res = new LinkedHashMap<>();
        m.forEach((k, v) -> res.put(String.valueOf(k), v == null ? null : String.valueOf(v)));
        return res;
    }

    public void addImportIfAbsent(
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

    public void addImportIfAbsent(CompilationUnit cu, PatchModels.ImportSpec imp) {
        addImportIfAbsent(cu, imp.name, imp.isStatic, imp.wildcard, imp.isModule);
    }

    public Integer asInteger(Object raw) {
        if (raw == null)
            return null;
        if (raw instanceof Number n)
            return n.intValue();
        return Integer.parseInt(String.valueOf(raw).trim());
    }

    public List<PatchModels.ImportSpec> parseImportSpecs(Object raw) {
        if (raw == null)
            return List.of();
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException("Expected list for imports");
        }
        List<PatchModels.ImportSpec> specs = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof String s) {
                String trimmed = s.trim();
                PatchModels.ImportSpec spec = new PatchModels.ImportSpec();
                if (trimmed.startsWith("import ")) {
                    trimmed = trimmed.substring("import ".length()).trim();
                }
                if (trimmed.endsWith(";")) {
                    trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
                }
                if (trimmed.startsWith("static ")) {
                    spec.isStatic = true;
                    trimmed = trimmed.substring("static ".length()).trim();
                }
                if (trimmed.startsWith("module ")) {
                    spec.isModule = true;
                    trimmed = trimmed.substring("module ".length()).trim();
                }
                if (trimmed.endsWith(".*")) {
                    spec.wildcard = true;
                    trimmed = trimmed.substring(0, trimmed.length() - 2);
                }
                if (spec.isModule && (spec.isStatic || spec.wildcard)) {
                    throw new IllegalArgumentException("Module import cannot be static or wildcard: " + s);
                }
                spec.name = trimmed;
                specs.add(spec);
            } else if (item instanceof Map<?, ?>) {
                PatchModels.ImportSpec spec = objectMapper.convertValue(item, PatchModels.ImportSpec.class);
                if (spec.name == null || spec.name.isBlank()) {
                    throw new IllegalArgumentException("ImportSpec requires non-empty 'name'");
                }
                if (spec.name.endsWith(".*")) {
                    spec.wildcard = true;
                    spec.name = spec.name.substring(0, spec.name.length() - 2);
                }
                if (spec.isModule && (spec.isStatic || spec.wildcard)) {
                    throw new IllegalArgumentException("Module import cannot be static or wildcard: " + spec.name);
                }
                specs.add(spec);
            } else {
                throw new IllegalArgumentException("Unsupported import entry: " + item);
            }
        }
        return specs;
    }

    public CompilationUnit parseCompilationUnit(String code, String fileName) {
        return unwrap(javaParser.parse(code), "file " + fileName);
    }

    public Type parseType(String typeStr) {
        return unwrap(javaParser.parseType(typeStr), "type '" + typeStr + "'");
    }

    public ClassOrInterfaceType parseClassOrInterfaceType(String typeStr) {
        return unwrap(javaParser.parseClassOrInterfaceType(typeStr), "class/interface type '" + typeStr + "'");
    }

    public TypeParameter parseTypeParameter(String tpStr) {
        return unwrap(javaParser.parseTypeParameter(tpStr), "type parameter '" + tpStr + "'");
    }

    public AnnotationExpr parseAnnotation(String annStr) {
        String normalized = annStr.trim().startsWith("@") ? annStr.trim() : "@" + annStr.trim();
        return unwrap(javaParser.parseAnnotation(normalized), "annotation '" + normalized + "'");
    }

    public Expression parseExpression(String exprStr) {
        return unwrap(javaParser.parseExpression(exprStr), "expression '" + exprStr + "'");
    }

    public Expression parseInitializerExpression(String exprStr) {
        String trimmed = exprStr.trim();
        if (trimmed.startsWith("{")) {
            return unwrap(javaParser.parseArrayInitializerExpr(trimmed), "array initializer '" + exprStr + "'");
        }
        return parseExpression(exprStr);
    }

    public Statement parseStatement(String stmtStr) {
        return unwrap(javaParser.parseStatement(stmtStr), "statement '" + stmtStr + "'");
    }

    public BlockStmt parseBlock(String bodyStr) {
        String trimmed = bodyStr.trim();
        if (!trimmed.startsWith("{")) {
            trimmed = "{\n" + bodyStr + "\n}";
        }
        return unwrap(javaParser.parseBlock(trimmed), "block");
    }

    public BodyDeclaration<?> parseBodyDeclaration(String code) {
        return unwrap(javaParser.parseBodyDeclaration(code), "body declaration");
    }

    public Name buildQualifiedName(String qualifiedName) {
        if (qualifiedName == null || qualifiedName.isBlank()) {
            throw new IllegalArgumentException("Qualified name must not be blank");
        }
        String[] parts = qualifiedName.trim().split("\\.");
        Name current = null;
        for (String part : parts) {
            String segment = part.trim();
            if (segment.isEmpty()) {
                throw new IllegalArgumentException("Invalid qualified name: " + qualifiedName);
            }
            current = current == null ? new Name(segment) : new Name(current, segment);
        }
        return current;
    }

    public Modifier.Keyword parseModifier(String mod) {
        String normalized = mod.trim().toLowerCase(Locale.ROOT);
        if ("non_sealed".equals(normalized) || "non-sealed".equals(normalized)) {
            return Modifier.Keyword.NON_SEALED;
        }
        for (Modifier.Keyword kw : Modifier.Keyword.values()) {
            if (kw.asString().equals(normalized)) {
                return kw;
            }
        }
        throw new IllegalArgumentException("Unknown Java modifier: " + mod);
    }

    public <N extends NodeWithModifiers<?>> void setModifiers(N node, List<String> modifiers) {
        NodeList<Modifier> list = new NodeList<>();
        for (String m : modifiers) {
            list.add(new Modifier(parseModifier(m)));
        }
        node.setModifiers(list);
    }

    public <N extends NodeWithModifiers<?>> void updateModifiers(N node, List<String> fullReplace, List<String> add, List<String> remove) {
        if (fullReplace != null) {
            setModifiers(node, fullReplace);
            return;
        }
        if (remove != null) {
            Set<Modifier.Keyword> toRemove = remove.stream().map(this::parseModifier).collect(Collectors.toSet());
            node.getModifiers().removeIf(m -> toRemove.contains(m.getKeyword()));
        }
        if (add != null) {
            for (String m : add) {
                Modifier.Keyword kw = parseModifier(m);
                boolean exists = node.getModifiers().stream().anyMatch(x -> x.getKeyword() == kw);
                if (!exists) {
                    node.addModifier(kw);
                }
            }
        }
    }

    public <N extends NodeWithAnnotations<?>> void setAnnotations(N node, List<String> annotations) {
        node.getAnnotations().clear();
        for (String ann : annotations) {
            node.getAnnotations().add(parseAnnotation(ann));
        }
    }

    public <N extends NodeWithAnnotations<?>> void updateAnnotations(N node, List<String> fullReplace, List<String> add, List<String> remove) {
        if (fullReplace != null) {
            setAnnotations(node, fullReplace);
            return;
        }
        if (remove != null) {
            for (String rm : remove) {
                String trimmed = rm.trim();
                if (trimmed.contains("(")) {
                    AnnotationExpr parsedRm = parseAnnotation(trimmed);
                    node.getAnnotations().removeIf(a -> a.toString().equals(parsedRm.toString()));
                } else {
                    String name = trimmed.startsWith("@") ? trimmed.substring(1) : trimmed;
                    node.getAnnotations().removeIf(a -> a.getNameAsString().equals(name));
                }
            }
        }
        if (add != null) {
            for (String ann : add) {
                AnnotationExpr parsed = parseAnnotation(ann);
                boolean exists = node.getAnnotations().stream().anyMatch(a -> a.toString().equals(parsed.toString()));
                if (!exists) {
                    node.getAnnotations().add(parsed);
                }
            }
        }
    }

    public void applyJavadoc(Node node, String text, boolean markdown) {
        if (text == null || text.isBlank()) {
            node.removeComment();
            return;
        }
        if (markdown) {
            node.setComment(new MarkdownComment(formatMarkdownContent(text)));
        } else if (node instanceof NodeWithJavadoc<?> nwj) {
            nwj.setJavadocComment(text);
        } else {
            node.setComment(new TraditionalJavadocComment(text));
        }
    }

    public String formatMarkdownContent(String text) {
        String[] lines = text.replace("\r\n", "\n").split("\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0)
                sb.append("\n");
            String line = lines[i];
            String trimmed = line.stripLeading();
            if (trimmed.startsWith("///")) {
                sb.append(trimmed);
            } else if (line.isEmpty()) {
                sb.append("///");
            } else {
                sb.append("/// ").append(line);
            }
        }
        return sb.toString();
    }

    public Parameter buildParameter(PatchModels.ParameterSpec spec) {
        if (spec.type == null || spec.type.isBlank() || spec.name == null || spec.name.isBlank()) {
            throw new IllegalArgumentException("Parameter requires non-empty 'type' and 'name'");
        }
        Parameter p = new Parameter(parseType(spec.type), spec.name);
        p.setVarArgs(spec.varArgs);
        if (spec.varArgs && spec.varArgsAnnotations != null && !spec.varArgsAnnotations.isEmpty()) {
            NodeList<AnnotationExpr> varArgsAnns = new NodeList<>();
            spec.varArgsAnnotations.forEach(a -> varArgsAnns.add(parseAnnotation(a)));
            p.setVarArgsAnnotations(varArgsAnns);
        }
        if (spec.finalModifier) {
            p.addModifier(Modifier.Keyword.FINAL);
        }
        if (spec.annotations != null) {
            setAnnotations(p, spec.annotations);
        }
        return p;
    }

    public ReceiverParameter buildReceiverParameter(PatchModels.ParameterSpec spec) {
        if (spec.type == null || spec.type.isBlank()) {
            throw new IllegalArgumentException("ReceiverParameter requires non-empty 'type'");
        }
        String name = (spec.name == null || spec.name.isBlank()) ? "this" : spec.name;
        NodeList<AnnotationExpr> anns = new NodeList<>();
        if (spec.annotations != null) {
            spec.annotations.forEach(a -> anns.add(parseAnnotation(a)));
        }
        return new ReceiverParameter(anns, parseType(spec.type), buildQualifiedName(name));
    }

    public EnumConstantDeclaration buildEnumConstant(PatchModels.EnumConstantSpec spec) {
        if (spec.name == null || spec.name.isBlank()) {
            throw new IllegalArgumentException("Enum constant requires 'name'");
        }
        EnumConstantDeclaration ec = new EnumConstantDeclaration(spec.name);
        if (spec.annotations != null) {
            setAnnotations(ec, spec.annotations);
        }
        if (spec.arguments != null) {
            for (String arg : spec.arguments) {
                ec.getArguments().add(parseExpression(arg));
            }
        }
        if (spec.classBody != null && !spec.classBody.isBlank()) {
            String dummy = "class __Dummy__ " + (spec.classBody.trim().startsWith("{") ? spec.classBody : "{\n" + spec.classBody + "\n}");
            CompilationUnit dummyCu = parseCompilationUnit(dummy, "__Dummy__");
            ClassOrInterfaceDeclaration dummyClass = dummyCu.getClassByName("__Dummy__").orElseThrow();
            ec.getClassBody().addAll(dummyClass.getMembers());
        }
        if (spec.javadoc != null && !spec.javadoc.isBlank()) {
            applyJavadoc(ec, spec.javadoc, Boolean.TRUE.equals(spec.markdownJavadoc));
        }
        return ec;
    }

    public String callableSignature(CallableDeclaration<?> callable) {
        String params = callable.getParameters().stream().map(p -> p.getType().asString() + (p.isVarArgs() ? "..." : "")).collect(Collectors.joining(", "));
        return callable.getNameAsString() + "(" + params + ")";
    }

    public boolean matchesSignatureExact(CallableDeclaration<?> callable, String targetName, String signature) {
        if (targetName != null && !targetName.isBlank() && !callable.getNameAsString().equals(targetName)) {
            return false;
        }
        if (signature == null || signature.isBlank()) {
            return true;
        }
        String normSig = stripInitPrefix(callable, normalizeSig(signature));
        String actualFull = normalizeSig(callableSignature(callable));
        String actualParamsOnly = normalizeSig(paramsSignature(callable));
        return actualFull.equals(normSig) || actualParamsOnly.equals(normSig);
    }

    public boolean matchesSignature(CallableDeclaration<?> callable, String targetName, String signature) {
        if (matchesSignatureExact(callable, targetName, signature)) {
            return true;
        }
        if (targetName != null && !targetName.isBlank() && !callable.getNameAsString().equals(targetName)) {
            return false;
        }
        if (signature == null || signature.isBlank()) {
            return true;
        }
        String normSig = simplifyForComparison(stripInitPrefix(callable, normalizeSig(signature)));
        String actualFull = simplifyForComparison(normalizeSig(callableSignature(callable)));
        String actualParamsOnly = simplifyForComparison(normalizeSig(paramsSignature(callable)));
        return actualFull.equals(normSig) || actualParamsOnly.equals(normSig);
    }

    private String paramsSignature(CallableDeclaration<?> callable) {
        return "(" + callable.getParameters().stream().map(p -> p.getType().asString() + (p.isVarArgs() ? "..." : "")).collect(Collectors.joining(",")) + ")";
    }

    private String stripInitPrefix(CallableDeclaration<?> callable, String normSig) {
        if (callable instanceof ConstructorDeclaration && normSig.startsWith("<init>(")) {
            return normSig.substring("<init>".length());
        }
        return normSig;
    }

    private String simplifyForComparison(String sig) {
        return FQN_PREFIX.matcher(sig).replaceAll("$2").replace("...", "[]");
    }

    public String normalizeSig(String sig) {
        return sig.replaceAll("\\s+", "");
    }

    public void validateJavaTypeConstraints(TypeDeclaration<?> typeDecl) {
        if (typeDecl.isTopLevelType()) {
            if (typeDecl.hasModifier(Modifier.Keyword.PRIVATE) || typeDecl.hasModifier(Modifier.Keyword.PROTECTED) || typeDecl.hasModifier(Modifier.Keyword.STATIC)) {
                throw new IllegalArgumentException("Top-level type '" + typeDecl.getNameAsString() + "' cannot be private, protected or static");
            }
        }
        if (typeDecl instanceof RecordDeclaration rd) {
            if (rd.hasModifier(Modifier.Keyword.ABSTRACT) || rd.hasModifier(Modifier.Keyword.SEALED) || rd.hasModifier(Modifier.Keyword.NON_SEALED)) {
                throw new IllegalArgumentException("Java record cannot be abstract, sealed or non-sealed");
            }
            boolean hasCompact = false;
            boolean hasExplicitCanonical = false;
            String expectedParams = normalizeSig(rd.getParameters().stream().map(p -> p.getType().asString() + (p.isVarArgs() ? "..." : "")).collect(Collectors.joining(",")));
            for (BodyDeclaration<?> member : rd.getMembers()) {
                if (member instanceof FieldDeclaration fd && !fd.isStatic()) {
                    throw new IllegalArgumentException("Java record cannot declare instance fields in its body; use JAVA_RECORD_COMPONENT instead");
                }
                if (member instanceof CompactConstructorDeclaration) {
                    hasCompact = true;
                } else if (member instanceof ConstructorDeclaration cd) {
                    String actualParams = normalizeSig(cd.getParameters().stream().map(p -> p.getType().asString() + (p.isVarArgs() ? "..." : "")).collect(Collectors.joining(",")));
                    if (actualParams.equals(expectedParams)) {
                        hasExplicitCanonical = true;
                    }
                }
            }
            if (hasCompact && hasExplicitCanonical) {
                throw new IllegalArgumentException("Java record cannot have both a compact constructor and an explicit canonical constructor");
            }
        } else if (typeDecl instanceof EnumDeclaration ed) {
            if (ed.hasModifier(Modifier.Keyword.SEALED) || ed.hasModifier(Modifier.Keyword.NON_SEALED) || ed.hasModifier(Modifier.Keyword.ABSTRACT) || ed.hasModifier(Modifier.Keyword.FINAL)) {
                throw new IllegalArgumentException("Java enum cannot be abstract, final, sealed or non-sealed");
            }
            for (BodyDeclaration<?> member : ed.getMembers()) {
                if (member instanceof ConstructorDeclaration cd && (cd.isPublic() || cd.isProtected())) {
                    throw new IllegalArgumentException("Java enum constructor cannot be public or protected");
                }
            }
        } else if (typeDecl instanceof AnnotationDeclaration ad) {
            if (ad.hasModifier(Modifier.Keyword.FINAL) || ad.hasModifier(Modifier.Keyword.SEALED) || ad.hasModifier(Modifier.Keyword.NON_SEALED)) {
                throw new IllegalArgumentException("Java @interface '" + ad.getNameAsString() + "' cannot be final, sealed or non-sealed");
            }
            for (BodyDeclaration<?> member : ad.getMembers()) {
                if (member instanceof ConstructorDeclaration || member instanceof CompactConstructorDeclaration) {
                    throw new IllegalArgumentException("Java @interface cannot declare constructors");
                }
                if (member instanceof InitializerDeclaration) {
                    throw new IllegalArgumentException("Java @interface cannot declare initializer blocks");
                }
                if (member instanceof MethodDeclaration) {
                    throw new IllegalArgumentException("Java @interface cannot declare regular methods; use JAVA_ANNOTATION_MEMBER");
                }
                if (member instanceof FieldDeclaration fd && (fd.isPrivate() || fd.isProtected())) {
                    throw new IllegalArgumentException("Java @interface field cannot be private or protected");
                }
                if (member instanceof TypeDeclaration<?> nested && (nested.isPrivate() || nested.isProtected())) {
                    throw new IllegalArgumentException("Java @interface nested type cannot be private or protected");
                }
                if (member instanceof AnnotationMemberDeclaration amd) {
                    if (amd.hasModifier(Modifier.Keyword.PRIVATE) || amd.hasModifier(Modifier.Keyword.PROTECTED) || amd.hasModifier(Modifier.Keyword.STATIC) || amd.hasModifier(Modifier.Keyword.FINAL) || amd.hasModifier(Modifier.Keyword.NATIVE) || amd.hasModifier(Modifier.Keyword.SYNCHRONIZED) || amd.hasModifier(Modifier.Keyword.STRICTFP) || amd.hasModifier(Modifier.Keyword.DEFAULT)) {
                        throw new IllegalArgumentException("Invalid modifier on @interface member '" + amd.getNameAsString() + "'");
                    }
                }
            }
        } else if (typeDecl instanceof ClassOrInterfaceDeclaration coi) {
            if (coi.isInterface()) {
                if (!coi.getImplementedTypes().isEmpty()) {
                    throw new IllegalArgumentException("Java interface cannot have 'implements' clause (use 'extends')");
                }
                if (coi.hasModifier(Modifier.Keyword.FINAL)) {
                    throw new IllegalArgumentException("Java interface cannot be 'final'");
                }
                if (!coi.getPermittedTypes().isEmpty() && !coi.hasModifier(Modifier.Keyword.SEALED)) {
                    throw new IllegalArgumentException("'permits' clause requires 'sealed' modifier");
                }
                if (coi.hasModifier(Modifier.Keyword.SEALED) && coi.hasModifier(Modifier.Keyword.NON_SEALED)) {
                    throw new IllegalArgumentException("Interface cannot be both 'sealed' and 'non-sealed'");
                }
                for (BodyDeclaration<?> member : coi.getMembers()) {
                    if (member instanceof ConstructorDeclaration || member instanceof CompactConstructorDeclaration) {
                        throw new IllegalArgumentException("Java interface cannot declare constructors");
                    }
                    if (member instanceof InitializerDeclaration) {
                        throw new IllegalArgumentException("Java interface cannot declare initializer blocks");
                    }
                    if (member instanceof FieldDeclaration fd && (fd.isPrivate() || fd.isProtected())) {
                        throw new IllegalArgumentException("Java interface field cannot be private or protected");
                    }
                    if (member instanceof TypeDeclaration<?> nested && (nested.isPrivate() || nested.isProtected())) {
                        throw new IllegalArgumentException("Java interface nested type cannot be private or protected");
                    }
                    if (member instanceof MethodDeclaration md) {
                        if (md.hasModifier(Modifier.Keyword.FINAL) || md.hasModifier(Modifier.Keyword.SYNCHRONIZED) || md.hasModifier(Modifier.Keyword.NATIVE) || md.hasModifier(Modifier.Keyword.STRICTFP) || md.isProtected()) {
                            throw new IllegalArgumentException("Invalid modifier on interface method '" + md.getNameAsString() + "'");
                        }
                    }
                }
            } else {
                if (coi.getExtendedTypes().size() > 1) {
                    throw new IllegalArgumentException("Java class cannot extend more than one class");
                }
                if (coi.hasModifier(Modifier.Keyword.ABSTRACT) && coi.hasModifier(Modifier.Keyword.FINAL)) {
                    throw new IllegalArgumentException("Java class cannot be both 'abstract' and 'final'");
                }
                if (!coi.getPermittedTypes().isEmpty() && !coi.hasModifier(Modifier.Keyword.SEALED)) {
                    throw new IllegalArgumentException("'permits' clause requires 'sealed' modifier");
                }
                if (coi.hasModifier(Modifier.Keyword.SEALED) && coi.hasModifier(Modifier.Keyword.FINAL)) {
                    throw new IllegalArgumentException("Type cannot be both 'sealed' and 'final'");
                }
                if (coi.hasModifier(Modifier.Keyword.SEALED) && coi.hasModifier(Modifier.Keyword.NON_SEALED)) {
                    throw new IllegalArgumentException("Type cannot be both 'sealed' and 'non-sealed'");
                }
                for (BodyDeclaration<?> member : coi.getMembers()) {
                    if (member instanceof MethodDeclaration md) {
                        if (md.hasModifier(Modifier.Keyword.DEFAULT)) {
                            throw new IllegalArgumentException("Class method '" + md.getNameAsString() + "' cannot have 'default' modifier");
                        }
                        if (md.isAbstract()) {
                            if (!coi.isAbstract()) {
                                throw new IllegalArgumentException("Abstract method '" + md.getNameAsString() + "' is not allowed in non-abstract class '" + coi.getNameAsString() + "'");
                            }
                            if (md.isFinal() || md.isStatic() || md.isPrivate() || md.isSynchronized() || md.isNative()) {
                                throw new IllegalArgumentException("Abstract method '" + md.getNameAsString() + "' cannot be final, static, private, synchronized or native");
                            }
                        }
                    }
                }
            }
        }
    }

    public String applyReplacements(String source, List<PatchModels.TextReplacement> replacements) {
        String current = source;
        for (PatchModels.TextReplacement r : replacements) {
            if (r.find == null || r.replace == null) {
                throw new IllegalArgumentException("Replacement requires both 'find' and 'replace'");
            }
            if (r.occurrence != null) {
                current = replaceNthOccurrence(current, r);
            } else if (r.mustMatchOnce) {
                current = replaceSingleOccurrence(current, r);
            } else if (r.regex) {
                Pattern p = Pattern.compile(r.find);
                Matcher m = p.matcher(current);
                if (!m.find()) {
                    throw new IllegalArgumentException("Fragment not found for replacement: " + r.find);
                }
                current = m.replaceAll(r.replace);
            } else {
                if (!current.contains(r.find)) {
                    throw new IllegalArgumentException("Fragment not found for replacement: " + r.find);
                }
                current = current.replace(r.find, r.replace);
            }
        }
        return current;
    }

    private String replaceSingleOccurrence(String source, PatchModels.TextReplacement r) {
        Pattern p = Pattern.compile(r.regex ? r.find : Pattern.quote(r.find));
        Matcher m = p.matcher(source);
        if (!m.find()) {
            throw new IllegalArgumentException("Fragment not found for replacement: " + r.find);
        }
        int start = m.start();
        int end = m.end();
        if (m.find()) {
            throw new IllegalArgumentException("Ambiguous replacement (mustMatchOnce=true), multiple matches found for: " + r.find);
        }
        if (r.regex) {
            return p.matcher(source).replaceFirst(r.replace);
        }
        return source.substring(0, start) + r.replace + source.substring(end);
    }

    private String replaceNthOccurrence(String source, PatchModels.TextReplacement r) {
        if (r.occurrence < 1) {
            throw new IllegalArgumentException("Replacement 'occurrence' must be >= 1, got: " + r.occurrence);
        }
        Pattern p = Pattern.compile(r.regex ? r.find : Pattern.quote(r.find));
        Matcher m = p.matcher(source);
        int count = 0;
        while (m.find()) {
            count++;
            if (count == r.occurrence) {
                if (r.regex) {
                    StringBuilder sb = new StringBuilder();
                    m.appendReplacement(sb, r.replace);
                    m.appendTail(sb);
                    return sb.toString();
                }
                return source.substring(0, m.start()) + r.replace + source.substring(m.end());
            }
        }
        throw new IllegalArgumentException("Occurrence #" + r.occurrence + " not found (found " + count + ") for: " + r.find);
    }

    public void removeUnusedImports(CompilationUnit cu) {
        Set<String> referenced = collectReferencedIdentifiers(cu);
        cu.getImports().removeIf(imp -> {
            if (imp.isAsterisk() || imp.isModule()) {
                return false;
            }
            String simpleName = imp.getName().getIdentifier();
            return !referenced.contains(simpleName);
        });
    }

    private Set<String> collectReferencedIdentifiers(CompilationUnit cu) {
        Set<String> ids = new HashSet<>();
        List<Node> roots = new ArrayList<>();
        cu.getPackageDeclaration().ifPresent(roots::add);
        roots.addAll(cu.getTypes());
        cu.getModule().ifPresent(roots::add);
        for (Node root : roots) {
            root.findAll(ClassOrInterfaceType.class).forEach(t -> ids.add(t.getNameAsString()));
            root.findAll(AnnotationExpr.class).forEach(a -> collectNameSegments(a.getName(), ids));
            root.findAll(NameExpr.class).forEach(n -> ids.add(n.getNameAsString()));
            root.findAll(MethodCallExpr.class).forEach(m -> {
                if (m.getScope().isEmpty()) {
                    ids.add(m.getNameAsString());
                }
            });
            root.findAll(Comment.class).forEach(c -> collectCommentTypeRefs(c, ids));
        }
        cu.getAllContainedComments().forEach(c -> collectCommentTypeRefs(c, ids));
        return ids;
    }

    private void collectNameSegments(Name name, Set<String> ids) {
        Name current = name;
        while (current != null) {
            ids.add(current.getIdentifier());
            current = current.getQualifier().orElse(null);
        }
    }

    private void collectCommentTypeRefs(Comment comment, Set<String> ids) {
        if (!(comment instanceof JavadocComment || comment instanceof MarkdownComment || comment instanceof TraditionalJavadocComment)) {
            return;
        }
        String content = comment.getContent();
        Matcher m = JAVADOC_TYPE_REF.matcher(content);
        while (m.find()) {
            if (m.group(1) != null)
                ids.add(m.group(1));
            if (m.group(2) != null)
                ids.add(m.group(2));
        }
        if (comment instanceof MarkdownComment) {
            Matcher md = MARKDOWN_LINK_REF.matcher(content);
            while (md.find()) {
                String ref = md.group(1);
                if (ref != null) {
                    for (String seg : ref.split("\\.")) {
                        if (!seg.isBlank()) {
                            ids.add(seg);
                        }
                    }
                }
            }
        }
    }

    private <T> T unwrap(ParseResult<T> result, String context) {
        if (result.isSuccessful() && result.getResult().isPresent()) {
            return result.getResult().get();
        }
        String problems = result.getProblems().stream().map(Object::toString).collect(Collectors.joining("; "));
        throw new IllegalArgumentException("Failed to parse " + context + ": " + problems);
    }
}
