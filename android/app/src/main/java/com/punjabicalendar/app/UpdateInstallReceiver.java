package com.punjabicalendar.app;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import java.lang.ref.WeakReference;
import java.util.Locale;

/**
 * Non-exported BroadcastReceiver for PackageInstaller.Session commits (used on Android 5.0-6.0,
 * API 21-23, so update APKs remain inside private internal cache storage).
 */
public class UpdateInstallReceiver extends BroadcastReceiver {
    static final String ACTION_INSTALL_COMMIT = "com.punjabicalendar.app.action.UPDATE_INSTALL_COMMIT";
    static final String EXTRA_EXPECTED_SESSION_ID = "com.punjabicalendar.app.extra.EXPECTED_SESSION_ID";

    private static final int URI_GRANT_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION
            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;

    interface FailureListener {
        void onSessionInstallFailed();
    }

    private static volatile WeakReference<FailureListener> failureListenerRef = new WeakReference<>(null);

    static void setFailureListener(FailureListener listener) {
        failureListenerRef = new WeakReference<>(listener);
    }

    static PendingIntent createCommitPendingIntent(Context context, int sessionId) {
        Context appCtx = context.getApplicationContext();
        Intent intent = new Intent(appCtx, UpdateInstallReceiver.class);
        intent.setAction(ACTION_INSTALL_COMMIT);
        intent.setPackage(appCtx.getPackageName());
        intent.putExtra(EXTRA_EXPECTED_SESSION_ID, sessionId);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        return PendingIntent.getBroadcast(appCtx, sessionId, intent, flags);
    }

    static int sanitizeConfirmationFlags(int rawFlags) {
        return (rawFlags & ~URI_GRANT_FLAGS) | Intent.FLAG_ACTIVITY_NEW_TASK;
    }

    static boolean isSafeConfirmationParameters(
            String action,
            int expectedSessionId,
            int actualSessionId,
            String ownPackageName,
            String dataScheme,
            String dataAuthority,
            String resolvedPackageName,
            String resolvedActivityName,
            int resolvedAppFlags) {
        if (!ACTION_INSTALL_COMMIT.equals(action)) {
            return false;
        }
        if (expectedSessionId < 0 || actualSessionId < 0 || expectedSessionId != actualSessionId) {
            return false;
        }
        if (ownPackageName == null || ownPackageName.isEmpty()) {
            return false;
        }
        if (dataScheme != null) {
            String scheme = dataScheme.toLowerCase(Locale.ROOT);
            if ("file".equals(scheme)) {
                return false;
            }
            if ("content".equals(scheme) && dataAuthority != null
                    && dataAuthority.toLowerCase(Locale.ROOT).startsWith(ownPackageName.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        if (resolvedPackageName == null || resolvedPackageName.isEmpty()
                || resolvedActivityName == null || resolvedActivityName.isEmpty()) {
            return false;
        }
        if (ownPackageName.equals(resolvedPackageName)) {
            return false;
        }
        int systemMask = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP;
        return (resolvedAppFlags & systemMask) != 0;
    }

    @SuppressWarnings("deprecation")
    private static Intent extractConfirmationIntent(Intent broadcast) {
        if (Build.VERSION.SDK_INT >= 33) {
            return broadcast.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
        }
        Object raw = broadcast.getParcelableExtra(Intent.EXTRA_INTENT);
        return raw instanceof Intent ? (Intent) raw : null;
    }

    private static void abandonQuietly(Context context, int sessionId) {
        if (sessionId < 0) return;
        try {
            context.getPackageManager().getPackageInstaller().abandonSession(sessionId);
        } catch (Exception ignored) {
        }
    }

    private static void notifyFailure() {
        FailureListener listener = failureListenerRef.get();
        if (listener != null) {
            listener.onSessionInstallFailed();
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null || !ACTION_INSTALL_COMMIT.equals(intent.getAction())) {
            return;
        }
        int expectedSessionId = intent.getIntExtra(EXTRA_EXPECTED_SESSION_ID, -1);
        int actualSessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -2);
        if (expectedSessionId < 0 || expectedSessionId != actualSessionId) {
            return;
        }

        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = extractConfirmationIntent(intent);
            if (confirm == null) {
                abandonQuietly(context, actualSessionId);
                notifyFailure();
                return;
            }
            PackageManager pm = context.getPackageManager();
            ResolveInfo resolved = pm.resolveActivity(confirm, 0);
            ActivityInfo actInfo = resolved != null ? resolved.activityInfo : null;
            ApplicationInfo appInfo = actInfo != null ? actInfo.applicationInfo : null;
            Uri data = confirm.getData();

            boolean safe = actInfo != null && appInfo != null && isSafeConfirmationParameters(
                    intent.getAction(),
                    expectedSessionId,
                    actualSessionId,
                    context.getPackageName(),
                    data != null ? data.getScheme() : null,
                    data != null ? data.getAuthority() : null,
                    actInfo.packageName,
                    actInfo.name,
                    appInfo.flags);
            if (!safe) {
                abandonQuietly(context, actualSessionId);
                notifyFailure();
                return;
            }

            // Prevent confused-deputy URI grants and pin the verified system installer component
            confirm.setClipData(null);
            confirm.setFlags(sanitizeConfirmationFlags(confirm.getFlags()));
            confirm.setComponent(new ComponentName(actInfo.packageName, actInfo.name));
            try {
                context.startActivity(confirm);
            } catch (Exception e) {
                abandonQuietly(context, actualSessionId);
                notifyFailure();
            }
            return;
        }

        if (status != PackageInstaller.STATUS_SUCCESS) {
            abandonQuietly(context, actualSessionId);
            notifyFailure();
        }
    }
}
