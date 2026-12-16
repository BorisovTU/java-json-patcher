package ru.borisov.console;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import org.junit.jupiter.api.Test;
import ru.borisov.console.engine.AstHelper;
import ru.borisov.console.engine.JavaFormattingSupport;
import ru.borisov.console.engine.JavaFormattingSupport.TransformResult;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class JavaFormattingSupportTest {

    private final AstHelper ast = new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper());

    private final JavaFormattingSupport support = new JavaFormattingSupport(ast);

    @Test
    void shouldPreserveCustomSpacingAndCommentsWhenPreserveFormattingIsTrue() {
        String source = """
            package demo;
            
            public class Sample {
              private int   spaced  =  1; // keep comment
            
            
              void tiny(){int a=1;}
              private int target = 2;
            }
            """;
        TransformResult<Boolean> res = support.transform("Sample.java", () -> ast.parseCompilationUnit(source, "Sample.java"), true, cu -> {
            ClassOrInterfaceDeclaration cls = cu.getClassByName("Sample").orElseThrow();
            FieldDeclaration fd = cls.getFieldByName("target").orElseThrow();
            fd.getVariable(0).setName("renamedTarget");
            return Boolean.TRUE;
        }, Boolean.TRUE::equals);
        assertTrue(res.applied());
        assertNull(res.fallbackWarning());
        assertTrue(res.rendered().contains("private int   spaced  =  1; // keep comment"), res.rendered());
        assertTrue(res.rendered().contains("void tiny(){int a=1;}"), res.rendered());
        assertTrue(res.rendered().contains("private int renamedTarget = 2;"), res.rendered());
    }

    @Test
    void shouldReturnNotAppliedWhenPredicateReturnsFalse() {
        String source = "package demo; class Empty {}";
        TransformResult<Boolean> res = support.transform("Empty.java", () -> ast.parseCompilationUnit(source, "Empty.java"), true, cu -> Boolean.FALSE, Boolean.TRUE::equals);
        assertFalse(res.applied());
        assertNull(res.rendered());
        assertNull(res.fallbackWarning());
    }

    @Test
    void shouldFormatWithFourSpacesWhenPreserveFormattingIsFalse() {
        String source = "package demo;\npublic class Compact{int x=1;}\n";
        TransformResult<Boolean> res = support.transform("Compact.java", () -> ast.parseCompilationUnit(source, "Compact.java"), false, cu -> {
            cu.getClassByName("Compact").orElseThrow().getFieldByName("x").orElseThrow().getVariable(0).setName("y");
            return Boolean.TRUE;
        }, Boolean.TRUE::equals);
        assertTrue(res.applied());
        assertNull(res.fallbackWarning());
        assertTrue(res.rendered().contains("    int y = 1;"), res.rendered());
    }

    @Test
    void shouldFallbackToDefaultPrettyPrinterWithWarningWhenLppFails() {
        String source = "package demo;\npublic class Fallback {\n  private int   x = 1;\n}\n";
        AtomicInteger attempts = new AtomicInteger(0);
        TransformResult<String> res = support.transform("Fallback.java", () -> ast.parseCompilationUnit(source, "Fallback.java"), true, cu -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("Simulated LPP failure");
            }
            VariableDeclarator vd = cu.getClassByName("Fallback").orElseThrow().getFieldByName("x").orElseThrow().getVariable(0);
            vd.setName("y");
            return "renamed";
        });
        assertTrue(res.applied());
        assertEquals("renamed", res.result());
        assertNotNull(res.fallbackWarning());
        assertTrue(res.fallbackWarning().contains("LexicalPreservingPrinter fallback to DefaultPrettyPrinter"));
        assertTrue(res.fallbackWarning().contains("Simulated LPP failure"));
        assertTrue(res.rendered().contains("    private int y = 1;"), res.rendered());
    }
}
