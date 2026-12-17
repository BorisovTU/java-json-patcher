package ru.borisov.console.engine;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.StringReader;
import java.io.StringWriter;

/**
 * Shared hardened XML parsing and serialization utilities (XXE-safe).
 */
public final class XmlSupport {

    private XmlSupport() {
    }

    public static Document newDocument(boolean namespaceAware) {
        try {
            DocumentBuilderFactory f = createSecureDocumentBuilderFactory(namespaceAware);
            return f.newDocumentBuilder().newDocument();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to create XML document", e);
        }
    }

    public static Document parseXml(String xml, boolean namespaceAware) {
        try {
            DocumentBuilderFactory f = createSecureDocumentBuilderFactory(namespaceAware);
            return f.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to parse XML: " + e.getMessage(), e);
        }
    }

    public static String toXml(Document doc) {
        try {
            doc.setXmlStandalone(true);
            if (doc.getDocumentElement() != null) {
                stripBlankTextNodes(doc.getDocumentElement());
            }
            TransformerFactory tf = TransformerFactory.newInstance();
            tf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            tf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            tf.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
            Transformer t = tf.newTransformer();
            t.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
            t.setOutputProperty(OutputKeys.INDENT, "yes");
            t.setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "4");
            StringWriter sw = new StringWriter();
            t.transform(new DOMSource(doc), new StreamResult(sw));
            return sw.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize XML", e);
        }
    }

    public static void stripBlankTextNodes(Element el) {
        NodeList children = el.getChildNodes();
        for (int i = children.getLength() - 1; i >= 0; i--) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.TEXT_NODE && child.getTextContent().trim().isEmpty()) {
                el.removeChild(child);
            } else if (child.getNodeType() == Node.ELEMENT_NODE) {
                stripBlankTextNodes((Element) child);
            }
        }
    }

    public static void inheritNamespaceIfUnqualified(Document doc, Node node, String ns) {
        if (ns != null && node.getNodeType() == Node.ELEMENT_NODE && node.getNamespaceURI() == null) {
            doc.renameNode(node, ns, node.getNodeName());
        }
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            inheritNamespaceIfUnqualified(doc, children.item(i), ns);
        }
    }

    private static DocumentBuilderFactory createSecureDocumentBuilderFactory(boolean namespaceAware) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(namespaceAware);
        f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        f.setFeature("http://xml.org/sax/features/external-general-entities", false);
        f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        f.setXIncludeAware(false);
        f.setExpandEntityReferences(false);
        return f;
    }
}
