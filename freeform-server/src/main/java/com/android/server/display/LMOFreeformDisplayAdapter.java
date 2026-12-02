package com.android.server.display;

import static com.android.server.display.DisplayDeviceInfo.FLAG_TRUSTED;

import android.content.Context;
import android.os.Handler;
import android.os.IBinder;
import android.os.Message;
import android.os.Process;
import android.os.RemoteException;
import android.util.ArrayMap;
import android.util.Slog;
import android.view.Display;
import android.view.DisplayShape;
import android.view.Surface;
import android.view.SurfaceControl;

import java.io.PrintWriter;
import java.util.concurrent.atomic.AtomicInteger;

import com.android.server.display.feature.DisplayManagerFlags;
import com.android.server.display.utils.DebugTransactionDetails;
import com.libremobileos.freeform.ILMOFreeformDisplayCallback;

public class LMOFreeformDisplayAdapter extends DisplayAdapter {
    private static final AtomicInteger sNextModeId = new AtomicInteger(1_000_000);
    private static final String TAG = "LMOFreeform/LMOFreeformDisplayAdapter";
    // Unique id prefix for freeform displays.
    public static final String UNIQUE_ID_PREFIX = "lmo-freeform:";

    private final ArrayMap<IBinder, FreeformDisplayDevice> mFreeformDisplayDevices =
            new ArrayMap<>();
    private final ArrayMap<FreeformDisplayDevice, ILMOFreeformDisplayCallback> lmoFreeformDisplayCallbackArrayMap =
            new ArrayMap<>();

    private final Handler mHandler;
    private final Handler mUiHandler;
    private final LogicalDisplayMapper mLogicalDisplayMapper;

    public LMOFreeformDisplayAdapter(
            DisplayManagerService.SyncRoot syncRoot,
            Context context,
            Handler handler,
            DisplayDeviceRepository listener,
            LogicalDisplayMapper logicalDisplayMapper,
            Handler uiHandler,
            DisplayManagerFlags featureFlags
    ) {
        super(syncRoot, context, handler, listener, TAG, featureFlags);
        mHandler = handler;
        mUiHandler = uiHandler;
        mLogicalDisplayMapper = logicalDisplayMapper;
    }

    @Override
    public void dumpLocked(PrintWriter pw) {
        super.dumpLocked(pw);
    }

    @Override
    public void registerLocked() {
        super.registerLocked();
    }

    /**
     * Create a freeform DisplayDevice
     */
    public void createFreeformLocked(String name, ILMOFreeformDisplayCallback callback,
                                     int width, int height, int densityDpi,
                                     boolean secure, boolean ownContentOnly, boolean shouldShowSystemDecorations,
                                     Surface surface, float refreshRate, long presentationDeadlineNanos) {
        if (callback == null || surface == null || width <= 0 || height <= 0 || densityDpi <= 0) {
            Slog.w(TAG, "createFreeformLocked ignored invalid arguments: name=" + name
                    + " width=" + width + " height=" + height + " densityDpi=" + densityDpi);
            return;
        }
        synchronized (getSyncRoot()) {
            IBinder appToken = callback.asBinder();
            FreeformDisplayDevice existing = mFreeformDisplayDevices.remove(appToken);
            if (existing != null) {
                lmoFreeformDisplayCallbackArrayMap.remove(existing);
                existing.destroyLocked(false);
                unlinkToDeathSafe(appToken, existing);
                sendDisplayDeviceEventLocked(existing, DISPLAY_DEVICE_EVENT_REMOVED);
            }

            FreeformFlags flags = new FreeformFlags(secure, ownContentOnly, shouldShowSystemDecorations);
            IBinder displayToken = DisplayControl.createVirtualDisplay(
                    name, flags.mSecure, true /* optimizeForPower */,
                    UNIQUE_ID_PREFIX + name, Process.myUid(), refreshRate);
            FreeformDisplayDevice device = new FreeformDisplayDevice(
                    displayToken, UNIQUE_ID_PREFIX + name, width, height, densityDpi,
                    refreshRate, presentationDeadlineNanos,
                    flags, surface, new Callback(callback, mHandler), appToken);

            try {
                appToken.linkToDeath(device, 0);
            } catch (RemoteException ex) {
                Slog.w(TAG, "Client token already dead when creating freeform display: " + name, ex);
                device.destroyLocked(false);
                return;
            }

            mFreeformDisplayDevices.put(appToken, device);
            lmoFreeformDisplayCallbackArrayMap.put(device, callback);
            sendDisplayDeviceEventLocked(device, DISPLAY_DEVICE_EVENT_ADDED);

            // Posted on the same single-threaded DisplayManager handler immediately after
            // DISPLAY_DEVICE_EVENT_ADDED, so LogicalDisplayMapper.handleDisplayDeviceAddedLocked
            // has completed synchronously before this runnable executes.
            mHandler.post(() -> {
                final int displayId;
                synchronized (getSyncRoot()) {
                    if (mFreeformDisplayDevices.get(appToken) != device) {
                        Slog.i(TAG, "Freeform display already released before onDisplayAdd: " + device.mName);
                        return;
                    }
                    LogicalDisplay display = mLogicalDisplayMapper.getDisplayLocked(device);
                    Slog.i(TAG, "findLogicalDisplayForDevice " + display);
                    if (display == null) {
                        Slog.e(TAG, "LogicalDisplay not found for freeform device " + device.mName
                                + ", cleaning up");
                        mFreeformDisplayDevices.remove(appToken);
                        lmoFreeformDisplayCallbackArrayMap.remove(device);
                        device.destroyLocked(false);
                        unlinkToDeathSafe(appToken, device);
                        sendDisplayDeviceEventLocked(device, DISPLAY_DEVICE_EVENT_REMOVED);
                        return;
                    }
                    displayId = display.getDisplayIdLocked();
                }
                try {
                    callback.onDisplayAdd(displayId);
                } catch (Exception e) {
                    Slog.w(TAG, "Failed to notify onDisplayAdd for " + device.mName, e);
                    releaseFreeform(appToken);
                }
            });
        }
    }

    public void resizeFreeform(IBinder appToken,
                               int width, int height, int densityDpi) {
        synchronized (getSyncRoot()) {
            FreeformDisplayDevice device = mFreeformDisplayDevices.get(appToken);
            if (device != null) {
                device.resizeLocked(width, height, densityDpi);
                Slog.i(TAG, "resize freeform display: " + appToken + " " + width + " " + height + " " + densityDpi);
            }
        }
    }

    public void releaseFreeform(IBinder appToken) {
        if (appToken == null) return;
        synchronized (getSyncRoot()) {
            FreeformDisplayDevice device = mFreeformDisplayDevices.remove(appToken);
            if (device != null) {
                lmoFreeformDisplayCallbackArrayMap.remove(device);

                device.destroyLocked(true);
                unlinkToDeathSafe(appToken, device);
                sendDisplayDeviceEventLocked(device, DISPLAY_DEVICE_EVENT_REMOVED);
                Slog.i(TAG, "release freeform display: " + device.mName);
            }
        }
    }

    private void unlinkToDeathSafe(IBinder appToken, IBinder.DeathRecipient recipient) {
        try {
            appToken.unlinkToDeath(recipient, 0);
        } catch (RuntimeException ignored) {
            // Death recipient may already be unlinked or token dead.
        }
    }

    public Handler getUiHandler() {
        return mUiHandler;
    }

    private FreeformDisplayDevice handleBinderDiedLocked(IBinder appToken, FreeformDisplayDevice expected) {
        FreeformDisplayDevice current = mFreeformDisplayDevices.get(appToken);
        if (current != expected) {
            return null;
        }
        mFreeformDisplayDevices.remove(appToken);
        lmoFreeformDisplayCallbackArrayMap.remove(expected);
        return expected;
    }

    public class FreeformDisplayDevice extends DisplayDevice implements IBinder.DeathRecipient {
        private static final int PENDING_SURFACE_CHANGE = 0x01;
        private static final int PENDING_RESIZE = 0x02;

        private String mName;
        private final float mRefreshRate;
        private final long mDisplayPresentationDeadlineNanos;
        private final FreeformFlags mFlags;
        private int mWidth;
        private int mHeight;
        private int mDensityDpi;
        protected Display.Mode mMode;
        protected Surface mSurface;
        protected DisplayDeviceInfo mInfo;

        protected final Callback mCallback;
        protected final IBinder mAppToken;

        private int mPendingChanges;
        private boolean mDestroyed;
        // Follows the display group's power state (requestDisplayStateLocked). Starts on:
        // a freeform window is only opened from an awake screen.
        private int mDisplayState = Display.STATE_ON;

        FreeformDisplayDevice(IBinder displayToken, String uniqueId,
                              int width, int height, int density,
                              float refreshRate, long presentationDeadlineNanos,
                              FreeformFlags flags,
                              Surface surface, Callback callback, IBinder appToken) {
            super(LMOFreeformDisplayAdapter.this, displayToken, uniqueId, getContext());
            mName = uniqueId;
            mRefreshRate = refreshRate > 0f ? refreshRate : 60.0f;
            mDisplayPresentationDeadlineNanos = presentationDeadlineNanos;
            mFlags = flags;
            mSurface = surface;
            mWidth = width;
            mHeight = height;
            mDensityDpi = density;
            mMode = createMode(mWidth, mHeight, mRefreshRate);
            mCallback = callback;
            mAppToken = appToken;
            mPendingChanges |= PENDING_SURFACE_CHANGE;
        }

        public void resizeLocked(int width, int height, int densityDpi) {
            if (width <= 0 || height <= 0 || densityDpi <= 0) {
                return;
            }
            if (mWidth != width || mHeight != height || mDensityDpi != densityDpi) {
                mWidth = width;
                mHeight = height;
                mDensityDpi = densityDpi;
                mMode = createMode(width, height, mRefreshRate);
                mInfo = null;
                mPendingChanges |= PENDING_RESIZE;
                sendDisplayDeviceEventLocked(this, DISPLAY_DEVICE_EVENT_CHANGED);
                sendTraversalRequestLocked();
            }
        }

        private Display.Mode createMode(int width, int height, float refreshRate) {
            final int modeId = sNextModeId.getAndIncrement();
            return new Display.Mode(modeId, width, height, refreshRate);
        }

        public void destroyLocked(boolean binderAlive) {
            if (mDestroyed) {
                return;
            }
            mDestroyed = true;
            if (mSurface != null) {
                mSurface.release();
                mSurface = null;
            }
            DisplayControl.destroyVirtualDisplay(getDisplayTokenLocked());
            if (binderAlive) {
                mCallback.dispatchDisplayStopped();
            }
        }

        @Override
        public Runnable requestDisplayStateLocked(int state, float brightnessState,
                float sdrBrightnessState, DisplayOffloadSessionImpl displayOffloadSession) {
            // As VirtualDisplayAdapter does. Without this the display kept reporting
            // STATE_ON while the phone slept, and anything that checks whether any display
            // is on (telephony's DeviceStateMonitor) kept the modem in its screen-on mode.
            if (state != mDisplayState) {
                Slog.d(TAG, "Changing state of freeform display " + mName + " from "
                        + Display.stateToString(mDisplayState) + " to "
                        + Display.stateToString(state));
                mDisplayState = state;
                mInfo = null;
                sendDisplayDeviceEventLocked(this, DISPLAY_DEVICE_EVENT_CHANGED);
                if (state == Display.STATE_OFF) {
                    mCallback.dispatchDisplayPaused();
                } else {
                    mCallback.dispatchDisplayResumed();
                }
            }
            return null;
        }

        @Override
        public boolean hasStableUniqueId() {
            return false;
        }

        @Override
        public void configureSurfaceLocked(SurfaceControl.Transaction t) {
            if ((mPendingChanges & PENDING_SURFACE_CHANGE) != 0) {
                setSurfaceLocked(t, mSurface);
                mPendingChanges &= ~PENDING_SURFACE_CHANGE;
            }
        }

        @Override
        public void configureDisplaySizeLocked(SurfaceControl.Transaction t,
                DebugTransactionDetails debugTransactionDetails) {
            if ((mPendingChanges & PENDING_RESIZE) != 0) {
                t.setDisplaySize(getDisplayTokenLocked(), mWidth, mHeight);
                mPendingChanges &= ~PENDING_RESIZE;
            }
        }

        @Override
        public void binderDied() {
            synchronized (getSyncRoot()) {
                if (handleBinderDiedLocked(mAppToken, this) == null) {
                    return;
                }
                Slog.i(TAG, "Freeform display device released because application token died: "
                        + mAppToken);
                destroyLocked(false);
                sendDisplayDeviceEventLocked(this, DISPLAY_DEVICE_EVENT_REMOVED);
            }
        }

        @Override
        public DisplayDeviceInfo getDisplayDeviceInfoLocked() {
            if (mInfo == null) {
                mInfo = new DisplayDeviceInfo();
                mInfo.name = mName;
                mInfo.uniqueId = getUniqueId();
                mInfo.width = mMode.getPhysicalWidth();
                mInfo.height = mMode.getPhysicalHeight();
                mInfo.modeId = mMode.getModeId();
                mInfo.defaultModeId = mMode.getModeId();
                mInfo.supportedModes = new Display.Mode[] { mMode };
                mInfo.densityDpi = mDensityDpi;
                mInfo.xDpi = mDensityDpi;
                mInfo.yDpi = mDensityDpi;
                final long frameDurationNanos = mRefreshRate > 0f
                        ? (long) (1_000_000_000L / mRefreshRate)
                        : 16_666_666L;
                mInfo.presentationDeadlineNanos = mDisplayPresentationDeadlineNanos + frameDurationNanos;
                //mInfo.flags = DisplayDeviceInfo.FLAG_PRESENTATION;
                if (mFlags.mSecure) {
                    mInfo.flags |= DisplayDeviceInfo.FLAG_SECURE;
                }
                if (mFlags.mOwnContentOnly) {
                    mInfo.flags |= DisplayDeviceInfo.FLAG_OWN_CONTENT_ONLY;
                }
                if (mFlags.mShouldShowSystemDecorations) {
                    mInfo.flags |= DisplayDeviceInfo.FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS;
                }
                mInfo.type = Display.TYPE_OVERLAY;
                mInfo.touch = DisplayDeviceInfo.TOUCH_VIRTUAL;
                mInfo.state = mDisplayState;
                // The display is trusted since it is created by system.
                mInfo.flags |= FLAG_TRUSTED;
                mInfo.displayShape = DisplayShape.createDefaultDisplayShape(mInfo.width, mInfo.height, false);
            }
            return mInfo;
        }
    }

    /** Represents the flags of the freeform display. */
    protected static final class FreeformFlags {
        final boolean mSecure;

        final boolean mOwnContentOnly;

        final boolean mShouldShowSystemDecorations;

        FreeformFlags(
                boolean secure,
                boolean ownContentOnly,
                boolean shouldShowSystemDecorations) {
            mSecure = secure;
            mOwnContentOnly = ownContentOnly;
            mShouldShowSystemDecorations = shouldShowSystemDecorations;
        }

        @Override
        public String toString() {
            return new StringBuilder("{")
                    .append("secure=").append(mSecure)
                    .append(", ownContentOnly=").append(mOwnContentOnly)
                    .append(", shouldShowSystemDecorations=").append(mShouldShowSystemDecorations)
                    .append("}")
                    .toString();
        }
    }

    protected static class Callback extends Handler {
        private static final int MSG_ON_DISPLAY_PAUSED = 0;
        private static final int MSG_ON_DISPLAY_RESUMED = 1;
        private static final int MSG_ON_DISPLAY_STOPPED = 2;

        private final ILMOFreeformDisplayCallback mCallback;

        public Callback(ILMOFreeformDisplayCallback callback, Handler handler) {
            super(handler.getLooper());
            mCallback = callback;
        }

        @Override
        public void handleMessage(Message msg) {
            try {
                switch (msg.what) {
                    case MSG_ON_DISPLAY_PAUSED:
                        mCallback.onDisplayPaused();
                        break;
                    case MSG_ON_DISPLAY_RESUMED:
                        mCallback.onDisplayResumed();
                        break;
                    case MSG_ON_DISPLAY_STOPPED:
                        mCallback.onDisplayStopped();
                        break;
                }
            } catch (RemoteException e) {
                Slog.w(TAG, "Failed to notify listener of freeform display event." + e);
            }
        }

        public void dispatchDisplayPaused() {
            sendEmptyMessage(MSG_ON_DISPLAY_PAUSED);
        }

        public void dispatchDisplayResumed() {
            sendEmptyMessage(MSG_ON_DISPLAY_RESUMED);
        }

        public void dispatchDisplayStopped() {
            sendEmptyMessage(MSG_ON_DISPLAY_STOPPED);
        }
    }
}
