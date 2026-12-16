package ru.borisov.console.engine;

import java.io.IOException;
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

    private final boolean dryRun;

    private final boolean backup;

    private final Map<Path, Optional<String>> stagingOverlay = new LinkedHashMap<>();

    private final Set<Path> dirsToCreate = new LinkedHashSet<>();

    private final Map<Path, String> lineEndings = new HashMap<>();

    private final List<UndoAction> undoLog = new ArrayList<>();

    private final List<Path> createdDirsLog = new ArrayList<>();

    private Path projectRoot;

    private final List<BackupAction> backupLog = new ArrayList<>();

    private final List<Path> deletedDirsLog = new ArrayList<>();

    public ProjectWorkspace(boolean dryRun, boolean backup) {
        this.dryRun = dryRun;
        this.backup = backup;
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
            return stagingOverlay.get(norm).orElseThrow(() -> new IllegalStateException("File was deleted in workspace: " + path));
        }
        String raw = Files.readString(norm, StandardCharsets.UTF_8);
        lineEndings.putIfAbsent(norm, raw.contains("\r\n") ? "\r\n" : "\n");
        return raw.replace("\r\n", "\n");
    }

    public void writeString(Path path, String content) {
        Path norm = normalize(path);
        stagingOverlay.put(norm, Optional.of(content));
    }

    public void move(Path from, Path to, String updatedContent) {
        Path normFrom = normalize(from);
        Path normTo = normalize(to);
        if (!normFrom.equals(normTo)) {
            if (lineEndings.containsKey(normFrom)) {
                lineEndings.putIfAbsent(normTo, lineEndings.get(normFrom));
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
            String before = existed ? Files.readString(path, StandardCharsets.UTF_8).replace("\r\n", "\n") : null;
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
            for (Map.Entry<Path, Optional<String>> entry : stagingOverlay.entrySet()) {
                Path target = entry.getKey();
                Optional<String> contentOpt = entry.getValue();
                boolean existed = Files.exists(target);
                byte[] originalBytes = existed ? Files.readAllBytes(target) : null;
                undoLog.add(new UndoAction(target, existed, originalBytes));
                if (existed && backup) {
                    Path bakPath = Path.of(target + ".bak");
                    boolean bakExisted = Files.exists(bakPath);
                    byte[] bakOriginal = bakExisted ? Files.readAllBytes(bakPath) : null;
                    backupLog.add(new BackupAction(bakPath, bakExisted, bakOriginal));
                    Files.copy(target, bakPath, StandardCopyOption.REPLACE_EXISTING);
                }
                if (contentOpt.isPresent()) {
                    if (target.getParent() != null) {
                        ensureDirectoriesWithUndo(target.getParent());
                    }
                    String eol = lineEndings.getOrDefault(target, "\n");
                    String out = "\r\n".equals(eol) ? contentOpt.get().replace("\r\n", "\n").replace("\n", "\r\n") : contentOpt.get();
                    Files.writeString(target, out, StandardCharsets.UTF_8);
                } else if (existed) {
                    Files.delete(target);
                    pruneEmptyDirectories(target.getParent());
                }
            }
        } catch (IOException | RuntimeException e) {
            rollback();
            throw e;
        }
    }

    public void rollback() {
        for (int i = deletedDirsLog.size() - 1; i >= 0; i--) {
            try {
                Files.createDirectories(deletedDirsLog.get(i));
            } catch (IOException ignored) {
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
            } catch (IOException ignored) {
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
            } catch (IOException ignored) {
            }
        }
        backupLog.clear();
        for (int i = createdDirsLog.size() - 1; i >= 0; i--) {
            Path dir = createdDirsLog.get(i);
            try {
                Files.deleteIfExists(dir);
            } catch (IOException ignored) {
            }
        }
        createdDirsLog.clear();
    }

    public void setProjectRoot(Path projectRoot) {
        this.projectRoot = projectRoot != null ? normalize(projectRoot) : null;
    }

    public Set<Path> getOverlayPaths() {
        return Collections.unmodifiableSet(stagingOverlay.keySet());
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
        List<String> protectedRoots = List.of("/src/main/java", "/src/test/java", "/src/main/kotlin", "/src/test/kotlin", "/src/main/resources", "/src/test/resources", "/src/main", "/src/test", "/src", "/java");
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
        for (String marker : List.of("/src/main/java/", "/src/test/java/", "/src/main/resources/", "/src/test/resources/", "/src/main/kotlin/", "/src/test/kotlin/")) {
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
