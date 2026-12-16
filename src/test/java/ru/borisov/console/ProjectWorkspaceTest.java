package ru.borisov.console;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.engine.DiffFormatter;
import ru.borisov.console.engine.ProjectWorkspace;
import ru.borisov.console.engine.ProjectWorkspace.ChangeKind;
import ru.borisov.console.engine.ProjectWorkspace.FileChange;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ProjectWorkspaceTest {

    @TempDir
    Path tempRoot;

    @Test
    void shouldStageReadsWritesMovesAndDeletesAndSupportDryRun() throws Exception {
        Path existing = tempRoot.resolve("a.txt");
        Files.writeString(existing, "hello\n", StandardCharsets.UTF_8);

        ProjectWorkspace dryWs = new ProjectWorkspace(true, false);
        assertTrue(dryWs.exists(existing));
        assertEquals("hello\n", dryWs.readString(existing));

        Path moved = tempRoot.resolve("sub/b.txt");
        dryWs.move(existing, moved, "hello\nworld\n");
        assertFalse(dryWs.exists(existing));
        assertTrue(dryWs.exists(moved));
        assertEquals("hello\nworld\n", dryWs.readString(moved));

        List<FileChange> changes = dryWs.collectChanges();
        assertEquals(2, changes.size());
        assertEquals(ChangeKind.DELETE, changes.get(0).kind());
        assertEquals(ChangeKind.CREATE, changes.get(1).kind());

        dryWs.commit();
        // При dryRun=true на диске ничего не меняется
        assertTrue(Files.exists(existing));
        assertFalse(Files.exists(moved));
    }

    @Test
    void shouldPreserveCrlfLineEndingsAndCreateBackupsOnCommit() throws Exception {
        Path file = tempRoot.resolve("win.txt");
        Files.writeString(file, "one\r\ntwo\r\n", StandardCharsets.UTF_8);

        ProjectWorkspace ws = new ProjectWorkspace(false, true);
        String content = ws.readString(file);
        assertEquals("one\ntwo\n", content);

        ws.writeString(file, content.replace("two", "THREE"));
        ws.commit();

        byte[] bytes = Files.readAllBytes(file);
        assertEquals("one\r\nTHREE\r\n", new String(bytes, StandardCharsets.UTF_8));
        assertTrue(Files.exists(Path.of(file + ".bak")));
        assertEquals("one\r\ntwo\r\n", Files.readString(Path.of(file + ".bak"), StandardCharsets.UTF_8));
    }

    @Test
    void shouldRollbackFilesAndEmptyCreatedDirectoriesWhileKeepingExistingNonEmptyDirs() throws Exception {
        Path keepDir = tempRoot.resolve("existing/sub");
        Files.createDirectories(keepDir);
        Path keepFile = keepDir.resolve("keep.txt");
        Files.writeString(keepFile, "original-keep\n", StandardCharsets.UTF_8);

        Path toDelete = keepDir.resolve("victim.txt");
        Files.writeString(toDelete, "will-be-deleted\n", StandardCharsets.UTF_8);

        Path brandNewFile = tempRoot.resolve("fresh/nested/deep/new.txt");

        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ws.writeString(keepFile, "modified-keep\n");
        ws.delete(toDelete);
        ws.writeString(brandNewFile, "new-content\n");
        ws.commit();

        assertEquals("modified-keep\n", Files.readString(keepFile, StandardCharsets.UTF_8));
        assertFalse(Files.exists(toDelete));
        assertTrue(Files.exists(brandNewFile));

        ws.rollback();

        assertEquals("original-keep\n", Files.readString(keepFile, StandardCharsets.UTF_8));
        assertTrue(Files.exists(toDelete));
        assertEquals("will-be-deleted\n", Files.readString(toDelete, StandardCharsets.UTF_8));
        assertFalse(Files.exists(brandNewFile));
        assertFalse(Files.exists(tempRoot.resolve("fresh")),
                "Empty newly created directories must be removed on rollback");
        assertTrue(Files.isDirectory(keepDir),
                "Pre-existing directories must remain intact on rollback");
    }

    @Test
    void shouldFormatUnifiedDiffForCreateModifyAndDelete() throws Exception {
        Path modFile = tempRoot.resolve("src/App.java");
        Files.createDirectories(modFile.getParent());
        Files.writeString(modFile, "line1\nline2\nline3\nline4\nline5\n", StandardCharsets.UTF_8);

        Path delFile = tempRoot.resolve("old.txt");
        Files.writeString(delFile, "bye\n", StandardCharsets.UTF_8);

        Path newFile = tempRoot.resolve("new.txt");

        ProjectWorkspace ws = new ProjectWorkspace(true, false);
        ws.writeString(modFile, "line1\nline2\nLINE_3_MOD\nline4\nline5\n");
        ws.delete(delFile);
        ws.writeString(newFile, "hello\n");

        DiffFormatter formatter = new DiffFormatter();
        List<String> diff = formatter.format(tempRoot, ws.collectChanges());
        String joined = String.join("\n", diff);

        assertTrue(joined.contains("=== DIFF ==="));
        assertTrue(joined.contains("--- a/src/App.java"));
        assertTrue(joined.contains("+++ b/src/App.java"));
        assertTrue(joined.contains("-line3"));
        assertTrue(joined.contains("+LINE_3_MOD"));
        assertTrue(joined.contains("--- a/old.txt"));
        assertTrue(joined.contains("-bye"));
        assertTrue(joined.contains("+++ b/new.txt"));
        assertTrue(joined.contains("+hello"));
    }

    @Test
    void shouldPreserveUtf8BomAcrossWriteMoveDiffAndRollback() throws Exception {
        Path bomFile = tempRoot.resolve("BomSample.java");
        byte[] bodyBytes = "package demo;\r\npublic class BomSample {}\r\n".getBytes(StandardCharsets.UTF_8);
        byte[] withBom = new byte[3 + bodyBytes.length];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(bodyBytes, 0, withBom, 3, bodyBytes.length);
        Files.write(bomFile, withBom);

        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        String read = ws.readString(bomFile);
        assertFalse(read.startsWith("\uFEFF"), "BOM must be stripped when reading into processors");
        assertEquals("package demo;\npublic class BomSample {}\n", read);

        Path movedFile = tempRoot.resolve("moved/BomMoved.java");
        ws.move(bomFile, movedFile, read.replace("BomSample", "BomMoved"));

        List<FileChange> changes = ws.collectChanges();
        assertEquals(2, changes.size());
        assertFalse(changes.get(0).before().startsWith("\uFEFF"));

        ws.commit();
        assertFalse(Files.exists(bomFile));
        byte[] movedBytes = Files.readAllBytes(movedFile);
        assertTrue(movedBytes.length > 3);
        assertEquals((byte) 0xEF, movedBytes[0]);
        assertEquals((byte) 0xBB, movedBytes[1]);
        assertEquals((byte) 0xBF, movedBytes[2]);
        assertEquals(
                "package demo;\r\npublic class BomMoved {}\r\n",
                new String(movedBytes, 3, movedBytes.length - 3, StandardCharsets.UTF_8));

        ws.rollback();
        assertTrue(Files.exists(bomFile));
        assertArrayEquals(withBom, Files.readAllBytes(bomFile));
    }

    @Test
    void shouldPreserveCustomDefaultCharsetAndUtf16LeBom() throws Exception {
        Path latinFile = tempRoot.resolve("latin.txt");
        Files.write(latinFile, "café\n".getBytes(StandardCharsets.ISO_8859_1));

        ProjectWorkspace latinWs = new ProjectWorkspace(false, false, StandardCharsets.ISO_8859_1);
        String latinContent = latinWs.readString(latinFile);
        assertEquals("café\n", latinContent);
        latinWs.writeString(latinFile, "café crème\n");
        latinWs.commit();
        assertArrayEquals("café crème\n".getBytes(StandardCharsets.ISO_8859_1), Files.readAllBytes(latinFile));

        Path utf16File = tempRoot.resolve("utf16le.txt");
        byte[] textBytes = "key=val\n".getBytes(StandardCharsets.UTF_16LE);
        byte[] utf16WithBom = new byte[2 + textBytes.length];
        utf16WithBom[0] = (byte) 0xFF;
        utf16WithBom[1] = (byte) 0xFE;
        System.arraycopy(textBytes, 0, utf16WithBom, 2, textBytes.length);
        Files.write(utf16File, utf16WithBom);

        ProjectWorkspace utf16Ws = new ProjectWorkspace(false, false);
        assertEquals("key=val\n", utf16Ws.readString(utf16File));
        utf16Ws.writeString(utf16File, "key=updated\n");
        utf16Ws.commit();

        byte[] written = Files.readAllBytes(utf16File);
        assertEquals((byte) 0xFF, written[0]);
        assertEquals((byte) 0xFE, written[1]);
        assertEquals("key=updated\n", new String(written, 2, written.length - 2, StandardCharsets.UTF_16LE));
    }
}
