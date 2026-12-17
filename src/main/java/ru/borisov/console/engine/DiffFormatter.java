package ru.borisov.console.engine;

import ru.borisov.console.engine.ProjectWorkspace.ChangeKind;
import ru.borisov.console.engine.ProjectWorkspace.FileChange;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

public class DiffFormatter {

    private static final int CONTEXT_LINES = 3;
    private static final long MAX_DP_CELLS = 4_000_000L;

    public List<String> format(Path projectRoot, List<FileChange> changes) {
        if (changes == null || changes.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        out.add("=== DIFF ===");
        for (FileChange change : changes) {
            String relPath = formatPath(projectRoot, change.path());
            switch (change.kind()) {
                case CREATE -> formatCreate(out, relPath, splitLines(change.after()));
                case DELETE -> formatDelete(out, relPath, splitLines(change.before()));
                case MODIFY -> formatModify(out, relPath, change.before(), change.after());
            }
        }
        return out;
    }

    private void formatCreate(List<String> out, String relPath, List<String> afterLines) {
        out.add("--- /dev/null");
        out.add("+++ b/" + relPath);
        int newStart = afterLines.isEmpty() ? 0 : 1;
        out.add("@@ -0,0 +" + newStart + "," + afterLines.size() + " @@");
        for (String line : afterLines) {
            out.add("+" + line);
        }
    }

    private void formatDelete(List<String> out, String relPath, List<String> beforeLines) {
        out.add("--- a/" + relPath);
        out.add("+++ /dev/null");
        int oldStart = beforeLines.isEmpty() ? 0 : 1;
        out.add("@@ -" + oldStart + "," + beforeLines.size() + " +0,0 @@");
        for (String line : beforeLines) {
            out.add("-" + line);
        }
    }

    private void formatModify(List<String> out, String relPath, String beforeText, String afterText) {
        List<String> oldLines = splitLines(beforeText);
        List<String> newLines = splitLines(afterText);
        List<Edit> edits = computeEdits(oldLines, newLines);
        boolean hasLineDiff = edits.stream().anyMatch(e -> e.type != EditType.KEEP);
        boolean oldEndsWithNl = beforeText != null && beforeText.endsWith("\n");
        boolean newEndsWithNl = afterText != null && afterText.endsWith("\n");
        if (!hasLineDiff) {
            if (oldEndsWithNl == newEndsWithNl || oldLines.isEmpty()) {
                return;
            }
            out.add("--- a/" + relPath);
            out.add("+++ b/" + relPath);
            int lastLineNum = oldLines.size();
            String lastLine = oldLines.get(lastLineNum - 1);
            out.add(String.format("@@ -%d,1 +%d,1 @@", lastLineNum, lastLineNum));
            out.add("-" + lastLine);
            if (!oldEndsWithNl) {
                out.add("\\ No newline at end of file");
            }
            out.add("+" + lastLine);
            if (!newEndsWithNl) {
                out.add("\\ No newline at end of file");
            }
            return;
        }

        out.add("--- a/" + relPath);
        out.add("+++ b/" + relPath);

        List<Hunk> hunks = groupIntoHunks(edits);
        for (Hunk hunk : hunks) {
            out.add(String.format("@@ -%d,%d +%d,%d @@",
                    hunk.oldStart, hunk.oldCount, hunk.newStart, hunk.newCount));
            out.addAll(hunk.lines);
        }
    }

    private enum EditType {
        KEEP, DELETE, INSERT
    }

    private record Edit(EditType type, int oldIdx, int newIdx, String line) {}

    private record Hunk(int oldStart, int oldCount, int newStart, int newCount, List<String> lines) {}

    private List<Edit> computeEdits(List<String> oldLines, List<String> newLines) {
        int oldSize = oldLines.size();
        int newSize = newLines.size();

        int prefix = 0;
        while (prefix < oldSize && prefix < newSize
                && Objects.equals(oldLines.get(prefix), newLines.get(prefix))) {
            prefix++;
        }

        int suffix = 0;
        while (suffix < (oldSize - prefix) && suffix < (newSize - prefix)
                && Objects.equals(oldLines.get(oldSize - 1 - suffix), newLines.get(newSize - 1 - suffix))) {
            suffix++;
        }

        List<Edit> result = new ArrayList<>(oldSize + newSize);
        for (int i = 0; i < prefix; i++) {
            result.add(new Edit(EditType.KEEP, i, i, oldLines.get(i)));
        }

        int midOld = oldSize - prefix - suffix;
        int midNew = newSize - prefix - suffix;

        if ((long) midOld * midNew > MAX_DP_CELLS) {
            for (int i = prefix; i < oldSize - suffix; i++) {
                result.add(new Edit(EditType.DELETE, i, prefix, oldLines.get(i)));
            }
            for (int j = prefix; j < newSize - suffix; j++) {
                result.add(new Edit(EditType.INSERT, oldSize - suffix, j, newLines.get(j)));
            }
        } else {
            int[][] dp = new int[midOld + 1][midNew + 1];
            for (int i = midOld - 1; i >= 0; i--) {
                for (int j = midNew - 1; j >= 0; j--) {
                    if (Objects.equals(oldLines.get(prefix + i), newLines.get(prefix + j))) {
                        dp[i][j] = dp[i + 1][j + 1] + 1;
                    } else {
                        dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                    }
                }
            }

            int i = 0;
            int j = 0;
            while (i < midOld && j < midNew) {
                if (Objects.equals(oldLines.get(prefix + i), newLines.get(prefix + j))) {
                    result.add(new Edit(EditType.KEEP, prefix + i, prefix + j, oldLines.get(prefix + i)));
                    i++;
                    j++;
                } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                    result.add(new Edit(EditType.DELETE, prefix + i, prefix + j, oldLines.get(prefix + i)));
                    i++;
                } else {
                    result.add(new Edit(EditType.INSERT, prefix + i, prefix + j, newLines.get(prefix + j)));
                    j++;
                }
            }
            while (i < midOld) {
                result.add(new Edit(EditType.DELETE, prefix + i, prefix + j, oldLines.get(prefix + i)));
                i++;
            }
            while (j < midNew) {
                result.add(new Edit(EditType.INSERT, prefix + i, prefix + j, newLines.get(prefix + j)));
                j++;
            }
        }

        for (int s = 0; s < suffix; s++) {
            int oldIdx = oldSize - suffix + s;
            int newIdx = newSize - suffix + s;
            result.add(new Edit(EditType.KEEP, oldIdx, newIdx, oldLines.get(oldIdx)));
        }
        return result;
    }

    private List<Hunk> groupIntoHunks(List<Edit> edits) {
        List<Integer> changeIndices = new ArrayList<>();
        for (int i = 0; i < edits.size(); i++) {
            if (edits.get(i).type != EditType.KEEP) {
                changeIndices.add(i);
            }
        }

        List<Hunk> hunks = new ArrayList<>();
        int idx = 0;
        while (idx < changeIndices.size()) {
            int start = Math.max(0, changeIndices.get(idx) - CONTEXT_LINES);
            int end = Math.min(edits.size() - 1, changeIndices.get(idx) + CONTEXT_LINES);
            idx++;
            while (idx < changeIndices.size() && changeIndices.get(idx) - CONTEXT_LINES <= end) {
                end = Math.min(edits.size() - 1, changeIndices.get(idx) + CONTEXT_LINES);
                idx++;
            }
            hunks.add(buildHunk(edits, start, end));
        }
        return hunks;
    }

    private Hunk buildHunk(List<Edit> edits, int start, int end) {
        Edit first = edits.get(start);
        int oldStart = first.oldIdx + 1;
        int newStart = first.newIdx + 1;
        int oldCount = 0;
        int newCount = 0;
        List<String> lines = new ArrayList<>(end - start + 1);

        for (int i = start; i <= end; i++) {
            Edit e = edits.get(i);
            switch (e.type) {
                case KEEP -> {
                    lines.add(" " + e.line);
                    oldCount++;
                    newCount++;
                }
                case DELETE -> {
                    lines.add("-" + e.line);
                    oldCount++;
                }
                case INSERT -> {
                    lines.add("+" + e.line);
                    newCount++;
                }
            }
        }
        return new Hunk(oldStart, oldCount, newStart, newCount, lines);
    }

    private List<String> splitLines(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        String normalized = text.replace("\r\n", "\n");
        List<String> list = new ArrayList<>(Arrays.asList(normalized.split("\n", -1)));
        if (!list.isEmpty() && list.get(list.size() - 1).isEmpty()) {
            list.remove(list.size() - 1);
        }
        return list;
    }

    private String formatPath(Path root, Path target) {
        try {
            return root.relativize(target).toString().replace('\\', '/');
        } catch (IllegalArgumentException e) {
            return target.toString().replace('\\', '/');
        }
    }
}
