package ru.borisov.console;

import com.github.javaparser.ParserConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.engine.PatchExecutor;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

class AdvancedRefactoringIntegrationTest {

    @TempDir
    Path tempRoot;

    @Test
    void shouldRefactorOverloadsNestedTypesPatternsAndCompileWithExternalJar() throws Exception {
        Path extJar = compileExternalJar(tempRoot.resolve("ext-build"), "com.ext.BaseTool", """
            package com.ext;
            public class BaseTool {
                public String runTool() { return "ext"; }
            }
            """);
        Path projectDir = tempRoot.resolve("adv-refactor-proj");
        Path serviceFile = projectDir.resolve("src/main/java/com/legacy/Service.java");
        Path errorFile = projectDir.resolve("src/main/java/com/legacy/LegacyError.java");
        Path pairFile = projectDir.resolve("src/main/java/com/legacy/PairToken.java");
        Path samePkgFile = projectDir.resolve("src/main/java/com/legacy/SamePkgClient.java");
        Path runnerFile = projectDir.resolve("src/main/java/com/app/ToolRunner.java");
        Files.createDirectories(serviceFile.getParent());
        Files.createDirectories(runnerFile.getParent());
        Files.writeString(serviceFile, """
            package com.legacy;
            
            public class Service {
                public static class Item {
                    private final int id;
                    public Item(int id) { this.id = id; }
                    public int id() { return id; }
                }
            
                public String process(int code) { return "int:" + code; }
                public String process(String label) { return "str:" + label; }
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(errorFile, """
            package com.legacy;
            public class LegacyError extends RuntimeException {
                public LegacyError(String msg) { super(msg); }
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(pairFile, """
            package com.legacy;
            public record PairToken(int x, int y) {}
            """, StandardCharsets.UTF_8);
        Files.writeString(samePkgFile, """
            package com.legacy;
            public class SamePkgClient {
                public Service.Item make() { return new Service.Item(5); }
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(runnerFile, """
            package com.app;
            
            import com.ext.BaseTool;
            import com.legacy.LegacyError;
            import com.legacy.PairToken;
            import com.legacy.Service;
            import com.legacy.Service.Item;
            import java.util.function.Function;
            import java.util.function.IntFunction;
            
            public class ToolRunner extends BaseTool {
              private final int   spaced  =  7; // keep spacing
            
              public String execute(Service svc, Object payload) {
                Item item = new Item(spaced);
                Service.Item qualified = new Service.Item(1);
                IntFunction<String> intFn = svc::process;
                Function<String, String> strFn = svc::process;
                try {
                  if (payload instanceof PairToken p) {
                    return svc.process(p.x()) + "|" + svc.process("ok") + "|" + intFn.apply(item.id()) + "|" + strFn.apply("s") + "|" + runTool() + "|" + qualified.id();
                  }
                } catch (LegacyError err) {
                  return "err";
                }
                return switch (payload) {
                  case PairToken(int x, int y) when x > 0 -> "pair:" + (x + y);
                  default -> "none";
                };
              }
            }
            """, StandardCharsets.UTF_8);
        PatchExecutor executor = new PatchExecutor(ParserConfiguration.LanguageLevel.JAVA_21);
        PatchExecutor.ExecutionOptions options = new PatchExecutor.ExecutionOptions(false, false, null, 60, false, true, List.of(extJar), StandardCharsets.UTF_8);
        executor.executeDetailed(projectDir, resourcePath("/patches/11-overload-nested-and-pattern-refactoring.json"), options);
        assertFalse(Files.exists(serviceFile));
        assertFalse(Files.exists(errorFile));
        assertFalse(Files.exists(pairFile));
        assertTrue(Files.exists(projectDir.resolve("src/main/java/com/v2/Engine.java")));
        assertTrue(Files.exists(projectDir.resolve("src/main/java/com/v2/DomainError.java")));
        assertTrue(Files.exists(projectDir.resolve("src/main/java/com/v2/CoordPair.java")));
        String runnerSrc = Files.readString(runnerFile, StandardCharsets.UTF_8);
        assertTrue(runnerSrc.contains("import com.v2.Engine;"), runnerSrc);
        assertTrue(runnerSrc.contains("import com.v2.Engine.Entry;"), runnerSrc);
        assertTrue(runnerSrc.contains("import com.v2.DomainError;"), runnerSrc);
        assertTrue(runnerSrc.contains("import com.v2.CoordPair;"), runnerSrc);
        assertTrue(runnerSrc.contains("public String execute(Engine svc, Object payload)"), runnerSrc);
        assertTrue(runnerSrc.contains("Entry item = new Entry(spaced);"), runnerSrc);
        assertTrue(runnerSrc.contains("Engine.Entry qualified = new Engine.Entry(1);"), runnerSrc);
        assertTrue(runnerSrc.contains("IntFunction<String> intFn = svc::processCode;"), runnerSrc);
        assertTrue(runnerSrc.contains("Function<String, String> strFn = svc::process;"), runnerSrc);
        assertTrue(runnerSrc.contains("svc.processCode(p.x())"), runnerSrc);
        assertTrue(runnerSrc.contains("svc.process(\"ok\")"), runnerSrc);
        assertTrue(runnerSrc.contains("if (payload instanceof CoordPair p)"), runnerSrc);
        assertTrue(runnerSrc.contains("catch (DomainError err)"), runnerSrc);
        assertTrue(Pattern.compile("case CoordPair\\s*\\(int x, int y\\) when x > 0 ->").matcher(runnerSrc).find(), runnerSrc);
        assertTrue(runnerSrc.contains("private final int   spaced  =  7; // keep spacing"), runnerSrc);
        String samePkgSrc = Files.readString(samePkgFile, StandardCharsets.UTF_8);
        assertTrue(samePkgSrc.contains("import com.v2.Engine;"), samePkgSrc);
        assertTrue(samePkgSrc.contains("public Engine.Entry make()"), samePkgSrc);
        assertTrue(samePkgSrc.contains("return new Engine.Entry(5);"), samePkgSrc);
        Path classesDir = tempRoot.resolve("out-classes");
        compileProject(projectDir, classesDir, extJar);
        try (URLClassLoader cl = new URLClassLoader(new URL[] { classesDir.toUri().toURL(), extJar.toUri().toURL() })) {
            Class<?> engineCls = Class.forName("com.v2.Engine", true, cl);
            Class<?> pairCls = Class.forName("com.v2.CoordPair", true, cl);
            Class<?> runnerCls = Class.forName("com.app.ToolRunner", true, cl);
            Object engine = engineCls.getConstructor().newInstance();
            Object pair = pairCls.getConstructor(int.class, int.class).newInstance(4, 5);
            Object runner = runnerCls.getConstructor().newInstance();
            String res = (String) runnerCls.getMethod("execute", engineCls, Object.class).invoke(runner, engine, pair);
            assertEquals("int:4|str:ok|int:7|str:s|ext|1", res);
            assertEquals("none", runnerCls.getMethod("execute", engineCls, Object.class).invoke(runner, engine, "other"));
        }
    }

    @Test
    void shouldRenameMethodFromExternalJarSubclassViaClasspathOption() throws Exception {
        Path extJar = compileExternalJar(tempRoot.resolve("ext-method-build"), "com.ext.RemoteApi", """
            package com.ext;
            public class RemoteApi {
                public String fetch() { return "remote"; }
            }
            """);
        Path projectDir = tempRoot.resolve("ext-method-proj");
        Path implFile = projectDir.resolve("src/main/java/com/app/ApiClient.java");
        Path otherFile = projectDir.resolve("src/main/java/com/app/LocalApi.java");
        Files.createDirectories(implFile.getParent());
        Files.writeString(implFile, """
            package com.app;
            import com.ext.RemoteApi;
            public class ApiClient extends RemoteApi {
                public String call() { return fetch(); }
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(otherFile, """
            package com.app;
            public class LocalApi {
                public String fetch() { return "local"; }
                public String call() { return fetch(); }
            }
            """, StandardCharsets.UTF_8);
        var updater = new ru.borisov.console.engine.ProjectReferenceUpdater(new ru.borisov.console.engine.AstHelper(ParserConfiguration.LanguageLevel.JAVA_21, new com.fasterxml.jackson.databind.ObjectMapper()));
        var ws = new ru.borisov.console.engine.ProjectWorkspace(false, false);
        updater.updateMethodReferences(projectDir, ws, "com.ext.RemoteApi", "fetch", "pull", "()", null, null, true, List.of(extJar));
        ws.commit();
        assertTrue(Files.readString(implFile, StandardCharsets.UTF_8).contains("return pull();"));
        assertTrue(Files.readString(otherFile, StandardCharsets.UTF_8).contains("return fetch();"));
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
            boolean ok = Boolean.TRUE.equals(compiler.getTask(null, fm, diagnostics, List.of("-d", outDir.toString(), "--release", "21"), null, units).call());
            assertTrue(ok, () -> diagnostics.getDiagnostics().toString());
        }
        Path jarPath = workDir.resolve("external.jar");
        String relClass = fqn.replace('.', '/') + ".class";
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            jos.putNextEntry(new JarEntry(relClass));
            jos.write(Files.readAllBytes(outDir.resolve(relClass)));
            jos.closeEntry();
        }
        return jarPath;
    }

    private void compileProject(Path projectRoot, Path classesOutDir, Path extraJar) throws IOException {
        Files.createDirectories(classesOutDir);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        List<Path> javaFiles;
        try (Stream<Path> walk = Files.walk(projectRoot)) {
            javaFiles = walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".java")).toList();
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(javaFiles);
            List<String> opts = List.of("-d", classesOutDir.toString(), "-cp", extraJar.toString(), "--release", "21");
            boolean ok = Boolean.TRUE.equals(compiler.getTask(null, fm, diagnostics, opts, null, units).call());
            assertTrue(ok, () -> diagnostics.getDiagnostics().toString());
        }
    }

    private Path resourcePath(String resource) throws URISyntaxException {
        URL url = Objects.requireNonNull(getClass().getResource(resource), "Missing resource: " + resource);
        return Path.of(url.toURI());
    }
}
