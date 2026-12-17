package ru.borisov.console.engine;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.stream.Stream;

public class ProjectWorkspace {

    public enum ChangeKind {
        CREATE, MODIFY, DELETE
    }

    public record FileChange(Path path, String before, String after, ChangeKind kind) {
    }

    private record UndoAction(Path path, boolean existedBefore, byte[] originalBytes) {
    }

    record BackupAction(Path path, boolean existedBefore, byte[] originalBytes) {
    }

    private record FileFormat(Charset charset, boolean hasBom, String lineEnding) {
    }

    private record DecodedText(String text, FileFormat format) {
    }

    private static final byte[] UTF8_BOM = new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
    private static final byte[] UTF16_BE_BOM = new byte[]{(byte) 0xFE, (byte) 0xFF};
    private static final byte[] UTF16_LE_BOM = new byte[]{(byte) 0xFF, (byte) 0xFE};

    private final boolean dryRun;
    private final boolean backup;
    private final Charset defaultCharset;
    private final Path backupDir;

    private final Map<Path, Optional<String>> stagingOverlay = new LinkedHashMap<>();
    private final Set<Path> dirsToCreate = new LinkedHashSet<>();
    private final Map<Path, FileFormat> fileFormats = new HashMap<>();
    private final List<UndoAction> undoLog = new ArrayList<>();
    private final List<Path> createdDirsLog = new ArrayList<>();
    private Path projectRoot;
    private final List<BackupAction> backupLog = new ArrayList<>();
    private final List<Path> deletedDirsLog = new ArrayList<>();
    private final List<String> lastRollbackErrors = new ArrayList<>();
    private final Map<Path, Set<Path>> cachedDiskJavaFiles = new HashMap<>();
    private final Map<Path, Set<Path>> cachedDiskConfigFiles = new HashMap<>();

    public ProjectWorkspace(boolean dryRun, boolean backup) {
        this(dryRun, backup, StandardCharsets.UTF_8, null);
    }

    public ProjectWorkspace(boolean dryRun, boolean backup, Charset defaultCharset) {
        this(dryRun, backup, defaultCharset, null);
    }

    public ProjectWorkspace(boolean dryRun, boolean backup, Charset defaultCharset, Path backupDir) {
        this.dryRun = dryRun;
        this.backup = backup;
        this.defaultCharset = defaultCharset != null ? defaultCharset : StandardCharsets.UTF_8;
        this.backupDir = backupDir != null ? normalize(backupDir) : null;
    }

    public boolean exists(Path path) {
        Path norm = normalize(path);
        if (stagingOverlay.containsKey(norm)) {
            return stagingOverlay.get(norm).isPresent();
        }
        return Files.exists(norm);
    }

    public String readString(Path path) throws IOException {
        Path norm = normalize(path);
        if (stagingOverlay.containsKey(norm)) {
            return stagingOverlay.get(norm)
                    .orElseThrow(() -> new IllegalStateException("File was deleted in workspace: " + path));
        }
        DecodedText decoded = decodeBytes(Files.readAllBytes(norm));
        fileFormats.putIfAbsent(norm, decoded.format());
        return decoded.text().replace("\r\n", "\n");
    }

    public void writeString(Path path, String content) {
        Path norm = normalize(path);
        stagingOverlay.put(norm, Optional.of(content));
    }

    public void move(Path from, Path to, String updatedContent) {
        Path normFrom = normalize(from);
        Path normTo = normalize(to);
        if (!normFrom.equals(normTo)) {
            if (fileFormats.containsKey(normFrom)) {
                fileFormats.putIfAbsent(normTo, fileFormats.get(normFrom));
            }
            stagingOverlay.put(normFrom, Optional.empty());
        }
        stagingOverlay.put(normTo, Optional.of(updatedContent));
    }

    public void createDirectories(Path dir) {
        dirsToCreate.add(normalize(dir));
    }

    public void delete(Path path) {
        Path norm = normalize(path);
        stagingOverlay.put(norm, Optional.empty());
    }

    public List<FileChange> collectChanges() throws IOException {
        List<FileChange> changes = new ArrayList<>();
        for (Map.Entry<Path, Optional<String>> entry : stagingOverlay.entrySet()) {
            Path path = entry.getKey();
            Optional<String> afterOpt = entry.getValue();
            boolean existed = Files.exists(path);
            String before = existed
                    ? decodeBytes(Files.readAllBytes(path)).text().replace("\r\n", "\n")
                    : null;
            if (afterOpt.isPresent()) {
                String after = afterOpt.get().replace("\r\n", "\n");
                if (!existed) {
                    changes.add(new FileChange(path, null, after, ChangeKind.CREATE));
                } else if (!Objects.equals(before, after)) {
                    changes.add(new FileChange(path, before, after, ChangeKind.MODIFY));
                }
            } else if (existed) {
                changes.add(new FileChange(path, before, null, ChangeKind.DELETE));
            }
        }
        return changes;
    }

    public void commit() throws IOException {
        if (dryRun) {
            return;
        }
        try {
            for (Path dir : dirsToCreate) {
                ensureDirectoriesWithUndo(dir);
            }

            List<Map.Entry<Path, Optional<String>>> deleteEntries = new ArrayList<>();
            List<Map.Entry<Path, Optional<String>>> writeEntries = new ArrayList<>();
            for (Map.Entry<Path, Optional<String>> entry : stagingOverlay.entrySet()) {
                if (entry.getValue().isEmpty()) {
                    deleteEntries.add(entry);
                } else {
                    writeEntries.add(entry);
                }
            }

            // Process deletes before writes so case-only renames (foo.java -> Foo.java)
            // work safely on case-insensitive filesystems (macOS APFS / Windows NTFS).
            List<Path> dirsToPrune = new ArrayList<>();
            for (Map.Entry<Path, Optional<String>> entry : deleteEntries) {
                Path target = entry.getKey();
                boolean existed = Files.exists(target);
                byte[] originalBytes = existed ? Files.readAllBytes(target) : null;
                undoLog.add(new UndoAction(target, existed, originalBytes));
                if (existed) {
                    backupExistingFile(target);
                    Files.delete(target);
                    if (target.getParent() != null) {
                        dirsToPrune.add(target.getParent());
                    }
                }
            }

            for (Map.Entry<Path, Optional<String>> entry : writeEntries) {
                Path target = entry.getKey();
                String content = entry.getValue().orElseThrow();
                boolean existed = Files.exists(target);
                byte[] originalBytes = existed ? Files.readAllBytes(target) : null;
                undoLog.add(new UndoAction(target, existed, originalBytes));

                if (existed) {
                    backupExistingFile(target);
                    if (!fileFormats.containsKey(target) && originalBytes != null) {
                        fileFormats.put(target, decodeBytes(originalBytes).format());
                    }
                }

                if (target.getParent() != null) {
                    ensureDirectoriesWithUndo(target.getParent());
                }
                FileFormat fmt = fileFormats.getOrDefault(target, new FileFormat(defaultCharset, false, "\n"));
                String out = "\r\n".equals(fmt.lineEnding())
                        ? content.replace("\r\n", "\n").replace("\n", "\r\n")
                        : content;
                byte[] encoded = out.getBytes(fmt.charset());
                if (fmt.hasBom()) {
                    byte[] bom = bomBytesFor(fmt.charset());
                    byte[] withBom = new byte[bom.length + encoded.length];
                    System.arraycopy(bom, 0, withBom, 0, bom.length);
                    System.arraycopy(encoded, 0, withBom, bom.length, encoded.length);
                    Files.write(target, withBom);
                } else {
                    Files.write(target, encoded);
                }
            }

            for (Path dir : dirsToPrune) {
                pruneEmptyDirectories(dir);
            }
            invalidateDiskCaches();
        } catch (IOException | RuntimeException e) {
            rollback();
            throw e;
        }
    }

    public void rollback() {
        lastRollbackErrors.clear();
        for (int i = deletedDirsLog.size() - 1; i >= 0; i--) {
            Path dir = deletedDirsLog.get(i);
            try {
                Files.createDirectories(dir);
            } catch (IOException e) {
                recordRollbackError("Failed to restore deleted directory " + dir, e);
            }
        }
        deletedDirsLog.clear();

        for (int i = undoLog.size() - 1; i >= 0; i--) {
            UndoAction action = undoLog.get(i);
            try {
                if (action.existedBefore()) {
                    if (action.path().getParent() != null) {
                        Files.createDirectories(action.path().getParent());
                    }
                    Files.write(action.path(), action.originalBytes());
                } else {
                    Files.deleteIfExists(action.path());
                }
            } catch (IOException e) {
                recordRollbackError("Failed to rollback file " + action.path(), e);
            }
        }
        undoLog.clear();

        for (int i = backupLog.size() - 1; i >= 0; i--) {
            BackupAction bak = backupLog.get(i);
            try {
                if (bak.existedBefore()) {
                    if (bak.path().getParent() != null) {
                        Files.createDirectories(bak.path().getParent());
                    }
                    Files.write(bak.path(), bak.originalBytes());
                } else {
                    Files.deleteIfExists(bak.path());
                }
            } catch (IOException e) {
                recordRollbackError("Failed to rollback backup " + bak.path(), e);
            }
        }
        backupLog.clear();

        for (int i = createdDirsLog.size() - 1; i >= 0; i--) {
            Path dir = createdDirsLog.get(i);
            try {
                Files.deleteIfExists(dir);
            } catch (IOException e) {
                recordRollbackError("Failed to remove created directory " + dir, e);
            }
        }
        createdDirsLog.clear();
        invalidateDiskCaches();
    }

    public List<String> getLastRollbackErrors() {
        return Collections.unmodifiableList(lastRollbackErrors);
    }

    public void setProjectRoot(Path projectRoot) {
        this.projectRoot = projectRoot != null ? normalize(projectRoot) : null;
    }

    public Set<Path> getOverlayPaths() {
        return Collections.unmodifiableSet(stagingOverlay.keySet());
    }

    public Set<Path> getCachedDiskJavaFiles(Path root) throws IOException {
        Path normRoot = normalize(root);
        Set<Path> cached = cachedDiskJavaFiles.get(normRoot);
        if (cached != null) {
            return cached;
        }
        Set<Path> discovered = new TreeSet<>();
        if (Files.isDirectory(normRoot)) {
            try (Stream<Path> walk = Files.walk(normRoot)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".java"))
                        .filter(p -> !JavaSourcePathResolver.isIgnoredBuildOrVcsPath(p))
                        .map(p -> p.toAbsolutePath().normalize())
                        .forEach(discovered::add);
            }
        }
        Set<Path> unmodifiable = Collections.unmodifiableSet(discovered);
        cachedDiskJavaFiles.put(normRoot, unmodifiable);
        return unmodifiable;
    }

    public Set<Path> getCachedDiskConfigFiles(Path root, java.util.function.Predicate<Path> filter) throws IOException {
        Path normRoot = normalize(root);
        Set<Path> cached = cachedDiskConfigFiles.get(normRoot);
        if (cached != null) {
            return cached;
        }
        Set<Path> discovered = new TreeSet<>();
        if (Files.isDirectory(normRoot)) {
            try (Stream<Path> walk = Files.walk(normRoot)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> !JavaSourcePathResolver.isIgnoredBuildOrVcsPath(p))
                        .filter(filter)
                        .map(p -> p.toAbsolutePath().normalize())
                        .forEach(discovered::add);
            }
        }
        Set<Path> unmodifiable = Collections.unmodifiableSet(discovered);
        cachedDiskConfigFiles.put(normRoot, unmodifiable);
        return unmodifiable;
    }

    private void invalidateDiskCaches() {
        cachedDiskJavaFiles.clear();
        cachedDiskConfigFiles.clear();
    }

    private void backupExistingFile(Path target) throws IOException {
        if (!backup) {
            return;
        }
        Path bakPath = resolveBackupPath(target);
        if (bakPath.getParent() != null) {
            ensureDirectoriesWithUndo(bakPath.getParent());
        }
        boolean bakExisted = Files.exists(bakPath);
        byte[] bakOriginal = bakExisted ? Files.readAllBytes(bakPath) : null;
        backupLog.add(new BackupAction(bakPath, bakExisted, bakOriginal));
        Files.copy(target, bakPath, StandardCopyOption.REPLACE_EXISTING);
    }

    private Path resolveBackupPath(Path target) {
        if (backupDir == null) {
            return Path.of(target + ".bak");
        }
        Path relative;
        if (projectRoot != null && target.startsWith(projectRoot)) {
            relative = projectRoot.relativize(target);
        } else {
            relative = target.getFileName();
        }
        return backupDir.resolve(relative.toString() + ".bak").normalize();
    }

    private void recordRollbackError(String context, IOException e) {
        String msg = context + ": " + e.getMessage();
        lastRollbackErrors.add(msg);
        System.err.println("WARNING [rollback]: " + msg);
    }

    private DecodedText decodeBytes(byte[] rawBytes) {
        Charset charset = defaultCharset;
        boolean hasBom = false;
        int offset = 0;

        if (rawBytes.length >= 3
                && rawBytes[0] == UTF8_BOM[0]
                && rawBytes[1] == UTF8_BOM[1]
                && rawBytes[2] == UTF8_BOM[2]) {
            charset = StandardCharsets.UTF_8;
            hasBom = true;
            offset = 3;
        } else if (rawBytes.length >= 2
                && rawBytes[0] == UTF16_BE_BOM[0]
                && rawBytes[1] == UTF16_BE_BOM[1]) {
            charset = StandardCharsets.UTF_16BE;
            hasBom = true;
            offset = 2;
        } else if (rawBytes.length >= 2
                && rawBytes[0] == UTF16_LE_BOM[0]
                && rawBytes[1] == UTF16_LE_BOM[1]) {
            charset = StandardCharsets.UTF_16LE;
            hasBom = true;
            offset = 2;
        }

        String text = new String(rawBytes, offset, rawBytes.length - offset, charset);
        String lineEnding = text.contains("\r\n") ? "\r\n" : "\n";
        return new DecodedText(text, new FileFormat(charset, hasBom, lineEnding));
    }

    private byte[] bomBytesFor(Charset charset) {
        if (StandardCharsets.UTF_8.equals(charset)) {
            return UTF8_BOM;
        }
        if (StandardCharsets.UTF_16BE.equals(charset)) {
            return UTF16_BE_BOM;
        }
        if (StandardCharsets.UTF_16LE.equals(charset)) {
            return UTF16_LE_BOM;
        }
        return new byte[0];
    }

    private void ensureDirectoriesWithUndo(Path dir) throws IOException {
        if (dir == null || Files.exists(dir)) {
            return;
        }
        List<Path> toCreate = new ArrayList<>();
        Path curr = dir;
        while (curr != null && !Files.exists(curr)) {
            toCreate.add(curr);
            curr = curr.getParent();
        }
        Collections.reverse(toCreate);
        for (Path d : toCreate) {
            if (!Files.exists(d)) {
                Files.createDirectory(d);
                createdDirsLog.add(d);
            }
        }
    }

    private Path normalize(Path p) {
        return p.toAbsolutePath().normalize();
    }

    private void pruneEmptyDirectories(Path startDir) throws IOException {
        Path dir = startDir != null ? normalize(startDir) : null;
        while (dir != null && dir.getParent() != null && !isStopDirectory(dir)) {
            if (!Files.isDirectory(dir) || !isDirectoryEmpty(dir)) {
                break;
            }
            Files.delete(dir);
            deletedDirsLog.add(dir);
            dir = dir.getParent();
        }
    }

    private boolean isStopDirectory(Path dir) {
        String norm = dir.toString().replace('\\', '/');
        List<String> protectedRoots = List.of(
                "/src/main/java",
                "/src/test/java",
                "/src/main/kotlin",
                "/src/test/kotlin",
                "/src/main/resources",
                "/src/test/resources",
                "/src/main",
                "/src/test",
                "/src",
                "/java"
        );
        for (String suffix : protectedRoots) {
            if (norm.endsWith(suffix)) {
                return true;
            }
        }
        if (projectRoot != null) {
            return dir.equals(projectRoot) || !dir.startsWith(projectRoot);
        }
        return !isInsideSourceRoot(norm);
    }

    private boolean isInsideSourceRoot(String norm) {
        for (String marker : List.of(
                "/src/main/java/",
                "/src/test/java/",
                "/src/main/resources/",
                "/src/test/resources/",
                "/src/main/kotlin/",
                "/src/test/kotlin/")) {
            if (norm.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private boolean isDirectoryEmpty(Path dir) throws IOException {
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.findFirst().isEmpty();
        }
    }
}
