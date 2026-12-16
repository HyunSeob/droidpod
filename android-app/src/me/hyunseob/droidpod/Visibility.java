package me.hyunseob.droidpod;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * Where a walk over accessibility nodes goes on below a node that says it is
 * not visible. Every walk that looks for what is on screen asks here.
 *
 * <p>A node is on screen by its own isVisibleToUser(), not by its parent's. A
 * View works that flag out from everything around it (the visibility, alpha
 * and clipping of each ancestor), so a visible View inside an invisible one
 * really is on screen. That is how every Compose screen with a View in it
 * looks to an accessibility service: Compose marks the holder of an
 * AndroidView as not visible, to keep TalkBack from focusing the holder, and
 * everything inside it as it is. The holder's class name is no help, because
 * release builds rename it.
 */
final class Visibility {
    private Visibility() {
    }

    private static final String WEB_VIEW = "android.webkit.WebView";
    private static final String COMPOSE_VIEW = "androidx.compose.ui.platform.ComposeView";
    /** Compose 1.5 and later offers this with every node of its own; a View never does. */
    private static final String COMPOSE_NODE = "androidx.compose.ui.semantics.id";

    /**
     * Whether to look below node, a child of parent that is not visible itself.
     * Two kinds of node stay closed:
     * <ul>
     * <li>One with no part of it on the screen: scrolled away, collapsed or
     *     clipped off. A long web page has thousands of them, and reading
     *     them all would use up the time meant for what is on screen.
     * <li>One that hosts content not made of Views, a web page or Compose, or
     *     that is a node of Compose itself. What is in it does not know that
     *     it is transparent and goes on saying that it is visible.
     * </ul>
     */
    static boolean opens(AccessibilityNodeInfo parent, AccessibilityNodeInfo node) {
        if (node.getChildCount() == 0) return false;
        Rect b = new Rect();
        node.getBoundsInScreen(b);
        if (b.isEmpty()) return false;
        // A page's own root, right inside the WebView, has the same class name but is not the host.
        if (is(node, WEB_VIEW)) return is(parent, WEB_VIEW);
        // The name is for apps with an older Compose. It is the real class name before Compose 1.13,
        // so a release build can change it, and a host of the app's own never has it.
        if (isComposeNode(node) || is(node, COMPOSE_VIEW)) return false;
        AccessibilityNodeInfo first = node.getChild(0);
        return first == null || !isComposeNode(first);
    }

    private static boolean isComposeNode(AccessibilityNodeInfo n) {
        return n.getAvailableExtraData().contains(COMPOSE_NODE);
    }

    private static boolean is(AccessibilityNodeInfo n, String cls) {
        CharSequence c = n.getClassName();
        return c != null && cls.contentEquals(c);
    }
}
