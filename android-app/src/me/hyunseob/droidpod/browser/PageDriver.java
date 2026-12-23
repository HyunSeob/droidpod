package me.hyunseob.droidpod.browser;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Locator;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Mode;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Node;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Op;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Snapshot;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Reads one Chromium page and acts on it over the DevTools protocol, without
 * knowing how the protocol and the inputs reach the page. What a page shows
 * comes from its accessibility tree; where it shows it, from a layout snapshot.
 *
 * <p>The page's own scripts are never used: helper functions run in a separate
 * world, where the page can neither see nor replace them, and are fixed in
 * this file. Clicks and typed text go in as the engine's native input.
 *
 * <p>An element is known by Chromium's id of its node and by the role and name
 * it had when it was seen. Both have to be the same when it is used: pages
 * reuse a node for something else.
 */
final class PageDriver {
    interface Cdp {
        /**
         * Runs a method on the page and gives its result as JSON. Null when the
         * protocol refused it, which mostly means that the node or the document
         * is gone. With {@code commit}, {@link Op#commit} is asked right before.
         */
        String call(String method, String params, boolean commit, Op op) throws BrowserException;
    }

    /** Native input. Every method asks {@link Op#commit} right before it delivers. */
    interface Hand {
        void click(int x, int y, Op op) throws BrowserException;

        /** Puts text in place of the selection; empty text deletes it. */
        void write(String text, Op op) throws BrowserException;
    }

    /** {@code dom} is acted on; {@code named} is the node that had the role and the name. */
    private record Element(String frame, int dom, int named, String role, String name) {
    }

    private static final String WORLD = "droidpod";
    private static final String GROUP = "droidpod";
    private static final int MAX_FRAMES = 10;
    private static final int MIN_FRAME = 10;
    private static final int MAX_DEPTH = 3;
    private static final int MAX_NAME = 300;
    private static final int MAX_LINE = 1000;
    /** What a page may take to describe, in characters. */
    private static final int MAX_JSON = 40_000_000;
    private static final long SETTLE_MS = 1000;
    private static final long WRITE_MS = 500;
    private static final long STEP_MS = 40;

    /** What can be clicked, typed into or picked. */
    private static final Set<String> INTERACTIVE = Set.of("button", "link", "textbox", "searchbox", "combobox",
            "checkbox", "radio", "switch", "slider", "spinbutton", "menuitem", "menuitemcheckbox",
            "menuitemradio", "option", "tab", "treeitem", "listbox", "date", "datetime", "time", "color");
    /** What says something about the page by its name alone. */
    private static final Set<String> NAMED = Set.of("heading", "image", "dialog", "alertdialog", "progressbar", "meter");
    /** Chromium's own role names that mean one of the above. */
    private static final Map<String, String> ROLES = Map.of("StaticText", "text", "img", "image",
            "DisclosureTriangle", "button", "DisclosureTriangleGrouped", "button", "PopUpButton", "combobox",
            "Date", "date", "DateTime", "datetime", "InputTime", "time", "ColorWell", "color");

    private final Cdp cdp;
    private final Hand hand;

    PageDriver(Cdp cdp, Hand hand) {
        this.cdp = cdp;
        this.hand = hand;
    }

    // ---- Looking ------------------------------------------------------------------------

    Snapshot snapshot(Mode mode, int maxNodes, Op op) throws BrowserException {
        Reader reader = new Reader(layout(op), maxNodes, op);
        reader.read(0, new double[] {0, 0, mode.width, mode.height}, 0, 0, 0);
        return new Snapshot(reader.out, reader.truncated);
    }

    List<Node> find(Locator locator, int limit, Op op) throws BrowserException {
        List<Node> found = new ArrayList<>();
        try {
            for (String frame : frames(op)) {
                if (locator.css() != null) findCss(frame, locator.css(), limit, found, op);
                else findNamed(frame, locator.role(), locator.name(), limit, found, op);
                if (found.size() >= limit) break;
            }
        } finally {
            release(op);
        }
        return found;
    }

    boolean present(Node node, Op op) throws BrowserException {
        Element e = (Element) node.handle();
        return same(e, op) && (e.role.equals("option") || !quads(params("backendNodeId", e.dom), op).isEmpty());
    }

    String readField(Node node, Op op) throws BrowserException {
        Element e = (Element) node.handle();
        try {
            JSONObject answer = value(run(target(e, op), READ, false, op));
            String refused = answer.optString("refused");
            if (!refused.isEmpty()) throw refused(refused);
            return answer.optString("value");
        } finally {
            release(op);
        }
    }

    /** Whether the page has been laid out for a viewport of this size. */
    boolean fits(Mode mode, Op op) throws BrowserException {
        JSONObject metrics = need(call("Page.getLayoutMetrics", params(), false, op)).optJSONObject("cssLayoutViewport");
        // A scroll bar may take some of the width.
        int width = metrics == null ? 0 : metrics.optInt("clientWidth");
        return width <= mode.width && width > mode.width - 25;
    }

    // ---- Acting --------------------------------------------------------------------------

    void click(Mode mode, Node node, Op op) throws BrowserException {
        Element e = (Element) node.handle();
        try {
            String target = target(e, op);
            String refused = value(run(target, CLICKABLE, false, op)).optString("refused");
            if (!refused.isEmpty()) throw refused(refused);
            String boxed = result(run(target, BOXED, false, op)).optString("objectId");
            if (boxed.isEmpty()) throw refused("not_visible");
            call("DOM.scrollIntoViewIfNeeded", params("objectId", boxed), false, op);
            List<double[]> places = settled(boxed, op);
            if (places.isEmpty()) throw refused("not_visible");
            boolean inView = false;
            for (int[] point : points(places, mode)) {
                inView = true;
                if (!hits(e, target, point, op)) continue;
                // The layout or the node may have changed while this was found out.
                if (!same(e, op)) throw stale();
                hand.click(point[0], point[1], op);
                return;
            }
            throw refused(inView ? "obscured" : "not_visible");
        } finally {
            release(op);
        }
    }

    void type(Node node, String text, Op op) throws BrowserException {
        Element e = (Element) node.handle();
        try {
            String target = target(e, op);
            JSONObject field = value(run(target, FIELD, false, op, text));
            String refused = field.optString("refused");
            if (!refused.isEmpty()) throw refused(refused);
            if (!field.optString("kind").equals("text")) {
                // Lists, dates and colors open a picker of the phone's when they are clicked.
                value(run(target, SET, true, op, text));
                return;
            }
            JSONObject focused = value(run(target, FOCUS, true, op));
            if (!focused.optBoolean("focused")) {
                throw BrowserException.failed("not_editable", "The field did not take the focus.");
            }
            if (text.isEmpty() && !focused.optBoolean("filled")) return;
            hand.write(text, op);
            // Input and script calls take different ways to the page: without
            // this, a click right after could overtake the text.
            long until = System.nanoTime() + WRITE_MS * 1_000_000;
            while (!value(run(target, WRITTEN, false, op, text)).optBoolean("written")
                    && System.nanoTime() < until) {
                sleep(op);
            }
        } finally {
            release(op);
        }
    }

    boolean scroll(boolean down, Node node, Op op) throws BrowserException {
        try {
            String target;
            if (node != null) {
                target = target((Element) node.handle(), op);
            } else {
                JSONObject document = need(call("Runtime.evaluate", params("expression", "document",
                        "contextId", world(mainFrame(op), op), "objectGroup", GROUP), false, op));
                target = result(document).optString("objectId");
            }
            return value(run(target, SCROLL, true, op, down)).optBoolean("moved");
        } finally {
            release(op);
        }
    }

    // ---- Reading a page ---------------------------------------------------------------------

    /** One node of the accessibility tree. */
    private static final class Ax {
        String id = "";
        boolean isRoot = true;
        String role = "";
        /** Chromium's role and name, to know the node again. */
        String rawRole = "";
        String rawName = "";
        boolean ignored;
        boolean editable;
        int dom;
        List<String> childIds = new ArrayList<>(4);
        final List<Ax> children = new ArrayList<>(4);
        private int shown = -1;
        private int holdsField = -1;
    }

    /** Puts together what the viewport shows, in reading order, frames included. */
    private final class Reader {
        final List<Node> out = new ArrayList<>();
        boolean truncated;
        private final List<Layout> documents;
        private final int maxNodes;
        private final Op op;
        private int framesRead;

        // The text that the next piece on the same line is added to.
        private Ax lineParent;
        private double[] lineEnd;
        private StringBuilder line;
        /** The last text, when it was a field's label. */
        private Node label;

        Reader(List<Layout> documents, int maxNodes, Op op) {
            this.documents = documents;
            this.maxNodes = maxNodes;
            this.op = op;
        }

        /** {@code window} is what of the frame can be seen; {@code left} and {@code top}, where the frame is. */
        void read(int document, double[] window, double left, double top, int depth) throws BrowserException {
            Layout layout = document < documents.size() ? documents.get(document) : null;
            if (layout == null || ++framesRead > MAX_FRAMES || depth > MAX_DEPTH) {
                truncated = true;
                return;
            }
            Ax root = tree(layout.frame, op);
            if (root == null) {
                if (depth == 0) throw changed();
                return;
            }
            Page page = new Page(layout, window, left, top);
            endLine();
            walk(root, null, "", false, page, layout.frame, depth);
            endLine();
        }

        private void walk(Ax n, Ax parent, String said, boolean inside, Page page, String frame, int depth)
                throws BrowserException {
            if (truncated && out.size() >= maxNodes) return;
            if (!n.ignored) {
                if (n.role.equals("inlinetextbox") || n.role.equals("listmarker") || n.role.equals("linebreak")) return;
                if (n.role.equals("text")) {
                    text(n, parent, said, inside, page, frame);
                    return;
                }
                if (n.role.equals("iframe") || n.role.equals("iframepresentational")) {
                    if (page.box(n.dom) == null || !page.shows(n)) return;
                    Integer child = page.children.get(n.dom);
                    if (child == null) {
                        // A frame of another site runs in a process of its own and cannot be read.
                        add("iframe", clip(n.rawName, MAX_NAME), null);
                    } else {
                        double[] box = page.box(n.dom);
                        read(child, intersect(box, page.window), box[0], box[1], depth + 1);
                    }
                    return;
                }
                boolean acts = n.editable || INTERACTIVE.contains(n.role)
                        || NAMED.contains(n.role) && !inside && page.pointer(n.dom);
                if (acts || NAMED.contains(n.role)) {
                    if (page.shows(n)) {
                        // What was typed is never told, so nothing in a field is either.
                        String role = n.editable && !INTERACTIVE.contains(n.role) ? "textbox" : n.role;
                        String name = clip(name(n), MAX_NAME);
                        if (acts || !name.isEmpty() && !said.contains(name)) {
                            add(role, name, acts ? new Element(frame, n.dom, n.dom, n.rawRole, n.rawName) : null);
                        }
                        if (!name.isEmpty()) said = name;
                    }
                    if (n.editable) return;
                    inside |= acts;
                }
                parent = n;
            }
            for (Ax child : n.children) walk(child, parent, said, inside, page, frame, depth);
        }

        private void text(Ax n, Ax parent, String said, boolean inside, Page page, String frame) {
            String text = n.rawName;
            if (text.isBlank() || !page.shows(n)) return;
            if (!said.isEmpty() && said.contains(clip(text, MAX_NAME))) return;
            double[] box = page.box(n.dom);
            if (!inside && page.pointer(n.dom) && page.parents.containsKey(n.dom)) {
                // Not a control, but it looks like one: many pages build theirs from plain text.
                add("text", clip(text, MAX_NAME),
                        new Element(frame, page.parents.get(n.dom), n.dom, n.rawRole, n.rawName));
                return;
            }
            boolean sameLine = line != null && parent == lineParent && box != null && lineEnd != null
                    && Math.min(box[3], lineEnd[3]) - Math.max(box[1], lineEnd[1])
                            > Math.min(box[3] - box[1], lineEnd[3] - lineEnd[1]) / 2;
            if (sameLine && line.length() < MAX_LINE) {
                if (box[0] - lineEnd[2] > 1.5) line.append(' ');
                line.append(text);
            } else {
                endLine();
                line = new StringBuilder(text);
                lineParent = parent;
            }
            lineEnd = box;
        }

        private void endLine() {
            if (line == null) return;
            StringBuilder ended = line;
            line = null;
            lineEnd = null;
            String text = clip(ended.toString(), MAX_LINE);
            boolean isLabel = lineParent != null && lineParent.role.equals("labeltext");
            // The label of a field is the field's name already.
            if (isLabel && !out.isEmpty() && last().handle() != null && last().name().equals(text)) return;
            put("text", text, null);
            label = isLabel ? last() : null;
        }

        private void add(String role, String name, Element handle) {
            endLine();
            if (label != null && handle != null && last() == label && label.name().equals(name)) {
                out.remove(out.size() - 1);
            }
            put(role, name, handle);
        }

        private Node last() {
            return out.get(out.size() - 1);
        }

        private void put(String role, String name, Element handle) {
            if (out.size() >= maxNodes) truncated = true;
            else out.add(new Node(role, name, handle));
        }

        private String clip(String raw, int max) {
            String text = tidy(raw, max);
            // One short of the limit when the cut fell on a space or inside a character.
            if (text.length() >= max - 1) truncated |= tidy(raw, max + 2).length() > text.length();
            return text;
        }
    }

    /** The layout of one document as Chromium reports it: lists that belong together by position. */
    private static final class Layout {
        int frameName = -1;
        String frame = "";
        double scrollX;
        double scrollY;
        /** Per node: Chromium's id, and the position of its parent. */
        int[] ids = {};
        int[] above = {};
        /** Per box: the position of its node, its bounds and the number of its cursor's name. */
        int[] nodes = {};
        double[][] bounds = {};
        int[] cursors = {};
        /** Per frame in the document: the position of its element, and which document it shows. */
        int[] owners = {};
        int[] shown = {};
        int pointer = -1;
    }

    private List<Layout> layout(Op op) throws BrowserException {
        String json = cdp.call("DOMSnapshot.captureSnapshot",
                params("computedStyles", new JSONArray().put("cursor")).toString(), false, op);
        if (json == null) throw changed();
        if (json.length() > MAX_JSON) throw tooLarge();
        List<Layout> documents = new ArrayList<>();
        try {
            JsonReader in = JsonReader.member(json, "documents");
            if (in == null) throw changed();
            for (in.beginArray(); in.more(); ) documents.add(layout(in));
            in = JsonReader.member(json, "strings");
            if (in == null || documents.isEmpty()) throw changed();
            int number = 0;
            for (in.beginArray(); in.more(); number++) {
                String string = in.nextString();
                for (Layout each : documents) {
                    if (each.frameName == number) each.frame = string;
                    if (string.equals("pointer")) each.pointer = number;
                }
            }
        } catch (JSONException e) {
            throw changed();
        }
        return documents;
    }

    private static Layout layout(JsonReader in) throws JSONException {
        Layout out = new Layout();
        in.beginObject();
        for (String key; (key = in.nextKey()) != null; ) {
            switch (key) {
                case "frameId" -> out.frameName = in.nextInt();
                case "scrollOffsetX" -> out.scrollX = in.nextDouble();
                case "scrollOffsetY" -> out.scrollY = in.nextDouble();
                case "nodes" -> {
                    in.beginObject();
                    for (String list; (list = in.nextKey()) != null; ) {
                        switch (list) {
                            case "backendNodeId" -> out.ids = ints(in);
                            case "parentIndex" -> out.above = ints(in);
                            case "contentDocumentIndex" -> {
                                in.beginObject();
                                for (String part; (part = in.nextKey()) != null; ) {
                                    if (part.equals("index")) out.owners = ints(in);
                                    else if (part.equals("value")) out.shown = ints(in);
                                    else in.skip();
                                }
                            }
                            default -> in.skip();
                        }
                    }
                }
                case "layout" -> {
                    in.beginObject();
                    for (String list; (list = in.nextKey()) != null; ) {
                        switch (list) {
                            case "nodeIndex" -> out.nodes = ints(in);
                            case "bounds" -> out.bounds = boxes(in);
                            case "styles" -> out.cursors = firsts(in);
                            default -> in.skip();
                        }
                    }
                }
                default -> in.skip();
            }
        }
        return out;
    }

    private static int[] ints(JsonReader in) throws JSONException {
        int[] out = new int[256];
        int n = 0;
        for (in.beginArray(); in.more(); ) {
            if (n == out.length) out = Arrays.copyOf(out, n * 2);
            out[n++] = in.nextInt();
        }
        return Arrays.copyOf(out, n);
    }

    /** The first number of each list, or -1. */
    private static int[] firsts(JsonReader in) throws JSONException {
        int[] out = new int[256];
        int n = 0;
        for (in.beginArray(); in.more(); ) {
            if (n == out.length) out = Arrays.copyOf(out, n * 2);
            int first = -1;
            int k = 0;
            for (in.beginArray(); in.more(); k++) {
                int value = in.nextInt();
                if (k == 0) first = value;
            }
            out[n++] = first;
        }
        return Arrays.copyOf(out, n);
    }

    private static double[][] boxes(JsonReader in) throws JSONException {
        List<double[]> out = new ArrayList<>();
        for (in.beginArray(); in.more(); ) {
            double[] box = new double[4];
            int k = 0;
            for (in.beginArray(); in.more(); k++) {
                double value = in.nextDouble();
                if (k < 4) box[k] = value;
            }
            out.add(box);
        }
        return out.toArray(new double[0][]);
    }

    /** What of one document is in view, and where, in the pixels of the whole page's viewport. */
    private static final class Page {
        final double[] window;
        final Map<Integer, Integer> parents = new HashMap<>();
        final Map<Integer, Integer> children = new HashMap<>();
        private final Map<Integer, double[]> boxes = new HashMap<>();
        private final Set<Integer> pointers = new HashSet<>();

        Page(Layout layout, double[] window, double left, double top) throws BrowserException {
            this.window = window;
            int boxCount = layout.nodes.length;
            if (layout.above.length != layout.ids.length || layout.bounds.length != boxCount
                    || layout.cursors.length != boxCount || layout.owners.length != layout.shown.length) {
                throw changed();
            }
            double dx = left - layout.scrollX;
            double dy = top - layout.scrollY;
            for (int i = 0; i < boxCount; i++) {
                double[] b = layout.bounds[i];
                double[] box = {b[0] + dx, b[1] + dy, b[0] + dx + b[2], b[1] + dy + b[3]};
                int node = layout.nodes[i];
                if (node < 0 || node >= layout.ids.length || empty(intersect(box, window))) continue;
                int id = layout.ids[node];
                boxes.putIfAbsent(id, box);
                int up = layout.above[node];
                if (up >= 0 && up < layout.ids.length) parents.put(id, layout.ids[up]);
                if (layout.cursors[i] >= 0 && layout.cursors[i] == layout.pointer) pointers.add(id);
            }
            for (int i = 0; i < layout.owners.length; i++) {
                if (layout.owners[i] < layout.ids.length) children.put(layout.ids[layout.owners[i]], layout.shown[i]);
            }
        }

        /** Null when it is out of view or takes up no space. */
        double[] box(int dom) {
            return boxes.get(dom);
        }

        boolean pointer(int dom) {
            if (pointers.contains(dom)) return true;
            Integer up = parents.get(dom);
            return up != null && pointers.contains(up);
        }

        /** Whether any of it is in view. An element without a box of its own is where its content is. */
        boolean shows(Ax n) {
            if (n.shown < 0) {
                boolean shown = boxes.containsKey(n.dom);
                for (int i = 0; !shown && i < n.children.size(); i++) shown = shows(n.children.get(i));
                n.shown = shown ? 1 : 0;
            }
            return n.shown == 1;
        }
    }

    /** The accessibility tree of one frame, or null when the frame is gone. */
    private Ax tree(String frame, Op op) throws BrowserException {
        String json = cdp.call("Accessibility.getFullAXTree", params("frameId", frame).toString(), false, op);
        if (json == null) return null;
        if (json.length() > MAX_JSON) throw tooLarge();
        Map<String, Ax> byId = new HashMap<>();
        Ax root = null;
        try {
            JsonReader in = JsonReader.member(json, "nodes");
            if (in == null) return null;
            for (in.beginArray(); in.more(); ) {
                Ax ax = ax(in);
                byId.put(ax.id, ax);
                if (root == null && ax.isRoot) root = ax;
            }
        } catch (JSONException e) {
            throw changed();
        }
        for (Ax ax : byId.values()) {
            for (String id : ax.childIds) {
                Ax child = byId.get(id);
                if (child != null && child != ax) ax.children.add(child);
            }
            ax.childIds = List.of();
        }
        return root;
    }

    private static Ax ax(JsonReader in) throws JSONException {
        Ax ax = new Ax();
        in.beginObject();
        for (String key; (key = in.nextKey()) != null; ) {
            switch (key) {
                case "nodeId" -> ax.id = in.nextString();
                case "parentId" -> ax.isRoot = in.nextString().isEmpty();
                case "ignored" -> ax.ignored = in.nextBoolean();
                case "backendDOMNodeId" -> ax.dom = in.nextInt();
                case "role" -> ax.rawRole = value(in);
                case "name" -> ax.rawName = value(in);
                case "childIds" -> {
                    for (in.beginArray(); in.more(); ) ax.childIds.add(in.nextString());
                }
                case "properties" -> {
                    for (in.beginArray(); in.more(); ) {
                        String name = "";
                        String value = "";
                        in.beginObject();
                        for (String part; (part = in.nextKey()) != null; ) {
                            if (part.equals("name")) name = in.nextString();
                            else if (part.equals("value")) value = value(in);
                            else in.skip();
                        }
                        if (name.equals("editable")) ax.editable = value.equals("plaintext") || value.equals("richtext");
                    }
                }
                default -> in.skip();
            }
        }
        ax.role = role(ax.rawRole);
        return ax;
    }

    /** The string in an object's {@code value}; empty for anything else. */
    private static String value(JsonReader in) throws JSONException {
        String value = "";
        in.beginObject();
        for (String key; (key = in.nextKey()) != null; ) {
            if (key.equals("value") && in.isString()) value = in.nextString();
            else in.skip();
        }
        return value;
    }

    /**
     * What an element is called. Chromium puts the value of a field into the
     * name of what surrounds it, so such a name is made again without it.
     */
    private static String name(Ax n) {
        if (n.editable || !holdsField(n)) return n.rawName;
        StringBuilder text = new StringBuilder();
        plainText(n, text);
        return text.toString();
    }

    private static boolean holdsField(Ax n) {
        if (n.holdsField < 0) {
            boolean holds = n.editable;
            for (int i = 0; !holds && i < n.children.size(); i++) holds = holdsField(n.children.get(i));
            n.holdsField = holds ? 1 : 0;
        }
        return n.holdsField == 1;
    }

    private static void plainText(Ax n, StringBuilder text) {
        if (n.editable || text.length() > MAX_LINE) return;
        if (n.role.equals("text")) text.append(n.rawName).append(' ');
        else for (Ax child : n.children) plainText(child, text);
    }

    // ---- Finding -----------------------------------------------------------------------------

    private void findNamed(String frame, String role, String name, int limit, List<Node> found, Op op)
            throws BrowserException {
        Ax root = tree(frame, op);
        if (root != null) collect(root, frame, role, tidy(name, MAX_NAME), limit, found, op);
    }

    private void collect(Ax n, String frame, String role, String name, int limit, List<Node> found, Op op)
            throws BrowserException {
        if (found.size() >= limit) return;
        if (!n.ignored) {
            String is = n.editable && !INTERACTIVE.contains(n.role) ? "textbox" : n.role;
            if (is.equals(role) && n.dom != 0 && tidy(name(n), MAX_NAME).equals(name)
                    && (is.equals("option") || !quads(params("backendNodeId", n.dom), op).isEmpty())) {
                found.add(new Node(is, name, new Element(frame, n.dom, n.dom, n.rawRole, n.rawName)));
            }
            if (n.editable) return;
        }
        for (Ax child : n.children) collect(child, frame, role, name, limit, found, op);
    }

    private void findCss(String frame, String css, int limit, List<Node> found, Op op) throws BrowserException {
        JSONObject answer = call("Runtime.evaluate", params(
                "expression", "(" + FIND + ")(" + JSONObject.quote(css) + "," + (limit - found.size()) + ")",
                "contextId", world(frame, op), "objectGroup", GROUP), false, op);
        JSONObject list = result(need(answer));
        String id = list.optString("objectId");
        if (id.isEmpty()) throw BrowserException.notSent("invalid_args", "The CSS selector is not valid.");
        JSONArray entries = need(call("Runtime.getProperties",
                params("objectId", id, "ownProperties", true), false, op)).optJSONArray("result");
        for (int i = 0; entries != null && i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            JSONObject value = entry == null ? null : entry.optJSONObject("value");
            if (value == null || !"node".equals(value.optString("subtype"))) continue;
            JSONObject about = call("DOM.describeNode", params("objectId", value.optString("objectId")), false, op);
            JSONObject dom = about == null ? null : about.optJSONObject("node");
            Ax ax = dom == null ? null : partial(dom.optInt("backendNodeId"), op);
            if (ax == null) throw changed();
            ax.dom = dom.optInt("backendNodeId");
            String role = ax.ignored || ax.role.isEmpty() || ax.role.equals("none") ? "generic"
                    : ax.editable && !INTERACTIVE.contains(ax.role) ? "textbox" : ax.role;
            // A partial tree does not say whether a field is inside, so only what
            // cannot hold one is named.
            String name = INTERACTIVE.contains(role) || role.equals("image") ? tidy(ax.rawName, MAX_NAME) : "";
            found.add(new Node(role, name, new Element(frame, ax.dom, ax.dom, ax.rawRole, ax.rawName)));
        }
    }

    /** The frames that can be read, the main one first, without the invisible ones pages are full of. */
    private List<String> frames(Op op) throws BrowserException {
        JSONObject tree = need(call("Page.getFrameTree", params(), false, op)).optJSONObject("frameTree");
        List<String> ids = new ArrayList<>();
        frames(tree, 0, ids, op);
        if (ids.isEmpty()) throw changed();
        return ids;
    }

    private void frames(JSONObject tree, int depth, List<String> ids, Op op) throws BrowserException {
        JSONObject frame = tree == null ? null : tree.optJSONObject("frame");
        if (frame == null || depth > MAX_DEPTH || ids.size() >= MAX_FRAMES) return;
        String id = frame.optString("id");
        if (depth > 0) {
            JSONObject owner = call("DOM.getFrameOwner", params("frameId", id), false, op);
            boolean seen = false;
            if (owner != null) {
                for (double[] box : quads(params("backendNodeId", owner.optInt("backendNodeId")), op)) {
                    seen |= box[2] - box[0] >= MIN_FRAME && box[3] - box[1] >= MIN_FRAME;
                }
            }
            if (!seen) return;
        }
        ids.add(id);
        JSONArray children = tree.optJSONArray("childFrames");
        for (int i = 0; children != null && i < children.length(); i++) {
            frames(children.optJSONObject(i), depth + 1, ids, op);
        }
    }

    private String mainFrame(Op op) throws BrowserException {
        JSONObject tree = need(call("Page.getFrameTree", params(), false, op)).optJSONObject("frameTree");
        JSONObject frame = tree == null ? null : tree.optJSONObject("frame");
        if (frame == null) throw changed();
        return frame.optString("id");
    }

    // ---- One element ---------------------------------------------------------------------------

    /** Whether a node is still what it was seen as. */
    private boolean same(Element e, Op op) throws BrowserException {
        Ax ax = partial(e.named, op);
        return ax != null && ax.rawRole.equals(e.role) && ax.rawName.equals(e.name);
    }

    private Ax partial(int dom, Op op) throws BrowserException {
        String json = cdp.call("Accessibility.getPartialAXTree",
                params("backendNodeId", dom, "fetchRelatives", false).toString(), false, op);
        if (json == null) return null;
        try {
            JsonReader in = JsonReader.member(json, "nodes");
            if (in == null) return null;
            in.beginArray();
            return in.more() ? ax(in) : null;
        } catch (JSONException e) {
            throw changed();
        }
    }

    /** The element as an object of the helper world, after a check that it is still the same. */
    private String target(Element e, Op op) throws BrowserException {
        if (!same(e, op)) throw stale();
        String id = object(e.dom, e.frame, op);
        if (id == null) throw stale();
        return id;
    }

    private String object(int dom, String frame, Op op) throws BrowserException {
        JSONObject world = worldOrNull(frame, op);
        if (world == null) return null;
        JSONObject answer = call("DOM.resolveNode", params("backendNodeId", dom,
                "executionContextId", world.optInt("executionContextId"), "objectGroup", GROUP), false, op);
        JSONObject object = answer == null ? null : answer.optJSONObject("object");
        String id = object == null ? "" : object.optString("objectId");
        return id.isEmpty() ? null : id;
    }

    private int world(String frame, Op op) throws BrowserException {
        return need(worldOrNull(frame, op)).optInt("executionContextId");
    }

    private JSONObject worldOrNull(String frame, Op op) throws BrowserException {
        // Asked again every time: Chromium gives the same world for the same name and document.
        return call("Page.createIsolatedWorld", params("frameId", frame, "worldName", WORLD), false, op);
    }

    /** Whether a click at a point reaches the element, and nothing else that acts on it first. */
    private boolean hits(Element e, String target, int[] point, Op op) throws BrowserException {
        // Asked in the document's coordinates, unlike boxes and clicks, which are the viewport's.
        JSONObject at = need(call("Page.getLayoutMetrics", params(), false, op)).optJSONObject("cssLayoutViewport");
        if (at == null) throw changed();
        JSONObject hit = call("DOM.getNodeForLocation", params("x", point[0] + at.optInt("pageX"),
                "y", point[1] + at.optInt("pageY"), "ignorePointerEventsNone", true), false, op);
        int dom = hit == null ? 0 : hit.optInt("backendNodeId");
        if (dom == 0) return false;
        if (dom == e.dom) return true;
        // Something on top in another frame has no object in this one's world.
        String id = object(dom, e.frame, op);
        return id != null && value(run(target, REACHES, false, op, new JSONObjectId(id))).optBoolean("reaches");
    }

    /** The boxes of an element once they have stopped moving. */
    private List<double[]> settled(String object, Op op) throws BrowserException {
        long until = System.nanoTime() + SETTLE_MS * 1_000_000;
        List<double[]> before = quads(params("objectId", object), op);
        while (true) {
            sleep(op);
            List<double[]> now = quads(params("objectId", object), op);
            boolean still = now.size() == before.size();
            for (int i = 0; still && i < now.size(); i++) still = Arrays.equals(now.get(i), before.get(i));
            if (still || System.nanoTime() >= until) return now;
            before = now;
        }
    }

    /** The boxes of an element that have a size, as left, top, right and bottom in the viewport. */
    private List<double[]> quads(JSONObject node, Op op) throws BrowserException {
        List<double[]> boxes = new ArrayList<>();
        JSONObject answer = call("DOM.getContentQuads", node, false, op);
        JSONArray quads = answer == null ? null : answer.optJSONArray("quads");
        for (int i = 0; quads != null && i < quads.length(); i++) {
            JSONArray q = quads.optJSONArray(i);
            if (q == null || q.length() < 8) continue;
            double[] box = {Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
            for (int k = 0; k < 8; k += 2) {
                box[0] = Math.min(box[0], q.optDouble(k));
                box[1] = Math.min(box[1], q.optDouble(k + 1));
                box[2] = Math.max(box[2], q.optDouble(k));
                box[3] = Math.max(box[3], q.optDouble(k + 1));
            }
            if (!empty(box)) boxes.add(box);
        }
        return boxes;
    }

    /** Where to try a click: the middle first, then around it, in the first few boxes. */
    private static List<int[]> points(List<double[]> places, Mode mode) {
        double[][] spots = {{.5, .5}, {.25, .5}, {.75, .5}, {.5, .25}, {.5, .75}, {.1, .5}, {.9, .5}};
        List<int[]> points = new ArrayList<>();
        double[] view = {0, 0, mode.width, mode.height};
        for (int i = 0; i < Math.min(3, places.size()); i++) {
            double[] box = intersect(places.get(i), view);
            if (empty(box)) continue;
            for (double[] spot : spots) {
                points.add(new int[] {(int) (box[0] + (box[2] - box[0]) * spot[0]),
                        (int) (box[1] + (box[3] - box[1]) * spot[1])});
            }
        }
        return points;
    }

    // ---- Plumbing ---------------------------------------------------------------------------------

    /** An argument that is an object of the page, not a value. */
    private record JSONObjectId(String id) {
    }

    private JSONObject call(String method, JSONObject params, boolean commit, Op op) throws BrowserException {
        String json = cdp.call(method, params.toString(), commit, op);
        try {
            return json == null ? null : new JSONObject(json);
        } catch (JSONException e) {
            throw changed();
        }
    }

    private JSONObject run(String object, String function, boolean commit, Op op, Object... args)
            throws BrowserException {
        JSONArray arguments = new JSONArray();
        for (Object arg : args) {
            arguments.put(arg instanceof JSONObjectId id ? params("objectId", id.id) : params("value", arg));
        }
        // An element is only wanted as an object, everything else only as a value.
        return call("Runtime.callFunctionOn", params("functionDeclaration", function, "objectId", object,
                "arguments", arguments, "returnByValue", !function.equals(BOXED), "objectGroup", GROUP), commit, op);
    }

    private static JSONObject result(JSONObject answer) throws BrowserException {
        JSONObject result = need(answer).optJSONObject("result");
        if (result == null || answer.has("exceptionDetails")) throw changed();
        return result;
    }

    private static JSONObject value(JSONObject answer) throws BrowserException {
        return need(result(answer).optJSONObject("value"));
    }

    /** The page would keep every object alive that it was asked for. */
    private void release(Op op) {
        try {
            call("Runtime.releaseObjectGroup", params("objectGroup", GROUP), false, op);
        } catch (BrowserException ignored) {
            // The call is over. The next one that works releases them.
        }
    }

    private static void sleep(Op op) throws BrowserException {
        try {
            Thread.sleep(STEP_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw BrowserException.failed("request_cancelled", "The browser call was interrupted.");
        }
        op.check();
    }

    private static JSONObject params(Object... pairs) {
        JSONObject json = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) json.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return json;
    }

    private static JSONObject need(JSONObject answer) throws BrowserException {
        if (answer == null) throw changed();
        return answer;
    }

    private static String role(String raw) {
        String known = ROLES.get(raw);
        return known != null ? known : raw.toLowerCase(java.util.Locale.ROOT);
    }

    /** One line without extra space, at most {@code max} long. */
    private static String tidy(String raw, int max) {
        StringBuilder out = new StringBuilder(Math.min(raw.length(), max));
        boolean space = false;
        for (int i = 0; i < raw.length() && out.length() < max; i++) {
            char c = raw.charAt(i);
            if (Character.isWhitespace(c) || c == 0xa0 || c == 0x200b || c == 0xfeff || Character.isISOControl(c)) {
                space = out.length() > 0;
                continue;
            }
            if (space && out.length() + 1 >= max) break;
            if (space) out.append(' ');
            space = false;
            out.append(c);
        }
        // Never half of a character that takes two.
        int end = out.length();
        if (end > 0 && end == max && Character.isHighSurrogate(out.charAt(end - 1))) out.setLength(end - 1);
        return out.toString();
    }

    private static double[] intersect(double[] a, double[] b) {
        return new double[] {Math.max(a[0], b[0]), Math.max(a[1], b[1]), Math.min(a[2], b[2]), Math.min(a[3], b[3])};
    }

    private static boolean empty(double[] box) {
        return box[2] - box[0] < 1 || box[3] - box[1] < 1;
    }

    // ---- Refusals -----------------------------------------------------------------------------------

    private static BrowserException changed() {
        return BrowserException.failed("page_changed", "The page changed in the meantime. Try again.");
    }

    private static BrowserException tooLarge() {
        return BrowserException.failed("page_too_large", "The page is too large to describe. Use a CSS selector.");
    }

    private static BrowserException stale() {
        return refused("stale_ref");
    }

    /** What the helper functions and the checks here answer with, in words. */
    private static BrowserException refused(String code) {
        String message;
        switch (code) {
            case "stale_ref":
                message = "The element is gone or has become something else. Take a new snapshot.";
                break;
            case "node_disabled":
                message = "The element is disabled.";
                break;
            case "not_editable":
                message = "The element takes no text.";
                break;
            case "not_visible":
                message = "The element has no visible place on the page.";
                break;
            case "obscured":
                message = "Something else covers the element.";
                break;
            case "no_match":
                message = "The list has no option with this text.";
                break;
            case "ambiguous_selector":
                message = "The list has more than one option with this text.";
                break;
            case "invalid_args":
                message = "The field does not take this value. Dates look like 2026-12-31, times like 23:59.";
                break;
            case "sensitive_field":
                message = "Passwords, codes and card details are not read out.";
                break;
            case "use_type":
                return BrowserException.notSent("unsupported", "Pick an option of this list with type and its text.");
            default:
                return BrowserException.notSent("unsupported", "Files cannot be chosen in the managed browser.");
        }
        return BrowserException.notSent(code, message);
    }

    // ---- What runs in the page's helper world -----------------------------------------------------------
    // Every function gets the element as `this` and answers with an object.

    private static final String SELF = """
            const e = this.nodeType === 1 ? this : this.parentElement;
            const off = e => e.matches(':disabled') || !!e.closest('[aria-disabled="true"]');
            """;

    private static final String CLICKABLE = "function() {" + SELF + """
            if (!e || !e.isConnected) return {refused: 'stale_ref'};
            if (off(e)) return {refused: 'node_disabled'};
            const c = e.localName === 'label' && e.control || e;
            if (c.localName === 'input' && c.type === 'file') return {refused: 'file'};
            const list = c.localName === 'option' ? c.closest('select') : c;
            if (list && list.localName === 'select' && !list.multiple && list.size < 2) return {refused: 'use_type'};
            return {};
            }""";

    /** The element, or the first thing in it that takes up space when it has no box of its own. */
    private static final String BOXED = "function() {" + SELF + """
            const boxed = n => [...n.getClientRects()].some(r => r.width >= 1 && r.height >= 1);
            if (!e || boxed(e)) return e;
            const all = document.createTreeWalker(e, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT);
            const range = document.createRange();
            for (let i = 0, n; i < 200 && (n = all.nextNode()); i++) {
              range.selectNodeContents(n);
              if (boxed(n.nodeType === 1 ? n : range)) return n;
            }
            return null;
            }""";

    private static final String REACHES = "function(hit) {" + SELF + """
            const acts = 'a[href],button,input,select,textarea,summary,[role=button],[role=link],[contenteditable]';
            const up = n => n.assignedSlot || n.parentNode || n.host;
            for (let n = hit; n; n = up(n)) {
              if (n === e) return {reaches: true};
              if (n.nodeType !== 1) continue;
              if (n.localName === 'label' && n.control === e) return {reaches: true};
              if (n.matches(acts)) return {reaches: false};
            }
            return {reaches: false};
            }""";

    private static final String OPTIONS = """
            const tidy = s => s.replace(/\\s+/g, ' ').trim();
            const options = (list, text) => {
              const all = [...list.options].filter(o => !o.disabled);
              const same = all.filter(o => tidy(o.label) === tidy(text));
              return same.length ? same : all.filter(o => o.value === text);
            };
            """;

    private static final String FIELD = "function(text) {" + SELF + OPTIONS + """
            if (!e || !e.isConnected) return {refused: 'stale_ref'};
            if (off(e)) return {refused: 'node_disabled'};
            if (e.localName === 'select') {
              const n = options(e, text).length;
              return n === 1 ? {kind: 'set'} : {refused: n ? 'ambiguous_selector' : 'no_match'};
            }
            if (e.localName === 'textarea') return e.readOnly ? {refused: 'not_editable'} : {kind: 'text'};
            if (e.localName === 'input') {
              if (e.type === 'file') return {refused: 'file'};
              if (/^(checkbox|radio|button|submit|reset|image|hidden)$/.test(e.type) || e.readOnly) {
                return {refused: 'not_editable'};
              }
              if (!/^(date|time|datetime-local|month|week|color|range)$/.test(e.type)) return {kind: 'text'};
              if (text === '') return /^(color|range)$/.test(e.type) ? {refused: 'invalid_args'} : {kind: 'set'};
              const probe = document.createElement('input');
              probe.type = e.type;
              if (e.type === 'range') { probe.min = e.min; probe.max = e.max; probe.step = e.step; }
              probe.value = text;
              const taken = e.type === 'range' ? Number(probe.value) === Number(text)
                  : e.type === 'color' ? probe.value === text.toLowerCase() : probe.value !== '';
              return taken ? {kind: 'set'} : {refused: 'invalid_args'};
            }
            return e.isContentEditable ? {kind: 'text'} : {refused: 'not_editable'};
            }""";

    private static final String SET = "function(text) {" + SELF + OPTIONS + """
            e.focus();
            if (e.localName !== 'select') {
              e.value = text;
            } else {
              const option = options(e, text)[0];
              if (e.multiple) for (const o of e.options) o.selected = o === option;
              else e.selectedIndex = option.index;
            }
            e.dispatchEvent(new Event('input', {bubbles: true, composed: true}));
            e.dispatchEvent(new Event('change', {bubbles: true}));
            return {};
            }""";

    // What a field held stays in the helper world, on its own view of the element.
    private static final String HELD = """
            const held = () => 'value' in e ? e.value : e.textContent;
            """;

    private static final String FOCUS = "function() {" + SELF + HELD + """
            let host = e;
            while ('value' in e === false && host.parentElement && host.parentElement.isContentEditable) {
              host = host.parentElement;
            }
            host.focus();
            if ('value' in e) {
              e.select();
            } else {
              const range = document.createRange();
              range.selectNodeContents(e);
              const selection = getSelection();
              selection.removeAllRanges();
              selection.addRange(range);
            }
            e.droidpodHeld = held();
            return {focused: host.getRootNode().activeElement === host, filled: e.droidpodHeld !== ''};
            }""";

    private static final String WRITTEN = "function(text) {" + SELF + HELD + """
            const now = held();
            return {written: now === text || now !== e.droidpodHeld};
            }""";

    private static final String READ = "function() {" + SELF + """
            if (!e || !e.isConnected) return {refused: 'stale_ref'};
            const secret = f => {
              if (f.type === 'password') return true;
              const auto = (f.getAttribute('autocomplete') || '').toLowerCase();
              if (/(^|\\s)(current-password|new-password|one-time-code|cc-\\S+)(\\s|$)/.test(auto)) return true;
              const style = getComputedStyle(f).webkitTextSecurity;
              if (style && style !== 'none') return true;
              const labels = [...(f.labels || [])].map(l => l.textContent);
              const about = [f.id, f.name, f.placeholder, f.getAttribute('aria-label'), f.title, ...labels]
                  .filter(Boolean).join(' ').replace(/([a-z])([A-Z])/g, '$1 $2').replace(/[_-]+/g, ' ');
              return new RegExp('pass ?(word|wd|code|phrase)|\\\\b(pwd|passwd|otp|pin|cvv2?|cvc2?|ssn)\\\\b'
                  + '|one ?time|(verification|security|auth\\\\w*) ?code|card ?(number|no)\\\\b'
                  + '|비밀 ?번호|패스워드|인증 ?(번호|코드)|보안 ?코드|카드 ?번호|주민(등록)? ?번호'
                  + '|密码|密碼|验证码|驗證碼|卡号|contraseña|código de (verificación|seguridad)', 'i').test(about);
            };
            if (/^(input|textarea|select)$/.test(e.localName)) {
              if (e.type === 'file') return {refused: 'file'};
              if (secret(e)) return {refused: 'sensitive_field'};
              if (e.localName === 'select') return {value: [...e.selectedOptions].map(o => o.label).join('\\n')};
              if (e.type === 'checkbox' || e.type === 'radio') return {value: String(e.checked)};
              return {value: e.value};
            }
            return {value: e.innerText ?? e.textContent ?? ''};
            }""";

    private static final String SCROLL = """
            function(down) {
            const page = this.nodeType === 9 ? this : this.ownerDocument;
            const view = page.defaultView;
            const root = page.scrollingElement || page.documentElement;
            const style = n => view.getComputedStyle(n).overflowY;
            const scrolls = n => /auto|scroll|overlay/.test(style(n)) && n.scrollHeight > n.clientHeight + 1;
            const around = n => {
              for (; n; n = n.assignedSlot || n.parentElement || n.getRootNode().host) {
                if (n !== root && n !== page.body && scrolls(n)) return n;
              }
              return null;
            };
            const held = /hidden|clip/.test(style(page.documentElement)) || page.body && /hidden|clip/.test(style(page.body));
            let to;
            if (this !== page) {
              to = around(this.nodeType === 1 ? this : this.parentElement) || root;
            } else if (!held && root.scrollHeight > root.clientHeight + 1) {
              to = root;
            } else {
              const size = n => n.clientWidth * n.clientHeight;
              to = around(page.elementFromPoint(view.innerWidth / 2, view.innerHeight / 2))
                  || [...page.querySelectorAll('*')].filter(scrolls).sort((a, b) => size(b) - size(a))[0] || root;
            }
            const before = to.scrollTop;
            const step = Math.max(40, Math.round((to === root ? view.innerHeight : to.clientHeight) * 0.8));
            to.scrollBy({top: down ? step : -step, behavior: 'instant'});
            return {moved: to.scrollTop !== before};
            }""";

    /** Visible matches in the document. Hidden ones are not there for a person either. */
    private static final String FIND = """
            (css, limit) => {
            let all;
            try { all = document.querySelectorAll(css); } catch (e) { return null; }
            const seen = n => n.checkVisibility({visibilityProperty: true})
                && [n, ...n.querySelectorAll('*')].slice(0, 200)
                    .some(m => [...m.getClientRects()].some(r => r.width >= 1 && r.height >= 1));
            const out = [];
            for (const n of all) {
              if (out.length >= limit) break;
              if (seen(n.localName === 'option' ? n.closest('select') || n : n)) out.push(n);
            }
            return out;
            }""";
}
