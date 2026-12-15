package ru.borisov.console.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.Expression;
import org.junit.jupiter.api.Test;
import ru.borisov.console.model.PatchModels;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AstHelperTest {

    private final AstHelper ast = new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper());
    private final AstHelper ast25 = new AstHelper(ParserConfiguration.LanguageLevel.JAVA_25, new ObjectMapper());

    @Test
    void shouldMatchSignaturesExactAndFlexibleWithFqnAndVarargs() {
        CompilationUnit cu = ast.parseCompilationUnit("""
                package demo;
                import java.util.List;
                public class Sample {
                    public Sample(String name) {}
                    public void process(List<String> items, String... tags) {}
                }
                """, "Sample.java");

        ConstructorDeclaration ctor = cu.getClassByName("Sample").orElseThrow().getConstructors().get(0);
        assertTrue(ast.matchesSignatureExact(ctor, null, "(String)"));
        assertTrue(ast.matchesSignatureExact(ctor, null, "<init>(String)"));
        assertTrue(ast.matchesSignature(ctor, null, "<init>(java.lang.String)"));

        MethodDeclaration md = cu.getClassByName("Sample").orElseThrow().getMethodsByName("process").get(0);
        assertTrue(ast.matchesSignatureExact(md, "process", "(List<String>, String...)"));
        assertTrue(ast.matchesSignature(md, "process", "(java.util.List<java.lang.String>, String[])"));
        assertFalse(ast.matchesSignature(md, "process", "(String)"));
    }

    @Test
    void shouldValidateJavaTypeConstraints() {
        // 1. Top-level private / static
        CompilationUnit topPrivate = ast.parseCompilationUnit("class TopPrivate {}", "TopPrivate.java");
        ast.setModifiers(topPrivate.getType(0), List.of("private"));
        assertConstraintFailure(topPrivate.getType(0));

        CompilationUnit topStatic = ast.parseCompilationUnit("class TopStatic {}", "TopStatic.java");
        ast.setModifiers(topStatic.getType(0), List.of("public", "static"));
        assertConstraintFailure(topStatic.getType(0));

        // 2. Enum: final, abstract, public constructor
        CompilationUnit enumFinal = ast.parseCompilationUnit("enum BadEnum { A }", "BadEnum.java");
        ast.setModifiers(enumFinal.getType(0), List.of("public", "final"));
        assertConstraintFailure(enumFinal.getType(0));

        CompilationUnit enumAbstract = ast.parseCompilationUnit("enum BadAbstractEnum { A }", "BadAbstractEnum.java");
        ast.setModifiers(enumAbstract.getType(0), List.of("public", "abstract"));
        assertConstraintFailure(enumAbstract.getType(0));

        CompilationUnit enumCtor = ast.parseCompilationUnit("public enum BadCtorEnum { A; BadCtorEnum() {} }", "BadCtorEnum.java");
        ast.setModifiers(enumCtor.getEnumByName("BadCtorEnum").orElseThrow().getConstructors().get(0), List.of("public"));
        assertConstraintFailure(enumCtor.getType(0));

        // 3. Interface: final, constructor, initializer, private field, final method, private nested type
        CompilationUnit ifaceFinal = ast.parseCompilationUnit("interface BadIface {}", "BadIface.java");
        ast.setModifiers(ifaceFinal.getType(0), List.of("public", "final"));
        assertConstraintFailure(ifaceFinal.getType(0));

        CompilationUnit ifaceCtor = ast.parseCompilationUnit("public interface BadIfaceCtor {}", "BadIfaceCtor.java");
        ifaceCtor.getType(0).getMembers().add(new ConstructorDeclaration(new NodeList<>(), "BadIfaceCtor"));
        assertConstraintFailure(ifaceCtor.getType(0));

        CompilationUnit ifaceInit = ast.parseCompilationUnit("public interface BadIfaceInit {}", "BadIfaceInit.java");
        ifaceInit.getType(0).getMembers().add(new InitializerDeclaration(true, ast.parseBlock("{}")));
        assertConstraintFailure(ifaceInit.getType(0));

        CompilationUnit ifaceField = ast.parseCompilationUnit("public interface BadIfaceField { int X = 1; }", "BadIfaceField.java");
        ast.setModifiers(ifaceField.getType(0).getFields().get(0), List.of("private"));
        assertConstraintFailure(ifaceField.getType(0));

        CompilationUnit ifaceMethod = ast.parseCompilationUnit("public interface BadIfaceMethod { void f(); }", "BadIfaceMethod.java");
        ast.setModifiers(ifaceMethod.getType(0).getMethods().get(0), List.of("final"));
        assertConstraintFailure(ifaceMethod.getType(0));

        CompilationUnit ifaceNested = ast.parseCompilationUnit("public interface BadIfaceNested { class Inner {} }", "BadIfaceNested.java");
        ast.setModifiers((TypeDeclaration<?>) ifaceNested.getType(0).getMember(0), List.of("private"));
        assertConstraintFailure(ifaceNested.getType(0));

        // 4. Class: abstract + final, permits without sealed, abstract + private method, abstract in concrete class, default method
        CompilationUnit absFinal = ast.parseCompilationUnit("class BadAbstractFinal {}", "BadAbstractFinal.java");
        ast.setModifiers(absFinal.getType(0), List.of("public", "abstract", "final"));
        assertConstraintFailure(absFinal.getType(0));

        CompilationUnit badPermits = ast.parseCompilationUnit("public class BadPermits {}", "BadPermits.java");
        badPermits.getClassByName("BadPermits").orElseThrow()
                .getPermittedTypes().add(ast.parseClassOrInterfaceType("Sub"));
        assertConstraintFailure(badPermits.getType(0));

        CompilationUnit badAbsMethod = ast.parseCompilationUnit("public abstract class BadAbs { abstract void f(); }", "BadAbs.java");
        ast.setModifiers(badAbsMethod.getType(0).getMethods().get(0), List.of("abstract", "private"));
        assertConstraintFailure(badAbsMethod.getType(0));

        CompilationUnit concreteWithAbs = ast.parseCompilationUnit("public class ConcreteAbs { abstract void f(); }", "ConcreteAbs.java");
        assertConstraintFailure(concreteWithAbs.getType(0));

        CompilationUnit classDefaultMethod = ast.parseCompilationUnit("public class ClassDef { void f() {} }", "ClassDef.java");
        ast.setModifiers(classDefaultMethod.getType(0).getMethods().get(0), List.of("default"));
        assertConstraintFailure(classDefaultMethod.getType(0));

        // 5. Record: non-static field, compact + explicit canonical constructor
        CompilationUnit badRecField = ast.parseCompilationUnit("public record BadRecord(int x) {}", "BadRecord.java");
        FieldDeclaration nonStaticField = new FieldDeclaration(new NodeList<>(), new VariableDeclarator(ast.parseType("int"), "y"));
        ast.setModifiers(nonStaticField, List.of("private"));
        badRecField.getType(0).getMembers().add(nonStaticField);
        assertConstraintFailure(badRecField.getType(0));

        CompilationUnit badRecCtors = ast.parseCompilationUnit(
                "public record BadRecordCtors(int x) { public BadRecordCtors {} }", "BadRecordCtors.java");
        ConstructorDeclaration canonical = new ConstructorDeclaration(new NodeList<>(), "BadRecordCtors");
        canonical.addParameter(ast.parseType("int"), "x");
        canonical.setBody(ast.parseBlock("{ this.x = x; }"));
        badRecCtors.getType(0).getMembers().add(canonical);
        assertConstraintFailure(badRecCtors.getType(0));

        // 6. Annotation (@interface) constraints
        CompilationUnit annFinal = ast.parseCompilationUnit("public @interface BadAnn {}", "BadAnn.java");
        ast.setModifiers(annFinal.getType(0), List.of("public", "final"));
        assertConstraintFailure(annFinal.getType(0));

        CompilationUnit annWithCtor = ast.parseCompilationUnit("public @interface AnnCtor {}", "AnnCtor.java");
        annWithCtor.getType(0).getMembers().add(new ConstructorDeclaration(new NodeList<>(), "AnnCtor"));
        assertConstraintFailure(annWithCtor.getType(0));

        CompilationUnit annWithMethod = ast.parseCompilationUnit("public @interface AnnMethod {}", "AnnMethod.java");
        MethodDeclaration regularMethod = new MethodDeclaration();
        regularMethod.setName("bad");
        regularMethod.setType("void");
        annWithMethod.getType(0).getMembers().add(regularMethod);
        assertConstraintFailure(annWithMethod.getType(0));

        CompilationUnit annPrivateMember = ast.parseCompilationUnit("public @interface AnnMember { String value(); }", "AnnMember.java");
        ast.setModifiers((AnnotationMemberDeclaration) annPrivateMember.getType(0).getMember(0), List.of("private"));
        assertConstraintFailure(annPrivateMember.getType(0));

        // 7. Valid sealed hierarchy & annotation
        CompilationUnit valid = ast.parseCompilationUnit(
                "public sealed interface Shape permits Circle {} "
                        + "public record Circle(int r) implements Shape {} "
                        + "public @interface Tag { String value() default \"x\"; }",
                "Shape.java");
        assertDoesNotThrow(() -> valid.getTypes().forEach(ast::validateJavaTypeConstraints));
    }

    @Test
    void shouldRemoveUnusedImportsIgnoringStringsAndCommentsWhileKeepingJavadocRefs() {
        CompilationUnit cu = ast.parseCompilationUnit("""
                package demo;
                import java.util.List;
                import java.util.Map;
                import java.math.BigDecimal;
                import java.io.IOException;
                import static java.util.Objects.requireNonNull;
                import static java.util.Collections.emptyList;
                import java.util.concurrent.*;

                /**
                 * Ссылается на {@link BigDecimal}.
                 */
                public class Demo {
                    // Упоминание List и Map в обычном комментарии не должно удерживать импорты
                    private final String literal = "List Map emptyList";

                    /**
                     * @throws IOException при ошибке
                     */
                    public void run(String arg) throws IOException {
                        requireNonNull(arg);
                    }
                }
                """, "Demo.java");

        ast.removeUnusedImports(cu);

        List<String> remaining = cu.getImports().stream().map(Object::toString).map(String::trim).toList();
        assertFalse(remaining.stream().anyMatch(s -> s.contains("java.util.List;")));
        assertFalse(remaining.stream().anyMatch(s -> s.contains("java.util.Map;")));
        assertFalse(remaining.stream().anyMatch(s -> s.contains("emptyList")));
        assertTrue(remaining.stream().anyMatch(s -> s.contains("BigDecimal")));
        assertTrue(remaining.stream().anyMatch(s -> s.contains("IOException")));
        assertTrue(remaining.stream().anyMatch(s -> s.contains("requireNonNull")));
        assertTrue(remaining.stream().anyMatch(s -> s.contains("java.util.concurrent.*")));
    }

    @Test
    void shouldKeepImportsReferencedInMarkdownJavadocAndModuleImports() {
        CompilationUnit cu = ast25.parseCompilationUnit("""
                package demo;
                import module java.base;
                import java.math.BigDecimal;
                import java.time.LocalDate;
                import java.util.List;

                /// См. [BigDecimal] и [дата][LocalDate#now].
                public class MdDemo {
                }
                """, "MdDemo.java");

        ast25.removeUnusedImports(cu);

        List<String> remaining = cu.getImports().stream().map(Object::toString).map(String::trim).toList();
        assertTrue(remaining.stream().anyMatch(s -> s.contains("import module java.base;")));
        assertTrue(remaining.stream().anyMatch(s -> s.contains("BigDecimal")));
        assertTrue(remaining.stream().anyMatch(s -> s.contains("LocalDate")));
        assertFalse(remaining.stream().anyMatch(s -> s.contains("java.util.List")));
    }

    @Test
    void shouldParseArrayInitializersAndQualifiedReceiverName() {
        Expression arrInt = ast.parseInitializerExpression("{1, 2, 3}");
        assertInstanceOf(ArrayInitializerExpr.class, arrInt);

        Expression arrStr = ast.parseInitializerExpression("{\"a\", \"b\"}");
        assertInstanceOf(ArrayInitializerExpr.class, arrStr);

        PatchModels.ParameterSpec rpSpec = new PatchModels.ParameterSpec();
        rpSpec.receiver = true;
        rpSpec.type = "Outer";
        rpSpec.name = "Outer.this";
        ReceiverParameter rp = ast.buildReceiverParameter(rpSpec);
        assertEquals("this", rp.getName().getIdentifier());
        assertEquals("Outer", rp.getName().getQualifier().orElseThrow().getIdentifier());
    }

    @Test
    void shouldRespectMustMatchOnceAndOccurrenceInApplyReplacements() {
        PatchModels.TextReplacement singleOk = new PatchModels.TextReplacement();
        singleOk.find = "alpha";
        singleOk.replace = "ALPHA";
        singleOk.mustMatchOnce = true;
        assertEquals("ALPHA beta", ast.applyReplacements("alpha beta", List.of(singleOk)));

        PatchModels.TextReplacement ambiguous = new PatchModels.TextReplacement();
        ambiguous.find = "dup";
        ambiguous.replace = "X";
        ambiguous.mustMatchOnce = true;
        assertThrows(IllegalArgumentException.class,
                () -> ast.applyReplacements("dup one dup two", List.of(ambiguous)));

        PatchModels.TextReplacement secondOnly = new PatchModels.TextReplacement();
        secondOnly.find = "dup";
        secondOnly.replace = "SECOND";
        secondOnly.occurrence = 2;
        assertEquals("dup one SECOND two", ast.applyReplacements("dup one dup two", List.of(secondOnly)));
    }

    @Test
    void shouldParseStaticWildcardAndModuleImportSpecs() {
        List<PatchModels.ImportSpec> specs = ast.parseImportSpecs(List.of(
                "java.util.List",
                "static java.util.Objects.requireNonNull",
                "static java.lang.Math.*",
                "import module java.sql;"
        ));
        assertEquals(4, specs.size());
        assertFalse(specs.get(0).isStatic);
        assertFalse(specs.get(0).wildcard);
        assertFalse(specs.get(0).isModule);
        assertEquals("java.util.List", specs.get(0).name);

        assertTrue(specs.get(1).isStatic);
        assertFalse(specs.get(1).wildcard);
        assertEquals("java.util.Objects.requireNonNull", specs.get(1).name);

        assertTrue(specs.get(2).isStatic);
        assertTrue(specs.get(2).wildcard);
        assertEquals("java.lang.Math", specs.get(2).name);

        assertTrue(specs.get(3).isModule);
        assertFalse(specs.get(3).isStatic);
        assertEquals("java.sql", specs.get(3).name);
    }

    private void assertConstraintFailure(TypeDeclaration<?> td) {
        assertThrows(IllegalArgumentException.class,
                () -> ast.validateJavaTypeConstraints(td),
                "Expected validation failure for: " + td.getNameAsString());
    }
}
