package ru.borisov.console.engine;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import ru.borisov.console.model.PatchModels.*;

import javax.xml.XMLConstants;
import javax.xml.namespace.NamespaceContext;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

public class XmlFileProcessor {

    private final AstHelper ast;

    public XmlFileProcessor(AstHelper ast) {
        this.ast = ast;
    }

    public String apply(Path targetFile, ChangeOperation op, ProjectWorkspace workspace) throws IOException {
        Map<String, Object> payload = op.payload != null ? op.payload : Map.of();
        Map<String, String> namespaces = asStringMap(payload.get("namespaces"));
        boolean namespaceAware = !namespaces.isEmpty()
                || Boolean.TRUE.equals(ast.asBoolean(payload.get("namespaceAware")));

        return switch (op.action) {
            case CREATE -> {
                boolean overwrite = Boolean.TRUE.equals(ast.asBoolean(payload.get("overwrite")));
                if (workspace.exists(targetFile) && !overwrite) {
                    throw new IllegalStateException("XML file already exists (overwrite=false): " + targetFile);
                }
                String content = ast.asString(payload.get("content"));
                if (content == null) throw new IllegalArgumentException("XML_FILE CREATE requires payload.content");
                Document doc = XmlSupport.parseXml(content, namespaceAware);
                workspace.writeString(targetFile, XmlSupport.toXml(doc));
                yield "CREATED XML file: " + op.filePath;
            }
            case MODIFY -> {
                if (!workspace.exists(targetFile)) {
                    throw new IllegalStateException("XML file not found: " + targetFile);
                }
                String xml = workspace.readString(targetFile);
                if (payload.containsKey("content")) {
                    Document doc = XmlSupport.parseXml(ast.asString(payload.get("content")), namespaceAware);
                    workspace.writeString(targetFile, XmlSupport.toXml(doc));
                    yield "MODIFIED XML file: " + op.filePath;
                }
                if (payload.containsKey("replacements")) {
                    xml = ast.applyReplacements(xml, ast.convertList(payload.get("replacements"), TextReplacement.class));
                }
                Document doc = XmlSupport.parseXml(xml, namespaceAware);
                XPath xpath = createXPath(namespaces);

                for (String rmXpath : ast.asStringList(payload.get("removeByXPath"))) {
                    NodeList nodes = evalNodes(xpath, doc, rmXpath);
                    for (int i = 0; i < nodes.getLength(); i++) {
                        Node n = nodes.item(i);
                        if (n.getParentNode() != null) n.getParentNode().removeChild(n);
                    }
                }
                if (payload.containsKey("setText")) {
                    asStringMap(payload.get("setText")).forEach((expr, val) -> {
                        NodeList nodes = evalNodes(xpath, doc, expr);
                        for (int i = 0; i < nodes.getLength(); i++) {
                            nodes.item(i).setTextContent(val);
                        }
                    });
                }
                for (XmlAttrSpec attr : ast.convertList(payload.get("setAttributes"), XmlAttrSpec.class)) {
                    NodeList nodes = evalNodes(xpath, doc, attr.xpath);
                    for (int i = 0; i < nodes.getLength(); i++) {
                        if (nodes.item(i) instanceof Element el) {
                            if (attr.value == null) {
                                el.removeAttribute(attr.name);
                            } else {
                                el.setAttribute(attr.name, attr.value);
                            }
                        }
                    }
                }
                for (XmlAppendSpec app : ast.convertList(payload.get("appendXml"), XmlAppendSpec.class)) {
                    NodeList parents = evalNodes(xpath, doc, app.parentXpath);
                    if (parents.getLength() == 0) {
                        throw new IllegalArgumentException("XPath parent not found: " + app.parentXpath);
                    }
                    Document frag = XmlSupport.parseXml("<__root__>" + app.xml + "</__root__>", namespaceAware);
                    NodeList fragChildren = frag.getDocumentElement().getChildNodes();
                    for (int p = 0; p < parents.getLength(); p++) {
                        Node parent = parents.item(p);
                        for (int c = 0; c < fragChildren.getLength(); c++) {
                            Node imported = doc.importNode(fragChildren.item(c), true);
                            if (namespaceAware && parent.getNamespaceURI() != null) {
                                XmlSupport.inheritNamespaceIfUnqualified(doc, imported, parent.getNamespaceURI());
                            }
                            parent.appendChild(imported);
                        }
                    }
                }
                workspace.writeString(targetFile, XmlSupport.toXml(doc));
                yield "MODIFIED XML file: " + op.filePath;
            }
            case DELETE -> {
                if (!workspace.exists(targetFile)) {
                    if (Boolean.TRUE.equals(ast.asBoolean(payload.get("ifExists")))) {
                        yield "SKIPPED missing XML file: " + op.filePath;
                    }
                    throw new IllegalStateException("XML file not found for deletion: " + targetFile);
                }
                workspace.delete(targetFile);
                yield "DELETED XML file: " + op.filePath;
            }
        };
    }

    private XPath createXPath(Map<String, String> namespaces) {
        XPath xpath = XPathFactory.newInstance().newXPath();
        if (!namespaces.isEmpty()) {
            Map<String, String> prefixToUri = new HashMap<>(namespaces);
            Map<String, String> uriToPrefix = new HashMap<>();
            namespaces.forEach((k, v) -> uriToPrefix.putIfAbsent(v, k));
            xpath.setNamespaceContext(new NamespaceContext() {
                @Override
                public String getNamespaceURI(String prefix) {
                    return prefixToUri.getOrDefault(prefix, XMLConstants.NULL_NS_URI);
                }

                @Override
                public String getPrefix(String namespaceURI) {
                    return uriToPrefix.get(namespaceURI);
                }

                @Override
                public Iterator<String> getPrefixes(String namespaceURI) {
                    String p = uriToPrefix.get(namespaceURI);
                    return p == null ? Collections.emptyIterator() : List.of(p).iterator();
                }
            });
        }
        return xpath;
    }

    private NodeList evalNodes(XPath xpath, Document doc, String expr) {
        try {
            return (NodeList) xpath.evaluate(expr, doc, XPathConstants.NODESET);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid XPath '" + expr + "': " + e.getMessage(), e);
        }
    }

    private Map<String, String> asStringMap(Object obj) {
        return ast.asStringMap(obj);
    }
}
