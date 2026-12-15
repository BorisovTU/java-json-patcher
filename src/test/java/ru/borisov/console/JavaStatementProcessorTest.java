package ru.borisov.console.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ParserConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.model.PatchModels.ActionType;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TargetSpec;
import ru.borisov.console.model.PatchModels.TargetType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.*;

class JavaStatementProcessorTest {

    @TempDir
    Path tempRoot;

    private final AstHelper ast = new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper());

    private final JavaPatchProcessor javaPatchProcessor = new JavaPatchProcessor(ast, new PlacementResolver(ast));

    private final JavaStatementProcessor stmtProcessor = new JavaStatementProcessor(ast, javaPatchProcessor);

    @Test
    void shouldPrependAppendInsertReplaceAndDeleteStatements() throws Exception {
        Path file = tempRoot.resolve("Calc.java");
        Files.writeString(file, """
            package demo;
            public class Calc {
                public int run(int x) {
                    int y = x + 1;
                    return y;
                }
            }
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        // PREPEND
        stmtProcessor.apply(file, stmtOp("Calc.java", "Calc", "run", "(int)", Map.of("operation", "PREPEND", "code", "if (x < 0) throw new IllegalArgumentException();")), ws);
        // INSERT_AFTER
        stmtProcessor.apply(file, stmtOp("Calc.java", "Calc", "run", "(int)", Map.of("operation", "INSERT_AFTER", "statementMatch", "int y = x + 1", "code", "y = y * 2;")), ws);
        // REPLACE
        stmtProcessor.apply(file, stmtOp("Calc.java", "Calc", "run", "(int)", Map.of("operation", "REPLACE", "statementMatch", "y = y * 2", "code", "y = y * 3;")), ws);
        String afterReplace = ws.readString(file);
        assertTrue(afterReplace.contains("if (x < 0)"));
        assertTrue(afterReplace.contains("y = y * 3;"));
        assertFalse(afterReplace.contains("y = y * 2;"));
        // DELETE
        stmtProcessor.apply(file, stmtOp("Calc.java", "Calc", "run", "(int)", Map.of("operation", "DELETE", "statementMatch", "y = y * 3")), ws);
        assertFalse(ws.readString(file).contains("y = y * 3;"));
    }

    @Test
    void shouldWrapStatementInTryCatchWithUnionTypeAndFinally() throws Exception {
        Path file = tempRoot.resolve("IoService.java");
        Files.writeString(file, """
            package demo;
            public class IoService {
                public void execute() {
                    doRiskyWork();
                }
                private void doRiskyWork() {}
            }
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        stmtProcessor.apply(file, stmtOp("IoService.java", "IoService", "execute", "()", Map.of("operation", "WRAP_TRY_CATCH", "statementMatch", "doRiskyWork()", "catchTypes", List.of("IllegalArgumentException", "IllegalStateException"), "catchVariable", "ex", "catchBody", "{ throw new RuntimeException(\"wrapped\", ex); }", "finallyBody", "{ System.out.println(\"done\"); }")), ws);
        String code = ws.readString(file);
        assertTrue(code.contains("try {"));
        assertTrue(code.contains("doRiskyWork();"));
        assertTrue(code.contains("catch (IllegalArgumentException | IllegalStateException ex)"));
        assertTrue(code.contains("finally {"));
    }

    @Test
    void shouldWrapInTryWithResourcesAndMultipleCatchClauses() throws Exception {
        Path file = tempRoot.resolve("ResourceSvc.java");
        Files.writeString(file, """
            package demo;
            import java.io.*;
            public class ResourceSvc {
                public void copy(InputStream in) throws IOException {
                    in.read();
                }
            }
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        stmtProcessor.apply(file, stmtOp("ResourceSvc.java", "ResourceSvc", "copy", "(InputStream)", Map.of("operation", "WRAP_TRY_CATCH", "statementMatch", "in.read()", "resources", List.of("var reader = new BufferedReader(new InputStreamReader(in))"), "catchClauses", List.of(Map.of("types", List.of("IOException"), "variable", "ioe", "body", "{ throw ioe; }"), Map.of("types", List.of("RuntimeException"), "variable", "re", "body", "{ throw re; }")))), ws);
        String code = ws.readString(file);
        assertTrue(code.contains("try (var reader = new BufferedReader(new InputStreamReader(in)))"));
        assertTrue(code.contains("catch (IOException ioe)"));
        assertTrue(code.contains("catch (RuntimeException re)"));
    }

    @Test
    void shouldPrependAfterSuperInConstructor() throws Exception {
        Path file = tempRoot.resolve("Child.java");
        Files.writeString(file, """
            package demo;
            public class Child extends Base {
                private final int x;
                public Child(int x) {
                    super(x);
                    this.x = x;
                }
            }
            class Base { Base(int v) {} }
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        stmtProcessor.apply(file, stmtOp("Child.java", "Child", "<init>", "(int)", Map.of("operation", "PREPEND", "code", "if (x < 0) throw new IllegalArgumentException();")), ws);
        String code = ws.readString(file);
        assertTrue(Pattern.compile("super\\(x\\);\\R\\s+if \\(x < 0\\).*\\R\\s+this\\.x = x;", Pattern.DOTALL).matcher(code).find(), () -> "Unexpected constructor body:\n" + code);
    }

    @Test
    void shouldHandleSwitchCaseSwitchExprAndExpressionLambda() throws Exception {
        Path file = tempRoot.resolve("SwitchesAndLambdas.java");
        Files.writeString(file, """
            package demo;
            import java.util.function.Function;
            public class SwitchesAndLambdas {
                public int classicSwitch(int k) {
                    switch (k) {
                        case 1:
                            int v = 10;
                            return v;
                        default:
                            return 0;
                    }
                }
            
                public int exprSwitch(int k) {
                    return switch (k) {
                        case 1 -> k * 2;
                        default -> 0;
                    };
                }
            
                public int lambdaCalc(int x) {
                    Function<Integer, Integer> fn = n -> n + 1;
                    return fn.apply(x);
                }
            }
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        // 1. Классический switch case без оборачивания в дополнительный блок
        stmtProcessor.apply(file, stmtOp("SwitchesAndLambdas.java", "SwitchesAndLambdas", "classicSwitch", "(int)", Map.of("operation", "INSERT_AFTER", "statementMatch", "int v = 10", "code", "v += 5;")), ws);
        // 2. Switch expression -> преобразование arrow expression в block c yield
        stmtProcessor.apply(file, stmtOp("SwitchesAndLambdas.java", "SwitchesAndLambdas", "exprSwitch", "(int)", Map.of("operation", "INSERT_BEFORE", "statementMatch", "k * 2", "code", "int bonus = 1;")), ws);
        // 3. Expression lambda -> преобразование в block c return
        stmtProcessor.apply(file, stmtOp("SwitchesAndLambdas.java", "SwitchesAndLambdas", "lambdaCalc", "(int)", Map.of("operation", "INSERT_BEFORE", "statementMatch", "n + 1", "code", "int d = 2;", "convertExpressionToBlock", true)), ws);
        String code = ws.readString(file);
        assertTrue(Pattern.compile("case 1:\\R\\s+int v = 10;\\R\\s+v \\+= 5;\\R\\s+return v;").matcher(code).find(), () -> "Classic switch must preserve variable scope:\n" + code);
        assertTrue(code.contains("case 1 ->") && code.contains("int bonus = 1;") && code.contains("yield k * 2;"), () -> "Switch expression arrow rule must convert to block with yield:\n" + code);
        assertTrue(code.contains("int d = 2;") && code.contains("return n + 1;"), () -> "Lambda expression must convert to block with return:\n" + code);
        assertDoesNotThrow(() -> ast.parseCompilationUnit(code, "SwitchesAndLambdas.java"));
    }

    @Test
    void shouldInsertIntoBracelessIfBranchAndPreserveFormatting() throws Exception {
        Path file = tempRoot.resolve("Braceless.java");
        Files.writeString(file, """
            package demo;
            public class Braceless {
                public int check(boolean ok) {
                    if (ok) return 1;
                    return 0;
                }
            }
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        stmtProcessor.apply(file, stmtOp("Braceless.java", "Braceless", "check", "(boolean)", Map.of("operation", "INSERT_BEFORE", "statementMatch", "return 1;", "code", "System.out.println(\"ok\");", "preserveFormatting", true)), ws);
        String code = ws.readString(file);
        assertTrue(code.contains("System.out.println(\"ok\");"));
        assertTrue(code.contains("return 1;"));
    }

    private ChangeOperation stmtOp(String filePath, String enclosingType, String method, String sig, Map<String, Object> payload) {
        ChangeOperation op = new ChangeOperation();
        op.action = ActionType.MODIFY;
        op.targetType = TargetType.JAVA_STATEMENT;
        op.filePath = filePath;
        op.target = new TargetSpec();
        op.target.enclosingType = enclosingType;
        op.target.name = method;
        op.target.signature = sig;
        op.payload = payload;
        return op;
    }
}
