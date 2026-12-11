package com.termux.window.control;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.annotation.NonNull;

import com.termux.shared.logger.Logger;
import com.termux.window.TermuxFloatService;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * AccessibilityService embedded directly inside Termux:Float so local Termux / agy
 * sessions can capture screenshots, inspect UI nodes, and dispatch tap/swipe/type gestures
 * without root, ADB, or any extra companion app.
 */
public class DeviceControlAccessibilityService extends AccessibilityService {

    private static final String LOG_TAG = "TermuxFloatControl";
    public static final int DEFAULT_PORT = 4790;

    private static volatile DeviceControlAccessibilityService sInstance;

    private LocalControlServer mServer;
    private volatile String mLastPackageName = "";

    public static DeviceControlAccessibilityService getInstance() {
        return sInstance;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        Logger.logInfo(LOG_TAG, "DeviceControlAccessibilityService connected");

        if (mServer != null) {
            mServer.stop();
        }
        mServer = new LocalControlServer(this, DEFAULT_PORT);
        mServer.start();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getPackageName() == null) return;
        String pkg = event.getPackageName().toString();
        if (!pkg.isEmpty() && !pkg.equals(getPackageName())) {
            mLastPackageName = pkg;
        }
    }

    @Override
    public void onInterrupt() {
        Logger.logWarn(LOG_TAG, "DeviceControlAccessibilityService interrupted");
    }

    @Override
    public boolean onUnbind(Intent intent) {
        stopServer();
        if (sInstance == this) sInstance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        stopServer();
        if (sInstance == this) sInstance = null;
        super.onDestroy();
    }

    private void stopServer() {
        if (mServer != null) {
            mServer.stop();
            mServer = null;
        }
    }

    public int[] getScreenSize() {
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm == null) return new int[]{1080, 2400};

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Rect bounds = wm.getCurrentWindowMetrics().getBounds();
            return new int[]{Math.max(1, bounds.width()), Math.max(1, bounds.height())};
        } else {
            Point p = new Point();
            wm.getDefaultDisplay().getRealSize(p);
            return new int[]{Math.max(1, p.x), Math.max(1, p.y)};
        }
    }

    public String getCurrentPackageName() {
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
            if (root != null && root.getPackageName() != null) {
                String pkg = root.getPackageName().toString();
                if (!pkg.isEmpty()) return pkg;
            }
        } catch (Exception ignored) {
        } finally {
            if (root != null) {
                try {
                    root.recycle();
                } catch (Exception ignored) {
                }
            }
        }
        return mLastPackageName;
    }

    public float toPixelX(double value, boolean normalized, int screenWidth) {
        float px = normalized ? (float) ((clamp(value, 0, 1000) / 1000.0) * screenWidth) : (float) value;
        return Math.max(1f, Math.min(screenWidth - 1f, px));
    }

    public float toPixelY(double value, boolean normalized, int screenHeight) {
        float py = normalized ? (float) ((clamp(value, 0, 1000) / 1000.0) * screenHeight) : (float) value;
        return Math.max(1f, Math.min(screenHeight - 1f, py));
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    public static class ScreenshotPayload {
        public final boolean ok;
        public final String error;
        public final byte[] bytes;
        public final String mimeType;
        public final int width;
        public final int height;
        public final int screenWidth;
        public final int screenHeight;
        public final String currentPackage;
        public final String savedPath;

        private ScreenshotPayload(boolean ok, String error, byte[] bytes, String mimeType,
                                  int width, int height, int screenWidth, int screenHeight,
                                  String currentPackage, String savedPath) {
            this.ok = ok;
            this.error = error;
            this.bytes = bytes;
            this.mimeType = mimeType;
            this.width = width;
            this.height = height;
            this.screenWidth = screenWidth;
            this.screenHeight = screenHeight;
            this.currentPackage = currentPackage;
            this.savedPath = savedPath;
        }

        static ScreenshotPayload fail(String error, int sw, int sh, String pkg) {
            return new ScreenshotPayload(false, error, null, null, 0, 0, sw, sh, pkg, null);
        }
    }

    public ScreenshotPayload captureScreenshot(int maxWidth, int quality, boolean png,
                                               boolean hideFloat, String savePath) {
        int[] size = getScreenSize();
        int sw = size[0];
        int sh = size[1];

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ScreenshotPayload.fail("takeScreenshot requires Android 11+ (API 30)", sw, sh, getCurrentPackageName());
        }

        boolean didHide = false;
        try {
            if (hideFloat && TermuxFloatService.isFloatCurrentlyVisible()) {
                TermuxFloatService.setTemporarilyHiddenSync(true, 300);
                didHide = true;
                Thread.sleep(140);
            }

            String currentPkg = getCurrentPackageName();
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<byte[]> bytesRef = new AtomicReference<>();
            AtomicReference<String> errorRef = new AtomicReference<>();
            int[] outDims = new int[2];

            int clampedQuality = Math.max(1, Math.min(100, quality));
            Bitmap.CompressFormat format = png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG;
            String mimeType = png ? "image/png" : "image/jpeg";

            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                @Override
                public void onSuccess(@NonNull ScreenshotResult screenshot) {
                    HardwareBuffer hb = screenshot.getHardwareBuffer();
                    try {
                        Bitmap hwBmp = Bitmap.wrapHardwareBuffer(hb, screenshot.getColorSpace());
                        if (hwBmp == null) {
                            errorRef.set("Failed to wrap screenshot hardware buffer");
                            return;
                        }
                        Bitmap swBmp = hwBmp.copy(Bitmap.Config.ARGB_8888, false);
                        hwBmp.recycle();
                        if (swBmp == null) {
                            errorRef.set("Failed to copy screenshot bitmap");
                            return;
                        }

                        Bitmap finalBmp = swBmp;
                        if (maxWidth > 0 && swBmp.getWidth() > maxWidth) {
                            int targetH = Math.max(1, Math.round(((float) swBmp.getHeight() / swBmp.getWidth()) * maxWidth));
                            finalBmp = Bitmap.createScaledBitmap(swBmp, maxWidth, targetH, true);
                            if (finalBmp != swBmp) swBmp.recycle();
                        }

                        outDims[0] = finalBmp.getWidth();
                        outDims[1] = finalBmp.getHeight();
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        finalBmp.compress(format, clampedQuality, baos);
                        finalBmp.recycle();
                        bytesRef.set(baos.toByteArray());
                    } catch (Exception e) {
                        errorRef.set("Screenshot encoding error: " + e.getMessage());
                    } finally {
                        try {
                            hb.close();
                        } catch (Exception ignored) {
                        }
                        latch.countDown();
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    errorRef.set("Screenshot failed (errorCode=" + errorCode + ")");
                    latch.countDown();
                }
            });

            if (!latch.await(6, TimeUnit.SECONDS)) {
                return ScreenshotPayload.fail("Screenshot timed out", sw, sh, currentPkg);
            }

            byte[] imageBytes = bytesRef.get();
            if (imageBytes == null || imageBytes.length == 0) {
                String err = errorRef.get();
                return ScreenshotPayload.fail(err != null ? err : "Empty screenshot (secure screen?)", sw, sh, currentPkg);
            }

            String writtenPath = null;
            if (savePath != null && !savePath.trim().isEmpty()) {
                File outFile = new File(savePath.trim());
                File parent = outFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    fos.write(imageBytes);
                }
                writtenPath = outFile.getAbsolutePath();
            }

            return new ScreenshotPayload(true, null, imageBytes, mimeType,
                    outDims[0], outDims[1], sw, sh, currentPkg, writtenPath);
        } catch (Exception e) {
            return ScreenshotPayload.fail("Screenshot exception: " + e.getMessage(), sw, sh, getCurrentPackageName());
        } finally {
            if (didHide) {
                TermuxFloatService.setTemporarilyHiddenSync(false, 300);
            }
        }
    }

    public JSONObject dumpUiNodes(int maxNodes, boolean includeUnlabeled) throws Exception {
        int[] size = getScreenSize();
        int sw = size[0];
        int sh = size[1];
        int limit = Math.max(1, Math.min(300, maxNodes));

        JSONArray nodes = new JSONArray();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        String pkg = mLastPackageName;
        if (root != null) {
            if (root.getPackageName() != null && !root.getPackageName().toString().isEmpty()) {
                pkg = root.getPackageName().toString();
            }
            try {
                Rect rect = new Rect();
                walkNodes(root, nodes, limit, includeUnlabeled, sw, sh, rect);
            } finally {
                try {
                    root.recycle();
                } catch (Exception ignored) {
                }
            }
        }

        return new JSONObject()
                .put("ok", true)
                .put("screenWidth", sw)
                .put("screenHeight", sh)
                .put("currentPackage", pkg)
                .put("count", nodes.length())
                .put("nodes", nodes);
    }

    private void walkNodes(AccessibilityNodeInfo node, JSONArray results, int limit,
                           boolean includeUnlabeled, int sw, int sh, Rect rect) throws Exception {
        if (node == null || results.length() >= limit) return;

        if (node.isVisibleToUser()) {
            String text = node.getText() != null ? node.getText().toString().trim() : "";
            String desc = node.getContentDescription() != null ? node.getContentDescription().toString().trim() : "";
            String viewId = node.getViewIdResourceName() != null ? node.getViewIdResourceName() : "";
            String cls = node.getClassName() != null ? node.getClassName().toString() : "";
            boolean clickable = node.isClickable();
            boolean editable = node.isEditable();
            boolean scrollable = node.isScrollable();

            boolean hasContent = !text.isEmpty() || !desc.isEmpty() || editable;
            if (hasContent || (includeUnlabeled && (clickable || scrollable))) {
                node.getBoundsInScreen(rect);
                if (rect.width() > 4 && rect.height() > 4 && rect.right > 0 && rect.bottom > 0) {
                    int px = (rect.left + rect.right) / 2;
                    int py = (rect.top + rect.bottom) / 2;
                    int cx = Math.max(0, Math.min(1000, Math.round(((float) px / sw) * 1000f)));
                    int cy = Math.max(0, Math.min(1000, Math.round(((float) py / sh) * 1000f)));

                    JSONArray bounds = new JSONArray()
                            .put(rect.left).put(rect.top).put(rect.right).put(rect.bottom);

                    results.put(new JSONObject()
                            .put("id", results.length() + 1)
                            .put("text", text.length() > 120 ? text.substring(0, 120) : text)
                            .put("desc", desc.length() > 120 ? desc.substring(0, 120) : desc)
                            .put("viewId", viewId)
                            .put("className", cls)
                            .put("clickable", clickable)
                            .put("editable", editable)
                            .put("scrollable", scrollable)
                            .put("cx", cx)
                            .put("cy", cy)
                            .put("px", px)
                            .put("py", py)
                            .put("bounds", bounds));
                }
            }
        }

        int count = Math.min(node.getChildCount(), 60);
        for (int i = 0; i < count; i++) {
            if (results.length() >= limit) break;
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                try {
                    walkNodes(child, results, limit, includeUnlabeled, sw, sh, rect);
                } finally {
                    try {
                        child.recycle();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    public boolean performTap(float px, float py, long durationMs, Boolean hideFloatOverride, boolean showIndicator) {
        long dur = Math.max(20L, Math.min(5000L, durationMs));
        boolean shouldHide = hideFloatOverride != null
                ? hideFloatOverride
                : TermuxFloatService.doesFloatCoverPoint(px, py);

        boolean didHide = false;
        try {
            if (shouldHide && TermuxFloatService.isFloatCurrentlyVisible()) {
                TermuxFloatService.setTemporarilyHiddenSync(true, 250);
                didHide = true;
                Thread.sleep(60);
            }
            if (showIndicator) {
                GestureIndicatorView.show(this, px, py, null, null);
            }
            Path path = new Path();
            path.moveTo(px, py);
            GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(path, 0, dur);
            return dispatchGestureSync(new GestureDescription.Builder().addStroke(stroke).build(), dur + 3000L);
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "performTap failed", e);
            return false;
        } finally {
            if (didHide) {
                TermuxFloatService.setTemporarilyHiddenSync(false, 250);
            }
        }
    }

    public boolean performSwipe(float x1, float y1, float x2, float y2, long durationMs,
                                Boolean hideFloatOverride, boolean showIndicator) {
        long dur = Math.max(50L, Math.min(5000L, durationMs));
        boolean shouldHide = hideFloatOverride != null
                ? hideFloatOverride
                : (TermuxFloatService.doesFloatCoverPoint(x1, y1) || TermuxFloatService.doesFloatCoverPoint(x2, y2));

        boolean didHide = false;
        try {
            if (shouldHide && TermuxFloatService.isFloatCurrentlyVisible()) {
                TermuxFloatService.setTemporarilyHiddenSync(true, 250);
                didHide = true;
                Thread.sleep(60);
            }
            if (showIndicator) {
                GestureIndicatorView.show(this, x1, y1, x2, y2);
            }
            Path path = new Path();
            path.moveTo(x1, y1);
            path.lineTo(x2, y2);
            GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(path, 0, dur);
            return dispatchGestureSync(new GestureDescription.Builder().addStroke(stroke).build(), dur + 3000L);
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "performSwipe failed", e);
            return false;
        } finally {
            if (didHide) {
                TermuxFloatService.setTemporarilyHiddenSync(false, 250);
            }
        }
    }

    private boolean dispatchGestureSync(GestureDescription gesture, long timeoutMs) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean completed = new AtomicBoolean(false);
        boolean dispatched = dispatchGesture(gesture, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                completed.set(true);
                latch.countDown();
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                completed.set(false);
                latch.countDown();
            }
        }, null);
        if (!dispatched) return false;
        latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        return completed.get();
    }

    public boolean setFocusedText(String text, boolean append) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        try {
            AccessibilityNodeInfo target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (target == null || !target.isEditable()) {
                if (target != null) target.recycle();
                target = findFirstEditable(root);
            }
            if (target == null) return false;
            try {
                String value = text != null ? text : "";
                if (append && target.getText() != null) {
                    value = target.getText().toString() + value;
                }
                Bundle args = new Bundle();
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
                return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            } finally {
                target.recycle();
            }
        } finally {
            root.recycle();
        }
    }

    private AccessibilityNodeInfo findFirstEditable(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if (node.isVisibleToUser() && node.isEditable()) {
            return AccessibilityNodeInfo.obtain(node);
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                AccessibilityNodeInfo found = findFirstEditable(child);
                child.recycle();
                if (found != null) return found;
            }
        }
        return null;
    }

    public boolean performNamedGlobalAction(String action) {
        if (action == null) return false;
        switch (action.trim().toLowerCase()) {
            case "home":
                return performGlobalAction(GLOBAL_ACTION_HOME);
            case "back":
                return performGlobalAction(GLOBAL_ACTION_BACK);
            case "recents":
                return performGlobalAction(GLOBAL_ACTION_RECENTS);
            case "notifications":
                return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
            case "quick_settings":
            case "quick-settings":
                return performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS);
            case "lock_screen":
            case "lock-screen":
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    return performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
                }
                return false;
            default:
                return false;
        }
    }

    public boolean launchAppPackage(String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return false;
        Intent intent = getPackageManager().getLaunchIntentForPackage(pkg.trim());
        if (intent == null) return false;
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(intent);
        return true;
    }

    public static String encodeBase64(byte[] bytes) {
        return Base64.encodeToString(bytes, Base64.NO_WRAP);
    }
}
