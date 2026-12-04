package com.libremobileos.freeform.server;

import static com.libremobileos.freeform.server.Debug.dlog;

import android.annotation.SuppressLint;
import android.app.ActivityOptions;
import android.app.ActivityThread;
import android.app.IApplicationThread;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.UserHandle;
import android.util.Slog;
import android.view.Display;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import com.libremobileos.freeform.ILMOFreeformDisplayCallback;
import com.libremobileos.freeform.server.ui.AppConfig;
import com.libremobileos.freeform.server.ui.FreeformConfig;

public class LMOFreeformServiceHolder {
    private static final String TAG = "LMOFreeform/LMOFreeformServiceManager";

    @SuppressLint("StaticFieldLeak")
    private static volatile LMOFreeformUIService lmoFreeformUIService = null;
    private static volatile LMOFreeformService lmoFreeformService = null;

    public static void init(LMOFreeformUIService uiService, LMOFreeformService freeformService) {
        lmoFreeformUIService = uiService;
        lmoFreeformService = freeformService;
    }

    public static boolean ping() {
        try {
            return lmoFreeformUIService != null && lmoFreeformUIService.ping();
        } catch (Exception e) {
            Slog.e(TAG, e.toString());
            return false;
        }
    }

    public static void createDisplay(FreeformConfig freeformConfig, AppConfig appConfig, Surface surface, ILMOFreeformDisplayCallback callback) {
        LMOFreeformService service = lmoFreeformService;
        if (service == null) {
            Slog.e(TAG, "createDisplay failed: lmoFreeformService is null");
            return;
        }
        String displayName = appConfig.getPackageName() + "," + appConfig.getActivityName() + "," + appConfig.getUserId();
        service.createFreeform(
                displayName,
                callback,
                freeformConfig.getFreeformWidth(),
                freeformConfig.getFreeformHeight(),
                freeformConfig.getDensityDpi(),
                freeformConfig.getSecure(),
                freeformConfig.getOwnContentOnly(),
                freeformConfig.getShouldShowSystemDecorations(),
                surface,
                freeformConfig.getRefreshRate(),
                freeformConfig.getPresentationDeadlineNanos()
        );
    }

    public static boolean startApp(Context context, AppConfig appConfig, int displayId) {
        dlog(TAG, "startApp " + appConfig + " displayId=" + displayId);
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(appConfig.getPackageName(), appConfig.getActivityName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.setAction(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            ActivityOptions activityOptions = ActivityOptions.makeBasic();
            activityOptions.setLaunchDisplayId(displayId);
            activityOptions.setCallerDisplayId(displayId);
            context.startActivityAsUser(intent, activityOptions.toBundle(), new UserHandle(appConfig.getUserId()));
            return true;
        } catch (Exception e) {
            Slog.e(TAG, "startApp failed", e);
            return false;
        }
    }

    public static void startPendingIntent(PendingIntent pendingIntent, int displayId) {
        ActivityOptions activityOptions = ActivityOptions.makeBasic();
        activityOptions.setLaunchDisplayId(displayId);
        activityOptions.setCallerDisplayId(displayId);

        final IApplicationThread app = ActivityThread.currentActivityThread()
                .getApplicationThread();
        try {
            SystemServiceHolder.activityManager.sendIntentSender(
                    app,
                    pendingIntent.getTarget(),
                    pendingIntent.getWhitelistToken(),
                    0,
                    null,
                    null,
                    null,
                    null,
                    activityOptions.toBundle()
            );
        } catch (RemoteException e) {
            Slog.e(TAG, "startPendingIntent failed!", e);
        }
    }

    public static boolean touch(MotionEvent event, int displayId) {
        LMOFreeformService service = lmoFreeformService;
        if (service == null || displayId == Display.INVALID_DISPLAY) {
            return false;
        }
        return service.injectInputEvent(event, displayId);
    }

    public static void back(int displayId) {
        LMOFreeformService service = lmoFreeformService;
        if (service == null || displayId == Display.INVALID_DISPLAY) {
            return;
        }
        KeyEvent down = new KeyEvent(
                SystemClock.uptimeMillis(),
                SystemClock.uptimeMillis(),
                KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_BACK,
                0
        );
        down.setSource(InputDevice.SOURCE_KEYBOARD);
        KeyEvent up = new KeyEvent(
                SystemClock.uptimeMillis(),
                SystemClock.uptimeMillis(),
                KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_BACK,
                0
        );
        up.setSource(InputDevice.SOURCE_KEYBOARD);
        service.injectInputEvent(down, displayId);
        service.injectInputEvent(up, displayId);
    }

    public static void resizeFreeform(IBinder token, int width, int height, int density) {
        LMOFreeformUIService uiService = lmoFreeformUIService;
        if (uiService == null) return;
        uiService.resizeFreeform(token, width, height, density);
    }

    public static void releaseFreeform(IBinder token) {
        LMOFreeformUIService uiService = lmoFreeformUIService;
        if (uiService == null) return;
        uiService.releaseFreeform(token);
    }
}
