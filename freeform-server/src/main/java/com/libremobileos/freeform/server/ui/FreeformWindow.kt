package com.libremobileos.freeform.server.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.annotation.SuppressLint
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.Slog
import android.view.Display
import android.view.DisplayInfo
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.IRotationWatcher
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.android.server.LocalServices
import com.android.server.wm.WindowManagerInternal
import com.libremobileos.freeform.ILMOFreeformDisplayCallback
import com.libremobileos.freeform.server.Debug.dlog
import com.libremobileos.freeform.server.LMOFreeformServiceHolder
import com.libremobileos.freeform.server.SystemServiceHolder
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class FreeformWindow(
    val handler: Handler,
    val context: Context,
    private val appConfig: AppConfig,
    val freeformConfig: FreeformConfig
): TextureView.SurfaceTextureListener, ILMOFreeformDisplayCallback.Stub(), View.OnTouchListener,
    WindowManagerInternal.DisplaySecureContentListener {

    @Volatile
    var freeformTaskStackListener: FreeformTaskStackListener? = null
    val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    val windowManagerInt = LocalServices.getService(WindowManagerInternal::class.java)
    val windowParams = WindowManager.LayoutParams()
    private val resourceHolder = RemoteResourceHolder(context, FREEFORM_PACKAGE)
    var freeformLayout: ViewGroup? = null
    var freeformRootView: ViewGroup? = null
    var freeformView: TextureView? = null
    private var topBarView: View? = null
    private var bottomBarView: View? = null
    var topDragHandleView: View? = null
    var leftScaleIndicatorView: View? = null
    var rightScaleIndicatorView: View? = null
    var veilView: ViewGroup? = null

    @Volatile
    var displayId = Display.INVALID_DISPLAY
        private set

    var defaultDisplayWidth = context.resources.displayMetrics.widthPixels
    var defaultDisplayHeight = context.resources.displayMetrics.heightPixels
    var defaultDisplayRotation = context.display.rotation
    private val hangUpGestureListener = HangUpGestureListener(this)
    private val defaultDisplayInfo = DisplayInfo()
    private val destroyRunnable = Runnable { destroy("destroyRunnable", true) }

    private var appPackageName: String = ""
    private var appIcon: Drawable? = null

    @Volatile
    private var isInitialized = false
    val isDestroyed = AtomicBoolean(false)
    fun isWindowDestroyed(): Boolean = isDestroyed.get()

    @Volatile
    private var viewAdded = false
    @Volatile
    private var rotationWatcherRegistered = false
    @Volatile
    private var secureListenerRegistered = false
    @Volatile
    private var componentCallbacksRegistered = false
    @Volatile
    private var displayCreated = false

    private val activeAnimators = CopyOnWriteArraySet<Animator>()

    private var lastUiMode: Int = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
    private var packageNameViewRef: TextView? = null
    private var pinIconView: ImageView? = null
    private var maximizeIconView: ImageView? = null
    private var closeIconView: ImageView? = null
    private var arrowBackPillView: View? = null
    private var arrowBackIconView: ImageView? = null
    private var veilIconContainerView: View? = null

    private val componentCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            if (isDestroyed.get()) return
            val newUiMode = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
            lastUiMode = newUiMode
            handler.post {
                if (!isDestroyed.get() && isInitialized) {
                    applyChromeTheme(newConfig)
                }
            }
        }

        override fun onLowMemory() = Unit
    }

    private val rotationWatcher = object : IRotationWatcher.Stub() {
        override fun onRotationChanged(rotation: Int) {
            if (isDestroyed.get()) return
            dlog(TAG, "onRotationChanged($rotation)")
            handler.post {
                if (isDestroyed.get()) return@post
                defaultDisplayWidth = context.resources.displayMetrics.widthPixels
                defaultDisplayHeight = context.resources.displayMetrics.heightPixels
                defaultDisplayRotation = context.display.rotation
                measureSize()
                changeOrientation()
                if (freeformConfig.isHangUp) toHangUp()
                else makeSureFreeformInScreen()
                measureScale()
                LMOFreeformServiceHolder.resizeFreeform(
                    this@FreeformWindow,
                    freeformConfig.freeformWidth,
                    freeformConfig.freeformHeight,
                    freeformConfig.densityDpi
                )
                freeformView?.surfaceTexture?.setDefaultBufferSize(
                    freeformConfig.freeformWidth,
                    freeformConfig.freeformHeight
                )
            }
        }
    }

    companion object {
        private const val TAG = "LMOFreeform/FreeformWindow"
        private const val FREEFORM_PACKAGE = "com.libremobileos.freeform"
        private const val FREEFORM_LAYOUT = "view_freeform"
        private const val WINDOW_DESTROY_WAIT_MS = 10000L
    }

    init {
        if (LMOFreeformServiceHolder.ping()) {
            Slog.i(TAG, "FreeformWindow init")
            extractPackageInfo()
            populateFreeformConfig()
            handler.post {
                if (isDestroyed.get()) return@post
                if (addFreeformView()) {
                    isInitialized = true
                } else {
                    destroy("init:addFreeform failed")
                }
            }
        } else {
            Slog.e(TAG, "FreeformWindow init failed: service not running")
            destroy("init:service not running")
        }
    }

    fun trackAnimator(animator: Animator) {
        if (isDestroyed.get()) {
            animator.cancel()
            return
        }
        activeAnimators.add(animator)
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                activeAnimators.remove(animation)
            }

            override fun onAnimationCancel(animation: Animator) {
                activeAnimators.remove(animation)
            }
        })
    }

    private fun cancelAllAnimators() {
        val snapshot = activeAnimators.toList()
        activeAnimators.clear()
        val cancelTask = Runnable {
            snapshot.forEach { runCatching { it.cancel() } }
            topDragHandleView?.animate()?.cancel()
            leftScaleIndicatorView?.animate()?.cancel()
            rightScaleIndicatorView?.animate()?.cancel()
        }
        if (handler.looper == Looper.myLooper()) {
            cancelTask.run()
        } else {
            handler.post(cancelTask)
        }
    }

    fun safeUpdateViewLayout(mutateParams: (WindowManager.LayoutParams.() -> Unit)? = null): Boolean {
        if (isDestroyed.get()) return false
        val layout = freeformLayout ?: return false
        if (!layout.isAttachedToWindow) return false
        mutateParams?.invoke(windowParams)
        return try {
            windowManager.updateViewLayout(layout, windowParams)
            true
        } catch (e: IllegalArgumentException) {
            Slog.w(TAG, "updateViewLayout ignored (view detached): ${e.message}")
            false
        } catch (e: WindowManager.BadTokenException) {
            Slog.w(TAG, "updateViewLayout ignored (bad token): ${e.message}")
            false
        } catch (e: Exception) {
            Slog.e(TAG, "updateViewLayout failed", e)
            false
        }
    }

    override fun onDisplayPaused() {
        //NOT USED
    }

    override fun onDisplayResumed() {
        //NOT USED
    }

    override fun onDisplayStopped() {
        //NOT USED
    }

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        if (isDestroyed.get()) return
        dlog(TAG, "onSurfaceTextureAvailable width:$width height:$height")
        if (displayId < 0 && !displayCreated) {
            displayCreated = true
            LMOFreeformServiceHolder.createDisplay(freeformConfig, appConfig, Surface(surfaceTexture), this)
        }
        surfaceTexture.setDefaultBufferSize(freeformConfig.freeformWidth, freeformConfig.freeformHeight)
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        if (isDestroyed.get()) return
        surfaceTexture.setDefaultBufferSize(freeformConfig.freeformWidth, freeformConfig.freeformHeight)
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        return true
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
        //NOT USED
    }

    override fun onDisplayAdd(displayId: Int) {
        Slog.i(TAG, "onDisplayAdd displayId=$displayId, $appConfig")
        handler.post {
            if (isDestroyed.get()) {
                Slog.i(TAG, "onDisplayAdd ignored on destroyed window, releasing displayId=$displayId")
                runCatching { LMOFreeformServiceHolder.releaseFreeform(this) }
                return@post
            }
            this.displayId = displayId
            val listener = FreeformTaskStackListener(displayId, this)
            freeformTaskStackListener = listener
            runCatching {
                SystemServiceHolder.activityTaskManager.registerTaskStackListener(listener)
            }.onFailure { e ->
                Slog.e(TAG, "registerTaskStackListener failed", e)
                destroy("onDisplayAdd:registerTaskStackListener failed")
                return@post
            }
            if (appConfig.taskId != -1) {
                dlog(TAG, "moving taskId=${appConfig.taskId} to freeform display")
                listener.taskId = appConfig.taskId
                runCatching {
                    // TODO: find a new way for this since getTaskDescription was removed in fwb commit a7cae90a991e
                    // if (SystemServiceHolder.activityTaskManager.getTaskDescription(appConfig.taskId) == null) {
                    //     throw Exception("stale task")
                    // }
                    SystemServiceHolder.activityTaskManager.moveRootTaskToDisplay(appConfig.taskId, displayId)
                }
                .onFailure { e ->
                    Slog.e(TAG, "failed to move task ${appConfig.taskId}: $e, fallback to startApp")
                    startApp()
                }
            } else if (appConfig.userId == -100) {
                if (appConfig.pendingIntent == null) destroy("onDisplayAdd:userId=-100, but pendingIntent is null")
                else {
                    LMOFreeformServiceHolder.startPendingIntent(appConfig.pendingIntent, displayId)
                }
            } else {
                startApp()
            }

            val layout = freeformLayout
            if (layout == null) {
                Slog.e(TAG, "freeformLayout is null")
                destroy("onDisplayAdd:freeformLayout is null")
                return@post
            }
            val arrowBack = resourceHolder.getLayoutChildViewByTag<View>(layout, "arrowBack")
            if (null == arrowBack) {
                Slog.e(TAG, "right&rightScale view is null")
                destroy("onDisplayAdd:backView is null")
                return@post
            }
            arrowBack.setOnClickListener(RightViewClickListener(displayId))
        }
    }

    private fun startApp() {
        val currentDisplayId = displayId
        if (currentDisplayId == Display.INVALID_DISPLAY || isDestroyed.get()) {
            Slog.e(TAG, "cannot startApp: displayId not yet set or destroyed!")
            return
        }
        if (LMOFreeformServiceHolder.startApp(context, appConfig, currentDisplayId).not())
            destroy("startApp failed")
    }

    override fun onDisplayHasSecureWindowOnScreenChanged(displayId: Int, hasSecureWindowOnScreen: Boolean) {
        if (displayId != this.displayId || isDestroyed.get()) return
        dlog(TAG, "onDisplayHasSecureWindowOnScreenChanged: $hasSecureWindowOnScreen")
        handler.post {
            safeUpdateViewLayout {
                flags = if (hasSecureWindowOnScreen) {
                    flags or WindowManager.LayoutParams.FLAG_SECURE
                } else {
                    flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(view: View, event: MotionEvent): Boolean {
        val currentDisplayId = displayId
        if (currentDisplayId == Display.INVALID_DISPLAY || isDestroyed.get()) {
            return false
        }
        val newEvent = MotionEvent.obtain(event)
        try {
            val scaleMatrix = Matrix().apply {
                setScale(freeformConfig.scale, freeformConfig.scale)
            }
            newEvent.transform(scaleMatrix)
            newEvent.setSource(InputDevice.SOURCE_TOUCHSCREEN)
            LMOFreeformServiceHolder.touch(newEvent, currentDisplayId)
        } finally {
            newEvent.recycle()
        }
        return true
    }

    /**
     * get freeform screen dimen / freeform view dimen
     */
    private fun populateFreeformConfig() {
        measureSize()
        measureScale()
        context.display.getDisplayInfo(defaultDisplayInfo)
        val maxRefreshRate = context.display.supportedModes
            .maxOfOrNull { it.refreshRate } ?: defaultDisplayInfo.refreshRate
        freeformConfig.apply {
            refreshRate = maxRefreshRate
            presentationDeadlineNanos = if (maxRefreshRate > 0f) {
                (1_000_000_000L / maxRefreshRate).toLong()
            } else {
                defaultDisplayInfo.presentationDeadlineNanos
            }
            dlog(TAG, "populateFreeformConfig: $this")
        }
    }

    fun measureSize() {
        val isPortrait = defaultDisplayRotation == Surface.ROTATION_0 ||
                defaultDisplayRotation == Surface.ROTATION_180
        freeformConfig.apply {
            height = (defaultDisplayHeight * (if (isPortrait) 0.4 else 0.7)).roundToInt()
            width = if (isPortrait) {
                (defaultDisplayWidth * 0.7).roundToInt()
            } else {
                // Landscape: increase width by 1.6x while preserving aspect ratio base
                val baseWidth = defaultDisplayHeight * defaultDisplayHeight / defaultDisplayWidth
                (baseWidth * 1.6).roundToInt()
            }
            dlog(TAG, "measureSize: isPortrait=$isPortrait width=$width height=$height")
        }
    }

    fun measureScale() {
        freeformConfig.apply {
            val widthScale = min(defaultDisplayWidth, defaultDisplayHeight) * 1.0f / min(width, height)
            val heightScale = max(defaultDisplayWidth, defaultDisplayHeight) * 1.0f / max(width, height)
            scale = min(widthScale, heightScale)
            freeformWidth = (width * scale).roundToInt()
            freeformHeight = (height * scale).roundToInt()
            dlog(TAG, "measureScale: $scale freeformWidth=$freeformWidth freeformHeight=$freeformHeight")
        }
    }

    /**
     * Called in system handler
     */
    @SuppressLint("WrongConstant")
    private fun addFreeformView(): Boolean {
        if (isDestroyed.get()) return false
        dlog(TAG, "addFreeformView")
        val tmpFreeformLayout = resourceHolder.getLayout(FREEFORM_LAYOUT) ?: return false
        freeformLayout = tmpFreeformLayout
        freeformRootView = resourceHolder.getLayoutChildViewByTag<FrameLayout>(tmpFreeformLayout, "freeform_root") ?: return false
        veilView = resourceHolder.getLayoutChildViewByTag<FrameLayout>(tmpFreeformLayout, "veilView") ?: return false
        topBarView = resourceHolder.getLayoutChildViewByTag(tmpFreeformLayout, "topBarView") ?: return false
        bottomBarView = resourceHolder.getLayoutChildViewByTag(tmpFreeformLayout, "bottomBarView") ?: return false
        topDragHandleView = tmpFreeformLayout.findViewWithTag("topDragHandle")
        leftScaleIndicatorView = tmpFreeformLayout.findViewWithTag("leftScale")
        rightScaleIndicatorView = tmpFreeformLayout.findViewWithTag("rightScale")
        val moveTouchListener = MoveTouchListener(this)
        topBarView?.setOnTouchListener(moveTouchListener)
        bottomBarView?.setOnTouchListener(moveTouchListener)
        val appIconView = resourceHolder.getLayoutChildViewByTag<ImageView>(tmpFreeformLayout, "appIcon")
        val packageNameView = resourceHolder.getLayoutChildViewByTag<TextView>(tmpFreeformLayout, "packageName")
        val maximizeView = resourceHolder.getLayoutChildViewByTag<View>(tmpFreeformLayout, "maximizeView")
        val minimizeView = resourceHolder.getLayoutChildViewByTag<View>(tmpFreeformLayout, "minimizeView")
        val pinView = resourceHolder.getLayoutChildViewByTag<View>(tmpFreeformLayout, "pinView")
        val leftScaleView = resourceHolder.getLayoutChildViewByTag<View>(tmpFreeformLayout, "leftScaleView")
        val rightScaleView = resourceHolder.getLayoutChildViewByTag<View>(tmpFreeformLayout, "rightScaleView")
        val veilAppIconView = resourceHolder.getLayoutChildViewByTag<ImageView>(tmpFreeformLayout, "veilAppIcon")
        if (null == minimizeView || null == leftScaleView || null == rightScaleView
                || null == maximizeView || null == pinView || null == appIconView || null == packageNameView
                || null == veilAppIconView) {
            Slog.e(TAG, "left&leftScale&rightScale view is null")
            return false
        }
        packageNameViewRef = packageNameView
        pinIconView = tmpFreeformLayout.findViewWithTag("pinIcon")
        maximizeIconView = tmpFreeformLayout.findViewWithTag("maximizeIcon")
        closeIconView = tmpFreeformLayout.findViewWithTag("closeIcon")
        arrowBackPillView = tmpFreeformLayout.findViewWithTag("arrowBackPill")
        arrowBackIconView = tmpFreeformLayout.findViewWithTag("arrowBackIcon")
        veilIconContainerView = tmpFreeformLayout.findViewWithTag("veilIconContainer")
        veilAppIconView.setImageDrawable(appIcon)
        appIconView.setImageDrawable(appIcon)
        packageNameView.text = appPackageName
        minimizeView.setOnClickListener(LeftViewClickListener(this))
        maximizeView.setOnClickListener(MaximizeClickListener(this))
        pinView.setOnClickListener(PinClickListener(this))
        leftScaleView.setOnTouchListener(ScaleTouchListener(this, false))
        rightScaleView.setOnTouchListener(ScaleTouchListener(this))

        topBarView?.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val newWidth = right - left
            if (newWidth != (oldRight - oldLeft) && newWidth > 0) {
                updateTopBarCompactVisibility(newWidth)
            }
        }
        updateTopBarCompactVisibility(freeformConfig.width)

        freeformView = FreeformTextureView(context).apply {
            setOnTouchListener(this@FreeformWindow)
            surfaceTextureListener = this@FreeformWindow
        }
        val rootView = freeformRootView ?: return false
        val view = freeformView ?: return false
        rootView.layoutParams = rootView.layoutParams.apply {
            width = freeformConfig.width
            height = freeformConfig.height
        }
        rootView.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        windowParams.apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            flags = WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            format = PixelFormat.RGBA_8888
            windowAnimations = 0
        }
        // Set initial positioning based on sidebar position
        setSidebarAwarePosition()

        runCatching {
            windowManager.addView(freeformLayout, windowParams)
            viewAdded = true
            SystemServiceHolder.windowManager.watchRotation(rotationWatcher, Display.DEFAULT_DISPLAY)
            rotationWatcherRegistered = true
            windowManagerInt.registerDisplaySecureContentListener(this)
            secureListenerRegistered = true
            context.registerComponentCallbacks(componentCallbacks)
            componentCallbacksRegistered = true
        }.onFailure {
            Slog.e(TAG, "addView failed: $it")
            return false
        }
        return true
    }

    private fun updateTopBarCompactVisibility(widthPx: Int) {
        if (widthPx <= 0) return
        val density = context.resources.displayMetrics.density
        val fontScale = context.resources.configuration.fontScale.coerceAtLeast(1f)
        // Base top bar chrome: 3x48dp actions (144dp) + 20dp app icon + 16dp horizontal padding.
        // Hide title on compact windows or high font scale so it never clips to 1-2 glyphs.
        val minWidthForTitlePx = (272f * density * fontScale.coerceAtMost(1.35f)).roundToInt()
        val minWidthForDragHandlePx = (224f * density).roundToInt()
        packageNameViewRef?.visibility = if (widthPx >= minWidthForTitlePx) View.VISIBLE else View.GONE
        topDragHandleView?.visibility = if (widthPx >= minWidthForDragHandlePx) View.VISIBLE else View.GONE
    }

    /**
     * Called in system handler
     */
    @SuppressLint("ClickableViewAccessibility")
    fun handleHangUp() {
        if (isDestroyed.get()) return
        val rootView = freeformRootView ?: return
        val layout = freeformLayout ?: return
        val topBar = topBarView ?: return
        val bottomBar = bottomBarView ?: return
        val view = freeformView ?: return
        layout.performHapticFeedback(HapticFeedbackConstants.GESTURE_END)

        if (freeformConfig.isHangUp) {
            rootView.layoutParams.apply {
                width = freeformConfig.width
                height = freeformConfig.height
            }
            safeUpdateViewLayout {
                x = freeformConfig.notInHangUpX
                y = freeformConfig.notInHangUpY
                flags = flags or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            }
            topBar.visibility = View.VISIBLE
            bottomBar.visibility = View.VISIBLE
            freeformConfig.isHangUp = false
            view.setOnTouchListener(this)
        } else {
            freeformConfig.notInHangUpX = windowParams.x
            freeformConfig.notInHangUpY = windowParams.y
            toHangUp()
            topBar.visibility = View.GONE
            bottomBar.visibility = View.GONE
            freeformConfig.isHangUp = true
            val gestureDetector = GestureDetector(context, hangUpGestureListener)
            view.setOnTouchListener { _, event ->
                gestureDetector.onTouchEvent(event)
                if (event.action == MotionEvent.ACTION_UP) makeSureFreeformInScreen()
                true
            }
        }
    }

    /**
     * Called in system handler
     */
    fun toHangUp() {
        if (isDestroyed.get()) return
        val rootView = freeformRootView ?: return
        rootView.layoutParams = rootView.layoutParams.apply {
            width = freeformConfig.hangUpWidth
            height = freeformConfig.hangUpHeight
        }
        safeUpdateViewLayout {
            x = (defaultDisplayWidth / 2 - freeformConfig.hangUpWidth / 2)
            y = -(defaultDisplayHeight / 2 - freeformConfig.hangUpHeight / 2)
            flags = flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM.inv()
        }
    }

    /**
     * Called in uiHandler
     */
    fun makeSureFreeformInScreen() {
        if (isDestroyed.get()) return
        val rootView = freeformRootView ?: return

        if (!freeformConfig.isHangUp) {
            val maxWidth = defaultDisplayWidth
            val maxHeight = (defaultDisplayHeight * 0.9).roundToInt()
            if (rootView.layoutParams.width > maxWidth || rootView.layoutParams.height > maxHeight) {
                rootView.layoutParams = rootView.layoutParams.apply {
                    width = min(rootView.width, maxWidth)
                    height = min(rootView.height, maxHeight)
                }
            }
        }
        if (windowParams.x < -(defaultDisplayWidth / 2)) FreeformAnimation.moveInScreenAnimator(windowParams.x, -(defaultDisplayWidth / 2), 300, true, this)
        else if (windowParams.x > (defaultDisplayWidth / 2)) FreeformAnimation.moveInScreenAnimator(windowParams.x, (defaultDisplayWidth / 2), 300, true, this)
        if (windowParams.y < -(defaultDisplayHeight / 2)) FreeformAnimation.moveInScreenAnimator(windowParams.y, -(defaultDisplayHeight / 2), 300, false, this)
        else if (windowParams.y > (defaultDisplayHeight / 2)) FreeformAnimation.moveInScreenAnimator(windowParams.y, (defaultDisplayHeight / 2), 300, false, this)
    }

    /**
     * Change freeform orientation
     * Called in system handler
     */
    fun changeOrientation() {
        if (isDestroyed.get()) return
        val rootView = freeformRootView ?: return

        rootView.layoutParams = rootView.layoutParams.apply {
            width = if (freeformConfig.isHangUp) freeformConfig.hangUpWidth else freeformConfig.width
            height = if (freeformConfig.isHangUp) freeformConfig.hangUpHeight else freeformConfig.height
        }
        updateTopBarCompactVisibility(rootView.layoutParams.width)
    }

    fun getFreeformId(): String {
        return "${appConfig.packageName},${appConfig.activityName},${appConfig.userId}"
    }

    fun close() {
        dlog(TAG, "close()")
        val taskId = freeformTaskStackListener?.taskId ?: -1
        if (taskId == -1) {
            destroy("window.close() without taskId")
            return
        }
        runCatching {
            SystemServiceHolder.activityTaskManager.removeTask(taskId)
            removeView()
        }.onFailure { exception ->
            Slog.e(TAG, "removeTask failed: ", exception)
            destroy("window.close() fallback")
        }
    }

    fun removeView(runDestroy: Boolean = true) {
        dlog(TAG, "removeView($runDestroy)")
        handler.removeCallbacks(destroyRunnable)

        val layout = freeformLayout
        if (layout != null) {
            val removeTask = Runnable {
                if (layout.isAttachedToWindow) {
                    try {
                        windowManager.removeViewImmediate(layout)
                        dlog(TAG, "removeView success")
                    } catch (e: IllegalArgumentException) {
                        Slog.w(TAG, "removeView ignored (already detached): ${e.message}")
                    } catch (e: Exception) {
                        Slog.e(TAG, "removeView failed $e")
                    }
                }
                viewAdded = false
            }
            if (handler.looper == Looper.myLooper()) {
                removeTask.run()
            } else {
                handler.post(removeTask)
            }
        }

        // wait for onTaskRemoved(), but take it into our own hands in case its never triggered.
        if (runDestroy && !isDestroyed.get()) {
            handler.postDelayed(destroyRunnable, WINDOW_DESTROY_WAIT_MS)
        }
    }

    fun destroy(callReason: String, shouldRemoveTask: Boolean = false) {
        if (!isDestroyed.compareAndSet(false, true)) {
            dlog(TAG, "destroy skipped (already destroyed) callReason=$callReason")
            return
        }
        Slog.i(TAG, "destroy ${getFreeformId()}, displayId=$displayId callReason: $callReason")

        cancelAllAnimators()
        handler.removeCallbacks(destroyRunnable)
        if (viewAdded || freeformLayout?.isAttachedToWindow == true) {
            removeView(false)
        }

        val listener = freeformTaskStackListener
        freeformTaskStackListener = null
        listener?.let {
            runCatching {
                SystemServiceHolder.activityTaskManager.unregisterTaskStackListener(it)
            }.onFailure { e ->
                Slog.e(TAG, "Failed to unregisterTaskStackListener", e)
            }
        }

        if (rotationWatcherRegistered) {
            rotationWatcherRegistered = false
            runCatching {
                SystemServiceHolder.windowManager.removeRotationWatcher(rotationWatcher)
            }.onFailure {
                Slog.e(TAG, "Failed to remove rotation watcher", it)
            }
        }

        if (displayCreated || displayId != Display.INVALID_DISPLAY) {
            displayCreated = false
            runCatching { LMOFreeformServiceHolder.releaseFreeform(this) }
                .onFailure { Slog.e(TAG, "Failed to releaseFreeform", it) }
        }
        displayId = Display.INVALID_DISPLAY

        FreeformWindowManager.removeWindow(getFreeformId(), this)

        if (secureListenerRegistered) {
            secureListenerRegistered = false
            runCatching { windowManagerInt.unregisterDisplaySecureContentListener(this) }
                .onFailure { Slog.e(TAG, "Failed to unregisterDisplaySecureContentListener", it) }
        }

        if (componentCallbacksRegistered) {
            componentCallbacksRegistered = false
            runCatching { context.unregisterComponentCallbacks(componentCallbacks) }
        }

        listener?.taskId?.let {
            if (it != -1 && shouldRemoveTask) {
                Slog.i(TAG, "destroy: remove taskId $it again")
                runCatching { SystemServiceHolder.activityTaskManager.removeTask(it) }
            }
        }

        isInitialized = false
    }

    private fun extractPackageInfo() {
        try {
            val pm = context.packageManager
            val ai = pm.getApplicationInfo(appConfig.packageName, 0)
            appPackageName = pm.getApplicationLabel(ai).toString()
            appIcon = pm.getApplicationIcon(ai)
        } catch (e: Exception) {
            Slog.e(TAG, "Failed to retrieve app info: ${e.message}")
            appPackageName = ""
            appIcon = null
        }
    }

    private fun setSidebarAwarePosition() {
        val isLandscape = defaultDisplayWidth > defaultDisplayHeight
        val windowWidth = freeformConfig.width
        val margin = 80 // pixels from edge

        windowParams.apply {
            if (isLandscape) {
                // Landscape: position on left side of screen
                x = -(defaultDisplayWidth / 2) + (windowWidth / 2) + margin
                y = 0 // center vertically
            } else {
                // Portrait: center on screen
                x = 0 // center horizontally
                y = -(defaultDisplayHeight / 8) // slightly above center
            }
        }

        val mode = if (isLandscape) "landscape (left side)" else "portrait (center)"
        dlog(TAG, "Orientation-aware positioning: $mode, windowX=${windowParams.x}, windowY=${windowParams.y}, screenSize=${defaultDisplayWidth}x${defaultDisplayHeight}")
    }

    private fun applyChromeTheme(configuration: Configuration) {
        if (isDestroyed.get()) return
        val layout = freeformLayout ?: return
        resourceHolder.refreshContext(configuration)

        resourceHolder.getColor("color_surface")?.let { surfaceColor ->
            runCatching {
                layout.javaClass
                    .getMethod("setCardBackgroundColor", Int::class.javaPrimitiveType)
                    .invoke(layout, surfaceColor)
            }
        }
        resourceHolder.getDrawable("bg_freeform_frame_border")?.let { layout.foreground = it }
        resourceHolder.getDrawable("color_background")?.let { bg ->
            topBarView?.background = bg
        }
        resourceHolder.getDrawable("color_background")?.let { bg ->
            bottomBarView?.background = bg
        }
        resourceHolder.getColor("color_veil_surface")?.let { veilView?.setBackgroundColor(it) }
        resourceHolder.getDrawable("bg_veil_icon_container")?.let { veilIconContainerView?.background = it }
        resourceHolder.getColor("color_text_secondary")?.let { packageNameViewRef?.setTextColor(it) }
        resourceHolder.getDrawable("bg_drag_handle_pill")?.let { topDragHandleView?.background = it }
        resourceHolder.getDrawable("bg_window_btn_pill")?.let { pinIconView?.background = it }
        resourceHolder.getDrawable("ic_pin")?.let { pinIconView?.setImageDrawable(it) }
        resourceHolder.getDrawable("bg_window_btn_pill")?.let { maximizeIconView?.background = it }
        resourceHolder.getDrawable("ic_maximize")?.let { maximizeIconView?.setImageDrawable(it) }
        resourceHolder.getDrawable("bg_window_btn_close_pill")?.let { closeIconView?.background = it }
        resourceHolder.getDrawable("ic_minimize")?.let { closeIconView?.setImageDrawable(it) }
        resourceHolder.getDrawable("bg_bottom_back_pill")?.let { arrowBackPillView?.background = it }
        resourceHolder.getDrawable("ic_arrow_back")?.let { arrowBackIconView?.setImageDrawable(it) }
        resourceHolder.getDrawable("bar_corners_bg")?.let { leftScaleIndicatorView?.background = it }
        resourceHolder.getDrawable("bar_corners_bg")?.let { rightScaleIndicatorView?.background = it }
        updateTopBarCompactVisibility(topBarView?.width ?: freeformConfig.width)
        layout.invalidate()
    }

    private fun setDefaultPosition() {
        // Use the same left side positioning as default
        setSidebarAwarePosition()
    }
}
