package com.termux.window;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.os.Build;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.view.Display;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.ScaleGestureDetector.OnScaleGestureListener;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.settings.preferences.TermuxFloatAppSharedPreferences;
import com.termux.shared.view.KeyboardUtils;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;
import com.termux.window.settings.properties.TermuxFloatAppSharedProperties;

public class TermuxFloatView extends LinearLayout {

    public static final float ALPHA_FOCUS = 0.9f;
    public static final float ALPHA_NOT_FOCUS = 0.7f;
    public static final float ALPHA_MOVING = 0.5f;

    private int DISPLAY_WIDTH, DISPLAY_HEIGHT;

    final WindowManager.LayoutParams layoutParams = new WindowManager.LayoutParams();
    WindowManager mWindowManager;

    private TerminalView mTerminalView;
    ViewGroup mTopBar;
    ViewGroup mWindowControls;
    ViewGroup mSelectionControls;
    FloatingBubbleManager mFloatingBubbleManager;
    TopBarMacroController mMacroController;
    TopBarVoiceController mVoiceController;

    /**
     *  The {@link TerminalViewClient} interface implementation to allow for communication between
     *  {@link TerminalView} and {@link TermuxFloatView}.
     */
    TermuxFloatViewClient mTermuxFloatViewClient;

    /**
     *  The {@link TerminalSessionClient} interface implementation to allow for communication between
     *  {@link TerminalSession} and {@link TermuxFloatService}.
     */
    TermuxFloatSessionClient mTermuxFloatSessionClient;

    /**
     * Termux Float app shared preferences manager.
     */
    private TermuxFloatAppSharedPreferences mPreferences;

    /**
     * Termux app shared properties manager, loaded from termux.properties
     */
    private TermuxFloatAppSharedProperties mProperties;

    private boolean withFocus = true;
    int initialX;
    int initialY;
    float initialTouchX;
    float initialTouchY;

    boolean isInLongPressState;
    private boolean mIsDraggingTitleBar;
    private int mTouchSlop;

    final int[] location = new int[2];

    final int[] topBarLocation = new int[2];

    final int[] macroSettingsLocation = new int[2];

    final int[] voiceUiLocation = new int[2];

    private final Runnable mTitleBarLongPressRunnable = () -> {
        if (!mIsDraggingTitleBar && !isInLongPressState && mFloatingBubbleManager != null && !mFloatingBubbleManager.isMinimized()) {
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            startLongPressMoveResize(initialTouchX, initialTouchY);
        }
    };

    private static final String LOG_TAG = "TermuxFloatView";

    final ScaleGestureDetector mScaleDetector = new ScaleGestureDetector(getContext(), new OnScaleGestureListener() {
        private static final int MIN_SIZE = 50;

        @Override
        public boolean onScaleBegin(ScaleGestureDetector detector) {
            return true;
        }

        @Override
        public boolean onScale(ScaleGestureDetector detector) {
            int widthChange = (int) (detector.getCurrentSpanX() - detector.getPreviousSpanX());
            int heightChange = (int) (detector.getCurrentSpanY() - detector.getPreviousSpanY());
            layoutParams.width += widthChange;
            layoutParams.height += heightChange;
            layoutParams.width = Math.max(MIN_SIZE, layoutParams.width);
            layoutParams.height = Math.max(MIN_SIZE, layoutParams.height);
            mWindowManager.updateViewLayout(TermuxFloatView.this, layoutParams);
            if (mPreferences != null) {
                mPreferences.setWindowWidth(layoutParams.width);
                mPreferences.setWindowHeight(layoutParams.height);
            }
            return true;
        }

        @Override
        public void onScaleEnd(ScaleGestureDetector detector) {
            // Do nothing.
        }
    });

    public TermuxFloatView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setAlpha(ALPHA_FOCUS);
    }

    private static int computeLayoutFlags(boolean withFocus) {
        if (withFocus) {
            return 0;
        } else {
            return WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        }
    }

    public void initFloatView(TermuxFloatService service) {
        Logger.logDebug(LOG_TAG, "initFloatView");

        // Load termux shared properties
        mProperties = new TermuxFloatAppSharedProperties(getContext());

        // Load termux float shared preferences
        // This will also fail if TermuxConstants.TERMUX_FLOAT_PACKAGE_NAME does not equal applicationId
        mPreferences = TermuxFloatAppSharedPreferences.build(getContext(), true);
        if (mPreferences == null) {
            return;
        }

        mTermuxFloatSessionClient = new TermuxFloatSessionClient(service, this);

        mTerminalView = findViewById(R.id.terminal_view);
        mTermuxFloatViewClient = new TermuxFloatViewClient(this, mTermuxFloatSessionClient);
        mTerminalView.setTerminalViewClient(mTermuxFloatViewClient);
        mTermuxFloatViewClient.initFloatView();

        mFloatingBubbleManager = new FloatingBubbleManager(this);
        initWindowControls();
    }

    @SuppressLint("ClickableViewAccessibility")
    private void initWindowControls() {
        mTopBar = findViewById(R.id.top_bar);
        mWindowControls = findViewById(R.id.window_controls);
        mSelectionControls = findViewById(R.id.selection_controls);
        mTouchSlop = ViewConfiguration.get(getContext()).getScaledTouchSlop();

        mWindowControls.setOnTouchListener((v, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    updateDisplaySize();
                    getLocationOnScreen(location);
                    initialX = location[0];
                    initialY = location[1];
                    initialTouchX = event.getRawX();
                    initialTouchY = event.getRawY();
                    mIsDraggingTitleBar = false;
                    postDelayed(mTitleBarLongPressRunnable, ViewConfiguration.getLongPressTimeout());
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (isInLongPressState) return false;
                    float dx = event.getRawX() - initialTouchX;
                    float dy = event.getRawY() - initialTouchY;
                    if (!mIsDraggingTitleBar && (Math.abs(dx) > mTouchSlop || Math.abs(dy) > mTouchSlop)) {
                        removeCallbacks(mTitleBarLongPressRunnable);
                        mIsDraggingTitleBar = true;
                        setAlpha(ALPHA_MOVING);
                    }
                    if (mIsDraggingTitleBar) {
                        moveWindowTo(initialX + (int) dx, initialY + (int) dy);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    removeCallbacks(mTitleBarLongPressRunnable);
                    if (mIsDraggingTitleBar) {
                        mIsDraggingTitleBar = false;
                        setAlpha(withFocus ? ALPHA_FOCUS : ALPHA_NOT_FOCUS);
                    } else if (!isInLongPressState) {
                        changeFocus(true);
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    removeCallbacks(mTitleBarLongPressRunnable);
                    if (mIsDraggingTitleBar) {
                        mIsDraggingTitleBar = false;
                        if (!isInLongPressState) {
                            setAlpha(withFocus ? ALPHA_FOCUS : ALPHA_NOT_FOCUS);
                        }
                    }
                    return true;
            }
            return false;
        });

        Button minimizeButton = findViewById(R.id.minimize_button);
        minimizeButton.setOnClickListener(v -> mFloatingBubbleManager.toggleBubble());

        Button exitButton = findViewById(R.id.exit_button);
        exitButton.setOnClickListener(v -> exit());

        View copyButton = findViewById(R.id.copy_button);
        copyButton.setOnClickListener(v -> copySelectedText());

        View pasteButton = findViewById(R.id.paste_button);
        pasteButton.setOnClickListener(v -> pasteFromClipboard());

        Button cancelSelectionButton = findViewById(R.id.cancel_selection_button);
        cancelSelectionButton.setOnClickListener(v -> mTerminalView.stopTextSelectionMode());

        mMacroController = new TopBarMacroController(this);
        mMacroController.bindViews(this);

        mVoiceController = new TopBarVoiceController(this);
        mVoiceController.bindViews(this);
    }

    private void copySelectedText() {
        if (mTerminalView == null) return;

        String selectedText = mTerminalView.getSelectedText();
        if (!TextUtils.isEmpty(selectedText) && mTerminalView.mTermSession != null) {
            mTerminalView.mTermSession.onCopyTextToClipboard(selectedText);
            Logger.showToast(getContext(), getContext().getString(R.string.copied_to_clipboard), false);
        }
        mTerminalView.stopTextSelectionMode();
    }

    private void pasteFromClipboard() {
        if (mTerminalView == null) return;

        mTerminalView.stopTextSelectionMode();
        if (mTerminalView.mTermSession != null) {
            mTerminalView.mTermSession.onPasteTextFromClipboard();
        }
    }

    void updateCopyMode(boolean copyMode) {
        if (mWindowControls == null || mSelectionControls == null) return;

        if (copyMode) {
            hideMacroSettingsPanel();
            hideVoiceSettingsPanel();
        }
        mWindowControls.setVisibility(copyMode ? View.GONE : View.VISIBLE);
        mSelectionControls.setVisibility(copyMode ? View.VISIBLE : View.GONE);
    }

    void hideMacroSettingsPanel() {
        if (mMacroController != null) {
            mMacroController.hideSettingsPanel();
        }
    }

    void hideVoiceSettingsPanel() {
        if (mVoiceController != null) {
            mVoiceController.hideSettingsPanel();
        }
    }

    void onMinimizedToBubble() {
        hideMacroSettingsPanel();
        if (mVoiceController != null) {
            mVoiceController.onMinimizedChanged(true);
        }
    }

    void onRestoredFromBubble() {
        if (mVoiceController != null) {
            mVoiceController.onMinimizedChanged(false);
        }
    }

    void onVoicePermissionResult(boolean granted) {
        if (mVoiceController != null) {
            mVoiceController.onPermissionResult(granted);
        }
    }

    public boolean isVoiceActive() {
        return mVoiceController != null && mVoiceController.isActive();
    }

    private void updateDisplaySize() {
        Display display = getDisplay();
        if (display != null) {
            Point displaySize = new Point();
            display.getSize(displaySize);
            DISPLAY_WIDTH = displaySize.x;
            DISPLAY_HEIGHT = displaySize.y;
        }
    }

    private void moveWindowTo(int newX, int newY) {
        layoutParams.x = Math.min(Math.max(0, DISPLAY_WIDTH - layoutParams.width), Math.max(0, newX));
        layoutParams.y = Math.min(Math.max(0, DISPLAY_HEIGHT - layoutParams.height), Math.max(0, newY));
        if (getWindowToken() != null) {
            mWindowManager.updateViewLayout(TermuxFloatView.this, layoutParams);
        }
        if (mPreferences != null) {
            mPreferences.setWindowX(layoutParams.x);
            mPreferences.setWindowY(layoutParams.y);
        }
    }

    void startLongPressMoveResize(float rawX, float rawY) {
        updateDisplaySize();
        updateLongPressMode(true);
        getLocationOnScreen(location);
        initialX = location[0];
        initialY = location[1];
        initialTouchX = rawX;
        initialTouchY = rawY;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();

        updateDisplaySize();

        if (mTermuxFloatSessionClient != null)
            mTermuxFloatSessionClient.onAttachedToWindow();

        if (mVoiceController != null)
            mVoiceController.onWindowAttached();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();

        if (mMacroController != null)
            mMacroController.stop(false);

        if (mVoiceController != null)
            mVoiceController.stop(false);

        if (mTermuxFloatSessionClient != null)
            mTermuxFloatSessionClient.onDetachedFromWindow();
    }

    @SuppressLint("RtlHardcoded")
    public void launchFloatingWindow() {
        int widthAndHeight = android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
        layoutParams.flags = computeLayoutFlags(true);
        layoutParams.width = widthAndHeight;
        layoutParams.height = widthAndHeight;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            layoutParams.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        } else {
            layoutParams.type = WindowManager.LayoutParams.TYPE_PHONE;
        }
        layoutParams.format = PixelFormat.RGBA_8888;

        layoutParams.gravity = Gravity.TOP | Gravity.LEFT;

        if (mPreferences != null) {
            layoutParams.x = mPreferences.getWindowX();
            layoutParams.y = mPreferences.getWindowY();
            layoutParams.width = mPreferences.getWindowWidth();
            layoutParams.height = mPreferences.getWindowHeight();
        }

        mWindowManager = (WindowManager) getContext().getSystemService(Context.WINDOW_SERVICE);
        if (getWindowToken() == null)
            mWindowManager.addView(this, layoutParams);
        showTouchKeyboard();
    }

    /**
     * Intercept touch events to obtain and loose focus on touch events.
     */
    @Override
    public boolean onInterceptTouchEvent(MotionEvent event) {
        if (isInLongPressState) {
            if (event.getAction() == MotionEvent.ACTION_UP || event.getAction() == MotionEvent.ACTION_CANCEL) {
                updateLongPressMode(false);
            }
            return true;
        }

        getLocationOnScreen(location);
        int x = location[0];
        int y = location[1];
        float touchX = event.getRawX();
        float touchY = event.getRawY();

        if (didClickInsideTopBar(touchX, touchY)) {
            // avoid unintended focus event if we are tapping on our top bar controls
            // so that keyboard doesn't possibly show briefly
            return false;
        }

        if (didClickInsideMacroSettings(touchX, touchY)) {
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                changeFocus(true, false);
            }
            return false;
        }

        if (didClickInsideVoiceUi(touchX, touchY)) {
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                changeFocus(true, false);
            }
            return false;
        }

        boolean clickedInside = (touchX >= x) && (touchX <= (x + layoutParams.width)) && (touchY >= y) && (touchY <= (y + layoutParams.height));

        switch (event.getAction()) {
            case MotionEvent.ACTION_DOWN:
                if (!clickedInside) {
                    if (mTerminalView != null && mTerminalView.isSelectingText()) {
                        mTerminalView.stopTextSelectionMode();
                    }
                    changeFocus(false);
                }
                break;
            case MotionEvent.ACTION_UP:
                if (clickedInside) {
                    if (mTerminalView != null && mTerminalView.isSelectingText()) {
                        changeFocus(true, false);
                    } else {
                        changeFocus(true);
                        showTouchKeyboard();
                    }
                }
                break;
        }
        return false;
    }

    private boolean didClickInsideTopBar(float touchX, float touchY) {
        if (mTopBar == null || mTopBar.getVisibility() == View.GONE) {
            return false;
        }
        mTopBar.getLocationOnScreen(topBarLocation);
        int controlsX = topBarLocation[0];
        int controlsY = topBarLocation[1];

        return (touchX >= controlsX && touchX <= controlsX + mTopBar.getWidth()) &&
                (touchY >= controlsY && touchY <= controlsY + mTopBar.getHeight());
    }

    private boolean didClickInsideMacroSettings(float touchX, float touchY) {
        if (mMacroController == null || !mMacroController.isSettingsPanelVisible()) {
            return false;
        }
        View panel = mMacroController.getSettingsPanel();
        if (panel == null) {
            return false;
        }
        panel.getLocationOnScreen(macroSettingsLocation);
        int panelX = macroSettingsLocation[0];
        int panelY = macroSettingsLocation[1];

        return (touchX >= panelX && touchX <= panelX + panel.getWidth()) &&
                (touchY >= panelY && touchY <= panelY + panel.getHeight());
    }

    private boolean didClickInsideVoiceUi(float touchX, float touchY) {
        if (mVoiceController == null) {
            return false;
        }
        if (mVoiceController.isLiveBarVisible() && isPointInsideView(mVoiceController.getLiveBar(), touchX, touchY)) {
            return true;
        }
        return mVoiceController.isSettingsPanelVisible()
                && isPointInsideView(mVoiceController.getSettingsPanel(), touchX, touchY);
    }

    private boolean isPointInsideView(View view, float touchX, float touchY) {
        if (view == null || view.getVisibility() != View.VISIBLE) {
            return false;
        }
        view.getLocationOnScreen(voiceUiLocation);
        int viewX = voiceUiLocation[0];
        int viewY = voiceUiLocation[1];
        return (touchX >= viewX && touchX <= viewX + view.getWidth()) &&
                (touchY >= viewY && touchY <= viewY + view.getHeight());
    }

    void showTouchKeyboard() {
        mTerminalView.post(() -> KeyboardUtils.showSoftKeyboard(getContext(), mTerminalView));

    }

    void hideTouchKeyboard() {
        mTerminalView.post(() -> KeyboardUtils.hideSoftKeyboard(getContext(), mTerminalView));
    }

    void updateLongPressMode(boolean newValue) {
        isInLongPressState = newValue;
        mFloatingBubbleManager.updateLongPressBackgroundResource(isInLongPressState);
        setAlpha(newValue ? ALPHA_MOVING : (withFocus ? ALPHA_FOCUS : ALPHA_NOT_FOCUS));
        if (newValue && !mFloatingBubbleManager.isMinimized())
            Logger.showToast(getContext(), getContext().getString(R.string.after_long_press), false);
    }

    /**
     * Motion events should only be dispatched here when {@link #onInterceptTouchEvent(MotionEvent)} returns true.
     */
    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (isInLongPressState) {
            mScaleDetector.onTouchEvent(event);
            if (mScaleDetector.isInProgress()) return true;
            switch (event.getAction()) {
                case MotionEvent.ACTION_MOVE:
                    moveWindowTo(initialX + (int) (event.getRawX() - initialTouchX), initialY + (int) (event.getRawY() - initialTouchY));
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    updateLongPressMode(false);
                    break;
            }
            return true;
        }
        return super.onTouchEvent(event);
    }

    /**
     * Visually indicate focus and show the soft input as needed.
     */
    void changeFocus(boolean newFocus) {
        changeFocus(newFocus, true);
    }

    void changeFocus(boolean newFocus, boolean showKeyboard) {
        if (newFocus && mFloatingBubbleManager != null && mFloatingBubbleManager.isMinimized()) {
            mFloatingBubbleManager.displayAsFloatingWindow();
        }
        if (newFocus == withFocus) {
            if (newFocus && showKeyboard) showTouchKeyboard();
            return;
        }
        withFocus = newFocus;
        layoutParams.flags = computeLayoutFlags(withFocus);
        if (getWindowToken() != null)
            mWindowManager.updateViewLayout(this, layoutParams);
        setAlpha(newFocus ? ALPHA_FOCUS : ALPHA_NOT_FOCUS);
    }

    public void closeFloatingWindow() {
        removeCallbacks(mTitleBarLongPressRunnable);
        if (mMacroController != null) {
            mMacroController.cleanup();
            mMacroController = null;
        }
        if (mVoiceController != null) {
            mVoiceController.cleanup();
            mVoiceController = null;
        }
        if (getWindowToken() != null)
            mWindowManager.removeView(this);

        if (mFloatingBubbleManager != null) {
            mFloatingBubbleManager.cleanup();
            mFloatingBubbleManager = null;
        }
    }

    private void exit() {
        Intent exitIntent = new Intent(getContext(), TermuxFloatService.class).setAction(TermuxConstants.TERMUX_FLOAT_APP.TERMUX_FLOAT_SERVICE.ACTION_STOP_SERVICE);
        getContext().startService(exitIntent);
    }



    public boolean isVisible() {
        return isAttachedToWindow() && isShown();
    }

    public TerminalView getTerminalView() {
        return mTerminalView;
    }

    public TermuxFloatViewClient getTermuxFloatViewClient() {
        return mTermuxFloatViewClient;
    }

    public TermuxFloatSessionClient getTermuxFloatSessionClient() {
        return mTermuxFloatSessionClient;
    }

    public TermuxFloatAppSharedPreferences getPreferences() {
        return mPreferences;
    }

    public TermuxFloatAppSharedProperties getProperties() {
        return mProperties;
    }


    public void reloadViewStyling() {
        // Leaving here for future support for termux-reload-settings
        if (mTermuxFloatSessionClient != null)
            mTermuxFloatSessionClient.onReload();
    }
}
