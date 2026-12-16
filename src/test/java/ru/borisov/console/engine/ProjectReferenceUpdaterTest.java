package ru.borisov.console.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.model.PatchModels.ActionType;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TargetSpec;
import ru.borisov.console.model.PatchModels.TargetType;
import java.util.regex.Pattern;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ProjectReferenceUpdaterTest {

    @TempDir
    Path tempRoot;

    @Test
    void shouldUpdateStringLiteralsContainingFqn() throws Exception {
        Path consumerFile = tempRoot.resolve("src/main/java/com/app/Consumer.java");
        Files.createDirectories(consumerFile.getParent());
        Files.writeString(consumerFile, """
                package com.app;
                public class Consumer {
                    public void doSomething() {
                        String className = "com.old.OldClass";
                        try {
                            Class.forName("com.old.OldClass");
                        } catch (Exception e) {}
                    }
                }
                """);
        Path oldClassFile = tempRoot.resolve("src/main/java/com/old/OldClass.java");
        Files.createDirectories(oldClassFile.getParent());
        Files.writeString(oldClassFile, """
                package com.old;
                public class OldClass {}
                """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation op = new ChangeOperation();
        op.action = ActionType.MODIFY;
        op.targetType = TargetType.JAVA_TYPE;
        op.filePath = "src/main/java/com/old/OldClass.java";
        op.target = new TargetSpec();
        op.target.enclosingType = "OldClass";
        op.payload = Map.of("newName", "NewClass", "moveToPackage", "com.new");

        ProjectReferenceUpdater updater = new ProjectReferenceUpdater(
                new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper()));
        updater.updateReferences(tempRoot, ws, "com.old.OldClass", "com.new.NewClass");
        ws.commit();

        String updatedContent = Files.readString(consumerFile);
        assertTrue(updatedContent.contains("\"com.new.NewClass\""), "String literal should be updated to new FQN");
        assertTrue(updatedContent.contains("Class.forName(\"com.new.NewClass\")"), "Class.forName string should be updated");
        assertFalse(updatedContent.contains("\"com.old.OldClass\""), "Old FQN string literal should be removed");
    }

    @Test
    void shouldResolveStagedTypesAndIgnoreDeletedDiskTypesWithWorkspaceAwareTypeSolver() throws Exception {
        Path staleFile = tempRoot.resolve("src/main/java/com/old/Stale.java");
        Path baseFile = tempRoot.resolve("src/main/java/com/demo/Base.java");
        Files.createDirectories(staleFile.getParent());
        Files.createDirectories(baseFile.getParent());
        Files.writeString(staleFile, "package com.old;\npublic class Stale { public void legacy() {} }\n", StandardCharsets.UTF_8);
        Files.writeString(baseFile, "package com.demo;\npublic class Base {}\n", StandardCharsets.UTF_8);

        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ws.delete(staleFile);
        ws.writeString(baseFile, "package com.demo;\npublic class Base {\n    public void ping() {}\n}\n");
        Path newHelperFile = tempRoot.resolve("src/main/java/com/demo/NewHelper.java");
        ws.writeString(newHelperFile, "package com.demo;\npublic class NewHelper {\n    public static class Nested {}\n    public int compute(int x) { return x + 1; }\n}\n");
        Path subFile = tempRoot.resolve("src/main/java/com/app/Sub.java");
        ws.writeString(subFile, "package com.app;\nimport com.demo.Base;\npublic class Sub extends Base {\n    public void call() { this.ping(); }\n}\n");

        JavaParser parser = SymbolSolverSupport.createParserWithSymbolSolver(
                tempRoot, ParserConfiguration.LanguageLevel.JAVA_21, ws);
        try {
            CompilationUnit subCu = SymbolSolverSupport.parseQuietly(parser, ws.readString(subFile)).orElseThrow();
            MethodCallExpr pingCall = subCu.findFirst(MethodCallExpr.class).orElseThrow();
            ResolvedMethodDeclaration resolved = pingCall.resolve();
            assertEquals("com.demo.Base", resolved.declaringType().getQualifiedName());
            assertEquals("ping", resolved.getName());

            CompilationUnit nestedUser = SymbolSolverSupport.parseQuietly(
                    parser,
                    "package com.app; class U { com.demo.NewHelper.Nested ref; }").orElseThrow();
            ClassOrInterfaceType nestedType = nestedUser.findFirst(ClassOrInterfaceType.class).orElseThrow();
            assertEquals("com.demo.NewHelper.Nested", nestedType.resolve().asReferenceType().getQualifiedName());

            CompilationUnit staleUser = SymbolSolverSupport.parseQuietly(
                    parser,
                    "package com.app; class V { com.old.Stale ref; }").orElseThrow();
            ClassOrInterfaceType staleType = staleUser.findFirst(ClassOrInterfaceType.class).orElseThrow();
            assertThrows(RuntimeException.class, staleType::resolve);
        } finally {
            SymbolSolverSupport.clearCaches();
        }

        ProjectReferenceUpdater updater = new ProjectReferenceUpdater(
                new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper()));
        List<Path> updated = updater.updateMethodReferences(
                tempRoot, ws, "com.demo.Base", "ping", "pong", "()", null, null);
        assertTrue(updated.contains(subFile.toAbsolutePath().normalize()));
        assertTrue(ws.readString(subFile).contains("this.pong();"));
    }

    @Test
    void shouldPreserveFormattingWithLexicalPreservingPrinterDuringRefactoring() throws Exception {
        Path oldBoxFile = tempRoot.resolve("src/main/java/com/old/OldBox.java");
        Path consumerFile = tempRoot.resolve("src/main/java/com/app/Consumer.java");
        Files.createDirectories(oldBoxFile.getParent());
        Files.createDirectories(consumerFile.getParent());
        Files.writeString(oldBoxFile, "package com.old;\npublic class OldBox {\n    public int oldValue() { return 1; }\n}\n", StandardCharsets.UTF_8);
        Files.writeString(consumerFile,
                "package com.app;\n\n"
                        + "import com.old.OldBox;\n\n"
                        + "/**\n"
                        + " * Использует {@link OldBox#oldValue}.\n"
                        + " */\n"
                        + "public class Consumer {\n"
                        + "  private final int   keepSpacing  =  1; // keep inline\n"
                        + "  private OldBox box;\n\n\n"
                        + "  void compact(){int a=1;int b=2;}\n\n"
                        + "  public int read() {\n"
                        + "    OldBox local = box;\n"
                        + "    return local.oldValue();\n"
                        + "  }\n"
                        + "}\n",
                StandardCharsets.UTF_8);

        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ProjectReferenceUpdater updater = new ProjectReferenceUpdater(
                new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper()));
        updater.updateMethodReferences(tempRoot, ws, "com.old.OldBox", "oldValue", "newValue", "()", null, null);
        updater.updateReferences(tempRoot, ws, "com.old.OldBox", "com.moved.NewBox");

        String updated = ws.readString(consumerFile);
        assertTrue(updated.contains("import com.moved.NewBox;"), updated);
        assertTrue(updated.contains("private NewBox box;"), updated);
        assertTrue(updated.contains("NewBox local = box;"), updated);
        assertTrue(updated.contains("return local.newValue();"), updated);
        assertTrue(updated.contains("{@link NewBox#newValue}"), updated);
        assertTrue(updated.contains("private final int   keepSpacing  =  1; // keep inline"), updated);
        assertTrue(updated.contains("void compact(){int a=1;int b=2;}"), updated);
        assertTrue(updated.contains("private NewBox box;\n\n\n  void compact()"), updated);
    }

    @Test
    void shouldDistinguishOverloadedMethodsWithSameArityByParameterTypes() throws Exception {
        Path procFile = tempRoot.resolve("src/main/java/com/demo/Processor.java");
        Path callerFile = tempRoot.resolve("src/main/java/com/app/Caller.java");
        Files.createDirectories(procFile.getParent());
        Files.createDirectories(callerFile.getParent());

        Files.writeString(procFile, """
                package com.demo;
                public class Processor {
                    public void handle(int value) {}
                    public void handle(String value) {}
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(callerFile, """
                package com.app;
                import com.demo.Processor;
                import java.util.function.Consumer;
                import java.util.function.IntConsumer;
                public class Caller {
                    public void invoke(Processor p) {
                        p.handle(42);
                        p.handle("text");
                        IntConsumer ic = p::handle;
                        Consumer<String> sc = p::handle;
                    }
                }
                """, StandardCharsets.UTF_8);

        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ProjectReferenceUpdater updater = new ProjectReferenceUpdater(
                new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper()));
        updater.updateMethodReferences(
                tempRoot, ws, "com.demo.Processor", "handle", "handleInt", "(int)", null, null);

        String callerSrc = ws.readString(callerFile);
        assertTrue(callerSrc.contains("p.handleInt(42);"), callerSrc);
        assertTrue(callerSrc.contains("p.handle(\"text\");"), "String overload call must stay intact:\n" + callerSrc);
        assertTrue(callerSrc.contains("IntConsumer ic = p::handleInt;"), callerSrc);
        assertTrue(callerSrc.contains("Consumer<String> sc = p::handle;"), callerSrc);
    }

    @Test
    void shouldUpdateNestedTypeReferencesForInnerAndOuterRenames() throws Exception {
        Path outerFile = tempRoot.resolve("src/main/java/com/demo/Outer.java");
        Path samePkgFile = tempRoot.resolve("src/main/java/com/demo/SamePkgUser.java");
        Path explicitFile = tempRoot.resolve("src/main/java/com/app/ExplicitUser.java");
        Path outerImpFile = tempRoot.resolve("src/main/java/com/app/OuterImpUser.java");
        Path wildcardFile = tempRoot.resolve("src/main/java/com/app/WildcardUser.java");
        Files.createDirectories(outerFile.getParent());
        Files.createDirectories(explicitFile.getParent());

        Files.writeString(outerFile, """
                package com.demo;
                public class Outer {
                    public static class Entry {}
                    private Inner ref;
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(samePkgFile, """
                package com.demo;
                public class SamePkgUser {
                    private Outer.Inner ref;
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(explicitFile, """
                package com.app;
                import com.demo.Outer.Inner;
                public class ExplicitUser {
                    private Inner ref;
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(outerImpFile, """
                package com.app;
                import com.demo.Outer;
                public class OuterImpUser {
                    private Outer.Inner ref;
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(wildcardFile, """
                package com.app;
                import com.demo.Outer.*;
                public class WildcardUser {
                    private Inner ref;
                }
                """, StandardCharsets.UTF_8);

        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ProjectReferenceUpdater updater = new ProjectReferenceUpdater(
                new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper()));

        updater.updateReferences(tempRoot, ws, "com.demo.Outer.Inner", "com.demo.Outer.Entry");
        assertTrue(ws.readString(outerFile).contains("private Entry ref;"));
        assertTrue(ws.readString(samePkgFile).contains("private Outer.Entry ref;"));
        assertTrue(ws.readString(explicitFile).contains("import com.demo.Outer.Entry;"));
        assertTrue(ws.readString(explicitFile).contains("private Entry ref;"));
        assertTrue(ws.readString(outerImpFile).contains("private Outer.Entry ref;"));
        assertTrue(ws.readString(wildcardFile).contains("private Entry ref;"));

        updater.updateReferences(tempRoot, ws, "com.demo.Outer", "com.v2.Container");
        assertTrue(ws.readString(explicitFile).contains("import com.v2.Container.Entry;"));
        assertTrue(ws.readString(outerImpFile).contains("import com.v2.Container;"));
        assertTrue(ws.readString(outerImpFile).contains("private Container.Entry ref;"));
        assertTrue(ws.readString(samePkgFile).contains("import com.v2.Container;"));
        assertTrue(ws.readString(samePkgFile).contains("private Container.Entry ref;"));
        assertTrue(ws.readString(wildcardFile).contains("import com.v2.Container.*;"));
    }

    @Test
    void shouldRewriteCatchClauseInstanceOfAndSwitchRecordPatternsPreservingFormatting() throws Exception {
        Path consumerFile = tempRoot.resolve("src/main/java/com/app/PatternUser.java");
        Files.createDirectories(consumerFile.getParent());
        Files.writeString(consumerFile, """
                package com.app;

                import com.old.OldEx;
                import com.old.OldPair;

                public class PatternUser {
                  private int   gap  =  1; // keep spacing

                  public int eval(Object obj) {
                    try {
                      if (obj instanceof OldPair p) {
                        return p.a();
                      }
                    } catch (OldEx e) {
                      return -1;
                    }
                    return switch (obj) {
                      case OldPair(int a, int b) when a > 0 -> a + b;
                      default -> 0;
                    };
                  }
                }
                """, StandardCharsets.UTF_8);

        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ProjectReferenceUpdater updater = new ProjectReferenceUpdater(
                new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper()));
        updater.updateReferences(tempRoot, ws, "com.old.OldEx", "com.moved.NewEx");
        updater.updateReferences(tempRoot, ws, "com.old.OldPair", "com.moved.NewPair");

        String out = ws.readString(consumerFile);
        assertTrue(out.contains("import com.moved.NewEx;"), out);
        assertTrue(out.contains("import com.moved.NewPair;"), out);
        assertTrue(out.contains("if (obj instanceof NewPair p)"), out);
        assertTrue(out.contains("catch (NewEx e)"), out);
        assertTrue(Pattern.compile("case NewPair\\s*\\(int a, int b\\) when a > 0 ->").matcher(out).find(), out);
        assertTrue(out.contains("private int   gap  =  1; // keep spacing"), out);
    }

    @Test
    void shouldResolveExternalJarTypesViaClasspathInSymbolSolver() throws Exception {
        Path jarFile = compileExternalJar(tempRoot.resolve("ext-lib"), "com.ext.ExternalBase", """
                package com.ext;
                public class ExternalBase {
                    public String extPing() { return "ok"; }
                }
                """);

        Path subFile = tempRoot.resolve("src/main/java/com/app/Sub.java");
        Path decoyFile = tempRoot.resolve("src/main/java/com/app/Decoy.java");
        Files.createDirectories(subFile.getParent());
        Files.writeString(subFile, """
                package com.app;
                import com.ext.ExternalBase;
                public class Sub extends ExternalBase {
                    public String call() {
                        return extPing();
                    }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(decoyFile, """
                package com.app;
                public class Decoy {
                    public String extPing() { return "decoy"; }
                    public String call() { return extPing(); }
                }
                """, StandardCharsets.UTF_8);

        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ProjectReferenceUpdater updater = new ProjectReferenceUpdater(
                new AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new ObjectMapper()));

        List<Path> updated = updater.updateMethodReferences(
                tempRoot, ws, "com.ext.ExternalBase", "extPing", "extPong", "()",
                null, null, true, List.of(jarFile));

        assertTrue(updated.contains(subFile.toAbsolutePath().normalize()));
        assertFalse(updated.contains(decoyFile.toAbsolutePath().normalize()));
        assertTrue(ws.readString(subFile).contains("return extPong();"));
        assertTrue(ws.readString(decoyFile).contains("return extPing();"));
    }

    private Path compileExternalJar(Path workDir, String fqn, String source) throws IOException {
        Path srcDir = workDir.resolve("src");
        Path outDir = workDir.resolve("classes");
        Path javaFile = srcDir.resolve(fqn.replace('.', '/') + ".java");
        Files.createDirectories(javaFile.getParent());
        Files.createDirectories(outDir);
        Files.writeString(javaFile, source, StandardCharsets.UTF_8);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(List.of(javaFile));
            boolean ok = Boolean.TRUE.equals(compiler.getTask(
                    null, fm, diagnostics, List.of("-d", outDir.toString(), "--release", "21"), null, units).call());
            assertTrue(ok, () -> diagnostics.getDiagnostics().toString());
        }

        Path jarPath = workDir.resolve("external-lib.jar");
        String relClass = fqn.replace('.', '/') + ".class";
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            jos.putNextEntry(new JarEntry(relClass));
            jos.write(Files.readAllBytes(outDir.resolve(relClass)));
            jos.closeEntry();
        }
        return jarPath;
    }
}
