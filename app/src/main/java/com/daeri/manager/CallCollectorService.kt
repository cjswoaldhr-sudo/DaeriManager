
package com.daeri.manager

import android.os.SystemClock
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.graphics.PixelFormat
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.View
import android.widget.TextView
import kotlin.math.abs
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class CallCollectorService : AccessibilityService() {

    companion object {
        private const val TARGET_PACKAGE = "com.kakao.wheel.driver"
        private const val TAG = "CALL_COLLECTOR"
        private const val PREFS_NAME = "DaeriCollector"
        private const val COLLECT_ENABLED = "collectEnabled"
        private const val CYCLE_PAUSED = "cyclePaused"
        private const val REFRESH_COUNT = 5
        private const val SCROLL_INTERVAL = 5000L
        private const val RETRY_INTERVAL = 500L
        private const val MAX_UNCHANGED_SCROLLS = 2
    }
    private fun getRefreshIntervalMs(): Long {
        val mainPreferences = getSharedPreferences(
            "DaeriSettings",
            MODE_PRIVATE
        )

        val intervalSeconds = mainPreferences
            .getString("intervalSeconds", "0.5")
            ?.toDoubleOrNull()
            ?.coerceIn(0.1, 10.0)
            ?: 0.5

        return (intervalSeconds * 1000).toLong()
    }

    private lateinit var database: CollectorDatabase
    private val handler = Handler(Looper.getMainLooper())

    private var refreshClickCount = 0
    private var refreshGestureInProgress = false
    private var lastScreenFingerprint: String? = null
    private var unchangedScrollCount = 0

    // 아래 스크롤 중복 실행 방지용 마지막 실행 시각
    private var lastDownScrollAt = 0L

    private enum class CyclePhase {
        IDLE,
        REFRESH,
        SCROLL_DOWN,
        SCROLL_UP,
        DETAIL_READ,
        DETAIL_RETURN
    }

    private data class DetailCandidate(
        val card: AccessibilityNodeInfo,
        val origin: String,
        val destination: String,
        val fare: Int,
        val affiliate: Boolean,
        val waypoint: Boolean,
        val firstDetectedAtElapsedMs: Long
    )

    private var currentDetailCandidate: DetailCandidate? = null
    private var detailReturnWaitCount = 0
    private var detailReadAttempts = 0
    private val attemptedDetailKeys = mutableSetOf<String>()
    // 팝업 원본 로그 중복 저장 방지용
    private var lastPopupRawSignature = ""

    private fun collectorLog(level: String, stage: String, message: String) {
        Log.println(
            when (level) {
                "ERROR" -> Log.ERROR
                "WARN" -> Log.WARN
                else -> Log.INFO
            },
            TAG,
            "[$stage] $message"
        )
        val diagnosticsEnabled = getSharedPreferences("DaeriSettings", MODE_PRIVATE)
            .getBoolean("unifiedDiagnosticsCollectionEnabled", false)
        if (diagnosticsEnabled && ::database.isInitialized) {
            try {
                database.addCollectorLog(level, stage, message)
            } catch (e: Exception) {
                Log.e(TAG, "진단 로그 DB 저장 실패", e)
            }
        }
    }

    private var phase = CyclePhase.IDLE

    private var collectorOverlay: TextView? = null
    private var collectorOverlayParams: WindowManager.LayoutParams? = null

    private var exitTargetOverlay: TextView? = null
    private var permanentlyClosed = false

    private var touchBlockerOverlay: View? = null
    private var touchStartedOnStopButton = false

    private var touchStartRawX = 0f
    private var touchStartRawY = 0f
    private var touchStartButtonX = 0
    private var touchStartButtonY = 0
    private var overlayDragging = false

    private val isCollectEnabled: Boolean
        get() = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(COLLECT_ENABLED, false)

    private val isCyclePaused: Boolean
        get() = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(CYCLE_PAUSED, false)

    override fun onServiceConnected() {
        super.onServiceConnected()

        database = CollectorDatabase(this)

        permanentlyClosed = false

        createCollectorOverlay()
        updateCollectorOverlay()

        Log.d(TAG, "콜 수집 서비스 연결 완료")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        if (permanentlyClosed && isCollectEnabled) {
            permanentlyClosed = false

            createCollectorOverlay()
            updateCollectorOverlay()

            Log.d(TAG, "콜 수집기 재실행: 플로팅 아이콘 복구")
        }

        if (collectorOverlay == null && !permanentlyClosed) {
            createCollectorOverlay()
        }

        updateCollectorOverlay()

        if (!isCollectEnabled || isCyclePaused) {
            stopCycle()
            return
        }

        if (event.packageName?.toString() != TARGET_PACKAGE) return

        if (
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) return

        // 콜수집기에서도 자동수락과 완전히 같은 진단기를 사용한다.
        // 상세 화면을 읽는 중 발생한 이벤트도 제외하지 않고 같은 형식으로 기록한다.
        if (getSharedPreferences("DaeriSettings", MODE_PRIVATE)
                .getBoolean("unifiedDiagnosticsCollectionEnabled", false)
        ) {
            val eventRoot = rootInActiveWindow
            try {
                val diagnostic = PopupAccessibilityDiagnostics.capture(
                    this, event, eventRoot, "콜수집기-상세콜카드"
                )
                if (!diagnostic.isNullOrBlank()) {
                    collectorLog("INFO", "팝업진단", diagnostic)
                }
            } catch (e: Exception) {
                collectorLog(
                    "ERROR",
                    "팝업진단",
                    "수집경로=콜수집기-상세콜카드; 진단검사=확인실패; 원인=${e.javaClass.simpleName}: ${e.message}"
                )
            }
        }

        // 접근성 이벤트에서는 수집을 직접 실행하지 않는다.
        // 수집과 화면 이동은 cycleRunnable에서만 실행한다.
        if (phase == CyclePhase.IDLE) {
            startCycle()
        }
    }

    override fun onInterrupt() {
        stopCycle()
        hideExitTargetOverlay()
        Log.w(TAG, "콜 수집 서비스 중단")
    }

    override fun onDestroy() {
        stopCycle()
        hideExitTargetOverlay()
        hideTouchBlockerOverlay()
        removeCollectorOverlay()
        super.onDestroy()
    }

    private fun createRoundedBackground(
        color: Int,
        radius: Float,
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidth: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius

            if (strokeWidth > 0) {
                setStroke(strokeWidth, strokeColor)
            }
        }
    }

    // ---------------------------------
    // 수집 중 화면 터치 차단
    // ---------------------------------

    private fun showTouchBlockerOverlay() {
        if (touchBlockerOverlay != null) return

        val blocker = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = true
            isFocusable = false

            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        touchStartedOnStopButton =
                            isTouchOnCollectorButton(
                                event.rawX,
                                event.rawY
                            )
                        true
                    }

                    MotionEvent.ACTION_MOVE -> true

                    MotionEvent.ACTION_UP -> {
                        val releasedOnStopButton =
                            isTouchOnCollectorButton(
                                event.rawX,
                                event.rawY
                            )

                        if (
                            touchStartedOnStopButton &&
                            releasedOnStopButton
                        ) {
                            Log.d(TAG, "터치 차단 중 수집 정지 버튼 입력")
                            toggleCollectorCycle()
                        }

                        touchStartedOnStopButton = false
                        true
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        touchStartedOnStopButton = false
                        true
                    }

                    else -> true
                }
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            wm.addView(blocker, params)
            touchBlockerOverlay = blocker

            Log.d(TAG, "수집 중 화면 터치 차단 활성화")
        } catch (e: Exception) {
            Log.e(TAG, "터치 차단 오버레이 표시 실패", e)
        }
    }

    private fun isTouchOnCollectorButton(
        rawX: Float,
        rawY: Float
    ): Boolean {
        val button = collectorOverlay ?: return false
        if (!button.isAttachedToWindow) return false

        val location = IntArray(2)
        button.getLocationOnScreen(location)

        val bounds = Rect(
            location[0],
            location[1],
            location[0] + button.width,
            location[1] + button.height
        )

        return bounds.contains(rawX.toInt(), rawY.toInt())
    }

    private fun hideTouchBlockerOverlay() {
        val blocker = touchBlockerOverlay ?: return

        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            wm.removeViewImmediate(blocker)
            Log.d(TAG, "화면 터치 차단 해제")
        } catch (e: Exception) {
            Log.e(TAG, "터치 차단 오버레이 제거 실패", e)
        }

        touchBlockerOverlay = null
        touchStartedOnStopButton = false
    }

    // ---------------------------------
    // 플로팅 버튼
    // ---------------------------------

    private fun createCollectorOverlay() {
        if (collectorOverlay != null || permanentlyClosed) return

        val preferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val savedX = preferences.getInt("collectorOverlayX", 16)
        val savedY = preferences.getInt("collectorOverlayY", 220)

        val button = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(20, 13, 20, 13)
            gravity = Gravity.CENTER
            isClickable = true
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            elevation = 10f

            background = createRoundedBackground(
                Color.rgb(35, 45, 65),
                40f,
                Color.rgb(90, 110, 140),
                2
            )

            setOnClickListener {
                toggleCollectorCycle()
            }

            setOnTouchListener { view, event ->
                val params = collectorOverlayParams
                    ?: return@setOnTouchListener false

                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        touchStartRawX = event.rawX
                        touchStartRawY = event.rawY
                        touchStartButtonX = params.x
                        touchStartButtonY = params.y
                        overlayDragging = false
                        true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - touchStartRawX
                        val dy = event.rawY - touchStartRawY

                        if (abs(dx) > 8 || abs(dy) > 8) {
                            if (!overlayDragging) {
                                overlayDragging = true
                                showExitTargetOverlay()
                            }
                        }

                        if (overlayDragging) {
                            val metrics = resources.displayMetrics

                            params.x = (touchStartButtonX - dx.toInt())
                                .coerceIn(
                                    0,
                                    (metrics.widthPixels - view.width)
                                        .coerceAtLeast(0)
                                )

                            params.y = (touchStartButtonY + dy.toInt())
                                .coerceIn(
                                    0,
                                    (metrics.heightPixels - view.height)
                                        .coerceAtLeast(0)
                                )

                            try {
                                val wm = getSystemService(
                                    WINDOW_SERVICE
                                ) as WindowManager

                                wm.updateViewLayout(view, params)
                            } catch (e: Exception) {
                                Log.e(TAG, "수집 버튼 이동 실패", e)
                            }
                        }

                        true
                    }

                    MotionEvent.ACTION_UP -> {
                        if (overlayDragging) {
                            val droppedOnExit = isDroppedOnExitTarget(view)
                            hideExitTargetOverlay()

                            if (droppedOnExit) {
                                quickExitCollector()
                            } else {
                                preferences.edit()
                                    .putInt("collectorOverlayX", params.x)
                                    .putInt("collectorOverlayY", params.y)
                                    .apply()
                            }
                        } else {
                            view.performClick()
                        }

                        overlayDragging = false
                        true
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        hideExitTargetOverlay()
                        overlayDragging = false
                        true
                    }

                    else -> true
                }
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = savedX
            y = savedY
        }

        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            wm.addView(button, params)

            collectorOverlay = button
            collectorOverlayParams = params

            updateCollectorOverlay()
            Log.d(TAG, "수집 플로팅 버튼 표시 완료")
        } catch (e: Exception) {
            Log.e(TAG, "수집 플로팅 버튼 표시 실패", e)
        }
    }

    private fun showExitTargetOverlay() {
        if (exitTargetOverlay != null) return

        val density = resources.displayMetrics.density
        val targetSize = (45 * density).toInt()
        val cornerRadius = 18f * density

        val target = TextView(this).apply {
            text = "✕"
            textSize = 24f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.create(
                "sans-serif",
                android.graphics.Typeface.BOLD
            )
            includeFontPadding = false
            minWidth = targetSize
            minHeight = targetSize
            setPadding(0, 0, 0, 0)
            elevation = 12f

            background = createRoundedBackground(
                Color.rgb(75, 80, 90),
                cornerRadius
            )
        }

        val params = WindowManager.LayoutParams(
            targetSize,
            targetSize,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            x = 0
            y = 200
        }

        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            wm.addView(target, params)
            exitTargetOverlay = target

            Log.d(TAG, "화면 하단 중앙 큰 X 아이콘 표시")
        } catch (e: Exception) {
            Log.e(TAG, "X 종료 영역 표시 실패", e)
        }
    }

    private fun isDroppedOnExitTarget(button: View): Boolean {
        val target = exitTargetOverlay ?: return false

        val buttonLocation = IntArray(2)
        val targetLocation = IntArray(2)

        button.getLocationOnScreen(buttonLocation)
        target.getLocationOnScreen(targetLocation)

        val buttonCenterX = buttonLocation[0] + button.width / 2
        val buttonCenterY = buttonLocation[1] + button.height / 2

        val targetBounds = Rect(
            targetLocation[0],
            targetLocation[1],
            targetLocation[0] + target.width,
            targetLocation[1] + target.height
        )

        val dropped = targetBounds.contains(buttonCenterX, buttonCenterY)

        Log.d(
            TAG,
            "X 종료 영역 판정: 버튼 중앙=($buttonCenterX,$buttonCenterY), " +
                    "종료 영역=$targetBounds, 판정=$dropped"
        )

        return dropped
    }

    private fun hideExitTargetOverlay() {
        val target = exitTargetOverlay ?: return

        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            wm.removeView(target)
        } catch (e: Exception) {
            Log.e(TAG, "X 종료 영역 제거 실패", e)
        }

        exitTargetOverlay = null
    }

    private fun quickExitCollector() {
        permanentlyClosed = true

        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(COLLECT_ENABLED, false)
            .putBoolean(CYCLE_PAUSED, false)
            .apply()

        stopCycle()
        hideTouchBlockerOverlay()
        hideExitTargetOverlay()
        removeCollectorOverlay()

        Log.w(TAG, "X 영역으로 종료: 콜 수집 중지 및 플로팅 아이콘 제거")
    }

    // ---------------------------------
    // 수집 정지 / 다시 시작
    // ---------------------------------

    private fun toggleCollectorCycle() {
        val preferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val currentlyRunning = isCollectEnabled && !isCyclePaused

        if (currentlyRunning) {
            preferences.edit()
                .putBoolean(CYCLE_PAUSED, true)
                .apply()

            stopCycle()
            Log.d(TAG, "플로팅 버튼으로 자동 수집 일시정지")
        } else {
            preferences.edit()
                .putBoolean(COLLECT_ENABLED, true)
                .putBoolean(CYCLE_PAUSED, false)
                .apply()

            Log.d(TAG, "플로팅 버튼으로 자동 수집 재시작 요청")

            val root = rootInActiveWindow
            if (root?.packageName?.toString() == TARGET_PACKAGE) {
                startCycle()
            }
        }

        updateCollectorOverlay()
    }

    private fun updateCollectorOverlay() {
        collectorOverlay?.post {
            val button = collectorOverlay ?: return@post

            when {
                !isCollectEnabled -> {
                    button.text = "▶  수집 시작"
                    button.background = createRoundedBackground(
                        Color.rgb(35, 105, 210),
                        40f,
                        Color.rgb(125, 175, 255),
                        2
                    )
                }

                isCyclePaused -> {
                    button.text = "▶  다시 시작"
                    button.background = createRoundedBackground(
                        Color.rgb(45, 60, 90),
                        40f,
                        Color.rgb(115, 140, 185),
                        2
                    )
                }

                else -> {
                    button.text = "■  수집 정지"
                    button.background = createRoundedBackground(
                        Color.rgb(25, 145, 90),
                        40f,
                        Color.rgb(120, 225, 175),
                        2
                    )
                }
            }
        }
    }

    private fun removeCollectorOverlay() {
        val button = collectorOverlay ?: return

        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            wm.removeViewImmediate(button)
        } catch (e: Exception) {
            Log.e(TAG, "수집 버튼 제거 실패", e)
        }

        collectorOverlay = null
        collectorOverlayParams = null
    }

    // ---------------------------------
    // 화면 텍스트 수집
    // ---------------------------------

    private data class TextItem(
        val text: String,
        val bounds: Rect
    )

    private fun collectTextItems(
        node: AccessibilityNodeInfo,
        result: MutableList<TextItem>
    ) {
        val text = node.text?.toString()?.trim().orEmpty()
        val description =
            node.contentDescription?.toString()?.trim().orEmpty()

        val bounds = Rect()
        node.getBoundsInScreen(bounds)

        if (text.isNotBlank()) {
            result.add(TextItem(text, Rect(bounds)))
        }

        if (description.isNotBlank() && description != text) {
            result.add(TextItem(description, Rect(bounds)))
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectTextItems(child, result)
        }
    }

    /**
     * 상단 팝업만 따로 확인하기 위한 간단 진단.
     * 실제 팝업 영역을 분리하지 못하면 화면 전체를 팝업 크기로 오인하지 않는다.
     */
    private fun captureTopPopupDiagnostics(root: AccessibilityNodeInfo) {
        val rootBounds = Rect()
        root.getBoundsInScreen(rootBounds)
        if (rootBounds.isEmpty) return

        // 자동수락 쪽과 같은 방식으로 접근성 화면 트리를 원본에 가깝게 기록한다.
        // 팝업 후보를 찾지 못하더라도 화면 전체 트리를 남겨 원인을 확인할 수 있게 한다.
        val tree = StringBuilder()
        var nodeCount = 0

        fun dumpTree(node: AccessibilityNodeInfo, depth: Int) {
            if (nodeCount >= 400 || tree.length >= 40000) return

            nodeCount++
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val text = node.text?.toString().orEmpty().replace('\n', ' ')
            val description = node.contentDescription?.toString().orEmpty().replace('\n', ' ')

            tree.append(
                "NODE#" + nodeCount +
                    " depth=" + depth +
                    " package=" + node.packageName?.toString().orEmpty() +
                    " class=" + node.className?.toString().orEmpty() +
                    " id=" + node.viewIdResourceName.orEmpty() +
                    " text=[" + text + "]" +
                    " desc=[" + description + "]" +
                    " bounds=" + bounds +
                    " clickable=" + node.isClickable +
                    " longClickable=" + node.isLongClickable +
                    " focusable=" + node.isFocusable +
                    " focused=" + node.isFocused +
                    " selected=" + node.isSelected +
                    " enabled=" + node.isEnabled +
                    " visible=" + node.isVisibleToUser +
                    " scrollable=" + node.isScrollable +
                    " checkable=" + node.isCheckable +
                    " checked=" + node.isChecked +
                    " actions=" + node.actionList +
                    "\n"
            )

            for (i in 0 until node.childCount) {
                if (nodeCount >= 400 || tree.length >= 40000) break
                val child = node.getChild(i) ?: continue
                dumpTree(child, depth + 1)
            }
        }

        dumpTree(root, 0)

        var bestNode: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE

        fun findCandidate(node: AccessibilityNodeInfo) {
            val items = mutableListOf<TextItem>()
            collectTextItems(node, items)
            val texts = items.map { it.text.replace('\u00A0', ' ').trim() }
            val joined = texts.joinToString(" ")
            val hasStart = texts.any {
                it == "출발지" || it == "출발" || it.contains("출발지")
            }
            val hasDestination = texts.any {
                it == "도착지" || it == "도착" || it.contains("도착지")
            }
            val hasCallValue = hasFare(items) || hasDistance(items) ||
                Regex("""\d+\s*분""").containsMatchIn(joined)

            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val area = bounds.width().coerceAtLeast(0).toLong() *
                bounds.height().coerceAtLeast(0).toLong()

            if (hasStart && hasDestination && hasCallValue &&
                !bounds.isEmpty &&
                bounds.top <= rootBounds.top + rootBounds.height() * 0.65f &&
                area > 0L && area < bestArea
            ) {
                bestNode = node
                bestArea = area
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                findCandidate(child)
            }
        }

        findCandidate(root)

        val popup = bestNode
        val popupBounds = Rect()
        if (popup != null) popup.getBoundsInScreen(popupBounds)

        // 후보가 잡히면 해당 영역의 텍스트를, 못 잡히면 전체 화면 텍스트를 남긴다.
        val rawItems = mutableListOf<TextItem>()
        collectTextItems(popup ?: root, rawItems)
        // 텍스트 요약은 별도로 5천 자까지 두고, 전체 원문은 아래 트리에 보존한다.
        val rawText = rawItems.joinToString(" | ") { it.text }.take(5000)

        val signature = (
            tree.toString() + "|root=" + rootBounds + "|popup=" + popupBounds
        ).hashCode().toString()
        if (signature == lastPopupRawSignature) return
        lastPopupRawSignature = signature

        val popupStatus = if (popup != null) {
            "팝업 후보=감지; 팝업Bounds=" + popupBounds
        } else {
            "팝업 후보=미감지; 후보 조건에 맞지 않아 화면 전체 트리 기록"
        }

        val message =
            "수집경로=콜수집기; " + popupStatus + "; 화면Bounds=" + rootBounds +
                "; 기록노드수=" + nodeCount +
                "; 텍스트항목수=" + rawItems.size +
                "; 원본텍스트=[" + rawText + "]" +
                "; ACCESSIBILITY_TREE=[" + tree.toString() + "]"

        collectorLog("INFO", "팝업진단", message)
    }

    private fun isFare(text: String): Boolean {
        return Regex(
            """^\d{1,3}(?:,\d{3})+(?:원|P)?$|^\d{4,}(?:원|P)?$"""
        ).matches(text.trim())
    }

    private fun isDistance(text: String): Boolean {
        return Regex("""^\d+(?:\.\d+)?\s?km$""")
            .matches(text.trim())
    }

    private fun hasFare(items: List<TextItem>): Boolean {
        return items.any { isFare(it.text) }
    }

    private fun hasDistance(items: List<TextItem>): Boolean {
        return items.any { isDistance(it.text) }
    }

    // ---------------------------------
    // 콜 카드 찾기
    // ---------------------------------

    private fun findCards(
        node: AccessibilityNodeInfo,
        result: MutableList<AccessibilityNodeInfo>
    ) {
        val items = mutableListOf<TextItem>()
        collectTextItems(node, items)

        val isCard =
            hasFare(items) &&
                    hasDistance(items) &&
                    items.size >= 4

        if (!isCard) {
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                findCards(child, result)
            }
            return
        }

        val childCards = mutableListOf<AccessibilityNodeInfo>()

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findCards(child, childCards)
        }

        if (childCards.isEmpty()) {
            result.add(node)
        } else {
            result.addAll(childCards)
        }
    }

    // ---------------------------------
    // 카드별 출발지 추출
    // ---------------------------------

    private fun extractOrigin(
        items: List<TextItem>,
        cardBounds: Rect
    ): String {
        val distanceItem = items
            .filter { isDistance(it.text) }
            .minByOrNull { it.bounds.centerY() }
            ?: return ""

        val leftLimit =
            cardBounds.left + (cardBounds.width() * 0.32).toInt()

        val distanceY = distanceItem.bounds.centerY()

        val excludedWords = listOf(
            "내위치", "내 위치", "출발지", "도착지",
            "실제수익", "현금", "카드", "제휴",
            "경유", "확정", "콜밭도착", "주소확인"
        )

        val candidates = items.filter { item ->
            val text = item.text.trim()

            item.bounds.centerX() < leftLimit &&
                    item.bounds.centerY() > distanceY &&
                    item.bounds.centerY() < cardBounds.bottom &&
                    text.isNotBlank() &&
                    !isDistance(text) &&
                    !isFare(text) &&
                    excludedWords.none { text.contains(it) }
        }

        return candidates
            .minByOrNull { it.bounds.centerY() }
            ?.text
            ?.trim()
            .orEmpty()
    }

    // ---------------------------------
    // 콜 정보 저장
    // ---------------------------------

    private fun collectCards(root: AccessibilityNodeInfo): DetailCandidate? {
        val cards = mutableListOf<AccessibilityNodeInfo>()
        findCards(root, cards)

        Log.d(TAG, "현재 화면에서 발견한 콜카드 수: ${cards.size}개")
        val detailCandidates = mutableListOf<DetailCandidate>()

        for (card in cards) {
            if (!isCollectEnabled || isCyclePaused) return null

            // 접근성 트리에서 이 카드가 처음 확인된 시각(단조 증가 시계).
            val firstDetectedAtElapsedMs = SystemClock.elapsedRealtime()
            val items = mutableListOf<TextItem>()
            collectTextItems(card, items)

            val cardBounds = Rect()
            card.getBoundsInScreen(cardBounds)

            val origin = extractOrigin(items, cardBounds)

            if (origin.isBlank()) {
                collectorLog("WARN", "일반정보", "카드 출발지 텍스트를 찾지 못해 저장 건너뜀")
                continue
            }

            val fareText = items.firstOrNull {
                isFare(it.text)
            }?.text ?: continue

            val fare = fareText
                .replace(",", "")
                .replace("원", "")
                .replace("P", "")
                .toIntOrNull() ?: continue

            val distance = items.firstOrNull {
                isDistance(it.text)
            }?.text ?: continue

            val allText = items.joinToString(" ") { it.text }

            val affiliate =
                allText.contains("제휴") &&
                        !allText.contains("NO제휴") &&
                        !allText.contains("NO 제휴") &&
                        !allText.contains("비제휴")

            val waypoint = allText.contains("경유")

            val destination = items.filter { item ->
                val centerX = item.bounds.centerX()
                val centerY = item.bounds.centerY()

                val inMiddle =
                    centerX > cardBounds.left + cardBounds.width() * 0.20 &&
                            centerX < cardBounds.left + cardBounds.width() * 0.85

                val inUpper =
                    centerY < cardBounds.top + cardBounds.height() * 0.65

                val text = item.text

                val excluded =
                    text.isBlank() ||
                            isDistance(text) ||
                            isFare(text) ||
                            text.contains("제휴") ||
                            text.contains("경유") ||
                            text.contains("출발지") ||
                            text.contains("도착지") ||
                            text.contains("내 위치") ||
                            text.contains("내위치") ||
                            text.contains("실제수익") ||
                            text.contains("분") ||
                            text.contains("현금") ||
                            text.contains("카드") ||
                            text.contains("확정") ||
                            text.contains("콜밭도착")

                inMiddle && inUpper && !excluded
            }
                .distinctBy { it.text }
                .maxByOrNull { it.text.length }
                ?.text
                ?.trim()
                .orEmpty()

            if (destination.isBlank()) {
                collectorLog("WARN", "일반정보", "목록 목적지 추출 실패: $origin / ${fare}원")
                continue
            }

            val changed = database.insertCall(
                origin = origin,
                destination = destination,
                fare = fare,
                distance = distance,
                affiliate = affiliate,
                waypoint = waypoint
            )

            if (changed) {
                Log.d(
                    TAG,
                    "콜 저장/최고단가 갱신: " +
                            "$origin → $destination / ${fare}원 / $distance"
                )
            }

            if (!affiliate) {
                val status = database.getDetailStatus(
                    origin, destination, affiliate, waypoint
                )
                val key = listOf(origin, destination, waypoint.toString())
                    .joinToString("|")
                if (status != 1 && !attemptedDetailKeys.contains(key)) {
                    detailCandidates.add(
                        DetailCandidate(
                            card = card,
                            origin = origin,
                            destination = destination,
                            fare = fare,
                            affiliate = false,
                            waypoint = waypoint,
                            firstDetectedAtElapsedMs = firstDetectedAtElapsedMs
                        )
                    )
                }
            } else {
            }
        }

        return detailCandidates
            .sortedBy { if (it.waypoint) 1 else 0 }
            .firstOrNull()
    }

    private fun detailAttemptKey(candidate: DetailCandidate): String {
        return listOf(
            candidate.origin,
            candidate.destination,
            candidate.waypoint.toString()
        ).joinToString("|")
    }

    private fun beginDetailCapture(candidate: DetailCandidate) {
        currentDetailCandidate = candidate
        detailReadAttempts = 0
        attemptedDetailKeys.add(detailAttemptKey(candidate))
        database.updateDetailResult(
            candidate.origin,
            candidate.destination,
            false,
            candidate.waypoint,
            "",
            0,
            "상세 화면 진입 대기 중"
        )
        val clicked = candidate.card.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val clickElapsedMs = SystemClock.elapsedRealtime() - candidate.firstDetectedAtElapsedMs
        collectorLog(
            if (clicked) "INFO" else "WARN",
            "처리시간",
            "콜카드 최초 감지 → 상세 클릭 시도: ${clickElapsedMs}ms, " +
                    "${candidate.origin} → ${candidate.destination}"
        )
        collectorLog(
            "INFO",
            "상세진입",
            "상세 주소 수집 시작: ${candidate.origin} → ${candidate.destination}" +
                    if (candidate.waypoint) " (경유)" else ""
        )
        if (!clicked) {
            collectorLog("WARN", "상세진입", "콜카드 자체 클릭 실패, 클릭 가능한 상위 항목 탐색")
            var parent = candidate.card.parent
            var parentClicked = false
            var depth = 0
            while (parent != null && depth < 5) {
                if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    parentClicked = true
                    break
                }
                val next = parent.parent
                parent.recycle()
                parent = next
                depth++
            }
            if (!parentClicked) {
                database.updateDetailResult(
                    candidate.origin, candidate.destination, false,
                    candidate.waypoint, "", 2, "콜카드와 상위 항목 클릭 실패"
                )
                collectorLog("ERROR", "상세진입", "콜카드와 상위 항목 모두 클릭할 수 없음")
                currentDetailCandidate = null
                startRefresh()
                return
            }
        }

        phase = CyclePhase.DETAIL_READ
        handler.removeCallbacks(cycleRunnable)
        handler.postDelayed(cycleRunnable, 300L)
    }

    private fun readDetailDestination(root: AccessibilityNodeInfo): String {
        val items = mutableListOf<TextItem>()
        collectTextItems(root, items)
        if (items.isEmpty()) {
            collectorLog("ERROR", "상세주소", "상세 화면의 접근성 텍스트가 비어 있음")
            return ""
        }

        val arrivalLabels = items.filter {
            it.text.trim() == "도착" || it.text.trim().startsWith("도착 ")
        }
        val arrivalLabel = arrivalLabels.maxByOrNull { label ->
            items.count { item ->
                val value = item.text.trim()
                val verticalDistance = item.bounds.centerY() - label.bounds.centerY()
                val hasAddressLine = value.lines().any { line ->
                    val trimmed = line.trim()
                    trimmed.isNotBlank() &&
                            trimmed != "도착" &&
                            !trimmed.contains("운행") &&
                            !trimmed.matches(Regex("약?\\s*\\d+분.*")) &&
                            !trimmed.contains("실제") &&
                            !trimmed.contains("수익")
                }
                item !== label &&
                        verticalDistance in -25..180 &&
                        item.bounds.centerX() >= label.bounds.left &&
                        hasAddressLine
            }
        }

        if (arrivalLabel == null) {
            collectorLog(
                "ERROR",
                "상세주소",
                "상세 화면에서 '도착' 항목을 찾지 못함. 화면 텍스트: " +
                        items.take(35).joinToString(" | ") { it.text }.take(500)
            )
            return ""
        }

        val candidates = items.filter { item ->
            val value = item.text.trim()
            val verticalDistance = item.bounds.centerY() - arrivalLabel.bounds.centerY()
            val addressLines = value.lines().map { it.trim() }.filter { line ->
                line.isNotBlank() &&
                        !line.contains("운행") &&
                        !line.matches(Regex("약?\\s*\\d+분.*")) &&
                        !line.contains("실제") &&
                        !line.contains("수익")
            }
            addressLines.isNotEmpty() &&
                    value != "도착" &&
                    verticalDistance in -25..180 &&
                    item.bounds.centerX() >= arrivalLabel.bounds.left &&
                    !value.contains("출발") &&
                    !value.contains("카드") &&
                    !value.contains("확정")
        }.sortedWith(
            compareBy<TextItem> {
                kotlin.math.abs(it.bounds.centerY() - arrivalLabel.bounds.centerY())
            }.thenByDescending { it.text.length }
        )

        val result = candidates.firstOrNull()?.text
            ?.lines()
            ?.map { it.trim() }
            ?.firstOrNull { line ->
                line.isNotBlank() &&
                        !line.contains("운행") &&
                        !line.matches(Regex("약?\\s*\\d+분.*")) &&
                        !line.contains("실제수익") &&
                        !line.contains("실제 수익")
            }
            ?.replace(Regex("^[♥♡❤\\s]+"), "")
            ?.trim()
            .orEmpty()

        if (result.isBlank()) {
            collectorLog(
                "ERROR",
                "상세주소",
                "'도착' 항목은 찾았지만 주소 텍스트를 찾지 못함. 주변 텍스트: " +
                        items.filter {
                            kotlin.math.abs(it.bounds.centerY() - arrivalLabel.bounds.centerY()) < 220
                        }.joinToString(" | ") { it.text }.take(500)
            )
        } else {
            collectorLog("INFO", "상세주소", "상세 도착지 추출 성공: $result")
        }

        return result
    }

    // ---------------------------------
    // 자동 순환
    // ---------------------------------

    private val cycleRunnable: Runnable = object : Runnable {

        override fun run() {
            if (!isCollectEnabled || isCyclePaused) {
                stopCycle()
                return
            }

            if (phase == CyclePhase.REFRESH && refreshGestureInProgress) {
                return
            }

            val root = rootInActiveWindow

            if (root == null) {
                collectorLog("WARN", "화면확인", "접근성 화면 정보(rootInActiveWindow)를 가져오지 못함")
                Log.w(TAG, "화면 정보를 가져오지 못함: 재시도")
                handler.postDelayed(this, RETRY_INTERVAL)
                return
            }

            if (root.packageName?.toString() != TARGET_PACKAGE) {
                collectorLog(
                    "WARN",
                    "화면확인",
                    "카카오 드라이버 화면이 아님: ${root.packageName ?: "패키지 정보 없음"}"
                )
                Log.w(TAG, "카카오 화면이 아님: 재시도")
                handler.postDelayed(this, RETRY_INTERVAL)
                return
            }

            try {
                when (phase) {

                    CyclePhase.DETAIL_READ -> {
                        val candidate = currentDetailCandidate
                        if (candidate == null) {
                            collectorLog("ERROR", "상세주소", "현재 처리 중인 콜 정보가 사라짐")
                            startRefresh()
                            return
                        }

                        detailReadAttempts++
                        val detailDestination = readDetailDestination(root)
                        if (detailDestination.isBlank() && detailReadAttempts < 4) {
                            collectorLog(
                                "WARN",
                                "상세주소",
                                "상세 화면 로딩 또는 텍스트 인식 대기. 재확인 ${detailReadAttempts}/3"
                            )
                            handler.postDelayed(this, 600L)
                            return
                        }

                        if (detailDestination.isNotBlank()) {
                            database.updateDetailResult(
                                candidate.origin,
                                candidate.destination,
                                false,
                                candidate.waypoint,
                                detailDestination,
                                1,
                                ""
                            )
                        } else {
                            database.updateDetailResult(
                                candidate.origin,
                                candidate.destination,
                                false,
                                candidate.waypoint,
                                "",
                                2,
                                "상세 도착지 텍스트 추출 실패"
                            )
                        }

                        val totalCaptureElapsedMs =
                            SystemClock.elapsedRealtime() - candidate.firstDetectedAtElapsedMs
                        collectorLog(
                            if (detailDestination.isNotBlank()) "INFO" else "WARN",
                            "처리시간",
                            "콜카드 최초 감지 → 상세정보 수집 완료: ${totalCaptureElapsedMs}ms, " +
                                    "상세주소 ${if (detailDestination.isNotBlank()) "성공" else "실패"}"
                        )
                        currentDetailCandidate = null
                        phase = CyclePhase.DETAIL_RETURN
                        detailReturnWaitCount = 0
                        val backed = performGlobalAction(GLOBAL_ACTION_BACK)
                        if (!backed) {
                            collectorLog("ERROR", "화면복귀", "상세 화면에서 뒤로가기 실행 실패")
                            startRefresh()
                        } else {
                            handler.removeCallbacks(this)
                            handler.postDelayed(this, 900L)
                        }
                        return
                    }

                    CyclePhase.DETAIL_RETURN -> {
                        val visibleCards = mutableListOf<AccessibilityNodeInfo>()
                        findCards(root, visibleCards)
                        val screenItems = mutableListOf<TextItem>()
                        collectTextItems(root, screenItems)
                        val hasRefreshLabel = screenItems.any {
                            it.text.contains("새로고침")
                        }
                        if (visibleCards.isEmpty() || !hasRefreshLabel) {
                            detailReturnWaitCount++
                            if (detailReturnWaitCount >= 10) {
                                collectorLog(
                                    "ERROR",
                                    "화면복귀",
                                    "뒤로가기 후에도 콜 목록을 확인하지 못함. 수집을 안전하게 일시 중지함"
                                )
                                stopCycle()
                                return
                            }
                            collectorLog(
                                "WARN",
                                "화면복귀",
                                "콜 목록 복귀 대기 중 ($detailReturnWaitCount/10)"
                            )
                            handler.postDelayed(this, 500L)
                            return
                        }
                        startRefresh()
                        return
                    }

                    CyclePhase.REFRESH -> {

                        // 5회 완료 전에는 절대로 스크롤하지 않는다.
                        if (refreshClickCount < REFRESH_COUNT) {
                            refreshGestureInProgress = true

                            val dispatched = clickRefreshButton(
                                root,
                                object : AccessibilityService.GestureResultCallback() {

                                    override fun onCompleted(
                                        gestureDescription: GestureDescription
                                    ) {
                                        refreshGestureInProgress = false

                                        if (
                                            phase != CyclePhase.REFRESH ||
                                            !isCollectEnabled ||
                                            isCyclePaused
                                        ) {
                                            return
                                        }

                                        refreshClickCount++

                                        Log.d(
                                            TAG,
                                            "새로고침 터치 완료 " +
                                                    "$refreshClickCount/$REFRESH_COUNT"
                                        )

                                        val intervalMs = getRefreshIntervalMs()

                                        Log.d(
                                            TAG,
                                            "메인 앱 새로고침 간격 적용: ${intervalMs}ms"
                                        )

                                        handler.postDelayed(
                                            cycleRunnable,
                                            intervalMs
                                        )
                                    }

                                    override fun onCancelled(
                                        gestureDescription: GestureDescription
                                    ) {
                                        refreshGestureInProgress = false

                                        if (phase != CyclePhase.REFRESH) {
                                            return
                                        }

                                        Log.w(
                                            TAG,
                                            "새로고침 터치 취소: " +
                                                    "${refreshClickCount + 1}/$REFRESH_COUNT 재시도"
                                        )

                                        handler.postDelayed(
                                            cycleRunnable,
                                            RETRY_INTERVAL
                                        )
                                    }
                                }
                            )

                            if (!dispatched) {
                                refreshGestureInProgress = false

                                collectorLog(
                                    "ERROR",
                                    "새로고침",
                                    "새로고침 버튼 탐색 또는 터치 요청 실패: " +
                                            "${refreshClickCount + 1}/$REFRESH_COUNT"
                                )
                                Log.w(
                                    TAG,
                                    "새로고침 버튼을 찾지 못했거나 터치 요청 실패: " +
                                            "${refreshClickCount + 1}/$REFRESH_COUNT"
                                )

                                handler.postDelayed(this, RETRY_INTERVAL)
                            }

                            return
                        }

                        // 여기까지 도달하면 실제 터치 완료 콜백이 5번 발생한 상태다.
                        Log.d(TAG, "새로고침 5회 완료: 현재 화면 콜 수집")

                        val nextDetail = collectCards(root)
                        if (nextDetail != null) {
                            beginDetailCapture(nextDetail)
                            return
                        }

                        val fingerprint = getScreenFingerprint(root)

                        if (lastScreenFingerprint == fingerprint) {
                            unchangedScrollCount++
                        } else {
                            unchangedScrollCount = 0
                        }

                        lastScreenFingerprint = fingerprint

                        Log.d(
                            TAG,
                            "현재 화면 수집 완료: " +
                                    "변경 없는 화면=${unchangedScrollCount}회"
                        )

                        if (unchangedScrollCount >= MAX_UNCHANGED_SCROLLS) {
                            Log.d(TAG, "목록 끝 확인, 위로 복귀 시작")
                            startScrollUp()
                            return
                        }

                        val scrollNode = findVerticalScrollableNode(root)

                        if (scrollNode == null) {
                            startScrollUp()
                            return
                        }

                        // ---------------------------------
                        // 아래 스크롤 중복 실행 방지
                        // 마지막 아래 스크롤 이후 5초가 지나야 실행
                        // ---------------------------------

                        val now = SystemClock.elapsedRealtime()

                        if (lastDownScrollAt > 0L) {
                            val elapsed = now - lastDownScrollAt

                            if (elapsed < SCROLL_INTERVAL) {
                                val remaining = SCROLL_INTERVAL - elapsed

                                Log.w(
                                    TAG,
                                    "아래 스크롤 중복 방지: " +
                                            "${remaining}ms 대기"
                                )

                                handler.removeCallbacks(this)
                                handler.postDelayed(this, remaining)
                                return
                            }
                        }

                        val moved = scrollNode.performAction(
                            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                        )

                        if (!moved) {
                            Log.d(TAG, "아래쪽 스크롤 종료, 위로 복귀")
                            startScrollUp()
                            return
                        }

                        // 실제 아래 스크롤 명령이 수락된 시각 기록
                        lastDownScrollAt = SystemClock.elapsedRealtime()

                        Log.d(
                            TAG,
                            "아래로 1회 스크롤 완료: " +
                                    "다음 아래 스크롤까지 최소 5초 대기"
                        )

                        refreshClickCount = 0
                        refreshGestureInProgress = false

                        // 다음 화면에서 새로고침 5회를 다시 실행한다.
                        handler.removeCallbacks(this)
                        handler.postDelayed(this, SCROLL_INTERVAL)
                    }

                    CyclePhase.SCROLL_DOWN -> {
                        startRefresh()
                    }

                    CyclePhase.SCROLL_UP -> {
                        collectCards(root)

                        val fingerprint = getScreenFingerprint(root)

                        if (lastScreenFingerprint == fingerprint) {
                            unchangedScrollCount++
                        } else {
                            unchangedScrollCount = 0
                        }

                        lastScreenFingerprint = fingerprint

                        if (unchangedScrollCount >= MAX_UNCHANGED_SCROLLS) {
                            Log.d(TAG, "맨 위 도착 확인, 새로고침 5회 시작")
                            startRefresh()
                            return
                        }

                        val scrollNode = findVerticalScrollableNode(root)

                        if (scrollNode == null) {
                            Log.w(TAG, "위쪽 스크롤 목록을 찾지 못했습니다.")
                            startRefresh()
                            return
                        }

                        val moved = scrollNode.performAction(
                            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                        )

                        if (!moved) {
                            Log.d(TAG, "맨 위 도착 확인")
                            startRefresh()
                            return
                        }

                        Log.d(TAG, "맨 위로 복귀 중: 5초 대기")

                        handler.removeCallbacks(this)
                        handler.postDelayed(this, SCROLL_INTERVAL)
                    }

                    CyclePhase.IDLE -> return
                }
            } catch (e: Exception) {
                Log.e(TAG, "자동 순환 오류", e)
                stopCycle()
            }
        }
    }

    private fun startCycle() {
        if (!isCollectEnabled || isCyclePaused) return
        if (phase != CyclePhase.IDLE) return

        Log.d(TAG, "자동 콜 수집 순환 시작")
        attemptedDetailKeys.clear()

        showTouchBlockerOverlay()
        startRefresh()
    }

    private fun startRefresh() {
        handler.removeCallbacks(cycleRunnable)

        phase = CyclePhase.REFRESH
        refreshClickCount = 0
        refreshGestureInProgress = false
        lastScreenFingerprint = null
        unchangedScrollCount = 0

        Log.d(TAG, "새로고침 5회 시작")

        handler.post(cycleRunnable)
    }

    private fun startScrollUp() {
        handler.removeCallbacks(cycleRunnable)

        phase = CyclePhase.SCROLL_UP
        refreshClickCount = 0
        refreshGestureInProgress = false
        lastScreenFingerprint = null
        unchangedScrollCount = 0

        Log.d(TAG, "위로 복귀 시작")
        attemptedDetailKeys.clear()

        handler.post(cycleRunnable)
    }

    private fun stopCycle() {
        handler.removeCallbacks(cycleRunnable)

        phase = CyclePhase.IDLE
        refreshClickCount = 0
        refreshGestureInProgress = false
        lastScreenFingerprint = null
        unchangedScrollCount = 0

        hideTouchBlockerOverlay()

        currentDetailCandidate = null
        updateCollectorOverlay()
    }

    // ---------------------------------
    // 새로고침 실제 터치
    // 터치 완료 콜백으로 횟수를 관리한다.
    // ---------------------------------

    private fun clickRefreshButton(
        root: AccessibilityNodeInfo,
        callback: AccessibilityService.GestureResultCallback
    ): Boolean {

        fun scan(node: AccessibilityNodeInfo): Boolean {
            val text = node.text?.toString()?.trim().orEmpty()
            val description =
                node.contentDescription?.toString()?.trim().orEmpty()

            // 자동화와 동일하게 텍스트 또는 설명에 '새로고침'이 포함되면 찾는다.
            if (text.contains("새로고침") || description.contains("새로고침")) {
                // 자동수락기와 동일하게 '새로고침' 글자 자체의 화면 좌표를 터치한다.
                // 클릭 가능한 상위 영역의 중앙을 누르던 기존 방식은 사용하지 않는다.
                val bounds = Rect()
                node.getBoundsInScreen(bounds)

                if (!bounds.isEmpty) {
                    val x = bounds.centerX().toFloat()
                    val y = bounds.centerY().toFloat()
                    val path = Path().apply { moveTo(x, y) }

                    val gesture = GestureDescription.Builder()
                        .addStroke(
                            GestureDescription.StrokeDescription(
                                path,
                                0L,
                                100L
                            )
                        )
                        .build()

                    Log.d(
                        TAG,
                        "새로고침 글자 좌표 터치 요청: " +
                                "다음 횟수=${refreshClickCount + 1}/$REFRESH_COUNT, " +
                                "x=$x, y=$y"
                    )

                    // 전체 화면 터치 차단 오버레이가 앱으로 가는 터치를 가로채지 않도록
                    // 새로고침 제스처를 보내기 직전에 잠시 제거한다.
                    hideTouchBlockerOverlay()

                    val wrappedCallback =
                        object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(
                                gestureDescription: GestureDescription
                            ) {
                                callback.onCompleted(gestureDescription)
                                if (isCollectEnabled && !isCyclePaused) {
                                    showTouchBlockerOverlay()
                                }
                            }

                            override fun onCancelled(
                                gestureDescription: GestureDescription
                            ) {
                                callback.onCancelled(gestureDescription)
                                if (isCollectEnabled && !isCyclePaused) {
                                    showTouchBlockerOverlay()
                                }
                            }
                        }

                    val dispatched = dispatchGesture(gesture, wrappedCallback, handler)
                    Log.d(
                        TAG,
                        "새로고침 dispatchGesture 결과=$dispatched, " +
                                "찾은텍스트=[$text], 설명=[$description], bounds=$bounds"
                    )
                    if (!dispatched && isCollectEnabled && !isCyclePaused) {
                        showTouchBlockerOverlay()
                    }
                    return dispatched
                }

                Log.w(TAG, "새로고침 글자 좌표를 가져오지 못함")
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                if (scan(child)) return true
            }

            return false
        }

        return scan(root)
    }

    // ---------------------------------
    // 세로 스크롤 목록 찾기
    // ---------------------------------

    private fun findVerticalScrollableNode(
        root: AccessibilityNodeInfo
    ): AccessibilityNodeInfo? {
        var bestNode: AccessibilityNodeInfo? = null
        var bestArea = 0L

        fun scan(node: AccessibilityNodeInfo) {
            if (node.isScrollable) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)

                val width = bounds.width()
                val height = bounds.height()

                if (height > width * 0.5 && width > 0 && height > 0) {
                    val area = width.toLong() * height.toLong()

                    if (area > bestArea) {
                        bestArea = area
                        bestNode = node
                    }
                }
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                scan(child)
            }
        }

        scan(root)
        return bestNode
    }

    // ---------------------------------
    // 화면 내용 비교
    // ---------------------------------

    private fun getScreenFingerprint(
        root: AccessibilityNodeInfo
    ): String {
        val texts = mutableListOf<String>()

        fun scan(node: AccessibilityNodeInfo) {
            node.text?.toString()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?.let { texts.add(it) }

            node.contentDescription?.toString()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?.let { texts.add(it) }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                scan(child)
            }
        }

        scan(root)
        return texts.joinToString("|")
    }
}
