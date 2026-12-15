package ru.borisov.console;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.*;
import org.junit.jupiter.api.Test;
import ru.borisov.console.engine.AstHelper;
import ru.borisov.console.engine.PlacementResolver;
import ru.borisov.console.model.PatchModels.BlockType;
import ru.borisov.console.model.PatchModels.PlacementSpec;
import ru.borisov.console.model.PatchModels.PlacementStrategy;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PlacementResolverTest {

    private final AstHelper ast = new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper());
    private final PlacementResolver resolver = new PlacementResolver(ast);

    @Test
    void shouldDistinguishOverloadedConstructorsBySignatureWhenUsingAnchor() {
        CompilationUnit cu = ast.parseCompilationUnit("""
                package demo;
                public class Service {
                    public Service() {}
                    public Service(String name) {}
                    public Service(String name, int retries) {}
                }
                """, "Service.java");
        ClassOrInterfaceDeclaration cls = cu.getClassByName("Service").orElseThrow();

        BodyDeclaration<?> factory = ast.parseBodyDeclaration("public static Service create() { return new Service(); }");
        PlacementSpec afterSecondCtor = new PlacementSpec();
        afterSecondCtor.strategy = PlacementStrategy.AFTER_MEMBER;
        afterSecondCtor.anchor = "<init>(String)";

        resolver.insertMember(cls, factory, afterSecondCtor);

        List<BodyDeclaration<?>> members = cls.getMembers();
        assertTrue(members.get(0) instanceof ConstructorDeclaration cd0 && cd0.getParameters().isEmpty());
        assertTrue(members.get(1) instanceof ConstructorDeclaration cd1 && cd1.getParameters().size() == 1);
        assertTrue(members.get(2) instanceof MethodDeclaration md && md.getNameAsString().equals("create"));
        assertTrue(members.get(3) instanceof ConstructorDeclaration cd3 && cd3.getParameters().size() == 2);

        PlacementSpec ambiguousInit = new PlacementSpec();
        ambiguousInit.strategy = PlacementStrategy.AFTER_MEMBER;
        ambiguousInit.anchor = "<init>";
        BodyDeclaration<?> another = ast.parseBodyDeclaration("private int x;");
        assertThrows(IllegalArgumentException.class, () -> resolver.insertMember(cls, another, ambiguousInit));
    }

    @Test
    void shouldPlaceInstanceInitializerInCanonicalBlockBeforeConstructors() {
        CompilationUnit cu = ast.parseCompilationUnit("""
                package demo;
                public class Bean {
                    private String name;
                    public Bean() {}
                    public String getName() { return name; }
                }
                """, "Bean.java");
        ClassOrInterfaceDeclaration cls = cu.getClassByName("Bean").orElseThrow();

        InitializerDeclaration instanceInit = new InitializerDeclaration(false, ast.parseBlock("{ name = \"default\"; }"));
        resolver.insertMember(cls, instanceInit, null);

        List<BodyDeclaration<?>> members = cls.getMembers();
        assertTrue(members.get(0) instanceof FieldDeclaration);
        assertTrue(members.get(1) instanceof InitializerDeclaration id && !id.isStatic(),
                "Instance initializer must be placed between instance fields and constructors");
        assertTrue(members.get(2) instanceof ConstructorDeclaration);
        assertTrue(members.get(3) instanceof MethodDeclaration);
    }

    @Test
    void shouldStartEndAtIndexBeforeAndFirstInBlockStrategies() {
        CompilationUnit cu = ast.parseCompilationUnit("""
                package demo;
                public class Box {
                    private int a;
                    private int b;
                    public void first() {}
                    public void last() {}
                }
                """, "Box.java");
        ClassOrInterfaceDeclaration cls = cu.getClassByName("Box").orElseThrow();

        // START
        PlacementSpec start = new PlacementSpec();
        start.strategy = PlacementStrategy.START;
        resolver.insertMember(cls, ast.parseBodyDeclaration("public static final int VERSION = 1;"), start);
        assertEquals("VERSION", ((FieldDeclaration) cls.getMember(0)).getVariable(0).getNameAsString());

        // END
        PlacementSpec end = new PlacementSpec();
        end.strategy = PlacementStrategy.END;
        resolver.insertMember(cls, ast.parseBodyDeclaration("private void helper() {}"), end);
        assertEquals("helper", ((MethodDeclaration) cls.getMembers().get(cls.getMembers().size() - 1)).getNameAsString());

        // FIRST_IN_BLOCK PUBLIC_METHODS
        PlacementSpec firstPublic = new PlacementSpec();
        firstPublic.strategy = PlacementStrategy.FIRST_IN_BLOCK;
        firstPublic.block = BlockType.PUBLIC_METHODS;
        resolver.insertMember(cls, ast.parseBodyDeclaration("public void alpha() {}"), firstPublic);

        List<String> methodOrder = cls.getMethods().stream().map(MethodDeclaration::getNameAsString).toList();
        assertEquals(List.of("alpha", "first", "last", "helper"), methodOrder);

        // BEFORE_MEMBER
        PlacementSpec beforeLast = new PlacementSpec();
        beforeLast.strategy = PlacementStrategy.BEFORE_MEMBER;
        beforeLast.anchor = "last()";
        resolver.insertMember(cls, ast.parseBodyDeclaration("public void middle() {}"), beforeLast);

        methodOrder = cls.getMethods().stream().map(MethodDeclaration::getNameAsString).toList();
        assertEquals(List.of("alpha", "first", "middle", "last", "helper"), methodOrder);

        // AT_INDEX
        PlacementSpec atOne = new PlacementSpec();
        atOne.strategy = PlacementStrategy.AT_INDEX;
        atOne.index = 1;
        resolver.insertMember(cls, ast.parseBodyDeclaration("private int zero;"), atOne);
        assertEquals("zero", ((FieldDeclaration) cls.getMember(1)).getVariable(0).getNameAsString());
    }

    @Test
    void shouldInsertParametersByNameAndPosition() {
        CompilationUnit cu = ast.parseCompilationUnit("class C { void m(int a, int c) {} }", "C.java");
        MethodDeclaration md = cu.getClassByName("C").orElseThrow().getMethodsByName("m").get(0);
        NodeList<Parameter> params = md.getParameters();

        PlacementSpec afterA = new PlacementSpec();
        afterA.strategy = PlacementStrategy.AFTER_MEMBER;
        afterA.anchor = "a";
        resolver.insertByName(params, new Parameter(ast.parseType("int"), "b"), afterA, Parameter::getNameAsString);

        assertEquals(List.of("a", "b", "c"), params.stream().map(Parameter::getNameAsString).toList());
    }

    @Test
    void shouldInsertIntoMemberListDirectlyAndSupportInitializerAnchors() {
        CompilationUnit cu = ast.parseCompilationUnit("""
                package demo;
                public enum Op {
                    PLUS {
                        public int apply(int a, int b) { return a + b; }
                    };
                    static { System.out.println("init-0"); }
                    static { System.out.println("init-1"); }
                    { System.out.println("inst-0"); }
                }
                """, "Op.java");
        EnumDeclaration ed = cu.getEnumByName("Op").orElseThrow();

        // Вставка в анонимное тело enum-константы
        NodeList<BodyDeclaration<?>> plusBody = ed.getEntries().get(0).getClassBody();
        PlacementSpec beforeApply = new PlacementSpec();
        beforeApply.strategy = PlacementStrategy.BEFORE_MEMBER;
        beforeApply.anchor = "apply(int, int)";
        resolver.insertMember(plusBody, ast.parseBodyDeclaration("private int bias = 0;"), beforeApply);
        assertTrue(plusBody.get(0) instanceof FieldDeclaration);
        assertTrue(plusBody.get(1) instanceof MethodDeclaration);

        // Якорь на второй static-инициализатор и первый instance-инициализатор
        PlacementSpec afterSecondStatic = new PlacementSpec();
        afterSecondStatic.strategy = PlacementStrategy.AFTER_MEMBER;
        afterSecondStatic.anchor = "<clinit>[1]";
        resolver.insertMember(ed, ast.parseBodyDeclaration("private static final int K = 1;"), afterSecondStatic);
        assertTrue(ed.getMembers().get(2) instanceof FieldDeclaration fd && fd.getVariable(0).getNameAsString().equals("K"));

        PlacementSpec beforeInstInit = new PlacementSpec();
        beforeInstInit.strategy = PlacementStrategy.BEFORE_MEMBER;
        beforeInstInit.anchor = "<init-block>";
        resolver.insertMember(ed, ast.parseBodyDeclaration("private int instanceField;"), beforeInstInit);
        int instFieldIdx = ed.getMembers().indexOf(ed.getFieldByName("instanceField").orElseThrow());
        assertTrue(ed.getMembers().get(instFieldIdx + 1) instanceof InitializerDeclaration id && !id.isStatic());
    }
}
