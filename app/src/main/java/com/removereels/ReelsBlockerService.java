package com.removereels;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Hides Instagram's Reels tab while blocking is on.
 *
 * Two layers:
 *  1. An opaque, touch-eating overlay is drawn exactly over the Reels button in
 *     Instagram's bottom tab bar, so the button disappears and can't be tapped.
 *  2. If the Reels tab still somehow becomes the selected tab (e.g. by swiping
 *     between tabs), we immediately switch back to the Home tab.
 *
 * Reels opened from DMs, the feed or links open in Instagram's reel viewer
 * without selecting the Reels tab, so they still play. But that viewer lets you
 * swipe on to an endless stream of other reels, so:
 *  3. If you swipe away from the reel you opened, we snap back to it (or close
 *     the viewer if snapping back isn't possible).
 *
 * Separately, during the scheduled hours Instagram is DMs-only: every tab except
 * Messages is covered, and if you end up on the home feed, Explore or a story
 * you're sent back to your DMs.
 */
public class ReelsBlockerService extends AccessibilityService
        implements SharedPreferences.OnSharedPreferenceChangeListener {

    private static final String INSTAGRAM = "com.instagram.android";
    private static final String ID_PREFIX = INSTAGRAM + ":id/";
    private static final String ID_REELS_TAB = ID_PREFIX + "clips_tab";
    private static final String ID_HOME_TAB = ID_PREFIX + "feed_tab";
    private static final String ID_DIRECT_TAB = ID_PREFIX + "direct_tab";
    private static final String ID_TAB_BAR = ID_PREFIX + "tab_bar";
    /** Every bottom-bar tab other than Messages. */
    private static final String[] NON_DM_TABS = {
            ID_HOME_TAB, ID_PREFIX + "search_tab", ID_PREFIX + "creation_tab",
            ID_REELS_TAB, ID_PREFIX + "profile_tab",
    };
    /** The full-screen vertical pager Instagram uses to show reels outside the Reels tab. */
    private static final String ID_REEL_VIEWER = ID_PREFIX + "clips_viewer_view_pager";
    private static final String REEL_VIEWER_ID_PART = "clips_viewer";
    /** Instagram calls stories "reels" internally; this is the story viewer. */
    private static final String STORY_VIEWER_ID_PART = "reel_viewer";
    private static final String INBOX_ID_PART = "inbox";
    private static final Uri DM_INBOX_LINK = Uri.parse("instagram://direct-inbox");

    /** Small delay to batch the flood of "content changed" events into one scan. */
    private static final long SCAN_DELAY_MS = 40;
    private static final long KICK_COOLDOWN_MS = 800;
    private static final long TOAST_COOLDOWN_MS = 5000;
    /** Scrolls right after the viewer opens are Instagram positioning it, not the user. */
    private static final long VIEWER_SETTLE_MS = 1200;
    private static final long SNAP_BACK_COOLDOWN_MS = 500;
    private static final long DM_NUDGE_COOLDOWN_MS = 1500;
    /** How long a schedule check stays valid, so floods of events don't re-check the clock. */
    private static final long LOCK_CHECK_MS = 1000;
    /** Upper bound on nodes inspected per scan in DMs-only mode, to keep scans cheap. */
    private static final int MAX_NODES = 1500;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable scanRunnable = this::scan;

    private WindowManager windowManager;
    private final List<View> covers = new ArrayList<>();
    private boolean scanPending;
    private long lastKickAt;
    private long lastToastAt;

    private boolean viewerOpen;
    private long viewerOpenedAt;
    /** Position of the reel that was opened, or -1 if Instagram doesn't report positions. */
    private int viewerStartIndex = -1;
    private long lastSnapBackAt;

    private long lastDmNudgeAt;
    private long lockCheckedAt = -LOCK_CHECK_MS;
    private boolean lockedNow;

    @Override
    protected void onServiceConnected() {
        windowManager = getSystemService(WindowManager.class);
        Prefs.get(this).registerOnSharedPreferenceChangeListener(this);
        scheduleScan();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!Prefs.isBlocking(this) && !isDmsOnlyNow()) {
            hideCovers();
            return;
        }
        int type = event.getEventType();
        CharSequence pkg = event.getPackageName();
        boolean fromInstagram = INSTAGRAM.contentEquals(pkg == null ? "" : pkg);
        if (fromInstagram && type == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            onInstagramScrolled(event);
        }
        if (fromInstagram
                || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            // Instagram changed, or some other window came/went (which may mean
            // Instagram is no longer on screen and the covers must come down).
            scheduleScan();
        }
    }

    private void scheduleScan() {
        if (!scanPending) {
            scanPending = true;
            handler.postDelayed(scanRunnable, SCAN_DELAY_MS);
        }
    }

    private void scan() {
        scanPending = false;
        boolean dmsOnly = isDmsOnlyNow();
        if (!Prefs.isBlocking(this) && !dmsOnly) {
            hideCovers();
            return;
        }

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || root.getPackageName() == null
                || !INSTAGRAM.contentEquals(root.getPackageName())) {
            viewerOpen = false;
            hideCovers();
            return;
        }

        updateViewerState(root);

        List<Rect> hide = new ArrayList<>();
        if (dmsOnly) {
            enforceDmsOnly(root, hide);
        } else {
            AccessibilityNodeInfo reelsTab = findReelsTab(root);
            if (reelsTab != null) {
                if (reelsTab.isSelected()) leaveReelsTab(root);
                addBounds(reelsTab, hide);
            }
            // No tab bar on screen (e.g. watching a reel someone sent you): nothing to cover.
        }
        showCovers(hide);
    }

    // ---- Reels tab ----

    private AccessibilityNodeInfo findReelsTab(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo byId = firstVisible(root, ID_REELS_TAB);
        if (byId != null) return byId;

        // Fallback in case Instagram renames the view id: a "Reels" button sitting
        // in the bottom tab bar area of the screen.
        int screenHeight = getResources().getDisplayMetrics().heightPixels;
        Rect r = new Rect();
        for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText("Reels")) {
            CharSequence desc = node.getContentDescription();
            if (desc == null || !"Reels".contentEquals(desc) || !node.isVisibleToUser()) continue;
            node.getBoundsInScreen(r);
            if (r.top < screenHeight * 0.75f || r.height() > screenHeight * 0.15f) continue;
            // Cover the whole tappable button, not just its icon.
            AccessibilityNodeInfo target = node;
            for (int i = 0; i < 3 && !target.isClickable(); i++) {
                AccessibilityNodeInfo parent = target.getParent();
                if (parent == null) break;
                target = parent;
            }
            return target.isClickable() ? target : node;
        }
        return null;
    }

    private void leaveReelsTab(AccessibilityNodeInfo root) {
        long now = SystemClock.uptimeMillis();
        if (now - lastKickAt < KICK_COOLDOWN_MS) return;
        lastKickAt = now;

        AccessibilityNodeInfo home = firstVisible(root, ID_HOME_TAB);
        if (home == null || !home.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            performGlobalAction(GLOBAL_ACTION_BACK);
        }
        showBlockedToast("Reels are blocked");
    }

    // ---- Reels opened from DMs / the feed ----

    private void updateViewerState(AccessibilityNodeInfo root) {
        boolean open = firstVisible(root, ID_REEL_VIEWER) != null;
        if (open && !viewerOpen) startViewerSession();
        viewerOpen = open;
    }

    private void startViewerSession() {
        viewerOpen = true;
        viewerOpenedAt = SystemClock.uptimeMillis();
        viewerStartIndex = -1;
    }

    /** Keeps you on the one reel you opened instead of swiping into an endless feed. */
    private void onInstagramScrolled(AccessibilityEvent event) {
        AccessibilityNodeInfo pager = event.getSource();
        if (pager == null) return;
        String id = pager.getViewIdResourceName();
        if (id == null || !id.contains(REEL_VIEWER_ID_PART)) return;

        if (!viewerOpen) startViewerSession();
        long now = SystemClock.uptimeMillis();
        int index = event.getFromIndex();

        if (now - viewerOpenedAt < VIEWER_SETTLE_MS) {
            if (index >= 0) viewerStartIndex = index;
            return;
        }
        if (index >= 0 && viewerStartIndex < 0) {
            // Never saw where it started; a reel you open is the first one in the viewer.
            viewerStartIndex = 0;
        }
        if (index >= 0 && index == viewerStartIndex) return; // Still on (or back on) your reel.
        if (now - lastSnapBackAt < SNAP_BACK_COOLDOWN_MS) return;
        lastSnapBackAt = now;

        boolean snapped = false;
        if (index > viewerStartIndex) {
            snapped = pager.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
        } else if (index >= 0) {
            snapped = pager.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
        }
        if (!snapped) {
            // Can't scroll back to it, so close the viewer (back to the chat).
            performGlobalAction(GLOBAL_ACTION_BACK);
        }
        showBlockedToast("Only the reel you opened");
    }

    // ---- DMs-only hours ----

    private boolean isDmsOnlyNow() {
        long now = SystemClock.uptimeMillis();
        if (now - lockCheckedAt >= LOCK_CHECK_MS) {
            lockCheckedAt = now;
            lockedNow = Prefs.isInstagramLockedNow(this);
        }
        return lockedNow;
    }

    private void enforceDmsOnly(AccessibilityNodeInfo root, List<Rect> hide) {
        // Cover every tab except Messages.
        boolean otherTabSelected = false;
        boolean tabBarShown = false;
        for (String id : NON_DM_TABS) {
            AccessibilityNodeInfo tab = firstVisible(root, id);
            if (tab == null) continue;
            tabBarShown = true;
            otherTabSelected |= tab.isSelected();
            addBounds(tab, hide);
        }
        // Catch any tab Instagram adds later that isn't in the list above.
        AccessibilityNodeInfo bar = firstVisible(root, ID_TAB_BAR);
        if (bar != null) {
            tabBarShown = true;
            for (int i = 0; i < bar.getChildCount(); i++) {
                AccessibilityNodeInfo tab = bar.getChild(i);
                if (tab == null || !tab.isVisibleToUser()) continue;
                String id = tab.getViewIdResourceName();
                if (id == null || !id.endsWith("_tab") || ID_DIRECT_TAB.equals(id)) continue;
                otherTabSelected |= tab.isSelected();
                addBounds(tab, hide);
            }
        }
        AccessibilityNodeInfo reelsFallback = findReelsTab(root);
        if (reelsFallback != null) {
            tabBarShown = true;
            otherTabSelected |= reelsFallback.isSelected();
            addBounds(reelsFallback, hide);
        }

        Screen screen = inspect(root);
        if (screen.storyViewer) {
            nudgeToDms(null, true);
            return;
        }
        if (tabBarShown) {
            AccessibilityNodeInfo dmTab = firstVisible(root, ID_DIRECT_TAB);
            boolean onDms = !otherTabSelected
                    && ((dmTab != null && dmTab.isSelected()) || screen.inbox);
            if (!onDms) nudgeToDms(dmTab, false);
        }
    }

    /** What kind of Instagram screen is showing, judged from the view ids on it. */
    private static final class Screen {
        boolean inbox;
        boolean storyViewer;
    }

    private Screen inspect(AccessibilityNodeInfo root) {
        Screen screen = new Screen();
        List<AccessibilityNodeInfo> stack = new ArrayList<>();
        stack.add(root);
        int seen = 0;
        while (!stack.isEmpty() && seen++ < MAX_NODES) {
            AccessibilityNodeInfo node = stack.remove(stack.size() - 1);
            if (node == null || !node.isVisibleToUser()) continue;
            String id = node.getViewIdResourceName();
            // The Messages tab's unread badge isn't the inbox either.
            if (ID_TAB_BAR.equals(id)) continue;
            if (id != null && id.startsWith(ID_PREFIX)) {
                String name = id.substring(ID_PREFIX.length());
                if (name.contains(STORY_VIEWER_ID_PART)) screen.storyViewer = true;
                // The home screen's DM button ("action_bar_inbox_button") isn't the inbox.
                if (name.contains(INBOX_ID_PART) && !name.startsWith("action_bar")) {
                    screen.inbox = true;
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) stack.add(node.getChild(i));
        }
        return screen;
    }

    /** Sends you back to the DM inbox: tap the Messages tab, press back, or open it by link. */
    private void nudgeToDms(AccessibilityNodeInfo dmTab, boolean pressBack) {
        long now = SystemClock.uptimeMillis();
        if (now - lastDmNudgeAt < DM_NUDGE_COOLDOWN_MS) return;
        lastDmNudgeAt = now;

        boolean done = false;
        if (pressBack) {
            done = performGlobalAction(GLOBAL_ACTION_BACK);
        } else if (dmTab != null) {
            done = dmTab.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        }
        if (!done) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, DM_INBOX_LINK)
                        .setPackage(INSTAGRAM)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (RuntimeException e) {
                performGlobalAction(GLOBAL_ACTION_HOME);
            }
        }

        int start = Prefs.scheduleStart(this);
        int end = Prefs.scheduleEnd(this);
        showBlockedToast(start == end
                ? "Only DMs today"
                : "Only DMs until " + MainActivity.formatTime(this, end));
    }

    // ---- Helpers ----

    private static AccessibilityNodeInfo firstVisible(AccessibilityNodeInfo root, String viewId) {
        for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByViewId(viewId)) {
            if (node.isVisibleToUser()) return node;
        }
        return null;
    }

    private static void addBounds(AccessibilityNodeInfo node, List<Rect> out) {
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        if (!r.isEmpty() && !out.contains(r)) out.add(r);
    }

    private void showBlockedToast(String message) {
        long now = SystemClock.uptimeMillis();
        if (now - lastToastAt > TOAST_COOLDOWN_MS) {
            lastToastAt = now;
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        }
    }

    // ---- Covers drawn over hidden tab buttons ----

    private int backgroundColor() {
        // Instagram follows the system dark mode by default: pure black or pure white bar.
        int night = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return night == Configuration.UI_MODE_NIGHT_YES ? Color.BLACK : Color.WHITE;
    }

    /** Shows exactly one cover per rectangle, reusing existing cover windows. */
    private void showCovers(List<Rect> rects) {
        if (windowManager == null) return;
        while (covers.size() > rects.size()) removeCover(covers.remove(covers.size() - 1));

        int color = backgroundColor();
        for (int i = 0; i < rects.size(); i++) {
            Rect bounds = rects.get(i);
            if (i < covers.size()) {
                View cover = covers.get(i);
                cover.setBackgroundColor(color);
                WindowManager.LayoutParams lp = (WindowManager.LayoutParams) cover.getLayoutParams();
                if (lp.x != bounds.left || lp.y != bounds.top
                        || lp.width != bounds.width() || lp.height != bounds.height()) {
                    lp.x = bounds.left;
                    lp.y = bounds.top;
                    lp.width = bounds.width();
                    lp.height = bounds.height();
                    try {
                        windowManager.updateViewLayout(cover, lp);
                    } catch (RuntimeException ignored) {
                    }
                }
                continue;
            }

            View cover = new View(this);
            // Clickable so taps on the hidden button are swallowed instead of reaching Instagram.
            cover.setClickable(true);
            cover.setLongClickable(true);
            cover.setBackgroundColor(color);

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    bounds.width(), bounds.height(),
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.OPAQUE);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = bounds.left;
            lp.y = bounds.top;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                lp.setFitInsetsTypes(0);
                lp.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                lp.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            try {
                windowManager.addView(cover, lp);
                covers.add(cover);
            } catch (RuntimeException ignored) {
                // Try again on the next scan.
                return;
            }
        }
    }

    private void removeCover(View cover) {
        try {
            windowManager.removeView(cover);
        } catch (RuntimeException ignored) {
        }
    }

    private void hideCovers() {
        if (windowManager != null) {
            for (View cover : covers) removeCover(cover);
        }
        covers.clear();
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
        lockCheckedAt = -LOCK_CHECK_MS; // Schedule may have changed; re-check right away.
        scheduleScan();
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        Prefs.get(this).unregisterOnSharedPreferenceChangeListener(this);
        handler.removeCallbacks(scanRunnable);
        hideCovers();
        super.onDestroy();
    }
}
