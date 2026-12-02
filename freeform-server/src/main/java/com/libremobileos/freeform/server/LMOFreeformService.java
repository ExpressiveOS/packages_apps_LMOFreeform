package com.libremobileos.freeform.server;

import static com.libremobileos.freeform.server.Debug.dlog;

import android.hardware.display.DisplayManagerInternal;
import android.util.Slog;
import android.view.Display;
import android.view.InputEvent;
import android.view.Surface;

import com.libremobileos.freeform.ILMOFreeformDisplayCallback;

public class LMOFreeformService {
    private static final String TAG = "LMOFreeform/LMOFreeformService";

    private DisplayManagerInternal displayManager = null;

    public LMOFreeformService(DisplayManagerInternal displayManager) {
        this.displayManager = displayManager;
    }

    public void createFreeform(String name, ILMOFreeformDisplayCallback callback,
                               int width, int height, int densityDpi, boolean secure,
                               boolean ownContentOnly, boolean shouldShowSystemDecorations, Surface surface,
                               float refreshRate, long presentationDeadlineNanos) {
        displayManager.createFreeformLocked(name, callback,
                width, height, densityDpi, secure,
                ownContentOnly, shouldShowSystemDecorations, surface,
                refreshRate, presentationDeadlineNanos);
        dlog(TAG, "createFreeform");
    }

    public boolean injectInputEvent(InputEvent event, int displayId) {
        if (event == null || displayId == Display.INVALID_DISPLAY) {
            return false;
        }
        if (SystemServiceHolder.inputManagerService == null) {
            Slog.w(TAG, "injectInputEvent skipped: inputManagerService is null");
            return false;
        }
        try {
            event.setDisplayId(displayId);
            return SystemServiceHolder.inputManagerService.injectInputEvent(event, 0);
        } catch (Exception e) {
            Slog.w(TAG, "injectInputEvent failed for displayId=" + displayId, e);
            return false;
        }
    }

    public boolean isRunning() {
        return null != SystemServiceHolder.inputManagerService;
    }
}
