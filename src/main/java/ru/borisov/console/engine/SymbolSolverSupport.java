package ru.borisov.console.engine;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.PackageDeclaration;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.modules.ModuleExportsDirective;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.model.SymbolReference;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFacade;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ClassLoaderTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JarTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

public final class SymbolSolverSupport {

    private static final List<String> SOURCE_ROOT_SUFFIXES = List.of(
            "/src/main/java",
            "/src/test/java",
            "/src/java",
            "/java"
    );

    private static final List<String> COMPILED_CLASSES_SUBDIRS = List.of(
            "target/classes",
            "target/test-classes",
            "build/classes/java/main",
            "build/classes/java/test"
    );

    private SymbolSolverSupport() {
    }

    public static final class SolverSession implements AutoCloseable {

        private final JavaParser parser;
        private final List<AutoCloseable> resources;

        private SolverSession(JavaParser parser, List<AutoCloseable> resources) {
            this.parser = parser;
            this.resources = resources;
        }

        public JavaParser parser() {
            return parser;
        }

        @Override
        public void close() {
            SymbolSolverSupport.clearCaches();
            for (AutoCloseable res : resources) {
                try {
                    res.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    public static Set<Path> discoverJavaSourceRoots(Path projectRoot) throws IOException {
        return discoverJavaSourceRoots(projectRoot, null);
    }

    public static Set<Path> discoverJavaSourceRoots(Path projectRoot, ProjectWorkspace workspace) throws IOException {
        Set<Path> roots = new LinkedHashSet<>();
        Path normRoot = projectRoot != null ? projectRoot.toAbsolutePath().normalize() : null;
        if (normRoot != null && Files.isDirectory(normRoot)) {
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
        }
        if (workspace != null) {
            for (Path staged : workspace.getOverlayPaths()) {
                if (!workspace.exists(staged) || !staged.toString().endsWith(".java")) {
                    continue;
                }
                Path dir = staged.toAbsolutePath().normalize().getParent();
                while (dir != null && (normRoot == null || dir.startsWith(normRoot))) {
                    String norm = dir.toString().replace('\\', '/');
                    if (!isIgnoredPath(norm)) {
                        for (String suffix : SOURCE_ROOT_SUFFIXES) {
                            if (norm.endsWith(suffix)) {
                                roots.add(dir);
                                break;
                            }
                        }
                    }
                    if (normRoot != null && dir.equals(normRoot)) {
                        break;
                    }
                    dir = dir.getParent();
                }
            }
        }
        if (roots.isEmpty() && normRoot != null) {
            Path srcDir = normRoot.resolve("src");
            if (Files.isDirectory(srcDir) || hasStagedFilesUnder(workspace, srcDir)) {
                roots.add(srcDir);
            } else {
                roots.add(normRoot);
            }
        }
        return roots;
    }

    public static JavaParser createParserWithSymbolSolver(
            Path projectRoot, ParserConfiguration.LanguageLevel level) throws IOException {
        return createParserWithSymbolSolver(projectRoot, level, null, List.of());
    }

    public static JavaParser createParserWithSymbolSolver(
            Path projectRoot, ParserConfiguration.LanguageLevel level, ProjectWorkspace workspace) throws IOException {
        return createParserWithSymbolSolver(projectRoot, level, workspace, List.of());
    }

    public static JavaParser createParserWithSymbolSolver(
            Path projectRoot,
            ParserConfiguration.LanguageLevel level,
            ProjectWorkspace workspace,
            List<Path> classpathEntries) throws IOException {
        return createSolverSession(projectRoot, level, workspace, classpathEntries).parser();
    }

    public static SolverSession createSolverSession(
            Path projectRoot,
            ParserConfiguration.LanguageLevel level,
            ProjectWorkspace workspace,
            List<Path> classpathEntries) throws IOException {
        CombinedTypeSolver combined = new CombinedTypeSolver();
        combined.add(new ReflectionTypeSolver(false));
        combined.add(new WorkspaceAwareTypeSolver(projectRoot, workspace, level));

        List<AutoCloseable> resources = new ArrayList<>();
        Set<Path> classDirs = new LinkedHashSet<>();
        Set<Path> jarFiles = new LinkedHashSet<>();

        if (projectRoot != null) {
            Path normRoot = projectRoot.toAbsolutePath().normalize();
            discoverCompiledClassDirs(normRoot, classDirs);
        }

        if (classpathEntries != null) {
            for (Path rawEntry : classpathEntries) {
                if (rawEntry == null) {
                    continue;
                }
                collectClasspathEntry(rawEntry, projectRoot, jarFiles, classDirs);
            }
        }

        for (Path jar : jarFiles) {
            try {
                JarTypeSolver jarSolver = new JarTypeSolver(jar);
                if (jarSolver instanceof AutoCloseable closeable) {
                    resources.add(closeable);
                }
                combined.add(jarSolver);
            } catch (IOException | RuntimeException ignored) {
            }
        }

        if (!classDirs.isEmpty()) {
            List<URL> urls = new ArrayList<>(classDirs.size());
            for (Path dir : classDirs) {
                urls.add(dir.toUri().toURL());
            }
            URLClassLoader classLoader = new URLClassLoader(urls.toArray(URL[]::new), null);
            resources.add(classLoader);
            combined.add(new ClassLoaderTypeSolver(classLoader));
        }

        ParserConfiguration config = new ParserConfiguration()
                .setLanguageLevel(level != null ? level : ParserConfiguration.LanguageLevel.JAVA_21)
                .setTabSize(1)
                .setSymbolResolver(new JavaSymbolSolver(combined));
        return new SolverSession(new JavaParser(config), resources);
    }

    private static void collectClasspathEntry(
            Path rawEntry, Path projectRoot, Set<Path> jarFiles, Set<Path> classDirs) {
        String rawStr = rawEntry.toString();
        if (rawStr.endsWith("/*") || rawStr.endsWith("\\*")) {
            Path dir = Path.of(rawStr.substring(0, rawStr.length() - 2));
            Path resolved = resolveEntry(dir, projectRoot);
            if (resolved != null && Files.isDirectory(resolved)) {
                try (Stream<Path> entries = Files.list(resolved)) {
                    entries.filter(Files::isRegularFile)
                            .filter(p -> p.toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                            .map(p -> p.toAbsolutePath().normalize())
                            .forEach(jarFiles::add);
                } catch (IOException ignored) {
                }
            }
            return;
        }
        Path resolved = resolveEntry(rawEntry, projectRoot);
        if (resolved == null) {
            return;
        }
        if (Files.isRegularFile(resolved) && resolved.toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
            jarFiles.add(resolved);
        } else if (Files.isDirectory(resolved)) {
            classDirs.add(resolved);
        }
    }

    private static Path resolveEntry(Path entry, Path projectRoot) {
        try {
            if (!entry.isAbsolute() && projectRoot != null) {
                Path candidate = projectRoot.toAbsolutePath().normalize().resolve(entry).normalize();
                if (Files.exists(candidate)) {
                    return candidate;
                }
            }
            return entry.toAbsolutePath().normalize();
        } catch (InvalidPathException ignored) {
            return null;
        }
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

    private static boolean hasStagedFilesUnder(ProjectWorkspace workspace, Path prefix) {
        if (workspace == null || prefix == null) {
            return false;
        }
        Path normPrefix = prefix.toAbsolutePath().normalize();
        for (Path p : workspace.getOverlayPaths()) {
            if (workspace.exists(p) && p.toAbsolutePath().normalize().startsWith(normPrefix)) {
                return true;
            }
        }
        return false;
    }

    private static void discoverCompiledClassDirs(Path projectRoot, Set<Path> classDirs) {
        for (String rel : COMPILED_CLASSES_SUBDIRS) {
            Path candidate = projectRoot.resolve(rel).normalize();
            if (Files.isDirectory(candidate)) {
                classDirs.add(candidate);
            }
        }
        // Discover multi-module Maven/Gradle compiled output directories (depth <= 4)
        if (!Files.isDirectory(projectRoot)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(projectRoot, 5)) {
            walk.filter(Files::isDirectory).forEach(dir -> {
                String norm = dir.toString().replace('\\', '/');
                if (norm.contains("/.git/") || norm.contains("/.idea/") || norm.contains("/node_modules/")) {
                    return;
                }
                for (String suffix : COMPILED_CLASSES_SUBDIRS) {
                    if (norm.endsWith("/" + suffix)) {
                        classDirs.add(dir.toAbsolutePath().normalize());
                        return;
                    }
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static boolean isIgnoredPath(String norm) {
        return norm.contains("/.git/") || norm.endsWith("/.git")
                || norm.contains("/target/") || norm.endsWith("/target")
                || norm.contains("/build/") || norm.endsWith("/build")
                || norm.contains("/.idea/") || norm.endsWith("/.idea")
                || norm.contains("/node_modules/") || norm.endsWith("/node_modules");
    }

    public static class WorkspaceAwareTypeSolver implements TypeSolver {

        private TypeSolver parent;
        private final ProjectWorkspace workspace;
        private final Set<Path> sourceRoots;
        private final JavaParser rawParser;
        private final Map<Path, Optional<CompilationUnit>> parsedFiles = new HashMap<>();
        private final Map<String, SymbolReference<ResolvedReferenceTypeDeclaration>> foundTypes = new HashMap<>();
        private final Map<String, List<String>> modulesToExportedPackages = new HashMap<>();
        private boolean modulesLoaded;

        public WorkspaceAwareTypeSolver(
                Path projectRoot, ProjectWorkspace workspace, ParserConfiguration.LanguageLevel level)
                throws IOException {
            this.workspace = workspace;
            this.sourceRoots = discoverJavaSourceRoots(projectRoot, workspace);
            ParserConfiguration cfg = new ParserConfiguration()
                    .setLanguageLevel(level != null ? level : ParserConfiguration.LanguageLevel.JAVA_21)
                    .setTabSize(1);
            this.rawParser = new JavaParser(cfg);
        }

        @Override
        public TypeSolver getParent() {
            return parent;
        }

        @Override
        public void setParent(TypeSolver parent) {
            Objects.requireNonNull(parent, "parent must not be null");
            if (this.parent != null) {
                throw new IllegalStateException("This TypeSolver already has a parent.");
            }
            if (parent == this) {
                throw new IllegalStateException("The parent of this TypeSolver cannot be itself.");
            }
            this.parent = parent;
        }

        @Override
        public SymbolReference<ResolvedReferenceTypeDeclaration> tryToSolveType(String name) {
            if (name == null || name.isBlank()) {
                return SymbolReference.unsolved();
            }
            SymbolReference<ResolvedReferenceTypeDeclaration> cached = foundTypes.get(name);
            if (cached != null) {
                return cached;
            }
            SymbolReference<ResolvedReferenceTypeDeclaration> solved = tryToSolveTypeUncached(name);
            foundTypes.put(name, solved);
            return solved;
        }

        @Override
        public SymbolReference<ResolvedReferenceTypeDeclaration> tryToSolveTypeInModule(
                String qualifiedModuleName, String simpleTypeName) {
            if (qualifiedModuleName == null || qualifiedModuleName.isBlank()
                    || simpleTypeName == null || simpleTypeName.isBlank()) {
                return SymbolReference.unsolved();
            }
            ensureModulesLoaded();
            List<String> exportedPackages = modulesToExportedPackages.get(qualifiedModuleName);
            if (exportedPackages != null) {
                for (String pkg : exportedPackages) {
                    SymbolReference<ResolvedReferenceTypeDeclaration> maybeSolved =
                            tryToSolveType(pkg + "." + simpleTypeName);
                    if (maybeSolved.isSolved()) {
                        return maybeSolved;
                    }
                }
            }
            return SymbolReference.unsolved();
        }

        private void ensureModulesLoaded() {
            if (modulesLoaded) {
                return;
            }
            modulesLoaded = true;
            for (Path root : sourceRoots) {
                Path modInfo;
                try {
                    modInfo = root.resolve("module-info.java").normalize();
                } catch (InvalidPathException ignored) {
                    continue;
                }
                parseFile(modInfo).flatMap(CompilationUnit::getModule).ifPresent(md -> {
                    List<String> exports = new ArrayList<>();
                    md.getDirectives().forEach(d -> {
                        if (d instanceof ModuleExportsDirective exp) {
                            exports.add(exp.getNameAsString());
                        }
                    });
                    modulesToExportedPackages.put(md.getNameAsString(), exports);
                });
            }
        }

        private SymbolReference<ResolvedReferenceTypeDeclaration> tryToSolveTypeUncached(String name) {
            String[] parts = name.split("\\.");
            for (int i = parts.length; i > 0; i--) {
                StringBuilder relPathBuilder = new StringBuilder();
                for (int j = 0; j < i; j++) {
                    if (j > 0) {
                        relPathBuilder.append('/');
                    }
                    relPathBuilder.append(parts[j]);
                }
                String relJavaPath = relPathBuilder + ".java";
                StringBuilder typeNameBuilder = new StringBuilder();
                for (int j = i - 1; j < parts.length; j++) {
                    if (j > i - 1) {
                        typeNameBuilder.append('.');
                    }
                    typeNameBuilder.append(parts[j]);
                }
                String typeName = typeNameBuilder.toString();
                String packageName = i == 1 ? "" : String.join(".", Arrays.copyOfRange(parts, 0, i - 1));

                for (Path root : sourceRoots) {
                    Path candidate;
                    try {
                        candidate = root.resolve(relJavaPath).normalize();
                    } catch (InvalidPathException ignored) {
                        continue;
                    }
                    Optional<CompilationUnit> cuOpt = parseFile(candidate);
                    if (cuOpt.isPresent()) {
                        String cuPkg = cuOpt.get().getPackageDeclaration()
                                .map(PackageDeclaration::getNameAsString).orElse("");
                        if (cuPkg.equals(packageName)) {
                            Optional<TypeDeclaration<?>> td = findTypeDeclaration(cuOpt.get(), typeName);
                            if (td.isPresent()) {
                                return SymbolReference.solved(
                                        JavaParserFacade.get(getRoot()).getTypeDeclaration(td.get()));
                            }
                        }
                    }
                }

                String relPkgDir = packageName.isEmpty() ? "" : packageName.replace('.', '/');
                for (Path root : sourceRoots) {
                    Path pkgDir;
                    try {
                        pkgDir = relPkgDir.isEmpty() ? root : root.resolve(relPkgDir).normalize();
                    } catch (InvalidPathException ignored) {
                        continue;
                    }
                    for (Path javaFile : listJavaFilesInDir(pkgDir)) {
                        Optional<CompilationUnit> cuOpt = parseFile(javaFile);
                        if (cuOpt.isPresent()) {
                            String cuPkg = cuOpt.get().getPackageDeclaration()
                                    .map(PackageDeclaration::getNameAsString).orElse("");
                            if (cuPkg.equals(packageName)) {
                                Optional<TypeDeclaration<?>> td = findTypeDeclaration(cuOpt.get(), typeName);
                                if (td.isPresent()) {
                                    return SymbolReference.solved(
                                            JavaParserFacade.get(getRoot()).getTypeDeclaration(td.get()));
                                }
                            }
                        }
                    }
                }
            }
            return SymbolReference.unsolved();
        }

        private List<Path> listJavaFilesInDir(Path pkgDir) {
            Set<Path> result = new TreeSet<>();
            Path normDir = pkgDir.toAbsolutePath().normalize();
            if (Files.isDirectory(normDir)) {
                try (Stream<Path> entries = Files.list(normDir)) {
                    entries.filter(p -> p.toString().endsWith(".java"))
                            .map(p -> p.toAbsolutePath().normalize())
                            .filter(this::isRegularJavaFile)
                            .forEach(result::add);
                } catch (IOException ignored) {
                }
            }
            if (workspace != null) {
                for (Path staged : workspace.getOverlayPaths()) {
                    Path norm = staged.toAbsolutePath().normalize();
                    if (normDir.equals(norm.getParent()) && isRegularJavaFile(norm)) {
                        result.add(norm);
                    }
                }
            }
            return new ArrayList<>(result);
        }

        private Optional<CompilationUnit> parseFile(Path file) {
            Path norm = file.toAbsolutePath().normalize();
            Optional<CompilationUnit> cached = parsedFiles.get(norm);
            if (cached != null) {
                return cached;
            }
            if (!isRegularJavaFile(norm)) {
                parsedFiles.put(norm, Optional.empty());
                return Optional.empty();
            }
            try {
                String content = workspace != null
                        ? workspace.readString(norm)
                        : Files.readString(norm, StandardCharsets.UTF_8);
                ParseResult<CompilationUnit> result = rawParser.parse(content);
                if (result.isSuccessful() && result.getResult().isPresent()) {
                    CompilationUnit cu = result.getResult().get();
                    new JavaSymbolSolver(getRoot()).inject(cu);
                    Optional<CompilationUnit> opt = Optional.of(cu);
                    parsedFiles.put(norm, opt);
                    return opt;
                }
            } catch (IOException | RuntimeException ignored) {
            }
            parsedFiles.put(norm, Optional.empty());
            return Optional.empty();
        }

        private boolean isRegularJavaFile(Path norm) {
            if (!norm.toString().endsWith(".java")) {
                return false;
            }
            if (workspace != null && workspace.getOverlayPaths().contains(norm)) {
                return workspace.exists(norm);
            }
            return Files.isRegularFile(norm);
        }

        private Optional<TypeDeclaration<?>> findTypeDeclaration(CompilationUnit cu, String typeName) {
            String[] segments = typeName.split("\\.");
            TypeDeclaration<?> current = null;
            for (TypeDeclaration<?> td : cu.getTypes()) {
                if (td.getNameAsString().equals(segments[0])) {
                    current = td;
                    break;
                }
            }
            if (current == null) {
                return Optional.empty();
            }
            for (int i = 1; i < segments.length; i++) {
                String seg = segments[i];
                TypeDeclaration<?> next = null;
                for (BodyDeclaration<?> member : current.getMembers()) {
                    if (member instanceof TypeDeclaration<?> nested && nested.getNameAsString().equals(seg)) {
                        next = nested;
                        break;
                    }
                }
                if (next == null) {
                    return Optional.empty();
                }
                current = next;
            }
            return Optional.of(current);
        }
    }
}
