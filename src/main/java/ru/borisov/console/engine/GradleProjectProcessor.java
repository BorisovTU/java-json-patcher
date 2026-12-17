package ru.borisov.console.engine;

import ru.borisov.console.model.PatchModels.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class GradleProjectProcessor {

    public enum GradleDsl {
        KOTLIN, GROOVY
    }

    private final AstHelper ast;
    private final PropertiesFileProcessor propertiesHelper;

    public GradleProjectProcessor(AstHelper ast) {
        this.ast = ast;
        this.propertiesHelper = new PropertiesFileProcessor(ast);
    }

    public String apply(Path targetPath, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();
        GradleDsl dsl = resolveDsl(targetPath, payload);
        Path buildFile = resolveBuildFile(targetPath, dsl);
        Path projectDir = buildFile.getParent();
        Path settingsFile = projectDir.resolve(dsl == GradleDsl.KOTLIN ? "settings.gradle.kts" : "settings.gradle");
        Path propsFile = projectDir.resolve("gradle.properties");

        return switch (op.action) {
            case CREATE -> createGradleProject(buildFile, settingsFile, propsFile, projectDir, dsl, op.filePath, payload, workspace);
            case MODIFY -> modifyGradleProject(buildFile, settingsFile, propsFile, dsl, op.filePath, payload, workspace);
            case DELETE -> {
                if (!workspace.exists(buildFile)) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                        yield "SKIPPED missing Gradle build file: " + buildFile.getFileName();
                    }
                    throw new IllegalStateException("Gradle build file not found for deletion: " + buildFile);
                }
                workspace.delete(buildFile);
                if (Boolean.TRUE.equals(ast.asBoolean(payload.get("deleteSettings"))) && workspace.exists(settingsFile)) {
                    workspace.delete(settingsFile);
                }
                yield "DELETED Gradle project file: " + buildFile.getFileName();
            }
        };
    }

    private String createGradleProject(
            Path buildFile, Path settingsFile, Path propsFile, Path projectDir,
            GradleDsl dsl, String displayPath, Map<String, Object> payload, ProjectWorkspace workspace) throws IOException {
        boolean overwrite = Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")));
        if (workspace.exists(buildFile) && !overwrite) {
            throw new IllegalStateException("Gradle build file already exists (overwrite=false): " + buildFile);
        }

        boolean isKotlin = dsl == GradleDsl.KOTLIN;
        String q = isKotlin ? "\"" : "'";
        StringBuilder sb = new StringBuilder();

        // Plugins
        List<GradlePluginSpec> plugins = new ArrayList<>(ast.convertList(payload.get("plugins"), GradlePluginSpec.class));
        String mainClass = ast.asString(payload.get("mainClass"));
        if (plugins.isEmpty()) {
            GradlePluginSpec javaPlugin = new GradlePluginSpec();
            javaPlugin.id = "java";
            plugins.add(javaPlugin);
        }
        if (mainClass != null && !mainClass.isBlank()
                && plugins.stream().noneMatch(p -> "application".equals(p.id))) {
            GradlePluginSpec appPlugin = new GradlePluginSpec();
            appPlugin.id = "application";
            plugins.add(appPlugin);
        }

        sb.append("plugins {\n");
        for (GradlePluginSpec p : plugins) {
            sb.append("    ").append(formatPluginLine(p, dsl)).append("\n");
        }
        sb.append("}\n\n");

        // Group & Version
        String group = ast.asString(payload.get("group"));
        String version = ast.asString(payload.get("version"));
        if (group != null && !group.isBlank()) {
            sb.append("group = ").append(q).append(group).append(q).append("\n");
        }
        if (version != null && !version.isBlank()) {
            sb.append("version = ").append(q).append(version).append(q).append("\n");
        }
        if ((group != null && !group.isBlank()) || (version != null && !version.isBlank())) {
            sb.append("\n");
        }

        // Java Toolchain
        String javaVersion = ast.asString(payload.get("javaVersion"));
        if (javaVersion == null || javaVersion.isBlank()) javaVersion = "21";
        sb.append("java {\n");
        sb.append("    toolchain {\n");
        sb.append("        languageVersion = JavaLanguageVersion.of(").append(javaVersion).append(")\n");
        sb.append("    }\n");
        sb.append("}\n\n");

        // Repositories
        List<String> repos = ast.asStringList(payload.get("repositories"));
        if (repos.isEmpty()) {
            repos = List.of("mavenCentral()");
        }
        sb.append("repositories {\n");
        for (String r : repos) {
            sb.append("    ").append(formatRepoLine(r, dsl)).append("\n");
        }
        sb.append("}\n\n");

        // Dependencies
        List<GradleDependencySpec> deps = ast.convertList(payload.get("dependencies"), GradleDependencySpec.class);
        sb.append("dependencies {\n");
        for (GradleDependencySpec d : deps) {
            sb.append("    ").append(formatDependencyLine(d, dsl)).append("\n");
        }
        sb.append("}\n");

        // Application mainClass
        if (mainClass != null && !mainClass.isBlank()) {
            sb.append("\napplication {\n");
            sb.append("    mainClass = ").append(q).append(mainClass).append(q).append("\n");
            sb.append("}\n");
        }

        // JUnit Platform
        boolean useJUnit = !Boolean.FALSE.equals(ast.asBoolean(payload.get("useJUnitPlatform")));
        if (useJUnit) {
            if (isKotlin) {
                sb.append("\ntasks.test {\n    useJUnitPlatform()\n}\n");
            } else {
                sb.append("\ntest {\n    useJUnitPlatform()\n}\n");
            }
        }

        String extra = ast.asString(payload.get("extraScript"));
        if (extra != null && !extra.isBlank()) {
            sb.append("\n").append(extra.stripTrailing()).append("\n");
        }

        workspace.writeString(buildFile, sb.toString());

        // settings.gradle(.kts)
        boolean isSubproject = Boolean.TRUE.equals(ast.asBoolean(payload.get("isSubproject")));
        if (!isSubproject) {
            StringBuilder settings = new StringBuilder();
            String rootName = ast.asString(payload.get("rootProjectName"));
            if (rootName != null && !rootName.isBlank()) {
                settings.append("rootProject.name = ").append(q).append(rootName).append(q).append("\n");
            }
            for (String inc : ast.asStringList(payload.get("includeModules"))) {
                settings.append("include(").append(q).append(inc).append(q).append(")\n");
            }
            if (!settings.isEmpty() && (!workspace.exists(settingsFile) || overwrite)) {
                workspace.writeString(settingsFile, settings.toString());
            }
        }

        // gradle.properties
        Map<String, String> props = asStringMap(payload.get("gradleProperties"));
        if (!props.isEmpty()) {
            writePropertiesFile(propsFile, props, workspace);
        }

        boolean createDirs = !Boolean.FALSE.equals(ast.asBoolean(payload.get("createDirectories")));
        if (createDirs) {
            for (String rel : List.of("src/main/java", "src/main/resources", "src/test/java", "src/test/resources")) {
                workspace.createDirectories(projectDir.resolve(rel));
            }
        }

        return "CREATED Gradle (" + dsl.name() + ") project: " + displayPath;
    }

    private String modifyGradleProject(
            Path buildFile, Path settingsFile, Path propsFile,
            GradleDsl dsl, String displayPath, Map<String, Object> payload, ProjectWorkspace workspace) throws IOException {
        if (!workspace.exists(buildFile)) {
            throw new IllegalStateException("Gradle build file not found: " + buildFile);
        }

        String content = workspace.readString(buildFile);
        String q = dsl == GradleDsl.KOTLIN ? "\"" : "'";

        if (payload.containsKey("replacements")) {
            List<TextReplacement> reps = ast.convertList(payload.get("replacements"), TextReplacement.class);
            content = ast.applyReplacements(content, reps);
        }

        List<GradlePluginSpec> addPlugins = ast.convertList(payload.get("addPlugins"), GradlePluginSpec.class);
        if (!addPlugins.isEmpty()) {
            List<String> lines = addPlugins.stream().map(p -> formatPluginLine(p, dsl)).toList();
            content = insertIntoBlock(content, "plugins", lines, true);
        }

        List<String> addRepos = ast.asStringList(payload.get("addRepositories"));
        if (!addRepos.isEmpty()) {
            List<String> lines = addRepos.stream().map(r -> formatRepoLine(r, dsl)).toList();
            content = insertIntoBlock(content, "repositories", lines, false);
        }

        for (String rmDep : ast.asStringList(payload.get("removeDependencies"))) {
            content = removeLinesInBlock(content, "dependencies", rmDep);
        }

        List<GradleDependencySpec> addDeps = ast.convertList(payload.get("addDependencies"), GradleDependencySpec.class);
        if (!addDeps.isEmpty()) {
            List<String> lines = addDeps.stream().map(d -> formatDependencyLine(d, dsl)).toList();
            content = insertIntoBlock(content, "dependencies", lines, false);
        }

        if (payload.containsKey("append")) {
            String app = ast.asString(payload.get("append"));
            if (app != null && !app.isBlank()) {
                if (!content.endsWith("\n")) content += "\n";
                content += "\n" + app.stripTrailing() + "\n";
            }
        }

        workspace.writeString(buildFile, content);

        // settings.gradle(.kts) modules
        List<String> addModules = ast.asStringList(payload.get("addModules"));
        if (!addModules.isEmpty()) {
            String settingsContent = workspace.exists(settingsFile) ? workspace.readString(settingsFile) : "";
            StringBuilder sb = new StringBuilder(settingsContent);
            if (!settingsContent.isEmpty() && !settingsContent.endsWith("\n")) sb.append("\n");
            for (String mod : addModules) {
                String line = "include(" + q + mod + q + ")";
                if (!settingsContent.contains(mod)) {
                    sb.append(line).append("\n");
                }
            }
            workspace.writeString(settingsFile, sb.toString());
        }

        // gradle.properties
        Map<String, String> setProps = asStringMap(payload.get("setGradleProperties"));
        if (!setProps.isEmpty()) {
            writePropertiesFile(propsFile, setProps, workspace);
        }

        return "MODIFIED Gradle (" + dsl.name() + ") project: " + displayPath;
    }

    private String formatPluginLine(GradlePluginSpec p, GradleDsl dsl) {
        if (p.id == null || p.id.isBlank()) {
            throw new IllegalArgumentException("Gradle plugin requires 'id'");
        }
        boolean kotlin = dsl == GradleDsl.KOTLIN;
        String q = kotlin ? "\"" : "'";
        StringBuilder line = new StringBuilder();
        if (kotlin && Set.of("java", "java-library", "application", "groovy").contains(p.id)) {
            line.append(p.id);
        } else {
            line.append("id(").append(q).append(p.id).append(q).append(")");
        }
        if (p.version != null && !p.version.isBlank()) {
            line.append(" version ").append(q).append(p.version).append(q);
        }
        if (Boolean.FALSE.equals(p.apply)) {
            line.append(" apply false");
        }
        return line.toString();
    }

    private String formatRepoLine(String repo, GradleDsl dsl) {
        String trimmed = repo.trim();
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return dsl == GradleDsl.KOTLIN
                    ? "maven { url = uri(\"" + trimmed + "\") }"
                    : "maven { url '" + trimmed + "' }";
        }
        return trimmed;
    }

    private String formatDependencyLine(GradleDependencySpec d, GradleDsl dsl) {
        String cfg = (d.configuration == null || d.configuration.isBlank()) ? "implementation" : d.configuration;
        boolean kotlin = dsl == GradleDsl.KOTLIN;
        String q = kotlin ? "\"" : "'";

        String arg;
        if (d.project != null && !d.project.isBlank()) {
            arg = "project(" + q + d.project + q + ")";
        } else if (d.notation != null && !d.notation.isBlank()) {
            arg = q + d.notation + q;
        } else if (d.group != null && d.name != null) {
            String coords = d.group + ":" + d.name + (d.version != null && !d.version.isBlank() ? ":" + d.version : "");
            arg = q + coords + q;
        } else {
            throw new IllegalArgumentException("Gradle dependency requires 'notation', 'project', or ('group' and 'name')");
        }

        if (Boolean.TRUE.equals(d.platform)) {
            arg = "platform(" + arg + ")";
        }
        return cfg + "(" + arg + ")";
    }

    private String insertIntoBlock(String content, String blockName, List<String> lines, boolean prependIfMissing) {
        int[] span = findBlockBraceSpan(content, blockName);
        if (span == null) {
            StringBuilder block = new StringBuilder();
            block.append(blockName).append(" {\n");
            lines.forEach(l -> block.append("    ").append(l).append("\n"));
            block.append("}\n");
            return prependIfMissing
                    ? block + "\n" + content
                    : content + (content.endsWith("\n") ? "\n" : "\n\n") + block;
        }

        int openBraceIdx = span[0];
        int closeBraceIdx = span[1];
        String existingBlock = content.substring(openBraceIdx, closeBraceIdx + 1);
        StringBuilder toInsert = new StringBuilder();
        for (String l : lines) {
            if (!existingBlock.contains(l)) {
                toInsert.append("    ").append(l).append("\n");
            }
        }
        if (toInsert.isEmpty()) {
            return content;
        }
        String prefix = content.substring(0, closeBraceIdx);
        if (!prefix.endsWith("\n")) {
            toInsert.insert(0, "\n");
        }
        return prefix + toInsert + content.substring(closeBraceIdx);
    }

    private String removeLinesInBlock(String content, String blockName, String needle) {
        int[] span = findBlockBraceSpan(content, blockName);
        if (span == null) return content;
        String inside = content.substring(span[0] + 1, span[1]);
        Pattern exactCoord = Pattern.compile("(?<![\\w.:-])" + Pattern.quote(needle) + "(?![\\w-])");
        StringBuilder filtered = new StringBuilder();
        for (String line : inside.split("\n", -1)) {
            if (!exactCoord.matcher(line).find()) {
                filtered.append(line).append("\n");
            }
        }
        String resultInside = filtered.toString();
        if (resultInside.endsWith("\n\n")) {
            resultInside = resultInside.substring(0, resultInside.length() - 1);
        }
        return content.substring(0, span[0] + 1) + resultInside + content.substring(span[1]);
    }

    private int[] findBlockBraceSpan(String content, String blockName) {
        // Match top-level block (column 0 or leading whitespace without enclosing braces)
        Pattern p = Pattern.compile("(?m)^[ \\t]*" + Pattern.quote(blockName) + "\\s*\\{");
        Matcher m = p.matcher(content);
        while (m.find()) {
            int openIdx = m.end() - 1;
            if (isInsideCommentOrString(content, openIdx)) {
                continue;
            }
            int closeIdx = findMatchingCloseBrace(content, openIdx);
            if (closeIdx >= 0) {
                return new int[]{openIdx, closeIdx};
            }
        }
        return null;
    }

    private int findMatchingCloseBrace(String content, int openIdx) {
        int depth = 0;
        int len = content.length();
        for (int i = openIdx; i < len; i++) {
            char c = content.charAt(i);
            // Line comment
            if (c == '/' && i + 1 < len && content.charAt(i + 1) == '/') {
                int nl = content.indexOf('\n', i + 2);
                if (nl < 0) {
                    return -1;
                }
                i = nl;
                continue;
            }
            // Block comment
            if (c == '/' && i + 1 < len && content.charAt(i + 1) == '*') {
                int end = content.indexOf("*/", i + 2);
                if (end < 0) {
                    return -1;
                }
                i = end + 1;
                continue;
            }
            // Triple-quoted strings (Kotlin/Groovy)
            if ((c == '"' || c == '\'') && i + 2 < len
                    && content.charAt(i + 1) == c && content.charAt(i + 2) == c) {
                String delim = String.valueOf(c).repeat(3);
                int end = content.indexOf(delim, i + 3);
                if (end < 0) {
                    return -1;
                }
                i = end + 2;
                continue;
            }
            // Single/double quoted strings
            if (c == '"' || c == '\'') {
                char quote = c;
                i++;
                while (i < len) {
                    char sc = content.charAt(i);
                    if (sc == '\\') {
                        i++;
                    } else if (sc == quote) {
                        break;
                    }
                    i++;
                }
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private boolean isInsideCommentOrString(String content, int targetIdx) {
        int len = Math.min(targetIdx, content.length());
        for (int i = 0; i < len; i++) {
            char c = content.charAt(i);
            if (c == '/' && i + 1 < content.length() && content.charAt(i + 1) == '/') {
                int nl = content.indexOf('\n', i + 2);
                if (nl < 0 || nl >= targetIdx) {
                    return true;
                }
                i = nl;
            } else if (c == '/' && i + 1 < content.length() && content.charAt(i + 1) == '*') {
                int end = content.indexOf("*/", i + 2);
                if (end < 0 || end + 1 >= targetIdx) {
                    return true;
                }
                i = end + 1;
            } else if (c == '"' || c == '\'') {
                char quote = c;
                i++;
                while (i < content.length()) {
                    char sc = content.charAt(i);
                    if (sc == '\\') {
                        i++;
                    } else if (sc == quote) {
                        break;
                    }
                    i++;
                }
                if (i >= targetIdx) {
                    return true;
                }
            }
        }
        return false;
    }

    private void writePropertiesFile(Path propsFile, Map<String, String> updates, ProjectWorkspace workspace) throws IOException {
        String existing = workspace.exists(propsFile) ? workspace.readString(propsFile) : "";
        String updated = propertiesHelper.updatePropertiesPreservingComments(existing, updates, Set.of());
        workspace.writeString(propsFile, updated);
    }

    private GradleDsl resolveDsl(Path targetPath, Map<String, Object> payload) {
        String dslStr = ast.asString(payload.get("dsl"));
        if (dslStr != null && !dslStr.isBlank()) {
            return GradleDsl.valueOf(dslStr.trim().toUpperCase(Locale.ROOT));
        }
        String pathStr = targetPath.toString().toLowerCase(Locale.ROOT);
        if (pathStr.endsWith(".gradle")) {
            return GradleDsl.GROOVY;
        }
        return GradleDsl.KOTLIN;
    }

    private Path resolveBuildFile(Path targetPath, GradleDsl dsl) {
        String name = targetPath.getFileName() != null ? targetPath.getFileName().toString() : "";
        if (name.endsWith(".gradle") || name.endsWith(".gradle.kts")) {
            return targetPath;
        }
        return targetPath.resolve(dsl == GradleDsl.KOTLIN ? "build.gradle.kts" : "build.gradle");
    }

    private Map<String, String> asStringMap(Object obj) {
        if (!(obj instanceof Map<?, ?> m)) return Map.of();
        Map<String, String> res = new LinkedHashMap<>();
        m.forEach((k, v) -> res.put(String.valueOf(k), String.valueOf(v)));
        return res;
    }
}
