package ru.borisov.console.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Shared helpers for Java source root detection, package path resolution,
 * project Java file collection, and symlink-safe path traversal validation.
 */
public final class JavaSourcePathResolver {

    public static final List<String> SOURCE_ROOT_MARKERS = List.of(
            "src/main/java",
            "src/test/java",
            "src/main/kotlin",
            "src/test/kotlin",
            "src",
            "java"
    );

    private JavaSourcePathResolver() {
    }

    public static Path resolveSafePath(Path projectRoot, String relativePath, String errorLabel) throws IOException {
        Path normalizedRoot = projectRoot.toAbsolutePath().normalize();
        Path resolved = normalizedRoot.resolve(relativePath).normalize();
        if (!resolved.startsWith(normalizedRoot)) {
            throw new SecurityException("Path traversal blocked for " + errorLabel + ": " + relativePath);
        }
        verifyNoSymlinkEscape(normalizedRoot, resolved, errorLabel + ": " + relativePath);
        return resolved;
    }

    public static void verifyNoSymlinkEscape(Path projectRoot, Path targetPath, String label) throws IOException {
        Path normalizedRoot = projectRoot.toAbsolutePath().normalize();
        Path realRoot = Files.exists(normalizedRoot) ? normalizedRoot.toRealPath() : normalizedRoot;
        Path probe = targetPath.toAbsolutePath().normalize();
        while (probe != null && !Files.exists(probe)) {
            probe = probe.getParent();
        }
        if (probe != null) {
            Path realProbe = probe.toRealPath();
            if (!realProbe.startsWith(realRoot)) {
                throw new SecurityException("Symlink path traversal blocked for " + label);
            }
        }
    }

    public static String inferPackageFromFile(Path javaFile) {
        if (javaFile == null) {
            return null;
        }
        return inferPackageFromDir(javaFile.getParent());
    }

    public static String inferPackageFromDir(Path dir) {
        if (dir == null) {
            return null;
        }
        String norm = dir.toString().replace('\\', '/');
        for (String marker : SOURCE_ROOT_MARKERS) {
            String token = "/" + marker;
            int idx = norm.lastIndexOf(token);
            if (idx >= 0) {
                int after = idx + token.length();
                if (after == norm.length()) {
                    return "";
                }
                if (norm.charAt(after) == '/') {
                    return norm.substring(after + 1).replace('/', '.');
                }
            }
        }
        return null;
    }

    public static Path findSourceRoot(Path dir) {
        if (dir == null) {
            return null;
        }
        String norm = dir.toString().replace('\\', '/');
        for (String marker : SOURCE_ROOT_MARKERS) {
            String token = "/" + marker;
            int idx = norm.lastIndexOf(token);
            if (idx >= 0) {
                int end = idx + token.length();
                if (end == norm.length() || norm.charAt(end) == '/') {
                    return Path.of(norm.substring(0, end));
                }
            }
        }
        return null;
    }

    public static Path resolveMovedPackagePath(Path file, String oldPkg, String newPkg) {
        Path dir = file.getParent();
        if (dir == null) {
            return file;
        }
        Path sourceRoot = null;
        if (oldPkg != null && !oldPkg.isBlank()) {
            String[] segments = oldPkg.split("\\.");
            Path candidate = dir;
            boolean matchedAll = true;
            for (int i = segments.length - 1; i >= 0; i--) {
                if (candidate == null
                        || candidate.getFileName() == null
                        || !candidate.getFileName().toString().equals(segments[i])) {
                    matchedAll = false;
                    break;
                }
                candidate = candidate.getParent();
            }
            if (matchedAll && candidate != null) {
                sourceRoot = candidate;
            }
        }
        if (sourceRoot == null) {
            sourceRoot = findSourceRoot(dir);
        }
        if (sourceRoot == null) {
            sourceRoot = dir;
        }
        Path newDir = (newPkg == null || newPkg.isBlank())
                ? sourceRoot
                : sourceRoot.resolve(newPkg.replace('.', '/'));
        return newDir.resolve(file.getFileName());
    }

    public static boolean isIgnoredBuildOrVcsPath(Path path) {
        String norm = path.toString().replace('\\', '/');
        return norm.contains("/.git/") || norm.endsWith("/.git")
                || norm.contains("/target/") || norm.endsWith("/target")
                || norm.contains("/build/") || norm.endsWith("/build")
                || norm.contains("/.idea/") || norm.endsWith("/.idea")
                || norm.contains("/node_modules/") || norm.endsWith("/node_modules")
                || norm.endsWith(".bak")
                || norm.endsWith(".class")
                || norm.endsWith(".jar");
    }

    public static Set<Path> collectProjectJavaFiles(Path projectRoot, ProjectWorkspace workspace) throws IOException {
        Set<Path> javaFiles = new TreeSet<>();
        if (projectRoot != null && Files.isDirectory(projectRoot)) {
            if (workspace != null) {
                javaFiles.addAll(workspace.getCachedDiskJavaFiles(projectRoot));
            } else {
                try (Stream<Path> walk = Files.walk(projectRoot)) {
                    walk.filter(Files::isRegularFile)
                            .filter(p -> p.toString().endsWith(".java"))
                            .filter(p -> !isIgnoredBuildOrVcsPath(p))
                            .map(p -> p.toAbsolutePath().normalize())
                            .forEach(javaFiles::add);
                }
            }
        }
        if (workspace != null) {
            for (Path staged : workspace.getOverlayPaths()) {
                Path norm = staged.toAbsolutePath().normalize();
                if (!norm.toString().endsWith(".java")) {
                    continue;
                }
                if (workspace.exists(norm)) {
                    javaFiles.add(norm);
                } else {
                    javaFiles.remove(norm);
                }
            }
        }
        return javaFiles;
    }
}
