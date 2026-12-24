package com.mekromn.betterpicker;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public final class BetterPickerAccessibilityService extends AccessibilityService {
    private static final int IDLE = 0;
    private static final int WAIT_LOCATION = 1;
    private static final int FIND_ENTRY = 2;
    private static final int FIND_SORT_ENTRY = 3;
    private static final int FIND_MODIFIED = 4;
    private static final int APPLIED = 5;
    private static final int ABORTED = 6;

    private static final int LOCATION_UNKNOWN = 0;
    private static final int LOCATION_RECENTS = 1;
    private static final int LOCATION_NORMAL = 2;

    private static final long ACTION_WINDOW_MS = 5000;
    private static final int MAX_LOCATION_PROBES = 15;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private int phase = IDLE;
    private int generation;
    private int retryAttempt;
    private boolean retryScheduled;
    private int locationProbeAttempt;
    private boolean locationProbeScheduled;
    private long actionWindowStartedMs;
    private int exitMisses;

    private String documentsPackage;
    private String localizedRecents;
    private String documentsAppLabel;
    private String filesLabel;

    private long ownClickValidUntilMs;
    private long ownClickTimeMs;
    private String ownClickViewId;
    private String ownClickLabel;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        diag("SERVICE_CONNECTED");
        resetSession();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;

        CharSequence pkgCs = event.getPackageName();
        if (pkgCs == null) return;
        String pkg = pkgCs.toString();

        if (!isDocumentsUi(pkg)) return;

        if (phase == IDLE) {
            beginSession(pkg);
        }

        if (phase == APPLIED) return;

        if (phase == ABORTED) {
            if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                beginSession(pkg);
            }
            return;
        }

        if (isActionPhase(phase)
                && event.getEventType() == AccessibilityEvent.TYPE_VIEW_CLICKED
                && !isOurOwnClickEvent(event)) {
            diag("USER_CLICK -> reset action window");
            phase = WAIT_LOCATION;
            actionWindowStartedMs = 0;
            retryAttempt = 0;
            retryScheduled = false;
            evaluateLocation();
            return;
        }

        if (phase == WAIT_LOCATION) {
            evaluateLocation();
        } else {
            tryAdvanceSort();
        }
    }

    @Override
    public void onInterrupt() {
        diag("SERVICE_INTERRUPT");
        resetSession();
    }

    private void beginSession(String pkg) {
        generation++;
        phase = WAIT_LOCATION;
        retryAttempt = 0;
        retryScheduled = false;
        locationProbeAttempt = 0;
        locationProbeScheduled = false;
        actionWindowStartedMs = 0;
        exitMisses = 0;
        ownClickValidUntilMs = 0;
        ownClickTimeMs = 0;
        ownClickViewId = null;
        ownClickLabel = null;
        documentsPackage = pkg;
        loadDocumentsUiLabels(pkg);
        diag("BEGIN pkg=" + pkg + " recents=" + localizedRecents);
        handler.removeCallbacksAndMessages(null);
        scheduleSessionPresenceCheck(generation, 500);
        evaluateLocation();
    }

    private void evaluateLocation() {
        if (phase != WAIT_LOCATION) return;

        int location = detectCurrentLocation();
        if (location == LOCATION_RECENTS) {
            diag("LOCATION=RECENTS");
            locationProbeScheduled = false;
            locationProbeAttempt = 0;
            return;
        }

        if (location == LOCATION_NORMAL) {
            diag("LOCATION=NORMAL");
            armSortForCurrentLocation();
            return;
        }

        scheduleLocationProbe();
    }

    private void armSortForCurrentLocation() {
        if (phase != WAIT_LOCATION) return;
        phase = FIND_ENTRY;
        actionWindowStartedMs = SystemClock.uptimeMillis();
        retryAttempt = 0;
        retryScheduled = false;
        locationProbeScheduled = false;
        tryAdvanceSort();
    }

    private boolean actionWindowExpired() {
        return actionWindowStartedMs == 0
                || SystemClock.uptimeMillis() - actionWindowStartedMs > ACTION_WINDOW_MS;
    }

    private void tryAdvanceSort() {
        if (!isActionPhase(phase)) return;

        if (actionWindowExpired()) {
            diag("TIMEOUT phase=" + phase);
            abortForSession();
            return;
        }

        List<AccessibilityNodeInfo> roots = getDocumentsUiRoots();
        if (roots.isEmpty()) {
            scheduleRetry();
            return;
        }

        for (AccessibilityNodeInfo root : roots) {
            if (isAlreadyModifiedNewest(root)) {
                diag("ALREADY_MODIFIED");
                markApplied(false);
                return;
            }
        }

        if (phase == FIND_ENTRY) {
            // 1. Если меню уже открыто вручную и виден пункт "Сортировать..." — сразу туда
            AccessibilityNodeInfo openSort = null;
            for (AccessibilityNodeInfo root : roots) {
                openSort = findSortMenuEntry(root);
                if (openSort != null) break;
            }
            if (openSort != null) {
                if (clickNode(openSort)) {
                    diag("CLICK_SORT_ENTRY (already open) label=" + nodeLabel(openSort));
                    phase = FIND_MODIFIED;
                    retryAttempt = 0;
                    scheduleRetry();
                    return;
                }
            }

            // 2. Прямая кнопка сортировки
            AccessibilityNodeInfo directSort = null;
            for (AccessibilityNodeInfo root : roots) {
                directSort = firstById(root,
                        "com.google.android.documentsui:id/menu_sort",
                        "com.android.documentsui:id/menu_sort",
                        "com.google.android.documentsui:id/option_menu_sort",
                        "com.android.documentsui:id/option_menu_sort");
                if (directSort == null) {
                    directSort = findClickableDescContaining(root, "сортиров");
                }
                if (directSort != null) break;
            }
            if (clickNode(directSort)) {
                diag("CLICK_DIRECT_SORT label=" + nodeLabel(directSort));
                phase = FIND_MODIFIED;
                retryAttempt = 0;
                scheduleRetry();
                return;
            }

            // 3. Кнопка overflow (⋮)
            AccessibilityNodeInfo overflow = findOverflowButton(roots);
            if (clickNode(overflow)) {
                Rect b = new Rect();
                overflow.getBoundsInScreen(b);
                diag("CLICK_OVERFLOW id=" + overflow.getViewIdResourceName()
                        + " label=" + nodeLabel(overflow)
                        + " bounds=" + b.toShortString());
                phase = FIND_SORT_ENTRY;
                retryAttempt = 0;
                scheduleRetry();
                return;
            }

            diag("NO_OVERFLOW_FOUND");
            scheduleRetry();
            return;
        }

        if (phase == FIND_SORT_ENTRY) {
            AccessibilityNodeInfo sortEntry = null;
            for (AccessibilityNodeInfo root : roots) {
                sortEntry = findSortMenuEntry(root);
                if (sortEntry != null) break;
            }
            if (clickNode(sortEntry)) {
                diag("CLICK_SORT_ENTRY label=" + nodeLabel(sortEntry));
                phase = FIND_MODIFIED;
                retryAttempt = 0;
                scheduleRetry();
                return;
            }
            diag("NO_SORT_ENTRY_FOUND");
            scheduleRetry();
            return;
        }

        if (phase == FIND_MODIFIED) {
            AccessibilityNodeInfo modified = null;
            for (AccessibilityNodeInfo root : roots) {
                modified = findModifiedNewest(root);
                if (modified != null) break;
            }
            if (clickNode(modified)) {
                diag("CLICK_MODIFIED label=" + nodeLabel(modified));
                markApplied(true);
                return;
            }
            diag("NO_MODIFIED_FOUND");
            scheduleRetry();
        }
    }

    private AccessibilityNodeInfo findOverflowButton(List<AccessibilityNodeInfo> roots) {
        for (AccessibilityNodeInfo root : roots) {
            AccessibilityNodeInfo n = firstById(root,
                    "com.google.android.documentsui:id/action_menu_overflow",
                    "com.android.documentsui:id/action_menu_overflow",
                    "com.google.android.documentsui:id/menu_overflow",
                    "com.android.documentsui:id/menu_overflow",
                    "android:id/action_menu_overflow");
            if (n != null) return n;
        }

        String[] exact = {
                "More options", "More options button", "Overflow",
                "Дополнительные параметры", "Доп. параметры", "Дополнительно",
                "Больше параметров", "Другие параметры", "Больше",
                "Ещё", "Еще", "Меню", "Параметры", "Опции", "Показать меню"
        };
        for (AccessibilityNodeInfo root : roots) {
            AccessibilityNodeInfo n = findExact(root, exact);
            if (n != null && isIconLike(n)) return n;
        }

        for (AccessibilityNodeInfo root : roots) {
            AccessibilityNodeInfo n = findClickableDescContaining(root,
                    "дополнительн", "больше параметр", "другие параметр",
                    "показать меню", "more option", "overflow");
            if (n != null && isIconLike(n)) return n;
        }

        PrimaryWindow primary = getPrimaryDocumentsUiWindow();
        if (primary != null && primary.root != null) {
            return findTopRightOverflow(primary.root);
        }
        return null;
    }

    private static boolean isIconLike(AccessibilityNodeInfo node) {
        if (node == null) return false;
        CharSequence text = node.getText();
        return text == null || text.length() == 0;
    }

    private AccessibilityNodeInfo findSortMenuEntry(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo n = findExact(root,
                "Sort by...", "Sort by…", "Sort by",
                "Сортировать...", "Сортировать…", "Сортировать", "Сортировка",
                "Сортировать по...", "Сортировать по…", "Сортировать по");
        if (n != null) return n;
        n = firstById(root,
                "com.google.android.documentsui:id/menu_sort",
                "com.android.documentsui:id/menu_sort",
                "com.google.android.documentsui:id/option_menu_sort",
                "com.android.documentsui:id/option_menu_sort");
        if (n != null) return n;
        return findClickableContaining(root, "сортировать");
    }

    private AccessibilityNodeInfo findTopRightOverflow(AccessibilityNodeInfo root) {
        Rect rootRect = new Rect();
        root.getBoundsInScreen(rootRect);
        if (rootRect.width() <= 0 || rootRect.height() <= 0) return null;

        int maxBottom = rootRect.top + (int) (rootRect.height() * 0.13);
        int minRight = rootRect.left + (int) (rootRect.width() * 0.80);
        int maxWidth = (int) (rootRect.width() * 0.25);
        int maxHeight = (int) (rootRect.height() * 0.09);

        List<AccessibilityNodeInfo> candidates = new ArrayList<>();
        collectTopRightClickable(root, rootRect, maxBottom, minRight,
                maxWidth, maxHeight, candidates);

        AccessibilityNodeInfo best = null;
        int bestScore = Integer.MIN_VALUE;
        for (AccessibilityNodeInfo c : candidates) {
            Rect r = new Rect();
            c.getBoundsInScreen(r);
            boolean noText = c.getText() == null || c.getText().length() == 0;
            int score = (noText ? 10000 : 0) + r.right - r.top;
            if (score > bestScore) {
                bestScore = score;
                best = c;
            }
        }
        return best;
    }

    private void collectTopRightClickable(
            AccessibilityNodeInfo node,
            Rect rootRect,
            int maxBottom,
            int minRight,
            int maxWidth,
            int maxHeight,
            List<AccessibilityNodeInfo> out) {
        if (node == null) return;
        Rect r = new Rect();
        node.getBoundsInScreen(r);

        boolean noText = node.getText() == null || node.getText().length() == 0;
        if (node.isClickable() && node.isVisibleToUser() && node.isEnabled()
                && noText
                && r.top >= rootRect.top
                && r.bottom <= maxBottom
                && r.right >= minRight
                && r.right <= rootRect.right + 10
                && r.width() > 0 && r.height() > 0
                && r.width() <= maxWidth
                && r.height() <= maxHeight) {
            out.add(node);
        }

        for (int i = 0; i < node.getChildCount(); i++) {
            collectTopRightClickable(node.getChild(i), rootRect, maxBottom,
                    minRight, maxWidth, maxHeight, out);
        }
    }

    private List<AccessibilityNodeInfo> getDocumentsUiRoots() {
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo window : windows) {
                    if (window == null) continue;
                    AccessibilityNodeInfo root = window.getRoot();
                    if (root != null && isDocumentsUiRoot(root)) {
                        roots.add(root);
                    }
                }
            }
        } catch (RuntimeException ignored) { }

        AccessibilityNodeInfo active = getRootInActiveWindow();
        if (active != null && isDocumentsUiRoot(active)) {
            boolean exists = false;
            for (AccessibilityNodeInfo root : roots) {
                if (root.equals(active)) {
                    exists = true;
                    break;
                }
            }
            if (!exists) roots.add(0, active);
        }
        return roots;
    }

    private static boolean isDocumentsUiRoot(AccessibilityNodeInfo root) {
        if (root == null) return false;
        CharSequence pkg = root.getPackageName();
        return pkg != null && isDocumentsUi(pkg.toString());
    }

    private int detectCurrentLocation() {
        PrimaryWindow primary = getPrimaryDocumentsUiWindow();
        if (primary == null) return LOCATION_UNKNOWN;

        String title = "";
        if (primary.root != null) {
            title = clean(readToolbarTitle(primary.root));
        }
        if (title.isEmpty()) {
            title = clean(primary.title);
        }
        if (title.isEmpty()) return LOCATION_UNKNOWN;

        if (isRecentsTitle(title)) return LOCATION_RECENTS;

        if (isGenericDocumentsTitle(title)) {
            if (primary.root != null) {
                String sub = clean(readSubtitle(primary.root));
                if (!sub.isEmpty()) {
                    if (isRecentsTitle(sub)) return LOCATION_RECENTS;
                    if (!isGenericDocumentsTitle(sub)) return LOCATION_NORMAL;
                }
                if (treeHasLocationHint(primary.root)) return LOCATION_NORMAL;
            }
            return LOCATION_UNKNOWN;
        }

        return LOCATION_NORMAL;
    }

    private boolean isRecentsTitle(String title) {
        String value = normalize(title);
        if (value.equals("recent") || value.equals("recents")
                || value.equals("недавние") || value.equals("последние")
                || value.equals("недавно")) {
            return true;
        }
        return localizedRecents != null && value.equals(normalize(localizedRecents));
    }

    private boolean isGenericDocumentsTitle(String title) {
        String value = normalize(title);
        if (value.isEmpty()) return true;
        if (documentsAppLabel != null && value.equals(normalize(documentsAppLabel))) return true;
        if (filesLabel != null && value.equals(normalize(filesLabel))) return true;
        return value.equals("files") || value.equals("documents")
                || value.equals("файлы") || value.equals("документы");
    }

    private String readToolbarTitle(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo node = firstVisibleById(root,
                "android:id/action_bar_title",
                "com.google.android.documentsui:id/action_bar_title",
                "com.android.documentsui:id/action_bar_title",
                "com.google.android.documentsui:id/toolbar_title",
                "com.android.documentsui:id/toolbar_title",
                "com.google.android.documentsui:id/title",
                "com.android.documentsui:id/title",
                "com.google.android.documentsui:id/directory_title",
                "com.android.documentsui:id/directory_title");
        if (node == null) return "";
        CharSequence text = node.getText();
        return text == null ? "" : text.toString();
    }

    private String readSubtitle(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo node = firstVisibleById(root,
                "com.google.android.documentsui:id/subtitle",
                "com.android.documentsui:id/subtitle",
                "com.google.android.documentsui:id/breadcrumb",
                "com.android.documentsui:id/breadcrumb",
                "com.google.android.documentsui:id/directory_subtitle",
                "com.android.documentsui:id/directory_subtitle");
        if (node == null) return "";
        CharSequence text = node.getText();
        return text == null ? "" : text.toString();
    }

    private static boolean treeHasLocationHint(AccessibilityNodeInfo root) {
        if (root == null) return false;
        String label = normalize((root.getText() == null ? "" : root.getText().toString())
                + " " + (root.getContentDescription() == null
                ? "" : root.getContentDescription().toString()));
        if (label.contains("на устройстве")
                || label.contains("on device")
                || label.contains("внутренняя память")
                || label.contains("internal storage")
                || label.contains("sd-карта")
                || label.contains("sd card")) {
            return true;
        }
        for (int i = 0; i < root.getChildCount(); i++) {
            if (treeHasLocationHint(root.getChild(i))) return true;
        }
        return false;
    }

    private PrimaryWindow getPrimaryDocumentsUiWindow() {
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows == null) return null;

            PrimaryWindow best = null;
            long bestArea = -1;
            Rect bounds = new Rect();
            for (AccessibilityWindowInfo window : windows) {
                if (window == null) continue;
                AccessibilityNodeInfo root = window.getRoot();
                if (root == null) continue;
                CharSequence pkg = root.getPackageName();
                if (pkg == null || !isDocumentsUi(pkg.toString())) continue;

                window.getBoundsInScreen(bounds);
                long area = Math.max(0, bounds.width()) * (long) Math.max(0, bounds.height());
                if (area > bestArea) {
                    CharSequence title = window.getTitle();
                    best = new PrimaryWindow(root, title == null ? "" : title.toString());
                    bestArea = area;
                }
            }
            return best;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private AccessibilityNodeInfo findModifiedNewest(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo node = findExact(root,
                "Modified (newest first)",
                "изменениям (с новых)",
                "Изменениям (с новых)",
                "По дате изменения (сначала новые)",
                "Дата изменения (сначала новые)",
                "Сначала новые");
        if (node != null) return node;

        node = findClickableContaining(root, "изменениям (с новых)");
        if (node != null) return node;

        node = firstById(root,
                "com.google.android.documentsui:id/menu_sort_date",
                "com.android.documentsui:id/menu_sort_date");
        if (node != null) return node;

        return findExact(root,
                "By date modified", "Date modified",
                "По дате изменения", "Дата изменения");
    }

    private boolean isAlreadyModifiedNewest(AccessibilityNodeInfo root) {
        return treeContains(root,
                "Sorted by Modified (newest first)",
                "Sorted by By date modified",
                "Сортировка: по дате изменения (сначала новые)",
                "Сортировка: изменениям (с новых)",
                "Упорядочено по дате изменения (сначала новые)");
    }

    private void markApplied(boolean changed) {
        phase = APPLIED;
        retryAttempt = 0;
        retryScheduled = false;
        locationProbeScheduled = false;
        actionWindowStartedMs = 0;
        clearOwnClickMarker();
        diag("APPLIED changed=" + changed);

        if (changed) {
            getSharedPreferences("runtime", MODE_PRIVATE)
                    .edit()
                    .putLong("last_success_ms", System.currentTimeMillis())
                    .apply();
        }
    }

    private void abortForSession() {
        phase = ABORTED;
        retryAttempt = 0;
        retryScheduled = false;
        locationProbeScheduled = false;
        actionWindowStartedMs = 0;
        clearOwnClickMarker();
        diag("ABORTED");
    }

    private void scheduleLocationProbe() {
        if (phase != WAIT_LOCATION || locationProbeScheduled
                || locationProbeAttempt >= MAX_LOCATION_PROBES) return;
        final int expectedGeneration = generation;
        final long delayMs = locationProbeDelay(locationProbeAttempt++);
        locationProbeScheduled = true;
        handler.postDelayed(() -> {
            if (generation != expectedGeneration || phase != WAIT_LOCATION) return;
            locationProbeScheduled = false;
            evaluateLocation();
        }, delayMs);
    }

    private static long locationProbeDelay(int attempt) {
        switch (attempt) {
            case 0: return 8;
            case 1: return 14;
            case 2: return 24;
            case 3: return 40;
            case 4: return 64;
            case 5: return 96;
            case 6: return 144;
            case 7: return 220;
            case 8: return 320;
            case 9: return 450;
            default: return 600;
        }
    }

    private void scheduleRetry() {
        if (!isActionPhase(phase) || retryScheduled) return;
        if (actionWindowExpired()) {
            abortForSession();
            return;
        }

        final int expectedGeneration = generation;
        final long delayMs = retryDelay(retryAttempt);
        retryScheduled = true;
        handler.postDelayed(() -> {
            if (generation != expectedGeneration) return;
            retryScheduled = false;
            retryAttempt++;
            if (isActionPhase(phase)) tryAdvanceSort();
        }, delayMs);
    }

    private static long retryDelay(int attempt) {
        switch (attempt) {
            case 0: return 6;
            case 1: return 10;
            case 2: return 14;
            case 3: return 20;
            case 4: return 28;
            case 5: return 40;
            case 6: return 56;
            case 7: return 80;
            case 8: return 112;
            case 9: return 160;
            default: return 220;
        }
    }

    private void scheduleSessionPresenceCheck(int expectedGeneration, long delayMs) {
        handler.postDelayed(() -> {
            if (generation != expectedGeneration || phase == IDLE) return;

            if (isDocumentsUiWindowPresent()) {
                exitMisses = 0;
                scheduleSessionPresenceCheck(expectedGeneration, 450);
            } else {
                exitMisses++;
                if (exitMisses >= 2) {
                    diag("SESSION_END");
                    resetSession();
                } else {
                    scheduleSessionPresenceCheck(expectedGeneration, 120);
                }
            }
        }, delayMs);
    }

    private boolean isDocumentsUiWindowPresent() {
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows == null) return false;
            for (AccessibilityWindowInfo window : windows) {
                if (window == null) continue;
                AccessibilityNodeInfo root = window.getRoot();
                if (root == null) continue;
                CharSequence pkg = root.getPackageName();
                if (pkg != null && isDocumentsUi(pkg.toString())) return true;
            }
        } catch (RuntimeException ignored) { }
        return false;
    }

    private boolean clickNode(AccessibilityNodeInfo node) {
        if (node == null || !node.isVisibleToUser() || !node.isEnabled()) return false;

        ownClickViewId = node.getViewIdResourceName();
        ownClickLabel = nodeLabel(node);
        ownClickTimeMs = SystemClock.uptimeMillis();
        ownClickValidUntilMs = ownClickTimeMs + 1000;
        boolean clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        if (!clicked) clearOwnClickMarker();
        return clicked;
    }

    private boolean isOurOwnClickEvent(AccessibilityEvent event) {
        long now = SystemClock.uptimeMillis();
        if (now > ownClickValidUntilMs) return false;

        AccessibilityNodeInfo source = event.getSource();
        if (source == null) {
            // Синтетический клик по узлу без текста/ID: игнорируем короткое эхо-событие
            if (now - ownClickTimeMs < 400) {
                clearOwnClickMarker();
                return true;
            }
            return false;
        }

        AccessibilityNodeInfo current = source;
        for (int i = 0; current != null && i < 4; i++) {
            String sourceId = current.getViewIdResourceName();
            if (ownClickViewId != null && ownClickViewId.equals(sourceId)) {
                clearOwnClickMarker();
                return true;
            }

            String sourceLabel = nodeLabel(current);
            if (ownClickLabel != null && !ownClickLabel.isEmpty()
                    && normalize(ownClickLabel).equals(normalize(sourceLabel))) {
                clearOwnClickMarker();
                return true;
            }
            current = current.getParent();
        }

        if (ownClickViewId == null
                && (ownClickLabel == null || ownClickLabel.isEmpty())
                && now - ownClickTimeMs < 400) {
            clearOwnClickMarker();
            return true;
        }
        return false;
    }

    private void clearOwnClickMarker() {
        ownClickValidUntilMs = 0;
        ownClickTimeMs = 0;
        ownClickViewId = null;
        ownClickLabel = null;
    }

    private void loadDocumentsUiLabels(String pkg) {
        documentsPackage = pkg;
        localizedRecents = resourceString(pkg, "root_recent");
        filesLabel = resourceString(pkg, "files_label");
        try {
            ApplicationInfo info = getPackageManager().getApplicationInfo(pkg, 0);
            CharSequence label = getPackageManager().getApplicationLabel(info);
            documentsAppLabel = label == null ? null : label.toString();
        } catch (Exception ignored) {
            documentsAppLabel = null;
        }
    }

    private String resourceString(String pkg, String name) {
        try {
            Context packageContext = createPackageContext(pkg, 0);
            int id = packageContext.getResources().getIdentifier(name, "string", pkg);
            return id == 0 ? null : packageContext.getString(id);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isActionPhase(int value) {
        return value == FIND_ENTRY || value == FIND_SORT_ENTRY || value == FIND_MODIFIED;
    }

    private static boolean isDocumentsUi(String pkg) {
        return "com.google.android.documentsui".equals(pkg)
                || "com.android.documentsui".equals(pkg)
                || pkg.endsWith(".documentsui");
    }

    private static AccessibilityNodeInfo firstById(
            AccessibilityNodeInfo root, String... ids) {
        if (root == null) return null;
        for (String id : ids) {
            try {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (nodes == null) continue;
                for (AccessibilityNodeInfo node : nodes) {
                    if (node != null && node.isVisibleToUser() && node.isEnabled()) {
                        AccessibilityNodeInfo clickable = clickableAncestor(node);
                        if (clickable != null && clickable.isVisibleToUser()) return clickable;
                    }
                }
            } catch (RuntimeException ignored) { }
        }
        return null;
    }

    private static AccessibilityNodeInfo firstVisibleById(
            AccessibilityNodeInfo root, String... ids) {
        if (root == null) return null;
        for (String id : ids) {
            try {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (nodes == null) continue;
                for (AccessibilityNodeInfo node : nodes) {
                    if (node != null && node.isVisibleToUser()) return node;
                }
            } catch (RuntimeException ignored) { }
        }
        return null;
    }

    private static AccessibilityNodeInfo findExact(
            AccessibilityNodeInfo root, String... labels) {
        if (root == null) return null;

        if (matchesAnyLabel(root, labels)) {
            AccessibilityNodeInfo clickable = clickableAncestor(root);
            if (clickable != null && clickable.isVisibleToUser()) return clickable;
        }

        for (int i = 0; i < root.getChildCount(); i++) {
            AccessibilityNodeInfo hit = findExact(root.getChild(i), labels);
            if (hit != null) return hit;
        }
        return null;
    }

    private static AccessibilityNodeInfo findClickableContaining(
            AccessibilityNodeInfo root, String needle) {
        if (root == null) return null;
        String normNeedle = normalize(needle);
        String hay = normalize((root.getText() == null ? "" : root.getText().toString())
                + " " + (root.getContentDescription() == null
                ? "" : root.getContentDescription().toString()));
        if (!normNeedle.isEmpty() && hay.contains(normNeedle)) {
            AccessibilityNodeInfo clickable = clickableAncestor(root);
            if (clickable != null && clickable.isVisibleToUser()) return clickable;
        }
        for (int i = 0; i < root.getChildCount(); i++) {
            AccessibilityNodeInfo hit = findClickableContaining(root.getChild(i), needle);
            if (hit != null) return hit;
        }
        return null;
    }

    private static AccessibilityNodeInfo findClickableDescContaining(
            AccessibilityNodeInfo root, String... needles) {
        if (root == null) return null;

        CharSequence desc = root.getContentDescription();
        String normDesc = normalize(desc == null ? "" : desc.toString());
        if (!normDesc.isEmpty()) {
            for (String needle : needles) {
                String n = normalize(needle);
                if (!n.isEmpty() && normDesc.contains(n)) {
                    AccessibilityNodeInfo clickable = clickableAncestor(root);
                    if (clickable != null && clickable.isVisibleToUser()) return clickable;
                }
            }
        }

        for (int i = 0; i < root.getChildCount(); i++) {
            AccessibilityNodeInfo hit = findClickableDescContaining(root.getChild(i), needles);
            if (hit != null) return hit;
        }
        return null;
    }

    private static boolean matchesAnyLabel(AccessibilityNodeInfo node, String... labels) {
        if (node == null) return false;
        String text = normalize(node.getText() == null ? "" : node.getText().toString());
        String desc = normalize(node.getContentDescription() == null
                ? "" : node.getContentDescription().toString());
        for (String label : labels) {
            String norm = normalize(label);
            if (norm.isEmpty()) continue;
            if (text.equals(norm) || desc.equals(norm)) return true;
        }
        return false;
    }

    private static boolean treeContains(AccessibilityNodeInfo root, String... needles) {
        if (root == null) return false;
        String hay = normalize((root.getText() == null ? "" : root.getText().toString())
                + " " + (root.getContentDescription() == null
                ? "" : root.getContentDescription().toString()));
        for (String needle : needles) {
            String norm = normalize(needle);
            if (!norm.isEmpty() && hay.contains(norm)) return true;
        }
        for (int i = 0; i < root.getChildCount(); i++) {
            if (treeContains(root.getChild(i), needles)) return true;
        }
        return false;
    }

    private static AccessibilityNodeInfo clickableAncestor(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo current = node;
        for (int i = 0; current != null && i < 10; i++) {
            if (current.isClickable() && current.isEnabled()) return current;
            current = current.getParent();
        }
        return null;
    }

    private static String nodeLabel(AccessibilityNodeInfo node) {
        if (node == null) return "";
        CharSequence text = node.getText();
        if (text != null && text.length() > 0) return text.toString();
        CharSequence desc = node.getContentDescription();
        return desc == null ? "" : desc.toString();
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    private static String normalize(String value) {
        if (value == null) return "";
        String s = clean(value)
                .replace('\u00A0', ' ')
                .replace("\u2026", "...");
        s = s.toLowerCase(Locale.ROOT);
        return s.replaceAll("\\s+", " ");
    }

    private void diag(String msg) {
        try {
            SharedPreferences sp = getSharedPreferences("runtime", MODE_PRIVATE);
            String old = sp.getString("diag_log", "");
            String time = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
            String neu = old + time + " " + msg + "\n";
            if (neu.length() > 5000) {
                neu = neu.substring(neu.length() - 5000);
            }
            sp.edit().putString("diag_log", neu).apply();
        } catch (Exception ignored) { }
    }

    private void resetSession() {
        phase = IDLE;
        retryAttempt = 0;
        retryScheduled = false;
        locationProbeAttempt = 0;
        locationProbeScheduled = false;
        actionWindowStartedMs = 0;
        exitMisses = 0;
        documentsPackage = null;
        localizedRecents = null;
        documentsAppLabel = null;
        filesLabel = null;
        clearOwnClickMarker();
        generation++;
        handler.removeCallbacksAndMessages(null);
    }

    private static final class PrimaryWindow {
        final AccessibilityNodeInfo root;
        final String title;

        PrimaryWindow(AccessibilityNodeInfo root, String title) {
            this.root = root;
            this.title = title;
        }
    }
}
