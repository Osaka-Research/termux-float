package com.termux.window;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.View;
import android.widget.CheckBox;
import android.widget.TextView;

import com.termux.shared.logger.Logger;
import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Top-bar continuous voice dictation controller for Termux:Float.
 * Uses Android's built-in SpeechRecognizer with automatic restart loops,
 * watchdog recovery, and configurable Auto-Enter submission.
 */
public class TopBarVoiceController {

    private static final String LOG_TAG = "TopBarVoiceController";

    private static final String PREFS_NAME = "termux_float_voice";
    private static final String KEY_ALWAYS_ON = "always_on";
    private static final String KEY_AUTO_ENTER = "auto_enter";
    private static final String KEY_LOWERCASE = "lowercase";
    private static final String KEY_PREFER_OFFLINE = "prefer_offline";
    private static final String KEY_AUTO_START = "auto_start";

    private static final long RESTART_AFTER_RESULT_DELAY_MS = 220L;
    private static final long RESTART_AFTER_SILENCE_DELAY_MS = 260L;
    private static final long BASE_ERROR_BACKOFF_MS = 450L;
    private static final long MAX_ERROR_BACKOFF_MS = 3000L;
    private static final long AUTO_ENTER_DELAY_MS = 60L;
    private static final long START_WATCHDOG_MS = 6000L;
    private static final long RESULT_WATCHDOG_MS = 6000L;
    private static final long IDLE_REFRESH_WATCHDOG_MS = 60000L;

    private enum ListenState {
        IDLE,
        STARTING,
        LISTENING,
        SPEAKING,
        RETRYING
    }

    private final TermuxFloatView mFloatView;
    private final Context mContext;
    private final SharedPreferences mPrefs;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private boolean mAlwaysOn = true;
    private boolean mAutoEnter = true;
    private boolean mLowercase = false;
    private boolean mPreferOffline = false;
    private boolean mAutoStartOnLaunch = false;

    private boolean mActive = false;
    private boolean mPendingStartAfterPermission = false;
    private boolean mMinimized = false;
    private boolean mAutoStartAttempted = false;
    private boolean mSuppressCheckListeners = false;
    private ListenState mState = ListenState.IDLE;

    private SpeechRecognizer mSpeechRecognizer;
    private int mSessionId = 0;
    private boolean mGotResultForCurrentUtterance = false;
    private int mConsecutiveErrors = 0;
    private int mConsecutiveNoMatch = 0;
    private String mLastPartialText = "";
    private String mLastStatusText = "";

    private TextView mToggleButton;
    private View mLiveBar;
    private TextView mLiveText;
    private TextView mQuickEnterChip;
    private View mConfigButton;
    private View mSettingsPanel;
    private CheckBox mAlwaysOnCheckBox;
    private CheckBox mAutoEnterCheckBox;
    private CheckBox mLowercaseCheckBox;
    private CheckBox mPreferOfflineCheckBox;
    private CheckBox mAutoStartCheckBox;
    private TextView mPanelStartStopButton;

    private Runnable mPendingRestartRunnable;
    private Runnable mWatchdogRunnable;

    public TopBarVoiceController(TermuxFloatView floatView) {
        mFloatView = floatView;
        mContext = floatView.getContext();
        mPrefs = mContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        loadPreferences();
    }

    private void loadPreferences() {
        mAlwaysOn = mPrefs.getBoolean(KEY_ALWAYS_ON, true);
        mAutoEnter = mPrefs.getBoolean(KEY_AUTO_ENTER, true);
        mLowercase = mPrefs.getBoolean(KEY_LOWERCASE, false);
        mPreferOffline = mPrefs.getBoolean(KEY_PREFER_OFFLINE, false);
        mAutoStartOnLaunch = mPrefs.getBoolean(KEY_AUTO_START, false);
    }

    private void savePreferences() {
        mPrefs.edit()
                .putBoolean(KEY_ALWAYS_ON, mAlwaysOn)
                .putBoolean(KEY_AUTO_ENTER, mAutoEnter)
                .putBoolean(KEY_LOWERCASE, mLowercase)
                .putBoolean(KEY_PREFER_OFFLINE, mPreferOffline)
                .putBoolean(KEY_AUTO_START, mAutoStartOnLaunch)
                .apply();
    }

    public void bindViews(View root) {
        mToggleButton = root.findViewById(R.id.voice_toggle_button);
        mLiveBar = root.findViewById(R.id.voice_live_bar);
        mLiveText = root.findViewById(R.id.voice_live_text);
        mQuickEnterChip = root.findViewById(R.id.voice_quick_enter_chip);
        mConfigButton = root.findViewById(R.id.voice_config_button);
        mSettingsPanel = root.findViewById(R.id.voice_settings_panel);
        mAlwaysOnCheckBox = root.findViewById(R.id.voice_always_on_checkbox);
        mAutoEnterCheckBox = root.findViewById(R.id.voice_auto_enter_checkbox);
        mLowercaseCheckBox = root.findViewById(R.id.voice_lowercase_checkbox);
        mPreferOfflineCheckBox = root.findViewById(R.id.voice_offline_checkbox);
        mAutoStartCheckBox = root.findViewById(R.id.voice_autostart_checkbox);
        mPanelStartStopButton = root.findViewById(R.id.voice_panel_start_stop_button);

        if (mToggleButton != null) {
            mToggleButton.setOnClickListener(v -> toggleActive());
            mToggleButton.setOnLongClickListener(v -> {
                toggleSettingsPanel();
                return true;
            });
        }

        if (mQuickEnterChip != null) {
            mQuickEnterChip.setOnClickListener(v -> {
                mAutoEnter = !mAutoEnter;
                savePreferences();
                syncCheckBoxes();
                updateUi();
            });
        }

        if (mConfigButton != null) {
            mConfigButton.setOnClickListener(v -> toggleSettingsPanel());
        }

        if (mAlwaysOnCheckBox != null) {
            mAlwaysOnCheckBox.setOnCheckedChangeListener((buttonView, isChecked) -> {
                if (mSuppressCheckListeners) return;
                mAlwaysOn = isChecked;
                savePreferences();
                updateUi();
            });
        }

        if (mAutoEnterCheckBox != null) {
            mAutoEnterCheckBox.setOnCheckedChangeListener((buttonView, isChecked) -> {
                if (mSuppressCheckListeners) return;
                mAutoEnter = isChecked;
                savePreferences();
                updateUi();
            });
        }

        if (mLowercaseCheckBox != null) {
            mLowercaseCheckBox.setOnCheckedChangeListener((buttonView, isChecked) -> {
                if (mSuppressCheckListeners) return;
                mLowercase = isChecked;
                savePreferences();
            });
        }

        if (mPreferOfflineCheckBox != null) {
            mPreferOfflineCheckBox.setOnCheckedChangeListener((buttonView, isChecked) -> {
                if (mSuppressCheckListeners) return;
                mPreferOffline = isChecked;
                savePreferences();
                if (mActive) {
                    scheduleRestart(150L, true);
                }
            });
        }

        if (mAutoStartCheckBox != null) {
            mAutoStartCheckBox.setOnCheckedChangeListener((buttonView, isChecked) -> {
                if (mSuppressCheckListeners) return;
                mAutoStartOnLaunch = isChecked;
                savePreferences();
            });
        }

        View sendEnterBtn = root.findViewById(R.id.voice_send_enter_button);
        if (sendEnterBtn != null) {
            sendEnterBtn.setOnClickListener(v -> sendEnterKey(true));
        }

        if (mPanelStartStopButton != null) {
            mPanelStartStopButton.setOnClickListener(v -> toggleActive());
        }

        View doneBtn = root.findViewById(R.id.voice_panel_done_button);
        if (doneBtn != null) {
            doneBtn.setOnClickListener(v -> hideSettingsPanel());
        }

        syncCheckBoxes();
        updateUi();
    }

    private void syncCheckBoxes() {
        mSuppressCheckListeners = true;
        if (mAlwaysOnCheckBox != null) mAlwaysOnCheckBox.setChecked(mAlwaysOn);
        if (mAutoEnterCheckBox != null) mAutoEnterCheckBox.setChecked(mAutoEnter);
        if (mLowercaseCheckBox != null) mLowercaseCheckBox.setChecked(mLowercase);
        if (mPreferOfflineCheckBox != null) mPreferOfflineCheckBox.setChecked(mPreferOffline);
        if (mAutoStartCheckBox != null) mAutoStartCheckBox.setChecked(mAutoStartOnLaunch);
        mSuppressCheckListeners = false;
    }

    public boolean isActive() {
        return mActive;
    }

    public boolean isSettingsPanelVisible() {
        return mSettingsPanel != null && mSettingsPanel.getVisibility() == View.VISIBLE;
    }

    public View getSettingsPanel() {
        return mSettingsPanel;
    }

    public boolean isLiveBarVisible() {
        return mLiveBar != null && mLiveBar.getVisibility() == View.VISIBLE;
    }

    public View getLiveBar() {
        return mLiveBar;
    }

    public void toggleSettingsPanel() {
        if (isSettingsPanelVisible()) {
            hideSettingsPanel();
        } else {
            showSettingsPanel();
        }
    }

    public void showSettingsPanel() {
        if (mSettingsPanel == null) return;
        mFloatView.hideMacroSettingsPanel();
        syncCheckBoxes();
        updateUi();
        mSettingsPanel.setVisibility(View.VISIBLE);
        mFloatView.changeFocus(true, false);
    }

    public void hideSettingsPanel() {
        if (mSettingsPanel != null && mSettingsPanel.getVisibility() != View.GONE) {
            mSettingsPanel.setVisibility(View.GONE);
        }
    }

    public void onWindowAttached() {
        if (mAutoStartOnLaunch && !mAutoStartAttempted && !mActive) {
            mAutoStartAttempted = true;
            if (hasRecordAudioPermission()) {
                mHandler.postDelayed(() -> {
                    if (!mActive && mFloatView.isAttachedToWindow()) {
                        start(false);
                    }
                }, 400L);
            }
        }
    }

    public void onMinimizedChanged(boolean minimized) {
        mMinimized = minimized;
        if (minimized) {
            hideSettingsPanel();
        }
        updateUi();
    }

    public void toggleActive() {
        if (mActive) {
            stop(true);
        } else {
            start(true);
        }
    }

    public void onPermissionResult(boolean granted) {
        if (granted) {
            if (mPendingStartAfterPermission) {
                mPendingStartAfterPermission = false;
                start(true);
            }
        } else {
            mPendingStartAfterPermission = false;
        }
    }

    public void start(boolean showToast) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mHandler.post(() -> start(showToast));
            return;
        }

        TerminalSession session = getActiveSession();
        if (session == null || !session.isRunning()) {
            Logger.showToast(mContext, mContext.getString(R.string.macro_no_session_toast), false);
            return;
        }

        if (!hasRecordAudioPermission()) {
            mPendingStartAfterPermission = true;
            requestRecordAudioPermission();
            return;
        }

        if (!isSpeechRecognitionSupported()) {
            Logger.showToast(mContext, mContext.getString(R.string.voice_unavailable_toast), true);
            return;
        }

        mPendingStartAfterPermission = false;
        mActive = true;
        mConsecutiveErrors = 0;
        mConsecutiveNoMatch = 0;
        mLastPartialText = "";
        mLastStatusText = mContext.getString(R.string.voice_status_starting);
        mState = ListenState.STARTING;

        updateUi();
        TermuxFloatService.refreshNotification();

        if (showToast) {
            mFloatView.hideTouchKeyboard();
            Logger.showToast(mContext,
                    mContext.getString(mAlwaysOn ? R.string.voice_started_always_on_toast : R.string.voice_started_single_toast),
                    false);
        }

        startListeningCycle(true);
    }

    public void stop(boolean showToast) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mHandler.post(() -> stop(showToast));
            return;
        }

        boolean wasActive = mActive;
        mActive = false;
        mPendingStartAfterPermission = false;
        mSessionId++;
        mState = ListenState.IDLE;
        mLastPartialText = "";
        mLastStatusText = "";
        mConsecutiveErrors = 0;
        mConsecutiveNoMatch = 0;

        cancelPendingRestart();
        cancelWatchdog();
        destroyRecognizer();

        updateUi();
        TermuxFloatService.refreshNotification();

        if (showToast && wasActive) {
            Logger.showToast(mContext, mContext.getString(R.string.voice_stopped_toast), false);
        }
    }

    public void cleanup() {
        mActive = false;
        mPendingStartAfterPermission = false;
        mSessionId++;
        mHandler.removeCallbacksAndMessages(null);
        mPendingRestartRunnable = null;
        mWatchdogRunnable = null;
        destroyRecognizer();
    }

    private boolean hasRecordAudioPermission() {
        return mContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestRecordAudioPermission() {
        try {
            Intent intent = new Intent(mContext, VoicePermissionActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            mContext.startActivity(intent);
        } catch (Exception e) {
            Logger.logStackTrace(LOG_TAG, e);
            mPendingStartAfterPermission = false;
            Logger.showToast(mContext, mContext.getString(R.string.voice_permission_denied_toast), false);
        }
    }

    private boolean isSpeechRecognitionSupported() {
        if (SpeechRecognizer.isRecognitionAvailable(mContext)) {
            return true;
        }
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && SpeechRecognizer.isOnDeviceRecognitionAvailable(mContext);
    }

    private SpeechRecognizer createRecognizerInstance() {
        if (SpeechRecognizer.isRecognitionAvailable(mContext)) {
            return SpeechRecognizer.createSpeechRecognizer(mContext);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && SpeechRecognizer.isOnDeviceRecognitionAvailable(mContext)) {
            return SpeechRecognizer.createOnDeviceSpeechRecognizer(mContext);
        }
        return null;
    }

    private void destroyRecognizer() {
        if (mSpeechRecognizer != null) {
            try {
                mSpeechRecognizer.cancel();
            } catch (Exception ignored) {
            }
            try {
                mSpeechRecognizer.destroy();
            } catch (Exception ignored) {
            }
            mSpeechRecognizer = null;
        }
    }

    private void cancelPendingRestart() {
        if (mPendingRestartRunnable != null) {
            mHandler.removeCallbacks(mPendingRestartRunnable);
            mPendingRestartRunnable = null;
        }
    }

    private void cancelWatchdog() {
        if (mWatchdogRunnable != null) {
            mHandler.removeCallbacks(mWatchdogRunnable);
            mWatchdogRunnable = null;
        }
    }

    private void armWatchdog(int sessionId, long delayMs, String reason) {
        cancelWatchdog();
        mWatchdogRunnable = () -> {
            if (!mActive || sessionId != mSessionId) return;
            Logger.logDebug(LOG_TAG, "Voice watchdog triggered (" + reason + "); restarting recognizer");
            startListeningCycle(true);
        };
        mHandler.postDelayed(mWatchdogRunnable, delayMs);
    }

    private void scheduleRestart(long delayMs, boolean recreate) {
        if (!mActive) return;
        cancelPendingRestart();
        cancelWatchdog();
        final int scheduledSession = ++mSessionId;
        mPendingRestartRunnable = () -> {
            mPendingRestartRunnable = null;
            if (!mActive || scheduledSession != mSessionId) return;
            startListeningCycle(recreate);
        };
        mHandler.postDelayed(mPendingRestartRunnable, delayMs);
    }

    private void startListeningCycle(boolean recreate) {
        if (!mActive) return;

        cancelPendingRestart();
        cancelWatchdog();

        if (!hasRecordAudioPermission()) {
            stop(false);
            mPendingStartAfterPermission = true;
            requestRecordAudioPermission();
            return;
        }

        final int sessionId = ++mSessionId;
        mGotResultForCurrentUtterance = false;
        mLastPartialText = "";

        if (recreate || mSpeechRecognizer == null) {
            destroyRecognizer();
            mSpeechRecognizer = createRecognizerInstance();
            if (mSpeechRecognizer == null) {
                Logger.showToast(mContext, mContext.getString(R.string.voice_unavailable_toast), true);
                stop(false);
                return;
            }
        }

        mSpeechRecognizer.setRecognitionListener(new SessionRecognitionListener(sessionId));

        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, mContext.getPackageName());
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        if (mPreferOffline) {
            intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
        }

        mState = ListenState.STARTING;
        if (TextUtils.isEmpty(mLastStatusText)) {
            mLastStatusText = mContext.getString(R.string.voice_status_listening);
        }
        updateUi();

        try {
            mSpeechRecognizer.startListening(intent);
            armWatchdog(sessionId, START_WATCHDOG_MS, "startListening");
        } catch (Exception e) {
            Logger.logStackTrace(LOG_TAG, e);
            handleRecoverableError(sessionId, SpeechRecognizer.ERROR_CLIENT);
        }
    }

    private class SessionRecognitionListener implements RecognitionListener {
        private final int mListenerSessionId;

        SessionRecognitionListener(int sessionId) {
            mListenerSessionId = sessionId;
        }

        private boolean isStale() {
            return !mActive || mListenerSessionId != mSessionId;
        }

        @Override
        public void onReadyForSpeech(Bundle params) {
            if (isStale()) return;
            mConsecutiveErrors = 0;
            mState = ListenState.LISTENING;
            if (TextUtils.isEmpty(mLastPartialText) && (TextUtils.isEmpty(mLastStatusText) || !mLastStatusText.startsWith("\u2713 "))) {
                mLastStatusText = mContext.getString(R.string.voice_status_listening);
            }
            armWatchdog(mListenerSessionId, IDLE_REFRESH_WATCHDOG_MS, "idleRefresh");
            updateUi();
        }

        @Override
        public void onBeginningOfSpeech() {
            if (isStale()) return;
            cancelWatchdog();
            mConsecutiveNoMatch = 0;
            mState = ListenState.SPEAKING;
            if (TextUtils.isEmpty(mLastPartialText)) {
                mLastStatusText = mContext.getString(R.string.voice_status_hearing);
            }
            updateUi();
        }

        @Override
        public void onRmsChanged(float rmsdB) {
            // Intentionally no-op to avoid excessive view invalidation on every audio frame.
        }

        @Override
        public void onBufferReceived(byte[] buffer) {
        }

        @Override
        public void onEndOfSpeech() {
            if (isStale()) return;
            armWatchdog(mListenerSessionId, RESULT_WATCHDOG_MS, "endOfSpeech");
        }

        @Override
        public void onError(int error) {
            if (isStale()) return;
            cancelWatchdog();
            if (mGotResultForCurrentUtterance) {
                return;
            }
            handleRecognitionError(mListenerSessionId, error);
        }

        @Override
        public void onResults(Bundle results) {
            if (isStale()) return;
            cancelWatchdog();
            if (mGotResultForCurrentUtterance) {
                return;
            }
            mGotResultForCurrentUtterance = true;
            mConsecutiveErrors = 0;
            mConsecutiveNoMatch = 0;

            String recognized = extractBestMatch(results);
            if (TextUtils.isEmpty(recognized) && !TextUtils.isEmpty(mLastPartialText)) {
                recognized = mLastPartialText;
            }

            if (!TextUtils.isEmpty(recognized)) {
                if (!sendRecognizedText(recognized)) {
                    stop(false);
                    return;
                }
                mLastStatusText = "\u2713 " + recognized;
            }

            mLastPartialText = "";
            if (mAlwaysOn && mActive) {
                mState = ListenState.LISTENING;
                updateUi();
                scheduleRestart(RESTART_AFTER_RESULT_DELAY_MS, false);
            } else {
                stop(false);
            }
        }

        @Override
        public void onPartialResults(Bundle partialResults) {
            if (isStale()) return;
            String partial = extractBestMatch(partialResults);
            if (!TextUtils.isEmpty(partial)) {
                mLastPartialText = partial;
                mLastStatusText = partial;
                mState = ListenState.SPEAKING;
                updateUi();
            }
        }

        @Override
        public void onEvent(int eventType, Bundle params) {
        }
    }

    private void handleRecognitionError(int sessionId, int error) {
        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
            stop(false);
            mPendingStartAfterPermission = true;
            requestRecordAudioPermission();
            return;
        }

        if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
            if (mAlwaysOn && mActive) {
                mConsecutiveErrors = 0;
                mConsecutiveNoMatch++;
                boolean recreate = (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) || (mConsecutiveNoMatch >= 3);
                if (recreate) {
                    mConsecutiveNoMatch = 0;
                }
                mState = ListenState.LISTENING;
                mLastStatusText = mContext.getString(R.string.voice_status_listening);
                updateUi();
                scheduleRestart(RESTART_AFTER_SILENCE_DELAY_MS, recreate);
            } else {
                Logger.showToast(mContext, mContext.getString(R.string.voice_no_speech_toast), false);
                stop(false);
            }
            return;
        }

        handleRecoverableError(sessionId, error);
    }

    private void handleRecoverableError(int sessionId, int error) {
        if (!mActive || sessionId != mSessionId) return;

        if (!mAlwaysOn) {
            Logger.showToast(mContext,
                    mContext.getString(R.string.voice_error_toast, describeError(error)),
                    false);
            stop(false);
            return;
        }

        mConsecutiveErrors++;
        long backoffMs = computeErrorBackoffMs(mConsecutiveErrors);
        mState = ListenState.RETRYING;
        mLastStatusText = mContext.getString(R.string.voice_status_retrying, describeError(error));
        updateUi();
        scheduleRestart(backoffMs, true);
    }

    private static long computeErrorBackoffMs(int consecutiveErrors) {
        int shift = Math.max(0, Math.min(consecutiveErrors - 1, 3));
        return Math.min(MAX_ERROR_BACKOFF_MS, BASE_ERROR_BACKOFF_MS * (1L << shift));
    }

    private String describeError(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_AUDIO:
                return "mic busy";
            case SpeechRecognizer.ERROR_CLIENT:
                return "client";
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                return "network";
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                return "busy";
            case SpeechRecognizer.ERROR_SERVER:
                return "server";
            case SpeechRecognizer.ERROR_SERVER_DISCONNECTED:
                return "disconnected";
            case SpeechRecognizer.ERROR_TOO_MANY_REQUESTS:
                return "rate limit";
            case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED:
            case SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE:
                return "language";
            default:
                return "code " + error;
        }
    }

    private static String extractBestMatch(Bundle bundle) {
        if (bundle == null) return "";
        ArrayList<String> matches = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (matches == null || matches.isEmpty()) return "";
        for (String candidate : matches) {
            if (candidate != null) {
                String trimmed = candidate.trim();
                if (!trimmed.isEmpty()) {
                    return trimmed;
                }
            }
        }
        return "";
    }

    private TerminalSession getActiveSession() {
        TerminalView terminalView = mFloatView.getTerminalView();
        return terminalView != null ? terminalView.mTermSession : null;
    }

    private boolean sendRecognizedText(String rawText) {
        TerminalSession session = getActiveSession();
        if (session == null || !session.isRunning()) {
            Logger.showToast(mContext, mContext.getString(R.string.macro_no_session_toast), false);
            return false;
        }

        String cleaned = rawText.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ').trim();
        if (cleaned.isEmpty()) {
            return true;
        }

        if (mLowercase) {
            cleaned = cleaned.toLowerCase(Locale.getDefault());
        }

        if (mAutoEnter) {
            session.write(cleaned);
            mHandler.postDelayed(() -> sendEnterKey(false), AUTO_ENTER_DELAY_MS);
        } else {
            session.write(cleaned + " ");
        }
        return true;
    }

    private void sendEnterKey(boolean showToastOnFailure) {
        TerminalSession session = getActiveSession();
        if (session == null || !session.isRunning()) {
            if (showToastOnFailure) {
                Logger.showToast(mContext, mContext.getString(R.string.macro_no_session_toast), false);
            }
            return;
        }

        String enterSequence = "\r";
        TerminalEmulator emulator = session.getEmulator();
        if (emulator != null) {
            String code = KeyHandler.getCode(
                    KeyEvent.KEYCODE_ENTER,
                    0,
                    emulator.isCursorKeysApplicationMode(),
                    emulator.isKeypadApplicationMode()
            );
            if (code != null && !code.isEmpty()) {
                enterSequence = code;
            }
        }
        session.write(enterSequence);
    }

    private void updateUi() {
        if (mToggleButton != null) {
            if (mActive) {
                if (mState == ListenState.SPEAKING) {
                    mToggleButton.setText(R.string.voice_pill_speaking);
                    mToggleButton.setBackgroundResource(R.drawable.voice_pill_speaking_bg);
                } else {
                    mToggleButton.setText(mAlwaysOn ? R.string.voice_pill_live : R.string.voice_pill_on);
                    mToggleButton.setBackgroundResource(R.drawable.voice_pill_active_bg);
                }
            } else {
                mToggleButton.setText(R.string.voice_pill_idle);
                mToggleButton.setBackgroundResource(R.drawable.macro_pill_idle_bg);
            }
        }

        if (mLiveBar != null) {
            mLiveBar.setVisibility((mActive && !mMinimized) ? View.VISIBLE : View.GONE);
        }

        if (mLiveText != null) {
            if (!TextUtils.isEmpty(mLastPartialText)) {
                mLiveText.setText(mLastPartialText);
            } else if (!TextUtils.isEmpty(mLastStatusText)) {
                mLiveText.setText(mLastStatusText);
            } else {
                mLiveText.setText(R.string.voice_status_listening);
            }
        }

        if (mQuickEnterChip != null) {
            mQuickEnterChip.setBackgroundResource(mAutoEnter ? R.drawable.macro_chip_selected_bg : R.drawable.macro_chip_bg);
            mQuickEnterChip.setText(mAutoEnter ? R.string.voice_quick_enter_on : R.string.voice_quick_enter_off);
        }

        if (mPanelStartStopButton != null) {
            mPanelStartStopButton.setText(mActive ? R.string.macro_stop : R.string.macro_start);
            mPanelStartStopButton.setBackgroundResource(mActive ? R.drawable.voice_pill_active_bg : R.drawable.macro_chip_selected_bg);
        }
    }
}
