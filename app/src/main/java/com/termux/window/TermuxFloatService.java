package com.termux.window;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;

import androidx.annotation.Nullable;
import android.view.LayoutInflater;
import android.view.View;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.termux.shared.data.IntentUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.notification.NotificationUtils;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_FLOAT_APP.TERMUX_FLOAT_SERVICE;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalSession;

public class TermuxFloatService extends Service {

    private TermuxFloatView mFloatingWindow;

    private TermuxSession mSession;

    private boolean mVisibleWindow = true;

    private static final String LOG_TAG = "TermuxFloatService";

    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());
    private static volatile TermuxFloatService sInstance;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        sInstance = this;
        runStartForeground();
        TermuxFloatApplication.setLogConfig(this, false);
        Logger.logVerbose(LOG_TAG, "onCreate");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        sInstance = this;
        Logger.logDebug(LOG_TAG, "onStartCommand");

        // Run again in case service is already started and onCreate() is not called
        runStartForeground();

        if (mFloatingWindow == null && !initializeFloatView())
            return Service.START_NOT_STICKY;

        String action = null;
        if (intent != null) {
            Logger.logVerboseExtended(LOG_TAG, "Received intent:\n" + IntentUtils.getIntentString(intent));
            action = intent.getAction();
        }

        if (action != null) {
            switch (action) {
                case TERMUX_FLOAT_SERVICE.ACTION_STOP_SERVICE:
                    actionStopService();
                    break;
                case TERMUX_FLOAT_SERVICE.ACTION_SHOW:
                    setVisible(true);
                    break;
                case TERMUX_FLOAT_SERVICE.ACTION_HIDE:
                    setVisible(false);
                    break;
                default:
                    Logger.logError(LOG_TAG, "Invalid action: \"" + action + "\"");
                    break;
            }
        } else if (!mVisibleWindow) {
            // Show window if hidden when launched through launcher icon.
            setVisible(true);
        }

        return Service.START_NOT_STICKY;

    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        Logger.logVerbose(LOG_TAG, "onDestroy");
        if (sInstance == this) sInstance = null;

        if (mFloatingWindow != null)
            mFloatingWindow.closeFloatingWindow();

        runStopForeground();
    }
    /** Request to stop service. */
    public void requestStopService() {
        Logger.logDebug(LOG_TAG, "Requesting to stop service");
        runStopForeground();
        stopSelf();
    }

    /** Process action to stop service. */
    private void actionStopService() {
        if (mSession != null)
            mSession.killIfExecuting(this, false);
        requestStopService();
    }

    /** Make service run in foreground mode. */
    private void runStartForeground() {
        setupNotificationChannel();
        startForeground(TermuxConstants.TERMUX_FLOAT_APP_NOTIFICATION_ID, buildNotification());
    }

    /** Make service leave foreground mode. */
    private void runStopForeground() {
        stopForeground(true);
    }



    private void setupNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;

        NotificationUtils.setupNotificationChannel(this, TermuxConstants.TERMUX_FLOAT_APP_NOTIFICATION_CHANNEL_ID,
                TermuxConstants.TERMUX_FLOAT_APP_NOTIFICATION_CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
    }

    private Notification buildNotification() {
        final Resources res = getResources();

        final String baseText = res.getString(mVisibleWindow ? R.string.notification_message_visible : R.string.notification_message_hidden);
        final String notificationText = (mFloatingWindow != null && mFloatingWindow.isVoiceActive())
                ? res.getString(R.string.notification_voice_prefix, baseText)
                : baseText;

        final String intentAction = mVisibleWindow ? TERMUX_FLOAT_SERVICE.ACTION_HIDE : TERMUX_FLOAT_SERVICE.ACTION_SHOW;
        Intent notificationIntent = new Intent(this, TermuxFloatService.class).setAction(intentAction);
        PendingIntent contentIntent = PendingIntent.getService(this, 0, notificationIntent,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);

        // Build the notification
        Notification.Builder builder =  NotificationUtils.geNotificationBuilder(this,
                TermuxConstants.TERMUX_FLOAT_APP_NOTIFICATION_CHANNEL_ID, Notification.PRIORITY_LOW,
                TermuxConstants.TERMUX_FLOAT_APP_NAME, notificationText, null,
                contentIntent, null, NotificationUtils.NOTIFICATION_MODE_SILENT);
        if (builder == null)  return null;

        // No need to show a timestamp:
        builder.setShowWhen(false);

        // Set notification icon
        builder.setSmallIcon(R.mipmap.ic_service_notification);

        // Set background color for small notification icon
        builder.setColor(0xFF000000);

        // TermuxSessions are always ongoing
        builder.setOngoing(true);

        // Set Exit button action
        Intent exitIntent = new Intent(this, TermuxFloatService.class).setAction(TERMUX_FLOAT_SERVICE.ACTION_STOP_SERVICE);
        builder.addAction(android.R.drawable.ic_delete, res.getString(R.string.notification_action_exit),
                PendingIntent.getService(this, 0, exitIntent,
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0));

        // Quick shortcut to Android Accessibility Settings for Device Control
        Intent accIntent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        builder.addAction(android.R.drawable.ic_menu_manage, res.getString(R.string.notification_action_accessibility),
                PendingIntent.getActivity(this, 1, accIntent,
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0));

        return builder.build();
    }



    @SuppressLint("InflateParams")
    private boolean initializeFloatView() {
        boolean floatWindowWasNull = false;
        if (mFloatingWindow == null) {
            mFloatingWindow = (TermuxFloatView) ((LayoutInflater)
                    getSystemService(Context.LAYOUT_INFLATER_SERVICE)).inflate(R.layout.activity_main, null);
            floatWindowWasNull = true;
        }

        mFloatingWindow.initFloatView(this);

        mSession = createTermuxSession(
                new ExecutionCommand(0, null, null, null, mFloatingWindow.getProperties().getDefaultWorkingDirectory(), ExecutionCommand.Runner.TERMINAL_SESSION.getName(), false), null);
        if (mSession == null)
            return false;
        mFloatingWindow.getTerminalView().attachSession(mSession.getTerminalSession());

        try {
            mFloatingWindow.launchFloatingWindow();
        } catch (Exception e) {
            Logger.logStackTrace(LOG_TAG, e);
            // Settings.canDrawOverlays() does not work (always returns false, perhaps due to sharedUserId?).
            // So instead we catch the exception and prompt here.
            startActivity(new Intent(this, TermuxFloatPermissionActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            requestStopService();
            return false;
        }

        if (floatWindowWasNull)
            Logger.showToast(this, getString(R.string.initial_instruction_toast), true);

        return true;
    }

    private void setVisible(boolean newVisibility) {
        mVisibleWindow = newVisibility;
        mFloatingWindow.setVisibility(newVisibility ? View.VISIBLE : View.GONE);
        updateNotification();
    }

    private void updateNotification() {
        Notification notification = buildNotification();
        if (notification != null) {
            ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE))
                    .notify(TermuxConstants.TERMUX_FLOAT_APP_NOTIFICATION_ID, notification);
        }
    }

    public static void refreshNotification() {
        TermuxFloatService svc = sInstance;
        if (svc == null) return;
        sMainHandler.post(() -> {
            if (sInstance == svc) {
                svc.updateNotification();
            }
        });
    }

    public static void onVoicePermissionResult(boolean granted) {
        TermuxFloatService svc = sInstance;
        if (svc == null || svc.mFloatingWindow == null) return;
        sMainHandler.post(() -> {
            if (svc.mFloatingWindow != null) {
                svc.mFloatingWindow.onVoicePermissionResult(granted);
            }
        });
    }

    public static boolean isFloatCurrentlyVisible() {
        TermuxFloatService svc = sInstance;
        if (svc == null || svc.mFloatingWindow == null) return false;
        return svc.mVisibleWindow && svc.mFloatingWindow.getVisibility() == View.VISIBLE;
    }

    public static boolean setFloatVisible(boolean visible) {
        TermuxFloatService svc = sInstance;
        if (svc == null || svc.mFloatingWindow == null) return false;
        sMainHandler.post(() -> {
            if (svc.mFloatingWindow != null) {
                svc.setVisible(visible);
            }
        });
        return true;
    }

    public static void setTemporarilyHiddenSync(boolean hidden, long timeoutMs) {
        TermuxFloatService svc = sInstance;
        if (svc == null || svc.mFloatingWindow == null) return;
        CountDownLatch latch = new CountDownLatch(1);
        sMainHandler.post(() -> {
            try {
                if (svc.mFloatingWindow != null) {
                    if (hidden) {
                        svc.mFloatingWindow.setVisibility(View.INVISIBLE);
                    } else {
                        svc.mFloatingWindow.setVisibility(svc.mVisibleWindow ? View.VISIBLE : View.GONE);
                    }
                }
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    public static boolean doesFloatCoverPoint(float px, float py) {
        TermuxFloatService svc = sInstance;
        if (svc == null || svc.mFloatingWindow == null || !svc.mVisibleWindow) return false;
        AtomicBoolean covers = new AtomicBoolean(false);
        CountDownLatch latch = new CountDownLatch(1);
        sMainHandler.post(() -> {
            try {
                TermuxFloatView fv = svc.mFloatingWindow;
                if (fv != null && fv.getVisibility() == View.VISIBLE && fv.isAttachedToWindow()) {
                    int[] loc = new int[2];
                    fv.getLocationOnScreen(loc);
                    int w = fv.getWidth();
                    int h = fv.getHeight();
                    if (px >= loc[0] && px <= loc[0] + w && py >= loc[1] && py <= loc[1] + h) {
                        covers.set(true);
                    }
                }
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(150, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return covers.get();
    }



    /** Create a {@link TermuxSession}. */
    @Nullable
    public synchronized TermuxSession createTermuxSession(ExecutionCommand executionCommand, String sessionName) {
        if (executionCommand == null) return null;

        Logger.logDebug(LOG_TAG, "Creating \"" + executionCommand.getCommandIdAndLabelLogString() + "\" TermuxSession");

        if (ExecutionCommand.Runner.APP_SHELL.getName().equals(executionCommand.runner)) {
            Logger.logDebug(LOG_TAG, "Ignoring a background execution command passed to createTermuxSession()");
            return null;
        }

        if (Logger.getLogLevel() >= Logger.LOG_LEVEL_VERBOSE)
            Logger.logVerboseExtended(LOG_TAG, executionCommand.toString());

        executionCommand.shellName = sessionName;
        executionCommand.terminalTranscriptRows = mFloatingWindow.getProperties().getTerminalTranscriptRows();
        TermuxSession newTermuxSession = TermuxSession.execute(this, executionCommand,
                mFloatingWindow.getTermuxFloatSessionClient(), null, new TermuxShellEnvironment(),
                null, executionCommand.isPluginExecutionCommand);
        if (newTermuxSession == null) {
            Logger.logError(LOG_TAG, "Failed to execute new TermuxSession command for:\n" + executionCommand.getCommandIdAndLabelLogString());
            return null;
        }

        // Emulator won't be set at this point so colors won't be set by TermuxFloatSessionClient.checkForFontAndColors()
        mFloatingWindow.reloadViewStyling();

        return newTermuxSession;
    }

    public TermuxSession getTermuxSession() {
        return mSession;
    }

    public TerminalSession getCurrentSession() {
        return mSession != null ? mSession.getTerminalSession() : null;
    }

}
