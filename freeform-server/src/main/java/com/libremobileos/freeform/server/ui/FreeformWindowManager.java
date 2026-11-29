package com.libremobileos.freeform.server.ui;

import static com.libremobileos.freeform.server.Debug.dlog;

import android.app.PendingIntent;
import android.content.Context;
import android.os.Handler;

import java.util.concurrent.ConcurrentHashMap;

public class FreeformWindowManager {
    private static final ConcurrentHashMap<String, FreeformWindow> freeformWindows = new ConcurrentHashMap<>(4);
    private static final String TAG = "FreeformWindowManager";

    public static void addWindow(
            Handler handler, Context context,
            String packageName, String activityName, int userId, int taskId,
            PendingIntent pendingIntent, int width, int height, int densityDpi) {
        String freeformId = packageName + "," + activityName + "," + userId;
        FreeformWindow oldWindow = freeformWindows.remove(freeformId);
        if (oldWindow != null) {
            oldWindow.close();
            oldWindow.destroy("addWindow", false);
        }
        AppConfig appConfig = new AppConfig(packageName, activityName, pendingIntent, userId, taskId);
        FreeformConfig freeformConfig = new FreeformConfig(width, height, densityDpi);
        FreeformWindow window = new FreeformWindow(handler, context, appConfig, freeformConfig);
        dlog(TAG, "addWindow: " + packageName + "/" + activityName + ", freeformId=" + freeformId
                + ", existing freeformWindows=" + freeformWindows.keySet());
        if (window.isWindowDestroyed()) {
            return;
        }
        FreeformWindow raceWindow = freeformWindows.put(freeformId, window);
        if (raceWindow != null && raceWindow != window) {
            raceWindow.close();
            raceWindow.destroy("addWindow:race", false);
        }
    }

    /**
     * @param freeformId packageName,activityName,userId
     */
    public static void removeWindow(String freeformId, Boolean close) {
        if (freeformId == null) return;
        FreeformWindow removedWindow = freeformWindows.remove(freeformId);
        if (Boolean.TRUE.equals(close) && removedWindow != null) {
            removedWindow.close();
        }
    }

    public static void removeWindow(String freeformId) {
        removeWindow(freeformId, false /*close*/);
    }

    public static void removeWindow(String freeformId, FreeformWindow expected) {
        if (freeformId == null || expected == null) return;
        freeformWindows.remove(freeformId, expected);
    }
}
