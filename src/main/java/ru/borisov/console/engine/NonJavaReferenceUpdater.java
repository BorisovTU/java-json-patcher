package ru.borisov.console.engine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Updates references to Java types and packages inside non-Java configuration, build, and SPI files.
 */
final class NonJavaReferenceUpdater {

    List<Path> updateNonJavaReferences(
            Path projectRoot,
            ProjectWorkspace workspace,
            String oldRef,
            String newRef,
            boolean isPackageRename,
            boolean recursive) throws IOException {
        if (projectRoot == null || oldRef == null || oldRef.isBlank() || newRef == null || oldRef.equals(newRef)) {
            return List.of();
        }
        Set<Path> candidates = collectConfigCandidates(projectRoot, workspace);

        Pattern fqnPattern = Pattern.compile("(?<![\\w$.])" + Pattern.quote(oldRef) + "(?![\\w$])");
        Pattern pkgConfigPattern = recursive
                ? Pattern.compile("(?<![\\w$])" + Pattern.quote(oldRef) + "(?![\\w$])")
                : Pattern.compile("(?<![\\w$])" + Pattern.quote(oldRef) + "(?=(?:\\.[A-Z_$*][\\w$.*]*)?(?![\\w$.]))");
        Pattern pkgDotPattern = recursive
                ? Pattern.compile("(?<![\\w$.])" + Pattern.quote(oldRef) + "(?=\\.[A-Za-z_$*])")
                : Pattern.compile("(?<![\\w$.])" + Pattern.quote(oldRef) + "(?=\\.[A-Z_$*][\\w$.*]*(?![\\w$.]))");

        List<Path> updated = new ArrayList<>();
        for (Path file : candidates) {
            if (!workspace.exists(file)) {
                continue;
            }
            String content = workspace.readString(file);
            String norm = file.toString().replace('\\', '/');
            String fileName = file.getFileName() != null ? file.getFileName().toString() : "";

            boolean renamedSpi = isMatchingSpiFile(norm, fileName, oldRef, isPackageRename, recursive);
            if (!renamedSpi && !content.contains(oldRef)) {
                continue;
            }

            boolean isBuildScript = fileName.equals("pom.xml")
                    || fileName.endsWith(".gradle")
                    || fileName.endsWith(".gradle.kts");
            Pattern activePattern = !isPackageRename
                    ? fqnPattern
                    : (isBuildScript ? pkgDotPattern : pkgConfigPattern);
            String updatedContent = activePattern.matcher(content).replaceAll(Matcher.quoteReplacement(newRef));

            if (renamedSpi) {
                String newSpiName = isPackageRename ? replacePackagePrefix(fileName, oldRef, newRef) : newRef;
                Path newSpiPath = file.resolveSibling(newSpiName);
                workspace.move(file, newSpiPath, updatedContent);
                updated.add(newSpiPath);
            } else if (!updatedContent.equals(content)) {
                workspace.writeString(file, updatedContent);
                updated.add(file);
            }
        }
        return updated;
    }

    private Set<Path> collectConfigCandidates(Path projectRoot, ProjectWorkspace workspace) throws IOException {
        Set<Path> candidates = new TreeSet<>();
        if (Files.isDirectory(projectRoot)) {
            if (workspace != null) {
                candidates.addAll(workspace.getCachedDiskConfigFiles(projectRoot, this::isSupportedConfigOrSpiFile));
            } else {
                try (Stream<Path> walk = Files.walk(projectRoot)) {
                    walk.filter(Files::isRegularFile)
                            .filter(p -> !JavaSourcePathResolver.isIgnoredBuildOrVcsPath(p))
                            .filter(this::isSupportedConfigOrSpiFile)
                            .map(p -> p.toAbsolutePath().normalize())
                            .forEach(candidates::add);
                }
            }
        }
        if (workspace != null) {
            for (Path staged : workspace.getOverlayPaths()) {
                Path norm = staged.toAbsolutePath().normalize();
                if (!isSupportedConfigOrSpiFile(norm)) {
                    continue;
                }
                if (workspace.exists(norm)) {
                    candidates.add(norm);
                } else {
                    candidates.remove(norm);
                }
            }
        }
        return candidates;
    }

    private boolean isMatchingSpiFile(
            String norm, String fileName, String oldRef, boolean isPackageRename, boolean recursive) {
        if (!norm.contains("/META-INF/services/")) {
            return false;
        }
        if (!isPackageRename) {
            return fileName.equals(oldRef);
        }
        if (fileName.equals(oldRef)) {
            return true;
        }
        if (!fileName.startsWith(oldRef + ".")) {
            return false;
        }
        if (recursive) {
            return true;
        }
        String rest = fileName.substring(oldRef.length() + 1);
        return !rest.contains(".") || Character.isUpperCase(rest.charAt(0));
    }

    private String replacePackagePrefix(String value, String oldPkg, String newPkg) {
        if (value.equals(oldPkg)) {
            return newPkg;
        }
        if (value.startsWith(oldPkg + ".")) {
            return newPkg + value.substring(oldPkg.length());
        }
        return value;
    }

    boolean isSupportedConfigOrSpiFile(Path path) {
        String norm = path.toString().replace('\\', '/');
        if (norm.contains("/META-INF/services/")) {
            return true;
        }
        String lower = norm.toLowerCase(Locale.ROOT);
        return lower.endsWith(".yaml")
                || lower.endsWith(".yml")
                || lower.endsWith(".properties")
                || lower.endsWith(".xml")
                || lower.endsWith(".toml")
                || lower.endsWith(".json")
                || lower.endsWith(".gradle")
                || lower.endsWith(".gradle.kts");
    }
}
