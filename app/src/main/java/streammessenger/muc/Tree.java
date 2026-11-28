package streammessenger.muc;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

import javax.xml.stream.XMLEventReader;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.events.Attribute;
import javax.xml.stream.events.StartElement;
import javax.xml.stream.events.XMLEvent;

import streammessenger.util.Xml;

public final class Tree {
    private static final Logger logger = Logger.getLogger(Tree.class.getName());
    public final String name, ns;
    public final Map<String, String> attrs = new LinkedHashMap<>();
    public final List<Tree> kids = new ArrayList<>();
    public final StringBuilder text = new StringBuilder();
    private Tree(String n, String ns) { this.name = n; this.ns = ns; }

    public static Tree read(StartElement se, XMLEventReader r) throws XMLStreamException {
        Tree root = of(se); // The opening StartElement IQ tag, <iq xmlns=''/>, namespace is null here
        Deque<Tree> st = new ArrayDeque<>();
        st.push(root);
        while (!st.isEmpty() && r.hasNext()) {
            XMLEvent e = r.nextEvent();
            if (e.isStartElement()) {
                Tree t = of(e.asStartElement());
                st.peek().kids.add(t);
                st.push(t);
                if (st.size() > 12) throw new XMLStreamException("too deep");
            }
            else if (e.isCharacters()) { Tree t = st.peek(); if (t.text.length() < 1_500_000) t.text.append(e.asCharacters().getData()); }
            else if (e.isEndElement()) st.pop();
        }
        return root;
    }
    private static Tree of(StartElement se) {
        Tree t = new Tree(se.getName().getLocalPart(), se.getName().getNamespaceURI());
        for (Iterator<?> it = se.getAttributes(); it.hasNext(); ) { Attribute a = (Attribute) it.next(); t.attrs.put(a.getName().getLocalPart(), a.getValue()); }
        return t;
    }
    public String attr(String k)  { return attrs.get(k); }
    public Tree child(String n)   { for (Tree k : kids) if (k.name.equals(n)) return k; return null; }
    public String xml() { StringBuilder sb = new StringBuilder(); write(sb, null); return sb.toString(); }
    private void write(StringBuilder sb, String pns) {
        sb.append('<').append(name);
        if (ns != null && !ns.isEmpty() && !ns.equals(pns)) sb.append(" xmlns='").append(Xml.esc(ns)).append('\'');
        attrs.forEach((k, v) -> sb.append(' ').append(k).append("='").append(Xml.esc(v)).append('\''));
        if (kids.isEmpty() && text.length() == 0) { sb.append("/>"); return; }
        sb.append('>').append(Xml.esc(text.toString()));
        for (Tree k : kids) k.write(sb, ns);
        sb.append("</").append(name).append('>');
    }
}