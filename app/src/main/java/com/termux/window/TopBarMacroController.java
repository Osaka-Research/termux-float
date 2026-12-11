package com.termux.window;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.termux.shared.logger.Logger;
import com.termux.shared.view.KeyboardUtils;
import com.termux.shared.view.ViewUtils;
import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Top-bar periodic key macro controller for Termux:Float.
 * Defaults to pressing Enter every 10 seconds, with adjustable interval (seconds) and key/text.
 */
public class TopBarMacroController {

    public static final long DEFAULT_INTERVAL_MS = 10_000L;
    public static final long MIN_INTERVAL_MS = 500L;
    public static final long MAX_INTERVAL_MS = 3_600_000L;

    private static final long COUNTDOWN_TICK_MS = 250L;
    private static final String PREFS_NAME = "termux_float_macro";
    private static final String KEY_INTERVAL_MS = "interval_ms";
    private static final String KEY_MACRO_KEY = "macro_key";
    private static final String KEY_CUSTOM_TEXT = "custom_text";
    private static final String KEY_CUSTOM_APPEND_ENTER = "custom_append_enter";

    private static final long[] INTERVAL_PRESETS_MS = {
            1_000L, 3_000L, 5_000L, 10_000L, 30_000L, 60_000L
    };

    public enum MacroKey {
        ENTER("ENTER", "Enter", KeyEvent.KEYCODE_ENTER, "\r"),
        SPACE("SPACE", "Space", -1, " "),
        TAB("TAB", "Tab", KeyEvent.KEYCODE_TAB, "\t"),
        ESC("ESC", "Esc", KeyEvent.KEYCODE_ESCAPE, "\u001b"),
        UP("UP", "Up", KeyEvent.KEYCODE_DPAD_UP, "\u001b[A"),
        DOWN("DOWN", "Down", KeyEvent.KEYCODE_DPAD_DOWN, "\u001b[B"),
        LEFT("LEFT", "Left", KeyEvent.KEYCODE_DPAD_LEFT, "\u001b[D"),
        RIGHT("RIGHT", "Right", KeyEvent.KEYCODE_DPAD_RIGHT, "\u001b[C"),
        CTRL_C("CTRL_C", "Ctrl+C", -1, "\u0003"),
        CTRL_D("CTRL_D", "Ctrl+D", -1, "\u0004"),
        Y_ENTER("Y_ENTER", "y+\u21B5", -1, "y\r"),
        CUSTOM("CUSTOM", "Custom", -1, "");

        public final String id;
        public final String label;
        public final int keyCode;
        public final String fallbackSequence;

        MacroKey(String id, String label, int keyCode, String fallbackSequence) {
            this.id = id;
            this.label = label;
            this.keyCode = keyCode;
            this.fallbackSequence = fallbackSequence;
        }

        public static MacroKey fromId(String id) {
            if (id != null) {
                for (MacroKey k : values()) {
                    if (k.id.equals(id)) return k;
                }
            }
            return ENTER;
        }
    }

    private final TermuxFloatView mFloatView;
    private final Context mContext;
    private final SharedPreferences mPrefs;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private long mIntervalMs = DEFAULT_INTERVAL_MS;
    private MacroKey mSelectedKey = MacroKey.ENTER;
    private String mCustomText = "";
    private boolean mCustomAppendEnter = false;

    private boolean mRunning = false;
    private long mNextFireElapsedMs = 0L;
    private boolean mSuppressIntervalWatcher = false;
    private boolean mSuppressCustomWatcher = false;

    private TextView mToggleButton;
    private View mConfigButton;
    private View mSettingsPanel;
    private EditText mIntervalInput;
    private LinearLayout mIntervalPresetsContainer;
    private LinearLayout mKeyChipsContainer;
    private View mCustomRow;
    private EditText mCustomTextInput;
    private CheckBox mCustomEnterCheckBox;
    private TextView mPanelStartStopButton;

    private final Map<Long, TextView> mIntervalPresetChips = new LinkedHashMap<>();
    private final Map<MacroKey, TextView> mKeyChips = new EnumMap<>(MacroKey.class);

    private final Runnable mFireRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mRunning) return;

            if (!sendMacroKey(false)) {
                stop(false);
                return;
            }

            mNextFireElapsedMs = SystemClock.elapsedRealtime() + mIntervalMs;
            mHandler.postDelayed(this, mIntervalMs);
            updateToggleButtonUi();
        }
    };

    private final Runnable mCountdownRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mRunning) return;
            updateToggleButtonUi();
            mHandler.postDelayed(this, COUNTDOWN_TICK_MS);
        }
    };

    public TopBarMacroController(TermuxFloatView floatView) {
        mFloatView = floatView;
        mContext = floatView.getContext();
        mPrefs = mContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        loadPreferences();
    }

    private void loadPreferences() {
        long savedInterval = mPrefs.getLong(KEY_INTERVAL_MS, DEFAULT_INTERVAL_MS);
        mIntervalMs = clampIntervalMs(savedInterval);
        mSelectedKey = MacroKey.fromId(mPrefs.getString(KEY_MACRO_KEY, MacroKey.ENTER.id));
        mCustomText = mPrefs.getString(KEY_CUSTOM_TEXT, "");
        if (mCustomText == null) mCustomText = "";
        mCustomAppendEnter = mPrefs.getBoolean(KEY_CUSTOM_APPEND_ENTER, false);
    }

    private void savePreferences() {
        mPrefs.edit()
                .putLong(KEY_INTERVAL_MS, mIntervalMs)
                .putString(KEY_MACRO_KEY, mSelectedKey.id)
                .putString(KEY_CUSTOM_TEXT, mCustomText)
                .putBoolean(KEY_CUSTOM_APPEND_ENTER, mCustomAppendEnter)
                .apply();
    }

    public void bindViews(View root) {
        mToggleButton = root.findViewById(R.id.macro_toggle_button);
        mConfigButton = root.findViewById(R.id.macro_config_button);
        mSettingsPanel = root.findViewById(R.id.macro_settings_panel);
        mIntervalInput = root.findViewById(R.id.macro_interval_input);
        mIntervalPresetsContainer = root.findViewById(R.id.macro_interval_presets);
        mKeyChipsContainer = root.findViewById(R.id.macro_key_chips);
        mCustomRow = root.findViewById(R.id.macro_custom_row);
        mCustomTextInput = root.findViewById(R.id.macro_custom_input);
        mCustomEnterCheckBox = root.findViewById(R.id.macro_custom_enter_checkbox);
        mPanelStartStopButton = root.findViewById(R.id.macro_panel_start_stop_button);

        if (mToggleButton != null) {
            mToggleButton.setOnClickListener(v -> toggleRunning());
            mToggleButton.setOnLongClickListener(v -> {
                toggleSettingsPanel();
                return true;
            });
        }

        if (mConfigButton != null) {
            mConfigButton.setOnClickListener(v -> toggleSettingsPanel());
        }

        View minusBtn = root.findViewById(R.id.macro_interval_minus);
        if (minusBtn != null) {
            minusBtn.setOnClickListener(v -> stepIntervalSeconds(-1));
        }

        View plusBtn = root.findViewById(R.id.macro_interval_plus);
        if (plusBtn != null) {
            plusBtn.setOnClickListener(v -> stepIntervalSeconds(1));
        }

        View sendNowBtn = root.findViewById(R.id.macro_send_now_button);
        if (sendNowBtn != null) {
            sendNowBtn.setOnClickListener(v -> {
                commitInputsFromFields();
                if (sendMacroKey(true)) {
                    Logger.showToast(mContext,
                            mContext.getString(R.string.macro_sent_toast, getKeyDisplayLabel()),
                            false);
                }
            });
        }

        if (mPanelStartStopButton != null) {
            mPanelStartStopButton.setOnClickListener(v -> {
                commitInputsFromFields();
                toggleRunning();
            });
        }

        View doneBtn = root.findViewById(R.id.macro_panel_done_button);
        if (doneBtn != null) {
            doneBtn.setOnClickListener(v -> {
                commitInputsFromFields();
                hideSettingsPanel();
            });
        }

        if (mIntervalInput != null) {
            mIntervalInput.setOnEditorActionListener((v, actionId, event) -> {
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    commitIntervalField(true);
                    return true;
                }
                return false;
            });
            mIntervalInput.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                }

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {
                }

                @Override
                public void afterTextChanged(Editable s) {
                    if (mSuppressIntervalWatcher) return;
                    Long parsed = parseIntervalMsOrNull(s != null ? s.toString() : null);
                    if (parsed != null) {
                        applyIntervalMs(parsed, false);
                    }
                }
            });
        }

        if (mCustomTextInput != null) {
            mSuppressCustomWatcher = true;
            mCustomTextInput.setText(mCustomText);
            mSuppressCustomWatcher = false;
            mCustomTextInput.setOnEditorActionListener((v, actionId, event) -> {
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    commitInputsFromFields();
                    mCustomTextInput.clearFocus();
                    KeyboardUtils.hideSoftKeyboard(mContext, mCustomTextInput);
                    return true;
                }
                return false;
            });
            mCustomTextInput.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                }

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {
                }

                @Override
                public void afterTextChanged(Editable s) {
                    if (mSuppressCustomWatcher) return;
                    mCustomText = s != null ? s.toString() : "";
                    savePreferences();
                    updateToggleButtonUi();
                }
            });
        }

        if (mCustomEnterCheckBox != null) {
            mCustomEnterCheckBox.setChecked(mCustomAppendEnter);
            mCustomEnterCheckBox.setOnCheckedChangeListener((buttonView, isChecked) -> {
                mCustomAppendEnter = isChecked;
                savePreferences();
                updateToggleButtonUi();
            });
        }

        buildIntervalPresetChips();
        buildKeyChips();
        syncIntervalInputField();
        updateSettingsPanelUi();
        updateToggleButtonUi();
    }

    private void buildIntervalPresetChips() {
        if (mIntervalPresetsContainer == null) return;
        mIntervalPresetsContainer.removeAllViews();
        mIntervalPresetChips.clear();

        for (long presetMs : INTERVAL_PRESETS_MS) {
            TextView chip = createChipView(formatSeconds(presetMs));
            chip.setOnClickListener(v -> {
                applyIntervalMs(presetMs, true);
                if (mIntervalInput != null) mIntervalInput.clearFocus();
            });
            mIntervalPresetsContainer.addView(chip);
            mIntervalPresetChips.put(presetMs, chip);
        }
    }

    private void buildKeyChips() {
        if (mKeyChipsContainer == null) return;
        mKeyChipsContainer.removeAllViews();
        mKeyChips.clear();

        for (MacroKey key : MacroKey.values()) {
            TextView chip = createChipView(key.label);
            chip.setOnClickListener(v -> {
                mSelectedKey = key;
                savePreferences();
                updateSettingsPanelUi();
                updateToggleButtonUi();
            });
            mKeyChipsContainer.addView(chip);
            mKeyChips.put(key, chip);
        }
    }

    private TextView createChipView(String label) {
        TextView chip = new TextView(mContext);
        chip.setText(label);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        chip.setTypeface(Typeface.DEFAULT_BOLD);
        chip.setTextColor(Color.WHITE);
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        int padH = (int) ViewUtils.dpToPx(mContext, 8);
        int padV = (int) ViewUtils.dpToPx(mContext, 4);
        chip.setPadding(padH, padV, padH, padV);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        lp.setMarginEnd((int) ViewUtils.dpToPx(mContext, 5));
        chip.setLayoutParams(lp);
        chip.setBackgroundResource(R.drawable.macro_chip_bg);
        chip.setClickable(true);
        return chip;
    }

    public boolean isSettingsPanelVisible() {
        return mSettingsPanel != null && mSettingsPanel.getVisibility() == View.VISIBLE;
    }

    public View getSettingsPanel() {
        return mSettingsPanel;
    }

    public void toggleSettingsPanel() {
        if (isSettingsPanelVisible()) {
            commitInputsFromFields();
            hideSettingsPanel();
        } else {
            showSettingsPanel();
        }
    }

    public void showSettingsPanel() {
        if (mSettingsPanel == null) return;
        mFloatView.hideVoiceSettingsPanel();
        syncIntervalInputField();
        updateSettingsPanelUi();
        mSettingsPanel.setVisibility(View.VISIBLE);
        mFloatView.changeFocus(true, false);
    }

    public void hideSettingsPanel() {
        if (mSettingsPanel == null) return;
        if (mSettingsPanel.getVisibility() != View.GONE) {
            if (mIntervalInput != null) mIntervalInput.clearFocus();
            if (mCustomTextInput != null) mCustomTextInput.clearFocus();
            KeyboardUtils.hideSoftKeyboard(mContext, mSettingsPanel);
            mSettingsPanel.setVisibility(View.GONE);
        }
    }

    public boolean isRunning() {
        return mRunning;
    }

    public void toggleRunning() {
        if (mRunning) {
            stop(true);
        } else {
            start();
        }
    }

    public void start() {
        commitInputsFromFields();

        if (mSelectedKey == MacroKey.CUSTOM && TextUtils.isEmpty(mCustomText) && !mCustomAppendEnter) {
            Logger.showToast(mContext, mContext.getString(R.string.macro_custom_empty_toast), false);
            showSettingsPanel();
            return;
        }

        TerminalSession session = getActiveSession();
        if (session == null || !session.isRunning()) {
            Logger.showToast(mContext, mContext.getString(R.string.macro_no_session_toast), false);
            return;
        }

        mHandler.removeCallbacks(mFireRunnable);
        mHandler.removeCallbacks(mCountdownRunnable);

        mRunning = true;
        mNextFireElapsedMs = SystemClock.elapsedRealtime() + mIntervalMs;
        mHandler.postDelayed(mFireRunnable, mIntervalMs);
        mHandler.postDelayed(mCountdownRunnable, COUNTDOWN_TICK_MS);

        updateToggleButtonUi();
        updateSettingsPanelUi();
        Logger.showToast(mContext,
                mContext.getString(R.string.macro_started_toast, getKeyDisplayLabel(), formatSeconds(mIntervalMs)),
                false);
    }

    public void stop(boolean showToast) {
        boolean wasRunning = mRunning;
        mRunning = false;
        mNextFireElapsedMs = 0L;
        mHandler.removeCallbacks(mFireRunnable);
        mHandler.removeCallbacks(mCountdownRunnable);

        updateToggleButtonUi();
        updateSettingsPanelUi();

        if (showToast && wasRunning) {
            Logger.showToast(mContext, mContext.getString(R.string.macro_stopped_toast), false);
        }
    }

    public void cleanup() {
        mRunning = false;
        mHandler.removeCallbacksAndMessages(null);
    }

    private void stepIntervalSeconds(int deltaSeconds) {
        long currentWholeSeconds = Math.max(1L, Math.round(mIntervalMs / 1000.0));
        long nextSeconds = Math.max(1L, currentWholeSeconds + deltaSeconds);
        applyIntervalMs(nextSeconds * 1000L, true);
    }

    private void commitInputsFromFields() {
        commitIntervalField(false);
        if (mCustomTextInput != null) {
            mCustomText = mCustomTextInput.getText() != null ? mCustomTextInput.getText().toString() : "";
        }
        if (mCustomEnterCheckBox != null) {
            mCustomAppendEnter = mCustomEnterCheckBox.isChecked();
        }
        savePreferences();
    }

    private void commitIntervalField(boolean normalizeDisplay) {
        if (mIntervalInput == null) return;
        Long parsed = parseIntervalMsOrNull(mIntervalInput.getText() != null ? mIntervalInput.getText().toString() : null);
        if (parsed != null) {
            applyIntervalMs(parsed, normalizeDisplay);
        } else if (normalizeDisplay) {
            syncIntervalInputField();
        }
    }

    private void applyIntervalMs(long rawMs, boolean updateInputText) {
        long clamped = clampIntervalMs(rawMs);
        boolean changed = (clamped != mIntervalMs);
        mIntervalMs = clamped;
        savePreferences();

        if (updateInputText) {
            syncIntervalInputField();
        }

        if (mRunning && changed) {
            mHandler.removeCallbacks(mFireRunnable);
            mNextFireElapsedMs = SystemClock.elapsedRealtime() + mIntervalMs;
            mHandler.postDelayed(mFireRunnable, mIntervalMs);
        }

        updateSettingsPanelUi();
        updateToggleButtonUi();
    }

    private void syncIntervalInputField() {
        if (mIntervalInput == null) return;
        mSuppressIntervalWatcher = true;
        String formatted = formatSecondsNumber(mIntervalMs);
        mIntervalInput.setText(formatted);
        mIntervalInput.setSelection(formatted.length());
        mSuppressIntervalWatcher = false;
    }

    private void updateSettingsPanelUi() {
        for (Map.Entry<Long, TextView> entry : mIntervalPresetChips.entrySet()) {
            boolean selected = entry.getKey() == mIntervalMs;
            entry.getValue().setBackgroundResource(selected ? R.drawable.macro_chip_selected_bg : R.drawable.macro_chip_bg);
        }

        for (Map.Entry<MacroKey, TextView> entry : mKeyChips.entrySet()) {
            boolean selected = entry.getKey() == mSelectedKey;
            entry.getValue().setBackgroundResource(selected ? R.drawable.macro_chip_selected_bg : R.drawable.macro_chip_bg);
        }

        if (mCustomRow != null) {
            mCustomRow.setVisibility(mSelectedKey == MacroKey.CUSTOM ? View.VISIBLE : View.GONE);
        }

        if (mPanelStartStopButton != null) {
            mPanelStartStopButton.setText(mRunning ? R.string.macro_stop : R.string.macro_start);
            mPanelStartStopButton.setBackgroundResource(mRunning ? R.drawable.macro_pill_active_bg : R.drawable.macro_chip_selected_bg);
        }
    }

    private void updateToggleButtonUi() {
        if (mToggleButton == null) return;

        String keyLabel = getKeyDisplayLabel();
        if (mRunning) {
            String timeText;
            if (mIntervalMs < 1000L) {
                timeText = formatSeconds(mIntervalMs);
            } else {
                long remainingMs = Math.max(0L, mNextFireElapsedMs - SystemClock.elapsedRealtime());
                long remainingSec = Math.max(1L, (long) Math.ceil(remainingMs / 1000.0));
                timeText = remainingSec + "s";
            }
            mToggleButton.setText("\u25A0 " + keyLabel + " " + timeText);
            mToggleButton.setBackgroundResource(R.drawable.macro_pill_active_bg);
        } else {
            mToggleButton.setText("\u25B6 " + keyLabel + " " + formatSeconds(mIntervalMs));
            mToggleButton.setBackgroundResource(R.drawable.macro_pill_idle_bg);
        }
    }

    private String getKeyDisplayLabel() {
        if (mSelectedKey == MacroKey.CUSTOM) {
            if (TextUtils.isEmpty(mCustomText)) {
                return mCustomAppendEnter ? "\u21B5" : "Custom";
            }
            String compact = mCustomText.replace("\r", "").replace("\n", " ");
            if (compact.length() > 6) {
                compact = compact.substring(0, 6) + "\u2026";
            }
            return mCustomAppendEnter ? (compact + "\u21B5") : compact;
        }
        return mSelectedKey.label;
    }

    private TerminalSession getActiveSession() {
        TerminalView terminalView = mFloatView.getTerminalView();
        return terminalView != null ? terminalView.mTermSession : null;
    }

    private boolean sendMacroKey(boolean showEmptyToast) {
        TerminalSession session = getActiveSession();
        if (session == null || !session.isRunning()) {
            if (showEmptyToast) {
                Logger.showToast(mContext, mContext.getString(R.string.macro_no_session_toast), false);
            }
            return false;
        }

        String payload = resolvePayload(session);
        if (TextUtils.isEmpty(payload)) {
            if (showEmptyToast) {
                Logger.showToast(mContext, mContext.getString(R.string.macro_custom_empty_toast), false);
            }
            return false;
        }

        session.write(payload);
        return true;
    }

    private String resolvePayload(TerminalSession session) {
        if (mSelectedKey == MacroKey.CUSTOM) {
            String normalized = mCustomText != null
                    ? mCustomText.replace("\r\n", "\r").replace("\n", "\r")
                    : "";
            return mCustomAppendEnter ? (normalized + "\r") : normalized;
        }

        if (mSelectedKey.keyCode != -1) {
            TerminalEmulator emulator = session.getEmulator();
            if (emulator != null) {
                String code = KeyHandler.getCode(
                        mSelectedKey.keyCode,
                        0,
                        emulator.isCursorKeysApplicationMode(),
                        emulator.isKeypadApplicationMode()
                );
                if (code != null && !code.isEmpty()) {
                    return code;
                }
            }
        }

        return mSelectedKey.fallbackSequence;
    }

    public static long clampIntervalMs(long ms) {
        return Math.max(MIN_INTERVAL_MS, Math.min(MAX_INTERVAL_MS, ms));
    }

    public static Long parseIntervalMsOrNull(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;
        try {
            double seconds = Double.parseDouble(trimmed);
            if (Double.isNaN(seconds) || Double.isInfinite(seconds) || seconds <= 0.0) {
                return null;
            }
            long ms = Math.round(seconds * 1000.0);
            return clampIntervalMs(ms);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static String formatSeconds(long ms) {
        return formatSecondsNumber(ms) + "s";
    }

    public static String formatSecondsNumber(long ms) {
        long clamped = clampIntervalMs(ms);
        if (clamped % 1000L == 0L) {
            return String.valueOf(clamped / 1000L);
        }
        return String.format(Locale.US, "%.1f", clamped / 1000.0);
    }
}
