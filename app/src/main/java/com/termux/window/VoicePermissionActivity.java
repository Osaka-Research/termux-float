package com.termux.window;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;

import com.termux.shared.logger.Logger;

/**
 * Transparent helper activity to request RECORD_AUDIO runtime permission
 * on behalf of the floating overlay service.
 */
public class VoicePermissionActivity extends Activity {

    private static final int REQ_RECORD_AUDIO = 4791;
    private static final String LOG_TAG = "VoicePermissionActivity";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            TermuxFloatService.onVoicePermissionResult(true);
            finish();
            return;
        }

        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_RECORD_AUDIO) {
            finish();
            return;
        }

        boolean granted = grantResults != null
                && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED;

        if (!granted) {
            boolean canAskAgain = shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO);
            if (!canAskAgain) {
                Logger.logWarn(LOG_TAG, "RECORD_AUDIO permanently denied; opening app settings");
                Logger.showToast(this, getString(R.string.voice_permission_settings_toast), true);
                try {
                    Intent settingsIntent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName()));
                    settingsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(settingsIntent);
                } catch (Exception e) {
                    Logger.logStackTrace(LOG_TAG, e);
                }
            } else {
                Logger.showToast(this, getString(R.string.voice_permission_denied_toast), false);
            }
        }

        TermuxFloatService.onVoicePermissionResult(granted);
        finish();
    }
}
