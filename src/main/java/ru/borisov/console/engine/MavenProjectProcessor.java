package ru.borisov.console.engine;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import ru.borisov.console.model.PatchModels.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

public class MavenProjectProcessor {

    private static final String POM_NS = "http://maven.apache.org/POM/4.0.0";
    private final AstHelper ast;

    public MavenProjectProcessor(AstHelper ast) {
        this.ast = ast;
    }

    public String apply(Path targetPath, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();
        Path pomFile = resolvePomPath(targetPath);
        Path projectDir = pomFile.getParent();

        return switch (op.action) {
            case CREATE -> createMavenProject(pomFile, projectDir, op.filePath, payload, workspace);
            case MODIFY -> modifyMavenProject(pomFile, op.filePath, payload, workspace);
            case DELETE -> {
                if (!workspace.exists(pomFile)) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                        yield "SKIPPED missing Maven pom.xml: " + pomFile.getFileName();
                    }
                    throw new IllegalStateException("pom.xml not found for deletion: " + pomFile);
                }
                workspace.delete(pomFile);
                yield "DELETED Maven pom.xml: " + pomFile.getFileName();
            }
        };
    }

    private String createMavenProject(
            Path pomFile, Path projectDir, String displayPath,
            Map<String, Object> payload, ProjectWorkspace workspace) throws IOException {
        boolean overwrite = Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")));
        if (workspace.exists(pomFile) && !overwrite) {
            throw new IllegalStateException("pom.xml already exists (overwrite=false): " + pomFile);
        }

        String artifactId = ast.asString(payload.get("artifactId"));
        if (artifactId == null || artifactId.isBlank()) {
            throw new IllegalArgumentException("MAVEN_PROJECT CREATE requires payload.artifactId");
        }

        Document doc = newDocument();
        Element project = doc.createElementNS(POM_NS, "project");
        project.setAttributeNS("http://www.w3.org/2001/XMLSchema-instance",
                "xsi:schemaLocation",
                POM_NS + " https://maven.apache.org/xsd/maven-4.0.0.xsd");
        doc.appendChild(project);

        appendText(doc, project, "modelVersion", "4.0.0");

        if (payload.containsKey("parent")) {
            MavenParentSpec parent = ast.convertPayload(asMap(payload.get("parent")), MavenParentSpec.class);
            Element parentEl = appendElement(doc, project, "parent");
            appendText(doc, parentEl, "groupId", parent.groupId);
            appendText(doc, parentEl, "artifactId", parent.artifactId);
            appendText(doc, parentEl, "version", parent.version);
            if (parent.relativePath != null) {
                appendText(doc, parentEl, "relativePath", parent.relativePath);
            }
        }

        String groupId = ast.asString(payload.get("groupId"));
        if (groupId != null && !groupId.isBlank()) {
            appendText(doc, project, "groupId", groupId);
        } else if (!payload.containsKey("parent")) {
            throw new IllegalArgumentException("MAVEN_PROJECT CREATE requires payload.groupId (or parent)");
        }

        appendText(doc, project, "artifactId", artifactId);
        String version = ast.asString(payload.get("version"));
        if (version != null && !version.isBlank()) {
            appendText(doc, project, "version", version);
        } else if (!payload.containsKey("parent")) {
            appendText(doc, project, "version", "1.0.0-SNAPSHOT");
        }

        String packaging = ast.asString(payload.get("packaging"));
        if (packaging != null && !packaging.isBlank()) {
            appendText(doc, project, "packaging", packaging);
        }
        String name = ast.asString(payload.get("name"));
        if (name != null && !name.isBlank()) {
            appendText(doc, project, "name", name);
        }
        String description = ast.asString(payload.get("description"));
        if (description != null && !description.isBlank()) {
            appendText(doc, project, "description", description);
        }

        // Modules (для multi-module проектов)
        List<String> modules = ast.asStringList(payload.get("modules"));
        if (!modules.isEmpty()) {
            Element modulesEl = appendElement(doc, project, "modules");
            modules.forEach(m -> appendText(doc, modulesEl, "module", m));
        }

        // Properties
        Map<String, String> props = new LinkedHashMap<>();
        String javaVersion = ast.asString(payload.get("javaVersion"));
        if (javaVersion == null || javaVersion.isBlank()) javaVersion = "21";
        if (!"pom".equalsIgnoreCase(packaging)) {
            props.put("maven.compiler.source", javaVersion);
            props.put("maven.compiler.target", javaVersion);
            props.put("project.build.sourceEncoding", "UTF-8");
        }
        props.putAll(asStringMap(payload.get("properties")));
        if (!props.isEmpty()) {
            Element propsEl = appendElement(doc, project, "properties");
            props.forEach((k, v) -> appendText(doc, propsEl, k, v));
        }

        // Repositories
        List<MavenRepositorySpec> repos = ast.convertList(payload.get("repositories"), MavenRepositorySpec.class);
        if (!repos.isEmpty()) {
            Element reposEl = appendElement(doc, project, "repositories");
            repos.forEach(r -> appendRepository(doc, reposEl, r));
        }

        // DependencyManagement
        List<MavenDependencySpec> depMgmt = ast.convertList(payload.get("dependencyManagement"), MavenDependencySpec.class);
        if (!depMgmt.isEmpty()) {
            Element dmEl = appendElement(doc, project, "dependencyManagement");
            Element depsEl = appendElement(doc, dmEl, "dependencies");
            depMgmt.forEach(d -> appendDependency(doc, depsEl, d));
        }

        // Dependencies
        List<MavenDependencySpec> deps = ast.convertList(payload.get("dependencies"), MavenDependencySpec.class);
        if (!deps.isEmpty()) {
            Element depsEl = appendElement(doc, project, "dependencies");
            deps.forEach(d -> appendDependency(doc, depsEl, d));
        }

        // Build Plugins
        List<MavenPluginSpec> plugins = ast.convertList(payload.get("plugins"), MavenPluginSpec.class);
        if (!plugins.isEmpty()) {
            Element buildEl = appendElement(doc, project, "build");
            Element pluginsEl = appendElement(doc, buildEl, "plugins");
            plugins.forEach(p -> appendPlugin(doc, pluginsEl, p));
        }

        workspace.writeString(pomFile, toXmlString(doc));

        boolean createDirs = !Boolean.FALSE.equals(ast.asBoolean(payload.get("createDirectories")));
        if (createDirs && !"pom".equalsIgnoreCase(packaging)) {
            createStandardLayout(projectDir, workspace);
        }
        return "CREATED Maven project: " + displayPath;
    }

    private String modifyMavenProject(
            Path pomFile, String displayPath,
            Map<String, Object> payload, ProjectWorkspace workspace) throws IOException {
        if (!workspace.exists(pomFile)) {
            throw new IllegalStateException("pom.xml not found: " + pomFile);
        }
        String xml = workspace.readString(pomFile);
        if (payload.containsKey("replacements")) {
            List<TextReplacement> reps = ast.convertList(payload.get("replacements"), TextReplacement.class);
            xml = ast.applyReplacements(xml, reps);
        }

        Document doc = parseDocument(xml);
        Element project = doc.getDocumentElement();

        if (Boolean.TRUE.equals(ast.asBoolean(payload.get("removeParent")))) {
            removeDirectChild(project, "parent");
        } else if (payload.containsKey("parent")) {
            removeDirectChild(project, "parent");
            MavenParentSpec parent = ast.convertPayload(asMap(payload.get("parent")), MavenParentSpec.class);
            Element parentEl = appendElement(doc, project, "parent");
            appendText(doc, parentEl, "groupId", parent.groupId);
            appendText(doc, parentEl, "artifactId", parent.artifactId);
            appendText(doc, parentEl, "version", parent.version);
            if (parent.relativePath != null) {
                appendText(doc, parentEl, "relativePath", parent.relativePath);
            }
        }

        for (String tag : List.of("groupId", "version", "packaging", "name", "description")) {
            if (payload.containsKey(tag)) {
                setOrReplaceDirectChildText(doc, project, tag, ast.asString(payload.get(tag)));
            }
        }

        // Properties
        if (payload.containsKey("setProperties") || payload.containsKey("removeProperties")) {
            Element propsEl = getOrCreateChild(doc, project, "properties");
            for (String rmKey : ast.asStringList(payload.get("removeProperties"))) {
                removeDirectChild(propsEl, rmKey);
            }
            asStringMap(payload.get("setProperties"))
                    .forEach((k, v) -> setOrReplaceDirectChildText(doc, propsEl, k, v));
        }

        // Modules
        if (payload.containsKey("addModules") || payload.containsKey("removeModules")) {
            Element modulesEl = getOrCreateChild(doc, project, "modules");
            Set<String> toRemove = new HashSet<>(ast.asStringList(payload.get("removeModules")));
            removeChildrenWhere(modulesEl, "module", el -> toRemove.contains(el.getTextContent().trim()));
            for (String mod : ast.asStringList(payload.get("addModules"))) {
                boolean exists = directChildren(modulesEl, "module").stream()
                        .anyMatch(el -> el.getTextContent().trim().equals(mod));
                if (!exists) {
                    appendText(doc, modulesEl, "module", mod);
                }
            }
        }

        // Repositories
        if (payload.containsKey("addRepositories") || payload.containsKey("removeRepositories")) {
            Element reposEl = getOrCreateChild(doc, project, "repositories");
            Set<String> rmRepoIds = new HashSet<>(ast.asStringList(payload.get("removeRepositories")));
            if (!rmRepoIds.isEmpty()) {
                removeChildrenWhere(reposEl, "repository", el -> rmRepoIds.contains(childText(el, "id")));
            }
            for (MavenRepositorySpec repo : ast.convertList(payload.get("addRepositories"), MavenRepositorySpec.class)) {
                removeChildrenWhere(reposEl, "repository", el -> Objects.equals(childText(el, "id"), repo.id));
                appendRepository(doc, reposEl, repo);
            }
        }

        // DependencyManagement
        if (payload.containsKey("addDependencyManagement") || payload.containsKey("removeDependencyManagement")) {
            Element dmEl = getOrCreateChild(doc, project, "dependencyManagement");
            Element depsEl = getOrCreateChild(doc, dmEl, "dependencies");
            for (MavenDependencySpec rm : ast.convertList(payload.get("removeDependencyManagement"), MavenDependencySpec.class)) {
                removeDependency(depsEl, rm);
            }
            for (MavenDependencySpec add : ast.convertList(payload.get("addDependencyManagement"), MavenDependencySpec.class)) {
                removeDependency(depsEl, add);
                appendDependency(doc, depsEl, add);
            }
        }

        // Dependencies
        if (payload.containsKey("addDependencies") || payload.containsKey("removeDependencies")) {
            Element depsEl = getOrCreateChild(doc, project, "dependencies");
            for (MavenDependencySpec rm : ast.convertList(payload.get("removeDependencies"), MavenDependencySpec.class)) {
                removeDependency(depsEl, rm);
            }
            for (MavenDependencySpec add : ast.convertList(payload.get("addDependencies"), MavenDependencySpec.class)) {
                removeDependency(depsEl, add);
                appendDependency(doc, depsEl, add);
            }
        }

        // Plugins
        if (payload.containsKey("addPlugins") || payload.containsKey("removePlugins")) {
            Element buildEl = getOrCreateChild(doc, project, "build");
            Element pluginsEl = getOrCreateChild(doc, buildEl, "plugins");
            for (MavenPluginSpec rm : ast.convertList(payload.get("removePlugins"), MavenPluginSpec.class)) {
                removePlugin(pluginsEl, rm.groupId, rm.artifactId);
            }
            for (MavenPluginSpec add : ast.convertList(payload.get("addPlugins"), MavenPluginSpec.class)) {
                removePlugin(pluginsEl, add.groupId, add.artifactId);
                appendPlugin(doc, pluginsEl, add);
            }
        }

        workspace.writeString(pomFile, toXmlString(doc));
        return "MODIFIED Maven project: " + displayPath;
    }

    private void createStandardLayout(Path projectDir, ProjectWorkspace workspace) throws IOException {
        for (String rel : List.of("src/main/java", "src/main/resources", "src/test/java", "src/test/resources")) {
            workspace.createDirectories(projectDir.resolve(rel));
        }
    }

    private Path resolvePomPath(Path targetPath) {
        Path fileName = targetPath.getFileName();
        if (fileName != null && fileName.toString().endsWith(".xml")) {
            return targetPath;
        }
        return targetPath.resolve("pom.xml");
    }

    private void appendRepository(Document doc, Element reposEl, MavenRepositorySpec r) {
        Element repoEl = appendElement(doc, reposEl, "repository");
        appendText(doc, repoEl, "id", r.id);
        if (r.name != null) appendText(doc, repoEl, "name", r.name);
        appendText(doc, repoEl, "url", r.url);
        if (r.releasesEnabled != null) {
            Element rel = appendElement(doc, repoEl, "releases");
            appendText(doc, rel, "enabled", String.valueOf(r.releasesEnabled));
        }
        if (r.snapshotsEnabled != null) {
            Element snap = appendElement(doc, repoEl, "snapshots");
            appendText(doc, snap, "enabled", String.valueOf(r.snapshotsEnabled));
        }
    }

    private void appendDependency(Document doc, Element depsEl, MavenDependencySpec d) {
        Element depEl = appendElement(doc, depsEl, "dependency");
        appendText(doc, depEl, "groupId", d.groupId);
        appendText(doc, depEl, "artifactId", d.artifactId);
        if (d.version != null && !d.version.isBlank()) appendText(doc, depEl, "version", d.version);
        if (d.scope != null && !d.scope.isBlank()) appendText(doc, depEl, "scope", d.scope);
        if (d.type != null && !d.type.isBlank()) appendText(doc, depEl, "type", d.type);
        if (d.classifier != null && !d.classifier.isBlank()) appendText(doc, depEl, "classifier", d.classifier);
        if (Boolean.TRUE.equals(d.optional)) appendText(doc, depEl, "optional", "true");
        if (d.exclusions != null && !d.exclusions.isEmpty()) {
            Element exclsEl = appendElement(doc, depEl, "exclusions");
            for (MavenExclusionSpec ex : d.exclusions) {
                Element exEl = appendElement(doc, exclsEl, "exclusion");
                appendText(doc, exEl, "groupId", ex.groupId);
                appendText(doc, exEl, "artifactId", ex.artifactId);
            }
        }
    }

    private void appendPlugin(Document doc, Element pluginsEl, MavenPluginSpec p) {
        Element plEl = appendElement(doc, pluginsEl, "plugin");
        if (p.groupId != null && !p.groupId.isBlank()) appendText(doc, plEl, "groupId", p.groupId);
        appendText(doc, plEl, "artifactId", p.artifactId);
        if (p.version != null && !p.version.isBlank()) appendText(doc, plEl, "version", p.version);
        if (p.configurationXml != null && !p.configurationXml.isBlank()) {
            importXmlBlock(doc, plEl, p.configurationXml, "configuration");
        }
        if (p.executionsXml != null && !p.executionsXml.isBlank()) {
            importXmlBlock(doc, plEl, p.executionsXml, "executions");
        }
    }

    private void importXmlBlock(Document doc, Element parent, String rawXml, String wrapperTag) {
        String trimmed = rawXml.trim();
        String wrapped = trimmed.startsWith("<" + wrapperTag)
                ? trimmed
                : "<" + wrapperTag + ">" + trimmed + "</" + wrapperTag + ">";
        Document frag = parseDocument("<__root__>" + wrapped + "</__root__>");
        NodeList children = frag.getDocumentElement().getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node imported = doc.importNode(children.item(i), true);
            setNamespaceRecursively(doc, imported, parent.getNamespaceURI());
            parent.appendChild(imported);
        }
    }

    private void setNamespaceRecursively(Document doc, Node node, String ns) {
        if (ns != null && node.getNodeType() == Node.ELEMENT_NODE) {
            doc.renameNode(node, ns, node.getNodeName());
        }
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            setNamespaceRecursively(doc, children.item(i), ns);
        }
    }

    private void removeDependency(Element depsEl, MavenDependencySpec spec) {
        String targetClassifier = normalizeOptional(spec.classifier);
        String targetType = normalizeMavenType(spec.type);
        removeChildrenWhere(depsEl, "dependency", el -> {
            if (!Objects.equals(childText(el, "groupId"), spec.groupId)
                    || !Objects.equals(childText(el, "artifactId"), spec.artifactId)) {
                return false;
            }
            String actualClassifier = normalizeOptional(childText(el, "classifier"));
            String actualType = normalizeMavenType(childText(el, "type"));
            return Objects.equals(actualClassifier, targetClassifier)
                    && Objects.equals(actualType, targetType);
        });
    }

    private String normalizeOptional(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private String normalizeMavenType(String type) {
        return (type == null || type.isBlank()) ? "jar" : type.trim();
    }

    private void removePlugin(Element pluginsEl, String groupId, String artifactId) {
        removeChildrenWhere(pluginsEl, "plugin", el -> {
            String actualArtifact = childText(el, "artifactId");
            String actualGroup = childText(el, "groupId");
            boolean artifactMatch = Objects.equals(actualArtifact, artifactId);
            boolean groupMatch = groupId == null || groupId.isBlank()
                    || Objects.equals(actualGroup != null ? actualGroup : "org.apache.maven.plugins", groupId);
            return artifactMatch && groupMatch;
        });
    }

    private Document newDocument() {
        return XmlSupport.newDocument(true);
    }

    private Document parseDocument(String xml) {
        return XmlSupport.parseXml(xml, true);
    }

    private String toXmlString(Document doc) {
        return XmlSupport.toXml(doc);
    }

    private Element appendElement(Document doc, Element parent, String tag) {
        Element el = parent.getNamespaceURI() != null
                ? doc.createElementNS(parent.getNamespaceURI(), tag)
                : doc.createElement(tag);
        parent.appendChild(el);
        return el;
    }

    private void appendText(Document doc, Element parent, String tag, String value) {
        Element el = appendElement(doc, parent, tag);
        el.setTextContent(value);
    }

    private Element getOrCreateChild(Document doc, Element parent, String tag) {
        return directChildren(parent, tag).stream()
                .findFirst()
                .orElseGet(() -> appendElement(doc, parent, tag));
    }

    private void setOrReplaceDirectChildText(Document doc, Element parent, String tag, String value) {
        Element el = getOrCreateChild(doc, parent, tag);
        el.setTextContent(value);
    }

    private void removeDirectChild(Element parent, String tag) {
        removeChildrenWhere(parent, tag, el -> true);
    }

    private void removeChildrenWhere(Element parent, String tag, java.util.function.Predicate<Element> predicate) {
        for (Element child : directChildren(parent, tag)) {
            if (predicate.test(child)) {
                parent.removeChild(child);
            }
        }
    }

    private List<Element> directChildren(Element parent, String tag) {
        List<Element> result = new ArrayList<>();
        NodeList list = parent.getChildNodes();
        for (int i = 0; i < list.getLength(); i++) {
            Node n = list.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE) {
                String name = n.getLocalName() != null ? n.getLocalName() : n.getNodeName();
                if (tag.equals(name)) {
                    result.add((Element) n);
                }
            }
        }
        return result;
    }

    private String childText(Element parent, String tag) {
        return directChildren(parent, tag).stream()
                .findFirst()
                .map(el -> el.getTextContent().trim())
                .orElse(null);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object obj) {
        if (obj instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return Map.of();
    }

    private Map<String, String> asStringMap(Object obj) {
        if (!(obj instanceof Map<?, ?> m)) return Map.of();
        Map<String, String> res = new LinkedHashMap<>();
        m.forEach((k, v) -> res.put(String.valueOf(k), String.valueOf(v)));
        return res;
    }
}
