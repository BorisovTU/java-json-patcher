package ru.borisov.console.engine;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFacade;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

public final class SymbolSolverSupport {

    private static final List<String> SOURCE_ROOT_SUFFIXES = List.of("/src/main/java", "/src/test/java", "/src/java", "/java");

    private SymbolSolverSupport() {
    }

    public static Set<Path> discoverJavaSourceRoots(Path projectRoot) throws IOException {
        Set<Path> roots = new LinkedHashSet<>();
        if (projectRoot == null || !Files.isDirectory(projectRoot)) {
            return roots;
        }
        Path normRoot = projectRoot.toAbsolutePath().normalize();
        try (Stream<Path> walk = Files.walk(normRoot)) {
            walk.filter(Files::isDirectory).forEach(dir -> {
                String norm = dir.toString().replace('\\', '/');
                if (isIgnoredPath(norm)) {
                    return;
                }
                for (String suffix : SOURCE_ROOT_SUFFIXES) {
                    if (norm.endsWith(suffix)) {
                        roots.add(dir.toAbsolutePath().normalize());
                        return;
                    }
                }
            });
        }
        if (roots.isEmpty()) {
            Path srcDir = normRoot.resolve("src");
            if (Files.isDirectory(srcDir)) {
                roots.add(srcDir);
            } else {
                roots.add(normRoot);
            }
        }
        return roots;
    }

    public static JavaParser createParserWithSymbolSolver(Path projectRoot, ParserConfiguration.LanguageLevel level) throws IOException {
        CombinedTypeSolver combined = new CombinedTypeSolver();
        combined.add(new ReflectionTypeSolver(false));
        for (Path root : discoverJavaSourceRoots(projectRoot)) {
            if (Files.isDirectory(root)) {
                combined.add(new JavaParserTypeSolver(root));
            }
        }
        ParserConfiguration config = new ParserConfiguration().setLanguageLevel(level != null ? level : ParserConfiguration.LanguageLevel.JAVA_21).setTabSize(1).setSymbolResolver(new JavaSymbolSolver(combined));
        return new JavaParser(config);
    }

    public static Optional<CompilationUnit> parseQuietly(JavaParser parser, String source) {
        try {
            ParseResult<CompilationUnit> result = parser.parse(source);
            return result.isSuccessful() ? result.getResult() : Optional.empty();
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    public static void clearCaches() {
        JavaParserFacade.clearInstances();
    }

    private static boolean isIgnoredPath(String norm) {
        return norm.contains("/.git/") || norm.endsWith("/.git") || norm.contains("/target/") || norm.endsWith("/target") || norm.contains("/build/") || norm.endsWith("/build") || norm.contains("/.idea/") || norm.endsWith("/.idea") || norm.contains("/node_modules/") || norm.endsWith("/node_modules");
    }
}
