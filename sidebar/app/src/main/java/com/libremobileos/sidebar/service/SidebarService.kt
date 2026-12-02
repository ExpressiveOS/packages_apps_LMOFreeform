package com.libremobileos.sidebar.service

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.IActivityManager
import android.app.Service
import android.app.UserSwitchObserver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ServiceManager
import android.os.UserHandle
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.animation.PathInterpolator
import androidx.appcompat.content.res.AppCompatResources
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.android.internal.policy.SystemBarUtils
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.utils.Logger
import kotlin.math.roundToInt

class SidebarService : Service(), SharedPreferences.OnSharedPreferenceChangeListener,
    GestureListener.Callback {
    private val logger = Logger(TAG)
    private lateinit var viewModel: ServiceViewModel
    private lateinit var windowManager: WindowManager
    private lateinit var iActivityManager: IActivityManager
    private lateinit var sidebarView: SidebarView
    private lateinit var sharedPrefs: SharedPreferences
    private var userId = 0
    private var serviceStarted = false
    private var showSideline = false
    private var isShowingSidebar = false
    private var isShowingSideline = false
    private var sidelinePositionX = 0
    private var sidelinePositionY = 0
    private var screenWidth = 0
    private var screenHeight = 0
    private val layoutParams = LayoutParams()
    private val handler = Handler(Looper.getMainLooper())
    private var sidelineShowSpring: SpringAnimation? = null
    private val gestureListener by lazy { GestureListener(this@SidebarService) }
    private val sideLineView by lazy {
        val gestureManager = MGestureManager(this@SidebarService, gestureListener)
        View(this).apply {
            background = AppCompatResources.getDrawable(this@SidebarService, R.drawable.ic_line)
            contentDescription = getString(R.string.sidebar_open_description)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setOnTouchListener { _, event ->
                gestureManager.onTouchEvent(event)
                true
            }
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    gestureListener.cancel()
                }
            })
        }
    }

    private val userSwitchObserver = object : UserSwitchObserver() {
        override fun onUserSwitchComplete(newUserId: Int) {
            handler.post {
                if (!serviceStarted) return@post
                logger.d("onUserSwitchComplete(newUserId=$newUserId, userId=$userId)")
                val shouldShow = showSideline ||
                    sharedPrefs.getBoolean(SidebarMonitorService.KEY_AUTO_ENABLED_TEMP, false)
                if (!shouldShow) return@post
                if (newUserId != userId) {
                    removeView(force = true)
                } else {
                    showView()
                }
            }
        }
    }

    private var isGameSpaceActive = false

    private val isPortrait: Boolean
        get() = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    private val offset: Int
        get() = if (isPortrait) OFFSET_PORTRAIT else OFFSET_LANDSCAPE

    companion object {
        private const val TAG = "SidebarService"
        private const val LEGACY_SIDELINE_WIDTH_PX = 100
        private const val LEGACY_SIDELINE_HEIGHT_PX = 200
        const val DEFAULT_SLIDER_LENGTH_DP = 72
        const val MIN_SLIDER_LENGTH_DP = 36
        const val MAX_SLIDER_LENGTH_DP = 180
        const val DEFAULT_SLIDER_WIDTH_DP = 36
        const val MIN_SLIDER_WIDTH_DP = 12
        const val MAX_SLIDER_WIDTH_DP = 72
        private const val SIDELINE_MOVE_WIDTH_DP = 72
        private const val OFFSET_PORTRAIT = 20
        private const val OFFSET_LANDSCAPE = 0

        const val SLIDER_TRANSPARENCY = "slider_transparency"
        const val SLIDER_LENGTH = "slider_length"
        const val SLIDER_WIDTH = "slider_width"
        const val SLIDER_LENGTH_DP = "slider_length_dp"
        const val SLIDER_WIDTH_DP = "slider_width_dp"
        const val SIDEBAR_COLUMNS = "sidebar_columns"
        const val SIDEBAR_ICON_SIZE = "sidebar_icon_size"
        const val SIDEBAR_ICON_PADDING = "sidebar_icon_padding"
        const val SIDEBAR_COLUMN_SPACING = "sidebar_column_spacing"
        const val SIDEBAR_CORNER_RADIUS = "sidebar_corner_radius"
        const val SIDEBAR_BACKGROUND_TRANSPARENCY = "sidebar_background_transparency"
        const val SIDEBAR_SHOW_SHADOW = "sidebar_show_shadow"
        const val SIDEBAR_TAP_TO_OPEN = "sidebar_tap_to_open"
        const val SIDEBAR_SWIPE_TO_OPEN = "sidebar_swipe_to_open"
        const val SIDEBAR_HIDE_ON_GAMESPACE = "sidebar_hide_on_gamespace"
        const val ACTION_GAME_START = "io.chaldeaprjkt.gamespace.action.GAME_START"
        const val ACTION_GAME_STOP = "io.chaldeaprjkt.gamespace.action.GAME_STOP"

        // 是否展示侧边条
        const val SIDELINE = "sideline"
        const val SIDELINE_POSITION_X = "sideline_position_x"
        const val SIDELINE_POSITION_Y_PORTRAIT = "sideline_position_y_portrait"
        const val SIDELINE_POSITION_Y_LANDSCAPE = "sideline_position_y_landscape"

        private val EXPRESSIVE_SPATIAL_INTERPOLATOR = PathInterpolator(0.2f, 0f, 0f, 1f)

        fun getSliderLengthDp(prefs: SharedPreferences, density: Float): Int {
            if (prefs.contains(SLIDER_LENGTH_DP)) {
                return prefs.getInt(SLIDER_LENGTH_DP, DEFAULT_SLIDER_LENGTH_DP)
                    .coerceIn(MIN_SLIDER_LENGTH_DP, MAX_SLIDER_LENGTH_DP)
            }
            if (prefs.contains(SLIDER_LENGTH)) {
                val safeDensity = density.coerceAtLeast(1f)
                return (prefs.getInt(SLIDER_LENGTH, LEGACY_SIDELINE_HEIGHT_PX) / safeDensity)
                    .roundToInt()
                    .coerceIn(MIN_SLIDER_LENGTH_DP, MAX_SLIDER_LENGTH_DP)
            }
            return DEFAULT_SLIDER_LENGTH_DP
        }

        fun getSliderWidthDp(prefs: SharedPreferences, density: Float): Int {
            if (prefs.contains(SLIDER_WIDTH_DP)) {
                return prefs.getInt(SLIDER_WIDTH_DP, DEFAULT_SLIDER_WIDTH_DP)
                    .coerceIn(MIN_SLIDER_WIDTH_DP, MAX_SLIDER_WIDTH_DP)
            }
            if (prefs.contains(SLIDER_WIDTH)) {
                val safeDensity = density.coerceAtLeast(1f)
                return (prefs.getInt(SLIDER_WIDTH, LEGACY_SIDELINE_WIDTH_PX) / safeDensity)
                    .roundToInt()
                    .coerceIn(MIN_SLIDER_WIDTH_DP, MAX_SLIDER_WIDTH_DP)
            }
            return DEFAULT_SLIDER_WIDTH_DP
        }
    }

    override fun onBind(intent: Intent): IBinder? {
        return null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        userId = UserHandle.myUserId()
        if (userId != 0) {
            logger.d("not starting for non-system user $userId")
            stopSelf()
            return START_NOT_STICKY
        }

        if (!serviceStarted) {
            logger.d("starting service for user $userId")
            viewModel = ServiceViewModel(application)
            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            iActivityManager = IActivityManager.Stub.asInterface(
                ServiceManager.getService(Context.ACTIVITY_SERVICE)
            )
            screenWidth = resources.displayMetrics.widthPixels
            screenHeight = resources.displayMetrics.heightPixels
            sharedPrefs = application.applicationContext.getSharedPreferences(
                SidebarApplication.CONFIG,
                Context.MODE_PRIVATE
            )
            sharedPrefs.registerOnSharedPreferenceChangeListener(this)
            runCatching {
                iActivityManager.registerUserSwitchObserver(userSwitchObserver, TAG)
            }.onFailure { e ->
                logger.e("failed to registerUserSwitchObserver", e)
            }
            sidebarView = SidebarView(this@SidebarService, viewModel, object : SidebarView.Callback {
                override fun onRemove() {
                    logger.d("sidebar view removed")
                    isShowingSidebar = false
                    val masterEnabled = sharedPrefs.getBoolean(SIDELINE, false)
                    val autoEnabled = sharedPrefs.getBoolean(
                        SidebarMonitorService.KEY_AUTO_ENABLED_TEMP,
                        false
                    )
                    val shouldShowService = masterEnabled || autoEnabled

                    logger.d(
                        "onRemove - masterEnabled: $masterEnabled, autoEnabled: $autoEnabled, " +
                            "shouldShowService: $shouldShowService, isShowingSideline: $isShowingSideline"
                    )

                    val hideOnGameSpace = sharedPrefs.getBoolean(SIDEBAR_HIDE_ON_GAMESPACE, false)
                    if (shouldShowService && isShowingSideline && !(isGameSpaceActive && hideOnGameSpace)) {
                        cancelSidelineAnimations()
                        animateShowSideline()
                    }
                }
            })
            isShowingSidebar = false
            serviceStarted = true
        }

        showSideline = sharedPrefs.getBoolean(SIDELINE, false)
        val autoEnabled = sharedPrefs.getBoolean(SidebarMonitorService.KEY_AUTO_ENABLED_TEMP, false)
        val shouldShow = showSideline || autoEnabled

        when (intent?.action) {
            ACTION_GAME_START -> {
                logger.d("onStartCommand: GameSpace started")
                isGameSpaceActive = true
                updateSidebarVisibility()
                if (!shouldShow) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                return START_STICKY
            }
            ACTION_GAME_STOP -> {
                logger.d("onStartCommand: GameSpace stopped")
                isGameSpaceActive = false
                updateSidebarVisibility()
                if (!shouldShow) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                return START_STICKY
            }
        }

        logger.d("screenWidth=$screenWidth screenHeight=$screenHeight showSideline=$showSideline autoEnabled=$autoEnabled")
        if (shouldShow) {
            showView()
            return START_STICKY
        }

        removeView(force = true)
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        if (!serviceStarted) return
        // Always refresh edge-handle drawable so Light/Dark/Black/Monet changes apply live
        sideLineView.background = AppCompatResources.getDrawable(this@SidebarService, R.drawable.ic_line)
        sideLineView.contentDescription = getString(R.string.sidebar_open_description)
        sideLineView.invalidate()

        val newWidth = resources.displayMetrics.widthPixels
        val newHeight = resources.displayMetrics.heightPixels
        val sizeChanged = newWidth != screenWidth || newHeight != screenHeight
        screenWidth = newWidth
        screenHeight = newHeight

        val masterEnabled = sharedPrefs.getBoolean(SIDELINE, false)
        val autoEnabled = sharedPrefs.getBoolean(SidebarMonitorService.KEY_AUTO_ENABLED_TEMP, false)
        val shouldShow = masterEnabled || autoEnabled

        if (shouldShow && isShowingSideline) {
            val sliderW = getSliderWidth()
            val sliderH = getSliderLength()
            if (layoutParams.width != sliderW || layoutParams.height != sliderH || sizeChanged) {
                layoutParams.width = sliderW
                layoutParams.height = sliderH
                updateExclusionRects(sliderW, sliderH)
                updateSidelinePosition()
            }
        }
        if (sizeChanged && isShowingSidebar) {
            logger.d(
                "onConfigChanged: screenWidth=$screenWidth height=$screenHeight" +
                    " isShowingSideline=$isShowingSideline isShowingSidebar=$isShowingSidebar"
            )
            sidebarView.updateSidebarPosition()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!serviceStarted) return
        serviceStarted = false
        cancelSidelineAnimations()
        gestureListener.cancel()
        handler.removeCallbacksAndMessages(null)
        sharedPrefs.unregisterOnSharedPreferenceChangeListener(this)
        runCatching { iActivityManager.unregisterUserSwitchObserver(userSwitchObserver) }
        removeView(force = true)
        viewModel.destroy()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences, key: String?) {
        if (!serviceStarted) return
        when (key) {
            SIDELINE, SidebarMonitorService.KEY_AUTO_ENABLED_TEMP -> {
                showSideline = sharedPrefs.getBoolean(SIDELINE, false)
                val autoEnabled = sharedPrefs.getBoolean(
                    SidebarMonitorService.KEY_AUTO_ENABLED_TEMP,
                    false
                )
                val shouldShow = showSideline || autoEnabled

                if (shouldShow) {
                    showView()
                } else {
                    removeView(force = true)
                    stopSelf()
                }
            }
            SLIDER_TRANSPARENCY -> {
                if (isShowingSideline) {
                    val transparency = sharedPrefs.getFloat(SLIDER_TRANSPARENCY, 0.80f)
                    sideLineView.alpha = transparency
                }
            }
            SLIDER_LENGTH_DP, SLIDER_WIDTH_DP, SLIDER_LENGTH, SLIDER_WIDTH, SIDELINE_POSITION_X -> {
                if (isShowingSideline) {
                    val newWidth = getSliderWidth()
                    val newLength = getSliderLength()
                    layoutParams.width = newWidth
                    layoutParams.height = newLength
                    updateExclusionRects(newWidth, newLength)
                    updateSidelinePosition()
                    updateViewLayout()
                }
            }
            SIDEBAR_COLUMNS, SIDEBAR_ICON_SIZE, SIDEBAR_ICON_PADDING, SIDEBAR_COLUMN_SPACING,
            SIDEBAR_CORNER_RADIUS, SIDEBAR_BACKGROUND_TRANSPARENCY, SIDEBAR_SHOW_SHADOW -> {
                logger.d("Sidebar appearance setting changed: $key")
            }
            SIDEBAR_HIDE_ON_GAMESPACE -> {
                updateSidebarVisibility()
            }
        }
    }

    override fun showSidebar() {
        logger.d("showSidebar")
        sideLineView.performHapticFeedback(HapticFeedbackConstants.GESTURE_END)
        sidebarView.showView()
        isShowingSidebar = true
        animateHideSideline()
    }

    override fun onSwipeToOpen() {
        if (sharedPrefs.getBoolean(SIDEBAR_SWIPE_TO_OPEN, true)) {
            logger.d("onSwipeToOpen: showing sidebar")
            showSidebar()
        }
    }

    override fun beginMoveSideline() {
        logger.d("beginMoveSideline")
        sideLineView.performHapticFeedback(HapticFeedbackConstants.GESTURE_START)
        if (ValueAnimator.areAnimatorsEnabled()) {
            sideLineView.animate()
                .scaleY(1.08f)
                .setDuration(150)
                .setInterpolator(EXPRESSIVE_SPATIAL_INTERPOLATOR)
                .start()
        } else {
            sideLineView.scaleY = 1.08f
        }
        val moveWidth = maxOf(
            (SIDELINE_MOVE_WIDTH_DP * resources.displayMetrics.density).roundToInt(),
            getSliderWidth() * 2
        )
        layoutParams.width = moveWidth
        updateViewLayout()
    }

    override fun moveSideline(xChanged: Int, yChanged: Int, positionX: Int, positionY: Int) {
        logger.d("moveSideline xChanged=$xChanged yChanged=$yChanged x=$positionX y=$positionY")
        sidelinePositionX = if (positionX > screenWidth / 2) 1 else -1
        layoutParams.apply {
            x = sidelinePositionX * (screenWidth / 2 - offset)
            y = layoutParams.y + yChanged
        }
        updateViewLayout()
    }

    override fun endMoveSideline() {
        logger.d("endMoveSideline")
        val targetWidth = getSliderWidth()
        if (layoutParams.width != targetWidth) {
            sideLineView.performHapticFeedback(HapticFeedbackConstants.GESTURE_END)
        }
        if (ValueAnimator.areAnimatorsEnabled()) {
            sideLineView.animate()
                .scaleY(1f)
                .setDuration(180)
                .setInterpolator(EXPRESSIVE_SPATIAL_INTERPOLATOR)
                .start()
        } else {
            sideLineView.scaleY = 1f
        }
        layoutParams.apply {
            width = targetWidth
            y = constrainY(y)
        }
        updateExclusionRects(targetWidth, layoutParams.height)
        updateViewLayout()
        setIntSp(SIDELINE_POSITION_X, sidelinePositionX)
        if (isPortrait) {
            setIntSp(SIDELINE_POSITION_Y_PORTRAIT, layoutParams.y)
        } else {
            setIntSp(SIDELINE_POSITION_Y_LANDSCAPE, layoutParams.y)
        }
    }

    override fun onSingleTapUp() {
        if (sharedPrefs.getBoolean(SIDEBAR_TAP_TO_OPEN, false)) {
            logger.d("onSingleTapUp: showing sidebar")
            showSidebar()
        }
    }

    private fun constrainY(y: Int): Int {
        // Avoid moving sideline into statusbar or navbar region
        val sbHeight = SystemBarUtils.getStatusBarHeight(this)
        val navbarHeight = if (isPortrait) {
            resources.getDimensionPixelSize(com.android.internal.R.dimen.navigation_bar_height)
        } else 0

        val half = getSliderLength() / 2
        val minVal = -(screenHeight / 2 - sbHeight - half)
        val maxVal = screenHeight / 2 - navbarHeight - half
        val newY = if (minVal <= maxVal) y.coerceIn(minVal, maxVal) else 0
        logger.d("constrainY: $y -> $newY")
        return newY
    }

    private fun getSliderLength(): Int {
        val density = resources.displayMetrics.density
        return (getSliderLengthDp(sharedPrefs, density) * density).roundToInt()
    }

    private fun getSliderWidth(): Int {
        val density = resources.displayMetrics.density
        return (getSliderWidthDp(sharedPrefs, density) * density).roundToInt()
    }

    private fun updateExclusionRects(widthPx: Int, lengthPx: Int) {
        sideLineView.setSystemGestureExclusionRects(
            listOf(Rect(0, 0, widthPx, lengthPx))
        )
    }

    private fun cancelSidelineAnimations() {
        sidelineShowSpring?.cancel()
        sidelineShowSpring = null
        sideLineView.animate().cancel()
    }

    /**
     * 启动侧边条
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun showView() {
        if (isShowingSideline) return
        if (isGameSpaceActive && sharedPrefs.getBoolean(SIDEBAR_HIDE_ON_GAMESPACE, false)) {
            logger.d("showView: GameSpace is active and hide toggle is on, skipping")
            return
        }

        logger.d("showView")

        val currentWidth = getSliderWidth()
        val currentLength = getSliderLength()
        layoutParams.apply {
            type = LayoutParams.TYPE_APPLICATION_OVERLAY
            width = currentWidth
            height = currentLength
            flags = LayoutParams.FLAG_NOT_FOCUSABLE or
                LayoutParams.FLAG_NOT_TOUCH_MODAL or
                LayoutParams.FLAG_HARDWARE_ACCELERATED
            privateFlags = LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS or
                LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                LayoutParams.PRIVATE_FLAG_SYSTEM_APPLICATION_OVERLAY
            format = PixelFormat.RGBA_8888
            windowAnimations = 0
        }

        val transparency = sharedPrefs.getFloat(SLIDER_TRANSPARENCY, 0.80f)
        sideLineView.alpha = transparency
        sideLineView.translationX = 0f
        updateExclusionRects(currentWidth, currentLength)
        updateSidelinePosition()

        val attachTask = Runnable {
            if (!serviceStarted || isShowingSideline || sideLineView.isAttachedToWindow) return@Runnable
            val stillEnabled = sharedPrefs.getBoolean(SIDELINE, false) ||
                sharedPrefs.getBoolean(SidebarMonitorService.KEY_AUTO_ENABLED_TEMP, false)
            if (!stillEnabled || (isGameSpaceActive && sharedPrefs.getBoolean(SIDEBAR_HIDE_ON_GAMESPACE, false))) {
                return@Runnable
            }
            runCatching {
                windowManager.addView(sideLineView, layoutParams)
                viewModel.registerCallbacks()
                isShowingSideline = true
            }.onFailure { e ->
                logger.e("failed to add sideline view: ", e)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            attachTask.run()
        } else {
            handler.post(attachTask)
        }
    }

    private fun updateSidelinePosition() {
        sidelinePositionX = sharedPrefs.getInt(SIDELINE_POSITION_X, 1)
        sidelinePositionY =
            if (isPortrait)
                sharedPrefs.getInt(SIDELINE_POSITION_Y_PORTRAIT, -screenHeight / 6)
            else
                sharedPrefs.getInt(SIDELINE_POSITION_Y_LANDSCAPE, -screenHeight / 6)

        layoutParams.apply {
            x = sidelinePositionX * (screenWidth / 2 - offset)
            y = constrainY(sidelinePositionY)
            logger.d("updateSidelinePosition: ($x,$y)")

            if (isPortrait) {
                layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                flags = (flags and LayoutParams.FLAG_LAYOUT_IN_SCREEN.inv()) or
                    LayoutParams.FLAG_LAYOUT_NO_LIMITS
            } else {
                // avoid going into navbar in landscape
                layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                flags = (flags and LayoutParams.FLAG_LAYOUT_NO_LIMITS.inv()) or
                    LayoutParams.FLAG_LAYOUT_IN_SCREEN
            }
        }

        if (isShowingSideline) {
            updateViewLayout()
        }
    }

    private fun updateViewLayout() {
        handler.post {
            if (!isShowingSideline || !sideLineView.isAttachedToWindow) return@post
            runCatching {
                windowManager.updateViewLayout(sideLineView, layoutParams)
            }.onFailure { e ->
                logger.e("failed to updateViewLayout: ", e)
            }
        }
    }

    private fun removeView(force: Boolean = false) {
        if (!isShowingSideline && !force) return

        logger.d("removeView")
        cancelSidelineAnimations()
        gestureListener.cancel()
        viewModel.unregisterCallbacks()

        val detachTask = Runnable {
            if (sideLineView.isAttachedToWindow) {
                runCatching {
                    windowManager.removeViewImmediate(sideLineView)
                }.onFailure { e ->
                    logger.e("failed to remove sideline view: $e")
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            detachTask.run()
        } else {
            handler.post(detachTask)
        }

        sidebarView.removeView(force)
        isShowingSideline = false
    }

    private fun updateSidebarVisibility() {
        if (!sharedPrefs.getBoolean(SIDEBAR_HIDE_ON_GAMESPACE, false)) {
            if (!isGameSpaceActive) {
                val masterEnabled = sharedPrefs.getBoolean(SIDELINE, false)
                val autoEnabled = sharedPrefs.getBoolean(
                    SidebarMonitorService.KEY_AUTO_ENABLED_TEMP,
                    false
                )
                if (masterEnabled || autoEnabled) {
                    showView()
                }
            }
            return
        }

        if (isGameSpaceActive) {
            logger.d("updateSidebarVisibility: GameSpace active, removing view")
            removeView()
        } else {
            logger.d("updateSidebarVisibility: GameSpace stopped, restoring view if needed")
            val masterEnabled = sharedPrefs.getBoolean(SIDELINE, false)
            val autoEnabled = sharedPrefs.getBoolean(
                SidebarMonitorService.KEY_AUTO_ENABLED_TEMP,
                false
            )
            if (masterEnabled || autoEnabled) {
                showView()
            }
        }
    }

    private fun animateHideSideline() {
        logger.d("animateHideSideline")
        val targetTranslation = sidelinePositionX * 1.0f * getSliderWidth()
        cancelSidelineAnimations()
        if (!ValueAnimator.areAnimatorsEnabled()) {
            sideLineView.translationX = targetTranslation
        } else {
            sideLineView.animate()
                .translationX(targetTranslation)
                .setDuration(220)
                .setInterpolator(EXPRESSIVE_SPATIAL_INTERPOLATOR)
                .start()
        }
    }

    private fun animateShowSideline() {
        logger.d("animateShowSideline")
        cancelSidelineAnimations()
        if (!ValueAnimator.areAnimatorsEnabled()) {
            sideLineView.translationX = 0f
        } else {
            sidelineShowSpring = SpringAnimation(sideLineView, DynamicAnimation.TRANSLATION_X, 0f).apply {
                spring = SpringForce(0f).apply {
                    dampingRatio = SpringForce.DAMPING_RATIO_LOW_BOUNCY
                    stiffness = SpringForce.STIFFNESS_MEDIUM
                }
                start()
            }
        }
    }

    private fun setIntSp(name: String, value: Int) {
        sharedPrefs.edit().apply {
            putInt(name, value)
            apply()
        }
    }
}
