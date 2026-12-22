package com.daeri.manager

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.SharedPreferences
import android.graphics.Path
import android.graphics.Rect
import android.graphics.PixelFormat
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

class CallAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG_RESULT = "CALL_RESULT"
        private const val TAG_ACTION = "AUTO_ACTION"
        private const val TARGET_PACKAGE = "com.kakao.wheel.driver"
        private const val DEBUG_DUMP = false
        private const val PREF_RECOMMENDED_FARE = "recommendedFareEnabled"
        private const val PREF_WAYPOINT_PRIORITY = "waypointPriorityEnabled"
        private const val PREF_BLACKLIST_ENABLED = "destinationBlacklistEnabled"
        private const val PREF_BLACKLIST = "destinationBlacklist"
        private const val PREF_ORIGIN_DISTANCES = "originAcceptanceDistances"
        private const val PREF_AUTO_REFRESH_ENABLED = "autoRefreshEnabled"
        private const val DEFAULT_ORIGIN_DISTANCE = 3.0

        private const val SCAN_SWIPE_DURATION = 260L
        private const val SCAN_SETTLE_DELAY = 120L
        private const val SCAN_MAX_PAGES = 8
        private const val SCAN_END_STABLE_COUNT = 2

        private const val REQUIRED_REFRESH_COUNT = 5
    }

    private data class TextItem(val text: String, val bounds: Rect)

    // 자동수락에서 감지한 상단 팝업도 콜수집기와 같은 DB에 기록한다.
    private val popupDiagnosticsDatabase by lazy { CollectorDatabase(this) }

    private data class AutomationCandidate(
        val node: AccessibilityNodeInfo,
        val info: CallInfo,
        val fare: Int,
        val fingerprint: String,
        val isPopup: Boolean
    )

    private data class CallInfo(
        val origin: String,
        val destination: String,
        val fare: Int?,
        val isAffiliate: Boolean,
        val hasWaypoint: Boolean,
        val isRecommendedFare: Boolean,
        val distance: String,
        val decision: String
    )

    private data class LongDistanceRule(
        val origin: String,
        val destination: String,
        val minPrice: Int,
        val priority: Int
    )

    private data class RuleSelection(
        val rule: LongDistanceRule? = null,
        val priority: Int = 0,
        val conflict: String? = null
    )

    private data class OriginDistanceRule(
        val origin: String,
        val distanceKm: Double
    )

    // 콜 판정에 필요한 설정은 서비스 메모리에 한 묶음으로 보관한다.
    private data class DecisionSettings(
        val longDistanceRules: List<LongDistanceRule> = emptyList(),
        val destinationBlacklist: List<String> = emptyList(),
        val originDistanceRules: List<OriginDistanceRule> = emptyList(),
        val excludeAffiliate: Boolean = true,
        val recommendedFareEnabled: Boolean = false,
        val waypointMinPrice: Int = 0
    )

    @Volatile
    private var decisionSettings = DecisionSettings()

    private data class ScanCandidate(
        val fingerprint: String,
        val pageIndex: Int,
        var fare: Int,
        val isWaypoint: Boolean,
        val isAffiliate: Boolean,
        val destination: String,
        val isPopup: Boolean = false
    )

    private enum class ScanPhase {
        FORWARD,
        RETURN
    }

    private val handler = Handler(Looper.getMainLooper())

    private var lastTreeDump = ""
    private var lastButtonDump = ""
    private var lastOriginDistanceLog = ""
    private var lastOriginDistanceSettingsLog = ""

    private val lastRuleDiagnosticByCall = mutableMapOf<String, String>()

    private var currentOrigin = ""
    private var automationScheduled = false
    private var pendingAutoAccept = false
    private var pendingSince = 0L
    private var pendingDetailAddressCaptured = false
    private var pendingDetailAddressAttempts = 0
    // 상세 진입/주소 추출/2차 판정 구간별 성능 측정
    private var pendingDetailEntryAtElapsedMs = 0L
    private var pendingDetailAddressReadCostMs = 0L
    private var pendingDetailAddressCapturedAtElapsedMs = 0L
    private var pendingDetailDecisionCompletedAtElapsedMs = 0L
    private var pendingDetailOrigin = ""
    private var pendingDetailDestination = ""
    private var pendingActualOrigin = ""
    private var pendingCallOrigin = ""
    private var pendingCallDestination = ""
    private var pendingCallFare: Int? = null
    private var pendingCallFingerprint = ""
    private var pendingCallInfo: CallInfo? = null
    private var pendingDetailFinalDecisionPassed = false
    private val rejectedDetailVersions = mutableSetOf<String>()
    private var refreshGestureInProgress = false
    private var automationEnabled = false

    // 새로고침 완료 횟수
    private var refreshCount = 0

    private var permanentlyClosed = false

    private var stopOverlay: TextView? = null
    private var stopOverlayParams: WindowManager.LayoutParams? = null
    private var refreshOverlay: TextView? = null
    private var refreshOverlayParams: WindowManager.LayoutParams? = null
    private var exitTargetOverlay: TextView? = null
    private var exitTargetParams: WindowManager.LayoutParams? = null

    private var touchStartRawX = 0f
    private var touchStartRawY = 0f
    private var touchStartButtonX = 0
    private var touchStartButtonY = 0
    private var overlayDragging = false

    // --------------------------------------------------
    // 전체 콜 탐색 상태
    // --------------------------------------------------

    private var scanPhase: ScanPhase? = null
    private val scanCandidates = mutableMapOf<String, ScanCandidate>()

    private var scanPageIndex = 0
    private var scanLastViewportSignature = ""
    private var scanSameViewportCount = 0
    private var scanGestureInProgress = false
    private var scanReturnRemaining = 0
    private var scanBestCandidate: ScanCandidate? = null
    private var scanRetryCount = 0

    // 상단 근거리 팝업은 일반 목록과 별도로 감지한다.
    private var lastPopupFingerprint = ""
    private var lastPopupRawSignature = ""
    private var lastPopupActionFingerprint = ""
    // 팝업별 분석시간/실패시간은 같은 팝업에서 반복 기록하지 않도록 추적한다.
    private var lastPopupTimingFingerprint = ""
    private var lastPopupFailureTimingSignature = ""
    // 상단 팝업 최초 감지부터 분석/행동까지 연결 측정
    private var activePopupFirstDetectedAtElapsedMs = 0L
    // 상세 닫기 후 같은 팝업의 X를 다시 눌렀는지 추적
    private var lastDetailRejectedPopupFingerprint = ""
    private var lastDetailClosedAtElapsedMs = 0L
    // 하단 일반 콜카드의 최초 분석시간은 콜별로 한 번만 보고서에 남긴다.
    private val lowerCardTimingFingerprints = mutableSetOf<String>()
    // 매크로를 켠 뒤 화면에 이미 떠 있던 콜도 세션별로 한 번씩 판정 보고서에 남긴다.
    private val automationSessionDecisionKeys = mutableSetOf<String>()
    // 같은 자동화 세션에서 동일한 카드 원문은 다시 파싱/판정하지 않는다.
    // 원문→판정 결과를 보관해 스크롤로 재등장한 카드도 기존 결과를 재사용한다.
    private val lowerCardAnalysisCache = mutableMapOf<String, CallInfo?>()

    // 콜이 접근성 트리에서 처음 인식된 시각을 보관한다.
    private val callFirstDetectedAt = mutableMapOf<String, Long>()
    private val callDecisionCompletedAt = mutableMapOf<String, Long>()
    // 최초 감지 시각은 5분 동안 보관해 최종 판정까지 걸린 시간을 계산한다.
    private val trackingDuration = 5 * 60 * 1000L
    private var activeCallDetectedAtElapsedMs = 0L
    // 상세화면 수락 버튼 탐색 및 클릭 구간별 처리시간 측정
    private var acceptSearchStartedAtElapsedMs = 0L
    private var acceptButtonFoundAtElapsedMs = 0L

    private fun rememberCallDetection(fingerprint: String, detectedAtElapsedMs: Long) {
        if (fingerprint.isBlank()) return
        val expiredBefore = detectedAtElapsedMs - trackingDuration
        callFirstDetectedAt.entries.removeAll { it.value < expiredBefore }
        if (callFirstDetectedAt.size >= 500) callFirstDetectedAt.clear()

        val previous = callFirstDetectedAt[fingerprint]
        if (previous == null || detectedAtElapsedMs - previous > trackingDuration) {
            callFirstDetectedAt[fingerprint] = detectedAtElapsedMs
        }
    }

    private fun rememberCallDecisionCompleted(fingerprint: String) {
        if (fingerprint.isBlank()) return
        callDecisionCompletedAt[fingerprint] = SystemClock.elapsedRealtime()
        if (callDecisionCompletedAt.size > 500) callDecisionCompletedAt.clear()
    }

    private fun callElapsedSinceDetection(): Long? {
        val startedAt = activeCallDetectedAtElapsedMs
        if (startedAt <= 0L) return null
        return (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
    }
    private var popupActionInProgress = false
    private var popupActionSince = 0L
    private var popupCloseGestureInProgress = false

    private fun resetScanState(reason: String) {
        if (scanPhase != null || scanCandidates.isNotEmpty()) {
            Log.d(TAG_ACTION, "전체 콜 탐색 초기화: $reason")
        }

        scanPhase = null
        scanCandidates.clear()
        scanPageIndex = 0
        scanLastViewportSignature = ""
        scanSameViewportCount = 0
        scanGestureInProgress = false
        scanReturnRemaining = 0
        scanBestCandidate = null
        scanRetryCount = 0
    }

    private fun startScan() {
        resetScanState("새로운 전체 탐색 시작")
        scanPhase = ScanPhase.FORWARD

        Log.d(TAG_ACTION, "========== 전체 콜 탐색 시작 ==========")
    }

    // --------------------------------------------------
    // 설정 변경 감지 및 기존 콜 재판정
    // --------------------------------------------------

    private var registeredPreferences: SharedPreferences? = null

    private val settingsRefreshRunnable = Runnable {
        refreshDecisionSettings()
        lastOriginDistanceLog = ""
        lastOriginDistanceSettingsLog = ""
        lastRuleDiagnosticByCall.clear()
        lowerCardAnalysisCache.clear()

        refreshCount = 0
        resetScanState("콜 판정 설정 변경")

        Log.d(TAG_RESULT, "설정 변경 감지: 기존 콜 전체 재판정 준비")

        val root = rootInActiveWindow

        if (
            root != null &&
            root.packageName?.toString() == TARGET_PACKAGE
        ) {
            updateCurrentOrigin(root)

            Log.d(TAG_RESULT, "설정 변경 후 자동화 설정 갱신 완료")
        } else {
            Log.d(
                TAG_RESULT,
                "현재 카카오 콜 화면이 아닙니다. 다음 콜 화면 진입 시 전체 재판정합니다."
            )
        }

        if (automationEnabled && !pendingAutoAccept) {
            scheduleNextTick()
        }
    }

    private val preferenceChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->

            // 보고서가 다른 곳(예: 설정 화면의 삭제 버튼)에서 바뀌면 메모리 복사본을 버린다.
            if (key == "automationReports") {
                val current = getSharedPreferences("DaeriSettings", MODE_PRIVATE)
                    .getString("automationReports", "[]") ?: "[]"

                if (current != lastWrittenReportJson) {
                    reportBuffer = null
                    reportMemos.clear()
                    reportFlushScheduled = false
                    handler.removeCallbacks(reportFlushRunnable)
                }

                return@OnSharedPreferenceChangeListener
            }

            val relevantKeys = setOf(
                PREF_ORIGIN_DISTANCES,
                "longDistanceRules",
                PREF_BLACKLIST_ENABLED,
                PREF_BLACKLIST,
                PREF_RECOMMENDED_FARE,
                "excludeAffiliate",
                "waypointMinPrice",
                "intervalSeconds",
                "automationStrategy"
            )

            if (key !in relevantKeys) return@OnSharedPreferenceChangeListener

            Log.d(TAG_RESULT, "콜 판정 설정 변경 감지: $key")

            handler.removeCallbacks(settingsRefreshRunnable)
            handler.postDelayed(settingsRefreshRunnable, 200L)
        }

    private val automationRunnable = Runnable {
        automationTick()
    }

    // --------------------------------------------------
    // 접근성 서비스 연결
    // --------------------------------------------------

    override fun onServiceConnected() {
        super.onServiceConnected()

        automationEnabled = false
        permanentlyClosed = false
        refreshCount = 0

        getSharedPreferences("DaeriSettings", MODE_PRIVATE)
            .edit()
            .putBoolean("automationEnabled", false)
            .apply()

        registeredPreferences?.unregisterOnSharedPreferenceChangeListener(
            preferenceChangeListener
        )

        registeredPreferences =
            getSharedPreferences("DaeriSettings", MODE_PRIVATE)

        // 서비스 연결 시 최초 한 번만 설정을 읽어 메모리에 준비한다.
        refreshDecisionSettings()

        registeredPreferences?.registerOnSharedPreferenceChangeListener(
            preferenceChangeListener
        )

        handler.removeCallbacks(automationRunnable)
        handler.removeCallbacks(settingsRefreshRunnable)

        automationScheduled = false
        pendingAutoAccept = false
        pendingSince = 0L
        refreshGestureInProgress = false

        resetScanState("서비스 연결")
        lastPopupFingerprint = ""
        lastPopupActionFingerprint = ""
        popupActionInProgress = false
        popupCloseGestureInProgress = false

        createStopOverlay()
        updateStopOverlay()

        Log.d(TAG_ACTION, "접근성 서비스 연결: 자동화 정지 상태, 플로팅 버튼 표시")
        Log.d(TAG_RESULT, "콜 판정 설정 변경 감지 등록 완료")
    }

    // --------------------------------------------------
    // 접근성 이벤트
    // --------------------------------------------------

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val preferences = getSharedPreferences("DaeriSettings", MODE_PRIVATE)

        if (
            permanentlyClosed &&
            preferences.getBoolean("automationEnabled", false)
        ) {
            permanentlyClosed = false

            preferences.edit()
                .putBoolean("automationEnabled", false)
                .apply()

            automationEnabled = false
            createStopOverlay()
            updateStopOverlay()

            Log.d(TAG_ACTION, "메인 화면 재실행 감지: 플로팅 버튼 재생성 완료")
        }

        if (stopOverlay == null && !permanentlyClosed) {
            createStopOverlay()
        }

        // 접근성 이벤트마다 오버레이 UI를 post하면 메인 스레드 큐가 불필요하게 쌓인다.
        // 버튼 상태는 자동화 토글/오버레이 생성 시점에만 갱신한다.

        if (event.packageName?.toString() != TARGET_PACKAGE) return

        // 토스트는 일반 화면 노드가 아니라 TYPE_NOTIFICATION_STATE_CHANGED 이벤트로 전달될 수 있다.
        // 상세 처리 중 해당 안내가 오면 화면 트리를 기다리지 않고 즉시 복귀시킨다.
        if (automationEnabled && pendingAutoAccept) {
            val unavailableToast = detectUnavailableCallToast(event)
            if (unavailableToast != null) {
                handleUnavailableCallNotice(unavailableToast)
                return
            }
        }

        if (
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_FOCUSED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED &&
            (Build.VERSION.SDK_INT < 28 ||
                event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED)
        ) return

        // 통합 진단 로그 수집이 켜진 경우에만 큰 접근성 트리 원본을 저장한다.
        val diagnosticRoot = rootInActiveWindow
        if (getSharedPreferences("DaeriSettings", MODE_PRIVATE)
                .getBoolean("unifiedDiagnosticsCollectionEnabled", false)
        ) {
            try {
                val diagnostic = PopupAccessibilityDiagnostics.capture(
                    this, event, diagnosticRoot, "상시-상단팝업원본"
                )
                if (!diagnostic.isNullOrBlank()) {
                    popupDiagnosticsDatabase.addCollectorLog("INFO", "팝업진단", diagnostic)
                }
            } catch (e: Exception) {
                Log.e(TAG_RESULT, "상시 상단 팝업 원본 진단 실패: ${e.message}", e)
                try {
                    popupDiagnosticsDatabase.addCollectorLog(
                        "ERROR", "팝업진단", "수집경로=상시-상단팝업원본; 진단검사=확인실패; 원인=${e.javaClass.simpleName}: ${e.message}"
                    )
                } catch (_: Exception) {}
            }
        }
        val root = diagnosticRoot ?: return

        updateCurrentOrigin(root)

        if (DEBUG_DUMP) {
            val treeBuilder = StringBuilder()
            var nodeCount = 0

            readNodeTree(root, treeBuilder, 0) {
                nodeCount++
            }

            val treeDump = treeBuilder.toString()

            if (treeDump.isNotBlank() && treeDump != lastTreeDump) {
                lastTreeDump = treeDump

                Log.d("CALL_TREE", "========== 콜 화면 구조 시작 ==========")
                Log.d("CALL_TREE", "전체 노드 수: $nodeCount")
                treeDump.lines().forEach { Log.d("CALL_TREE", it) }
                Log.d("CALL_TREE", "========== 콜 화면 구조 종료 ==========")
            }

            logButtonNodes(root)
        }

        // 콜카드 전체를 매 접근성 이벤트마다 별도로 재분석하던 구형 로그 경로 제거.
        // 실제 자동화 후보 분석은 automationTick() 한 곳에서만 수행한다.

        // 자동화 반복 루프에서 상단 팝업을 확인한다.

        if (automationEnabled && !automationScheduled) {
            automationScheduled = true
            handler.post(automationRunnable)
        }
    }

    private fun updateCurrentOrigin(root: AccessibilityNodeInfo) {
        val extracted = extractCurrentOrigin(root)

        if (extracted.isNotBlank() && extracted != currentOrigin) {
            currentOrigin = extracted
            Log.d(TAG_RESULT, "현재 출발지 갱신: $currentOrigin")
        }
    }

    private fun extractCurrentOrigin(root: AccessibilityNodeInfo): String {
        val texts = mutableListOf<String>()

        fun collect(node: AccessibilityNodeInfo) {
            val text = node.text?.toString()?.trim().orEmpty()
            val description = node.contentDescription?.toString()?.trim().orEmpty()

            if (text.isNotBlank()) texts.add(text)
            if (description.isNotBlank() && description != text) {
                texts.add(description)
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collect(child)
            }
        }

        collect(root)

        for (text in texts) {
            val normalized = text.replace('\u00A0', ' ')
            val match = Regex("""내\s*위치\s*[:：]\s*([^\r\n]+)""")
                .find(normalized)

            if (match != null) {
                val address = cleanOriginText(match.groupValues[1])
                if (isValidOrigin(address)) return address
            }
        }

        for (i in texts.indices) {
            val label = texts[i].replace('\u00A0', ' ').trim()
            if (!Regex("""내\s*위치\s*[:：]?""").matches(label)) continue

            for (nextIndex in i + 1 until texts.size) {
                val nextText = cleanOriginText(texts[nextIndex])

                if (isValidOrigin(nextText)) return nextText

                if (
                    nextText.contains("새로고침") ||
                    nextText.contains("콜 대기") ||
                    nextText.contains("콜대기") ||
                    nextText.contains("확인 중") ||
                    nextText.contains("확인중")
                ) continue
            }
        }

        return ""
    }

    private fun cleanOriginText(text: String): String =
        text.replace('\u00A0', ' ')
            .trim()
            .trimStart(':', '：')
            .trim()

    private fun isValidOrigin(text: String): Boolean {
        if (text.isBlank()) return false

        val invalidWords = listOf(
            "내위치", "내 위치", "확인 중", "확인중",
            "콜 대기", "콜대기", "새로고침", "수락"
        )

        if (invalidWords.any { text.contains(it) }) return false

        return listOf("시", "군", "구", "읍", "면", "동", "리", "로", "길")
            .any { text.contains(it) }
    }

    /**
     * 상세 콜 화면의 '출발' 또는 '도착' 라벨 주변에서 주소를 한 번 추출한다.
     * 접근성 트리에서 전체 주소를 추출하며, 목적지 추출 실패 시 자동수락을 중단한다.
     */
    private fun readDetailAddress(root: AccessibilityNodeInfo, labelText: String): String {
        val items = mutableListOf<TextItem>()
        collectTextItems(root, items)
        if (items.isEmpty()) return ""

        val label = items.firstOrNull {
            val value = it.text.replace('\u00A0', ' ').trim()
            value == labelText || value == labelText + "지"
        } ?: return ""

        val candidates = items.filter { item ->
            val value = item.text.replace('\u00A0', ' ').trim()
            val verticalDistance = item.bounds.centerY() - label.bounds.centerY()
            val addressLines = value.lines().map { it.trim() }.filter { line ->
                line.isNotBlank() &&
                    line != "출발" && line != "도착" &&
                    line != "출발지" && line != "도착지" &&
                    !line.contains("운행") &&
                    !Regex("""약?\s*\d+분.*""").matches(line) &&
                    !line.contains("실제") &&
                    !line.contains("수익") &&
                    !line.contains("수락") &&
                    !line.contains("카드")
            }
            addressLines.isNotEmpty() &&
                value != labelText &&
                verticalDistance in -25..180 &&
                item.bounds.centerX() >= label.bounds.left
        }.sortedWith(
            compareBy<TextItem> {
                kotlin.math.abs(it.bounds.centerY() - label.bounds.centerY())
            }.thenByDescending { it.text.length }
        )

        return candidates.firstOrNull()?.text
            ?.lines()
            ?.map { it.trim() }
            ?.filter { line ->
                line.isNotBlank() &&
                    line != "출발" && line != "도착" &&
                    line != "출발지" && line != "도착지" &&
                    !line.contains("운행") &&
                    !Regex("""약?\s*\d+분.*""").matches(line) &&
                    !line.contains("실제") &&
                    !line.contains("수익") &&
                    !line.contains("수락") &&
                    !line.contains("카드")
            }
            ?.joinToString(" ")
            ?.replace(Regex("^[♥♡❤\\s]+"), "")
            ?.trim()
            .orEmpty()
    }

    // --------------------------------------------------
    // 긴급 정지 버튼 및 드래그 종료 기능
    // --------------------------------------------------

    private fun createStopOverlay() {
        if (stopOverlay != null || permanentlyClosed) return

        val preferences = getSharedPreferences("DaeriSettings", MODE_PRIVATE)
        val savedX = preferences.getInt("stopOverlayX", 16)
        val savedY = preferences.getInt("stopOverlayY", 140)

        val button = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(20, 13, 20, 13)
            gravity = Gravity.CENTER
            isClickable = true
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            elevation = 10f

            background = GradientDrawable().apply {
                setColor(Color.rgb(45, 60, 90))
                cornerRadius = 40f
                setStroke(2, Color.rgb(115, 140, 185))
            }

            setOnClickListener { toggleAutomation() }

            setOnTouchListener { view, event ->
                val params = stopOverlayParams ?: return@setOnTouchListener false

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

                            params.x = (touchStartButtonX - dx.toInt()).coerceIn(
                                0,
                                (metrics.widthPixels - view.width).coerceAtLeast(0)
                            )

                            params.y = (touchStartButtonY + dy.toInt()).coerceIn(
                                0,
                                (metrics.heightPixels - view.height).coerceAtLeast(0)
                            )

                            try {
                                val wm = getSystemService(WINDOW_SERVICE) as WindowManager
                                wm.updateViewLayout(view, params)
                                updateRefreshOverlayPosition()
                            } catch (e: Exception) {
                                Log.e(TAG_ACTION, "버튼 이동 실패", e)
                            }
                        }
                        true
                    }

                    MotionEvent.ACTION_UP -> {
                        if (overlayDragging) {
                            val droppedOnExit = isDroppedOnExitTarget(view)
                            hideExitTargetOverlay()

                            if (droppedOnExit) {
                                quickExitAutomation()
                            } else {
                                preferences.edit()
                                    .putInt("stopOverlayX", params.x)
                                    .putInt("stopOverlayY", params.y)
                                    .apply()

                                Log.d(
                                    TAG_ACTION,
                                    "정지 버튼 위치 저장: X=${params.x}, Y=${params.y}"
                                )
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
            stopOverlay = button
            stopOverlayParams = params

            // 정지 버튼 크기가 확정되거나 바뀔 때마다 새로고침 버튼 위치를 다시 맞춘다.
            button.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updateRefreshOverlayPosition()
            }

            createRefreshOverlay(savedX, savedY)
            updateStopOverlay()
        } catch (e: Exception) {
            Log.e(TAG_ACTION, "정지 버튼 표시 실패", e)
        }
    }

    // --------------------------------------------------
    // 자동 새로고침 ON/OFF 플로팅 버튼
    // --------------------------------------------------

    private fun isAutoRefreshEnabled(): Boolean =
        getSharedPreferences("DaeriSettings", MODE_PRIVATE)
            .getBoolean(PREF_AUTO_REFRESH_ENABLED, true)

    private fun createRefreshOverlay(savedX: Int, savedY: Int) {
        if (refreshOverlay != null || permanentlyClosed) return

        val button = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(14, 8, 14, 8)
            gravity = Gravity.CENTER
            isClickable = true
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            elevation = 10f
            setOnClickListener { toggleAutoRefresh() }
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
            refreshOverlay = button
            refreshOverlayParams = params
            button.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updateRefreshOverlayPosition()
            }
            updateRefreshOverlay()
            updateRefreshOverlayPosition()
            Log.d(TAG_ACTION, "자동 새로고침 플로팅 버튼 표시")
        } catch (e: Exception) {
            Log.e(TAG_ACTION, "자동 새로고침 플로팅 버튼 표시 실패", e)
        }
    }

    private fun toggleAutoRefresh() {
        val next = !isAutoRefreshEnabled()
        getSharedPreferences("DaeriSettings", MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_AUTO_REFRESH_ENABLED, next)
            .apply()

        updateRefreshOverlay()
        if (next) {
            Log.w(TAG_ACTION, "자동 새로고침 ON: 자동 새로고침을 다시 사용합니다.")
        } else {
            Log.w(TAG_ACTION, "자동 새로고침 OFF: 새로고침 터치는 중단하고 콜 감지/판정은 계속합니다.")
        }
    }

    private fun updateRefreshOverlay() {
        refreshOverlay?.post {
            val button = refreshOverlay ?: return@post
            if (isAutoRefreshEnabled()) {
                button.text = "↻  새로고침 ON"
                button.background = GradientDrawable().apply {
                    setColor(Color.rgb(35, 115, 85))
                    cornerRadius = 40f
                    setStroke(2, Color.rgb(115, 210, 170))
                }
            } else {
                button.text = "↻  새로고침 OFF"
                button.background = GradientDrawable().apply {
                    setColor(Color.rgb(95, 95, 100))
                    cornerRadius = 40f
                    setStroke(2, Color.rgb(175, 175, 180))
                }
            }
        }
    }

    private fun updateRefreshOverlayPosition() {
        val refreshButton = refreshOverlay ?: return
        val refreshParams = refreshOverlayParams ?: return
        val stopButton = stopOverlay ?: return
        val stopParams = stopOverlayParams ?: return

        var stopHeight = stopButton.height
        if (stopHeight <= 0) {
            stopButton.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(
                    0, android.view.View.MeasureSpec.UNSPECIFIED
                ),
                android.view.View.MeasureSpec.makeMeasureSpec(
                    0, android.view.View.MeasureSpec.UNSPECIFIED
                )
            )
            stopHeight = stopButton.measuredHeight
        }

        val gap = (8 * resources.displayMetrics.density).toInt()
        val newX = stopParams.x
        val newY = stopParams.y + stopHeight + gap
        if (refreshParams.x == newX && refreshParams.y == newY) return

        refreshParams.x = newX
        refreshParams.y = newY
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            wm.updateViewLayout(refreshButton, refreshParams)
        } catch (e: Exception) {
            Log.e(TAG_ACTION, "새로고침 버튼 위치 동기화 실패", e)
        }
    }

    // --------------------------------------------------
    // X 종료 영역
    // --------------------------------------------------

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

            background = GradientDrawable().apply {
                setColor(Color.rgb(75, 80, 90))
                setCornerRadius(cornerRadius)
            }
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
            exitTargetParams = params
            Log.d(TAG_ACTION, "화면 하단 중앙 큰 X 아이콘 표시")
        } catch (e: Exception) {
            Log.e(TAG_ACTION, "종료 영역 표시 실패", e)
        }
    }

    private fun isDroppedOnExitTarget(button: android.view.View): Boolean {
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
            TAG_ACTION,
            "종료 영역 판정: 버튼 중앙=($buttonCenterX,$buttonCenterY), " +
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
            Log.e(TAG_ACTION, "종료 영역 제거 실패", e)
        }

        exitTargetOverlay = null
        exitTargetParams = null
    }

    // --------------------------------------------------
    // 플로팅 버튼 완전 종료
    // --------------------------------------------------

    private fun quickExitAutomation() {
        automationEnabled = false
        permanentlyClosed = true
        refreshCount = 0

        getSharedPreferences("DaeriSettings", MODE_PRIVATE)
            .edit()
            .putBoolean("automationEnabled", false)
            .apply()

        handler.removeCallbacks(automationRunnable)
        automationScheduled = false
        pendingAutoAccept = false
        pendingSince = 0L
        refreshGestureInProgress = false

        resetScanState("긴급 종료")

        hideExitTargetOverlay()
        removeStopOverlay()

        Log.w(TAG_ACTION, "플로팅 버튼 종료 영역에 놓음: 자동화 및 플로팅 버튼 종료")
    }

    // --------------------------------------------------
    // 자동화 정지 / 다시 시작
    // --------------------------------------------------

    private fun toggleAutomation() {
        if (automationEnabled) {
            getSharedPreferences("DaeriSettings", MODE_PRIVATE)
                .edit()
                .putBoolean("automationEnabled", false)
                .apply()

            automationEnabled = false
            refreshCount = 0

            handler.removeCallbacks(automationRunnable)
            automationScheduled = false
            pendingAutoAccept = false
            pendingSince = 0L
            refreshGestureInProgress = false

            resetScanState("사용자 정지")
            lowerCardAnalysisCache.clear()

            Log.w(TAG_ACTION, "사용자가 긴급 정지를 실행했습니다.")
        } else {
            getSharedPreferences("DaeriSettings", MODE_PRIVATE)
                .edit()
                .putBoolean("automationEnabled", true)
                .apply()

            automationEnabled = true
            automationSessionDecisionKeys.clear()
            lowerCardAnalysisCache.clear()
            rejectedDetailVersions.clear()
            refreshCount = 0
            pendingAutoAccept = false
            pendingSince = 0L
            refreshGestureInProgress = false

            resetScanState("자동화 재시작")

            handler.removeCallbacks(automationRunnable)
            automationScheduled = true
            handler.post(automationRunnable)

            Log.w(TAG_ACTION, "사용자가 자동화를 다시 시작했습니다. 팝업/목록 실시간 감지를 시작합니다.")
        }

        updateStopOverlay()
    }

    private fun updateStopOverlay() {
        stopOverlay?.post {
            val button = stopOverlay ?: return@post

            if (automationEnabled) {
                button.text = "■  자동화 정지"
                button.background = GradientDrawable().apply {
                    setColor(Color.rgb(25, 145, 90))
                    cornerRadius = 40f
                    setStroke(2, Color.rgb(120, 225, 175))
                }
            } else {
                button.text = "▶  다시 시작"
                button.background = GradientDrawable().apply {
                    setColor(Color.rgb(45, 60, 90))
                    cornerRadius = 40f
                    setStroke(2, Color.rgb(115, 140, 185))
                }
            }
        }
    }

    private fun removeStopOverlay() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager

        refreshOverlay?.let { button ->
            try {
                wm.removeViewImmediate(button)
                Log.d(TAG_ACTION, "새로고침 플로팅 버튼 제거 성공")
            } catch (e: Exception) {
                Log.e(TAG_ACTION, "새로고침 플로팅 버튼 제거 실패", e)
            }
        }
        refreshOverlay = null
        refreshOverlayParams = null

        stopOverlay?.let { button ->
            try {
                wm.removeViewImmediate(button)
                Log.d(TAG_ACTION, "정지 플로팅 버튼 제거 성공")
            } catch (e: Exception) {
                Log.e(TAG_ACTION, "정지 플로팅 버튼 제거 실패", e)
            }
        }
        stopOverlay = null
        stopOverlayParams = null
    }

    // --------------------------------------------------
    // 자동화 반복 실행
    // --------------------------------------------------

    // 상세 진입 중 콜이 배정 완료/취소됐다는 토스트 접근성 이벤트를 확인한다.
    private fun detectUnavailableCallToast(event: AccessibilityEvent): String? {
        if (event.eventType != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) return null

        val allText = buildString {
            event.text.forEach { append(it).append(' ') }
            event.contentDescription?.toString()?.let { append(it).append(' ') }
        }
        val normalized = allText
            .replace('\u00A0', ' ')
            .filterNot { it.isWhitespace() }

        return when {
            normalized.contains("배정완료된콜입니다") -> "배정 완료된 콜입니다"
            normalized.contains("이미배정된콜입니다") -> "이미 배정된 콜입니다"
            normalized.contains("취소된콜입니다") -> "취소된 콜입니다"
            else -> null
        }
    }

    // 사용 불가 안내를 받으면 현재 상세 처리만 폐기하고 다음 콜 탐색으로 복귀한다.
    private fun handleUnavailableCallNotice(unavailableNotice: String) {
        val info = pendingCallInfo
        if (info != null) {
            if (rejectedDetailVersions.size >= 500) rejectedDetailVersions.clear()
            rejectedDetailVersions.add(detailDecisionVersionKey(info))
        }

        Log.i(TAG_ACTION, "상세 콜 사용 불가 안내 감지: $unavailableNotice. 수락하지 않고 다음 콜 탐색으로 복귀합니다.")
        appendAutomationReport(
            stage = "DETAIL_CALL_UNAVAILABLE",
            origin = pendingCallOrigin,
            destination = pendingCallDestination,
            fare = pendingCallFare,
            decision = "제외: $unavailableNotice",
            detail = "상세 진입 중 콜이 이미 배정되었거나 취소됨. 수락 시도 없이 상세 처리 상태 초기화",
            fingerprint = pendingCallFingerprint,
            actualOrigin = pendingActualOrigin,
            detailOrigin = pendingDetailOrigin,
            detailDestination = pendingDetailDestination
        )

        pendingAutoAccept = false
        pendingSince = 0L
        pendingDetailAddressCaptured = false
        pendingDetailAddressAttempts = 0
        pendingDetailEntryAtElapsedMs = 0L
        pendingDetailAddressReadCostMs = 0L
        pendingDetailAddressCapturedAtElapsedMs = 0L
        pendingDetailDecisionCompletedAtElapsedMs = 0L
        pendingDetailOrigin = ""
        pendingDetailDestination = ""
        pendingActualOrigin = ""
        pendingCallOrigin = ""
        pendingCallDestination = ""
        pendingCallFare = null
        pendingCallFingerprint = ""
        pendingCallInfo = null
        pendingDetailFinalDecisionPassed = false
        acceptSearchStartedAtElapsedMs = 0L
        acceptButtonFoundAtElapsedMs = 0L
        activeCallDetectedAtElapsedMs = 0L
        popupActionInProgress = false
        resetScanState("상세 콜 사용 불가 안내 감지 후 다음 콜 탐색 복귀")
        scheduleNextTick()
        return
    }

    // 상세 화면 접근성 트리에도 문구가 남아 있는 경우를 위한 보조 감지 경로.
    private fun detectUnavailableCallNotice(root: AccessibilityNodeInfo): String? {
        val allText = StringBuilder()

        fun collect(node: AccessibilityNodeInfo) {
            node.text?.toString()?.let { allText.append(it).append(' ') }
            node.contentDescription?.toString()?.let { allText.append(it).append(' ') }

            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                collect(child)
            }
        }

        collect(root)
        val normalized = allText.toString()
            .replace('\u00A0', ' ')
            .filterNot { it.isWhitespace() }

        return when {
            normalized.contains("배정완료된콜입니다") -> "배정 완료된 콜입니다"
            normalized.contains("이미배정된콜입니다") -> "이미 배정된 콜입니다"
            normalized.contains("취소된콜입니다") -> "취소된 콜입니다"
            else -> null
        }
    }

    private fun automationTick() {
        automationScheduled = false

        if (!automationEnabled) {
            resetScanState("자동화 OFF")
            return
        }

        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() != TARGET_PACKAGE) {
            scheduleNextTick()
            return
        }

        updateCurrentOrigin(root)

        // 상세 화면 수락 대기가 시작되면 팝업 감지보다 수락 버튼 처리를 먼저 한다.
        if (pendingAutoAccept) {
            // 토스트 이벤트 또는 상세 화면 텍스트 감지 시 동일한 복귀 처리를 수행한다.
            val unavailableNotice = detectUnavailableCallNotice(root)
            if (unavailableNotice != null) {
                handleUnavailableCallNotice(unavailableNotice)
                return
            }

            val now = System.currentTimeMillis()
            if (now - pendingSince > 15000L) {
                Log.w(TAG_ACTION, "상세 화면 처리 시간 초과. 수락하지 않고 상세 화면을 닫습니다.")
                appendAutomationReport("DETAIL_TIMEOUT", detail = "상세 화면 최종 판정/버튼 처리 15초 초과")
                closeRejectedDetail(
                    root, "상세 화면 처리 시간 초과",
                    rememberRejected = !pendingDetailFinalDecisionPassed
                )
                return
            }

            if (!pendingDetailAddressCaptured) {
                pendingDetailAddressAttempts++
                val addressReadStartedAt = SystemClock.elapsedRealtime()
                val detailOrigin = readDetailAddress(root, "출발")
                val detailDestination = readDetailAddress(root, "도착")
                pendingDetailAddressReadCostMs += (SystemClock.elapsedRealtime() - addressReadStartedAt).coerceAtLeast(0L)
                if (detailOrigin.isNotBlank()) pendingDetailOrigin = detailOrigin
                if (detailDestination.isNotBlank()) pendingDetailDestination = detailDestination

                if (pendingDetailDestination.isNotBlank()) {
                    pendingDetailAddressCaptured = true
                    pendingDetailAddressCapturedAtElapsedMs = SystemClock.elapsedRealtime()
                    val entryToAddressMs = if (pendingDetailEntryAtElapsedMs > 0L) (pendingDetailAddressCapturedAtElapsedMs - pendingDetailEntryAtElapsedMs).coerceAtLeast(0L) else -1L
                    val addressTimingMessage = "상세 진입→주소 추출 완료=${entryToAddressMs}ms, 주소 읽기 함수 누적 실행=${pendingDetailAddressReadCostMs}ms, 시도=${pendingDetailAddressAttempts}회"
                    Log.i(TAG_ACTION, "[상세 처리시간 A/B] $addressTimingMessage")
                    appendAutomationReport("DETAIL_ADDRESS_TIMING", pendingCallOrigin, pendingCallDestination, pendingCallFare, "주소 추출 완료", addressTimingMessage, pendingCallFingerprint, actualOrigin = pendingActualOrigin, detailOrigin = pendingDetailOrigin, detailDestination = pendingDetailDestination)
                    appendAutomationReport(
                        stage = "DETAIL_ADDRESSES_CAPTURED",
                        origin = pendingCallOrigin,
                        destination = pendingCallDestination,
                        fare = pendingCallFare,
                        detail = "상세 화면 출발지/목적지 추출",
                        fingerprint = pendingCallFingerprint,
                        actualOrigin = pendingActualOrigin,
                        detailOrigin = pendingDetailOrigin,
                        detailDestination = pendingDetailDestination
                    )
                    Log.i(TAG_ACTION, "[상세주소] 실제출발지=$pendingActualOrigin, 상세출발지=$pendingDetailOrigin, 상세목적지=$pendingDetailDestination")
                } else if (pendingDetailAddressAttempts >= 3) {
                    Log.w(TAG_ACTION, "[상세주소] 실제 목적지 추출 실패. 수락하지 않고 닫습니다.")
                    closeRejectedDetail(root, "상세 목적지 주소 추출 실패")
                    return
                }
            }

            if (!pendingDetailAddressCaptured) {
                // 상세 화면의 주소 노드가 아직 나타나지 않았다. 주소 확인 전에는 절대 수락/거절 판정하지 않는다.
                scheduleNextTick()
                return
            }

            if (!pendingDetailFinalDecisionPassed) {
                val baseInfo = pendingCallInfo
                if (baseInfo == null) {
                    closeRejectedDetail(root, "상세 2차 판정에 필요한 원본 콜 정보 없음")
                    return
                }

                val finalInfo = analyzeCallInternal(
                    root,
                    allowEmbeddedPopupValues = true,
                    source = "상세페이지 2차 최종 판정",
                    baseInfo = baseInfo,
                    destinationOverride = pendingDetailDestination
                )
                pendingDetailDecisionCompletedAtElapsedMs = SystemClock.elapsedRealtime()
                val addressToDecisionMs = if (pendingDetailAddressCapturedAtElapsedMs > 0L) (pendingDetailDecisionCompletedAtElapsedMs - pendingDetailAddressCapturedAtElapsedMs).coerceAtLeast(0L) else -1L
                val entryToDecisionMs = if (pendingDetailEntryAtElapsedMs > 0L) (pendingDetailDecisionCompletedAtElapsedMs - pendingDetailEntryAtElapsedMs).coerceAtLeast(0L) else -1L
                val decisionTimingMessage =
                    "상세 진입→2차 최종 판정 완료=${entryToDecisionMs}ms, " +
                    "주소 추출 완료→2차 판정 완료=${addressToDecisionMs}ms, " +
                    "상세 진입→2차 판정 완료=${entryToDecisionMs}ms"
                Log.i(TAG_ACTION, "[상세 처리시간 C] $decisionTimingMessage")
                appendAutomationReport("DETAIL_DECISION_TIMING", pendingCallOrigin, pendingDetailDestination, pendingCallFare, finalInfo?.decision ?: "판정 실패", decisionTimingMessage, pendingCallFingerprint, actualOrigin = pendingActualOrigin, detailOrigin = pendingDetailOrigin, detailDestination = pendingDetailDestination)
                if (finalInfo == null || !finalInfo.decision.startsWith("수락 후보")) {
                    val reason = finalInfo?.decision ?: "상세 콜 정보 분석 실패"
                    Log.w(TAG_ACTION, "상세 2차 판정 탈락: $reason")
                    appendAutomationReport(
                        "DETAIL_SECOND_STAGE_REJECTED",
                        pendingCallOrigin,
                        pendingDetailDestination,
                        pendingCallFare,
                        reason,
                        "상세주소 기준 최종 판정 탈락. 수락하지 않고 닫기 실행",
                        pendingCallFingerprint,
                        actualOrigin = pendingActualOrigin,
                        detailOrigin = pendingDetailOrigin,
                        detailDestination = pendingDetailDestination
                    )
                    closeRejectedDetail(root, reason)
                    return
                }

                pendingDetailFinalDecisionPassed = true
                appendAutomationReport(
                    "DETAIL_SECOND_STAGE_ACCEPT_CANDIDATE",
                    finalInfo.origin,
                    finalInfo.destination,
                    finalInfo.fare,
                    finalInfo.decision,
                    "상세주소 기준 2차 판정 통과. 이제 수락 버튼을 탐색함",
                    pendingCallFingerprint,
                    actualOrigin = pendingActualOrigin,
                    detailOrigin = pendingDetailOrigin,
                    detailDestination = pendingDetailDestination
                )
                Log.i(TAG_ACTION, "[2차 판정 통과] ${finalInfo.destination}, ${finalInfo.fare}원 / ${finalInfo.decision}")
            }

            if (acceptSearchStartedAtElapsedMs <= 0L) {
                acceptSearchStartedAtElapsedMs = SystemClock.elapsedRealtime()
            }
            val acceptText = findTextNode(root, "수락")
            if (acceptText != null) {
                if (acceptButtonFoundAtElapsedMs <= 0L) {
                    acceptButtonFoundAtElapsedMs = SystemClock.elapsedRealtime()
                }
                val clickableParent = findClickableAncestor(acceptText, root, 0.90f)
                val clickStartedAtElapsedMs = SystemClock.elapsedRealtime()
                val clicked = clickableParent?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                if (clicked) {
                    val clickCompletedAtElapsedMs = SystemClock.elapsedRealtime()
                    val searchToFoundMs =
                        (acceptButtonFoundAtElapsedMs - acceptSearchStartedAtElapsedMs).coerceAtLeast(0L)
                    val foundToClickMs =
                        (clickCompletedAtElapsedMs - acceptButtonFoundAtElapsedMs).coerceAtLeast(0L)
                    val clickActionMs =
                        (clickCompletedAtElapsedMs - clickStartedAtElapsedMs).coerceAtLeast(0L)
                    val buttonTimingMessage =
                        "수락 버튼 탐색 시작→발견 ${searchToFoundMs}ms, " +
                        "발견→클릭 성공 ${foundToClickMs}ms, " +
                        "클릭 명령 처리 ${clickActionMs}ms"
                    Log.i(TAG_ACTION, "[처리시간] $buttonTimingMessage")
                    appendAutomationReport("CALL_TIMING", detail = buttonTimingMessage)

                    val elapsed = callElapsedSinceDetection()
                    Log.w(TAG_ACTION, "상세 화면 수락 버튼 클릭 성공")
                    if (elapsed != null) {
                        val timingMessage = "콜 최초 감지 → 수락 버튼 클릭: ${elapsed}ms"
                        Log.i(TAG_ACTION, "[처리시간] $timingMessage")
                        appendAutomationReport("CALL_TIMING", detail = timingMessage)
                    } else {
                        Log.i(TAG_ACTION, "[처리시간] 수락 버튼 클릭 시점의 최초 감지 시각을 찾지 못함")
                    }
                    appendAutomationReport("ACCEPT_CLICKED", detail = "상세 화면 수락 버튼 ACTION_CLICK 성공")
                    stopAutomationAfterAcceptance()
                    return
                }
            }
            scheduleNextTick()
            return
        }

        // 상세 화면 대기 상태가 아닐 때만 상단 팝업 감지와 팝업 처리 대기를 수행한다.
        val popupHandled = inspectTopPopup(root, allowAction = true)
        if (popupHandled) {
            scheduleNextTick()
            return
        }

        if (popupActionInProgress) {
            if (System.currentTimeMillis() - popupActionSince < 1800L) {
                scheduleNextTick()
                return
            }
            popupActionInProgress = false
        }

        if (refreshGestureInProgress || scanGestureInProgress) {
            scheduleNextTick()
            return
        }

        // 기존 5회 새로고침 및 왕복 전체 스캔을 제거하고 매 주기 현재 화면을 바로 판정한다.
        val cards = mutableListOf<AccessibilityNodeInfo>()
        findCallCards(root, cards)

        val instantMode = isInstantStrategy()

        // 상세확인 전략은 기존 판정 결과를 누적하며 화면을 순차 탐색한다.
        // 즉시처리 전략은 아래의 기존 단일 화면 처리 흐름을 그대로 사용한다.
        if (!instantMode) {
            if (scanPhase == ScanPhase.RETURN) {
                scanReturnPage(root, cards)
            } else {
                scanForwardPage(root, cards)
            }
            return
        }

        val candidates = mutableListOf<AutomationCandidate>()

        cards.forEach { card ->
            val signature = lowerCardContentSignature(card)
            if (signature.isNotBlank() && lowerCardAnalysisCache.containsKey(signature)) {
                return@forEach
            }
            val detectedAtElapsedMs = SystemClock.elapsedRealtime()
            val info = analyzeLowerCallCardOnce(card) ?: return@forEach
            val fingerprint = createFingerprint(info)

            // 매크로 실행 중 분석한 콜은, 매크로 시작 전에 이미 화면에 떠 있던 콜도 포함해
            // 현재 자동화 세션에서 한 번씩 별도 기록한다. 반복 접근성 이벤트는 세션 키로 억제한다.
            val sessionDecisionKey = fingerprint + "|" + (info.fare ?: -1)
            if (automationSessionDecisionKeys.add(sessionDecisionKey)) {
                if (automationSessionDecisionKeys.size > 3000) automationSessionDecisionKeys.clear()
                appendAutomationReport(
                    stage = "AUTOMATION_CALL_DECISION",
                    origin = info.origin,
                    destination = info.destination,
                    fare = info.fare,
                    decision = info.decision,
                    detail = "매크로 실행 중 콜 분석. 거리=" + info.distance + ", 제휴=" + info.isAffiliate +
                        ", 경유=" + info.hasWaypoint + ", 추천가=" + info.isRecommendedFare +
                        "; 판정=" + info.decision + "; 발견유형=하단 일반 콜카드",
                    fingerprint = fingerprint,
                    source = "하단 일반 콜카드",
                    actualOrigin = currentOrigin
                )
            }

            if (lowerCardTimingFingerprints.add(fingerprint)) {
                if (lowerCardTimingFingerprints.size > 1000) lowerCardTimingFingerprints.clear()
                val analysisElapsedMs =
                    (SystemClock.elapsedRealtime() - detectedAtElapsedMs).coerceAtLeast(0L)
                val timingMessage =
                    "발견유형=하단 일반 콜카드; 하단 콜카드 발견→정보 추출 및 판정 완료 ${analysisElapsedMs}ms"
                Log.i(TAG_ACTION, "[처리시간] $timingMessage")
                appendAutomationReport(
                    "CALL_TIMING", info.origin, info.destination, info.fare,
                    info.decision, timingMessage, fingerprint
                )
            }
            if (!info.decision.startsWith("수락 후보")) return@forEach
            val fare = info.fare ?: return@forEach
            rememberCallDetection(fingerprint, detectedAtElapsedMs)
            rememberCallDecisionCompleted(fingerprint)
            if (candidates.none { it.fingerprint == fingerprint }) {
                candidates.add(
                    AutomationCandidate(card, info, fare, fingerprint, isPopup = false)
                )
            }
        }

        // 상세확인 모드에서는 상단 근거리 팝업도 일반 목록과 같은 후보로 비교한다.
        if (!instantMode) {
            val popupNode = findTopPopupNode(root)
            if (popupNode != null) {
                val popupBounds = Rect()
                val rootBounds = Rect()
                popupNode.getBoundsInScreen(popupBounds)
                root.getBoundsInScreen(rootBounds)
                val isTopPopup = !popupBounds.isEmpty &&
                    popupBounds.top <= rootBounds.top + rootBounds.height() * 0.55f

                if (isTopPopup) {
                    val popupInfo = analyzeTopPopup(popupNode)
                    if (popupInfo != null && popupInfo.decision.startsWith("수락 후보")) {
                        val popupFare = popupInfo.fare
                        val popupFingerprint = createFingerprint(popupInfo)
                        if (popupFare != null &&
                            candidates.none { it.fingerprint == popupFingerprint }
                        ) {
                            candidates.add(
                                AutomationCandidate(
                                    popupNode, popupInfo, popupFare,
                                    popupFingerprint, isPopup = true
                                )
                            )
                        }
                    }
                }
            }
        }

        if (candidates.isEmpty()) {
            refreshCallList()
            return
        }

        val waypointPriorityEnabled = getSharedPreferences("DaeriSettings", MODE_PRIVATE)
            .getBoolean(PREF_WAYPOINT_PRIORITY, true)
        val hasWaypointCandidate = waypointPriorityEnabled &&
            candidates.any { it.info.hasWaypoint && !it.info.isAffiliate }

        val selected = if (instantMode) {
            if (hasWaypointCandidate) {
                candidates.first { it.info.hasWaypoint && !it.info.isAffiliate }
            } else {
                candidates.first()
            }
        } else {
            // 경유콜 우선 → 목적지 설정 순서 → 금액 순으로 팝업과 목록을 함께 비교한다.
            candidates.maxWithOrNull(
                compareBy<AutomationCandidate> {
                    if (hasWaypointCandidate && it.info.hasWaypoint && !it.info.isAffiliate) 1 else 0
                }.thenBy {
                    getDestinationPriority(it.info.destination)
                }.thenBy { it.fare }
            ) ?: candidates.first()
        }

        val card = selected.node
        val info = selected.info
        val fare = selected.fare
        val selectedPriority = getDestinationPriority(info.destination)
        appendAutomationReport(
            "CANDIDATE_SELECTED", info.origin, info.destination, fare,
            info.decision,
            "${if (instantMode) "즉시처리" else "상세확인"} 모드에서 최종 선택. " +
                "선택출처=${if (selected.isPopup) "상단 팝업" else "하단 목록"}, " +
                "목적지 우선순위 점수=$selectedPriority, 후보수=${candidates.size}",
            selected.fingerprint
        )
        candidates.filter { it.fingerprint != selected.fingerprint }.forEach { candidate ->
            appendAutomationReport(
                "CANDIDATE_NOT_SELECTED", candidate.info.origin, candidate.info.destination,
                candidate.fare, candidate.info.decision,
                "다른 후보가 최종 선택됨. 선택된 목적지=${info.destination}, 선택된 금액=${fare}원, " +
                        "이 후보 우선순위=${getDestinationPriority(candidate.info.destination)}, " +
                        "선택 후보 우선순위=$selectedPriority, 출처=${if (candidate.isPopup) "상단 팝업" else "하단 목록"}",
                candidate.fingerprint
            )
        }

        if (!card.isEnabled) {
            refreshCallList()
            return
        }

        val clicked = clickNodeOrClickableAncestor(card, root)
        if (clicked) {
            activeCallDetectedAtElapsedMs =
                callFirstDetectedAt[createFingerprint(info)] ?: SystemClock.elapsedRealtime()
            val clickAtElapsedMs = SystemClock.elapsedRealtime()
            val decisionAtElapsedMs =
                callDecisionCompletedAt[createFingerprint(info)] ?: activeCallDetectedAtElapsedMs
            val detectionToDecisionMs =
                (decisionAtElapsedMs - activeCallDetectedAtElapsedMs).coerceAtLeast(0L)
            val decisionToClickMs =
                (clickAtElapsedMs - decisionAtElapsedMs).coerceAtLeast(0L)
            val detectionToDetailClickMs =
                (clickAtElapsedMs - activeCallDetectedAtElapsedMs).coerceAtLeast(0L)
            val timingMessage =
                "발견유형=하단 일반 콜카드; 최초 발견→판정 완료 ${detectionToDecisionMs}ms, " +
                "판정 완료→상세 클릭 ${decisionToClickMs}ms, " +
                "감지→상세 클릭 합계 ${detectionToDetailClickMs}ms"
            Log.i(TAG_ACTION, "[처리시간] $timingMessage")
            appendAutomationReport(
                "CALL_TIMING", info.origin, info.destination, fare, info.decision,
                timingMessage, createFingerprint(info)
            )
            Log.w(
                TAG_ACTION,
                "${if (instantMode) "즉시 전략" else "선별 전략"} 후보 진입: " +
                        "${info.origin} → ${info.destination}, ${fare}원"
            )
            appendAutomationReport(
                "DETAIL_ENTER_CLICKED", info.origin, info.destination, fare,
                info.decision, "${if (instantMode) "즉시처리" else "상세확인"} 모드에서 콜 카드 클릭 성공",
                createFingerprint(info)
            )
            pendingAutoAccept = true
            pendingSince = System.currentTimeMillis()
            pendingDetailEntryAtElapsedMs = SystemClock.elapsedRealtime()
            pendingDetailAddressReadCostMs = 0L
            pendingDetailAddressCapturedAtElapsedMs = 0L
            pendingDetailDecisionCompletedAtElapsedMs = 0L
            pendingDetailAddressCaptured = false
            pendingDetailAddressAttempts = 0
            pendingDetailOrigin = ""
            pendingDetailDestination = ""
            pendingActualOrigin = currentOrigin
            pendingCallOrigin = info.origin
            pendingCallDestination = info.destination
            pendingCallFare = fare
            pendingCallFingerprint = createFingerprint(info)
            pendingCallInfo = info
            pendingDetailFinalDecisionPassed = false
        } else {
            Log.w(TAG_ACTION, "선정 콜 진입 실패: 다음 감지 주기로 넘깁니다.")
            appendAutomationReport(
                "DETAIL_ENTER_FAILED", info.origin, info.destination, fare,
                info.decision, "조건 통과 후 콜 카드 클릭 실패", createFingerprint(info)
            )
            refreshCallList()
            return
        }
        scheduleNextTick()
    }

    /** 상세확인 모드를 제거하고 즉시처리만 사용한다. 이전 설정값도 INSTANT로 고정한다. */
    private fun isInstantStrategy(): Boolean {
        val preferences = getSharedPreferences("DaeriSettings", MODE_PRIVATE)
        val configured = preferences.getString("automationStrategy", "INSTANT") ?: "INSTANT"
        if (!configured.equals("INSTANT", true)) {
            preferences.edit().putString("automationStrategy", "INSTANT").apply()
        }
        return true
    }

    /** longDistanceRules 배열에서 목적지 키워드가 먼저 등장한 규칙일수록 우선순위를 높게 본다. */
    private fun getDestinationPriority(destination: String): Int {
        val normalized = normalizeBlacklistText(destination)
        val rules = getLongDistanceRules()
        val matchedIndex = rules.indexOfFirst { rule ->
            rule.destination.split(',', '，').map { normalizeBlacklistText(it) }
                .filter { it.isNotBlank() }
                .any { normalized.contains(it) }
        }
        return if (matchedIndex < 0) 0 else rules.size - matchedIndex
    }

    private fun clickNodeOrClickableAncestor(
        node: AccessibilityNodeInfo,
        root: AccessibilityNodeInfo
    ): Boolean {
        if (node.isClickable && node.isEnabled &&
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        ) return true
        val parent = findClickableAncestor(node, root, 1.0f) ?: return false
        return parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    /** 상단 팝업 콜 감지 및 블랙리스트 즉시 닫기. true면 팝업 처리 중이므로 목록 동작을 잠시 멈춘다. */
    private fun inspectTopPopup(
        root: AccessibilityNodeInfo,
        allowAction: Boolean
    ): Boolean {
        // 운행 표식으로 팝업을 확정하면 제휴 여부만 확인하고 즉시 X 또는 상세 진입한다.
        val markerPopupNode = findTopPopupCandidateNode(root)
        if (markerPopupNode != null) return handleTopPopupByMarker(markerPopupNode, root, allowAction)

        val popupInspectionStartedAtElapsedMs = SystemClock.elapsedRealtime()
        val popupNode = findTopPopupNode(root) ?: run {
            val candidate = findTopPopupCandidateNode(root)
            if (candidate != null) {
                if (activePopupFirstDetectedAtElapsedMs <= 0L) {
                    activePopupFirstDetectedAtElapsedMs = popupInspectionStartedAtElapsedMs
                    appendAutomationReport("POPUP_FIRST_DETECTED", detail = "상단 팝업 운행 표식 최초 감지")
                }
                captureTopPopupDiagnostics(candidate, null, "운행 표식으로 상단 팝업 감지; 상세 분석 노드 확정 대기")
                // '약 ○○분 운행'이 보이는 동안은 하단 콜카드 처리를 절대 허용하지 않는다.
                return true
            }
            if (hasTopPopupDurationMarker(root)) {
                if (activePopupFirstDetectedAtElapsedMs <= 0L) {
                    activePopupFirstDetectedAtElapsedMs = popupInspectionStartedAtElapsedMs
                    appendAutomationReport("POPUP_FIRST_DETECTED", detail = "상단 팝업 운행 표식 최초 감지(루트 기준)")
                }
                captureTopPopupDiagnostics(root, null, "운행 표식 감지; 팝업 정보 영역 확정 대기")
                // 팝업 표식은 확인됐지만 분석용 노드를 못 찾은 경우도 fail-closed.
                return true
            }
            lastPopupFingerprint = ""
            lastPopupRawSignature = ""
            lastPopupActionFingerprint = ""
            lastPopupTimingFingerprint = ""
            lastPopupFailureTimingSignature = ""
            activePopupFirstDetectedAtElapsedMs = 0L
            lastDetailRejectedPopupFingerprint = ""
            lastDetailClosedAtElapsedMs = 0L
            popupActionInProgress = false
            return false
        }
        if (activePopupFirstDetectedAtElapsedMs <= 0L) {
            activePopupFirstDetectedAtElapsedMs = popupInspectionStartedAtElapsedMs
            appendAutomationReport("POPUP_FIRST_DETECTED", detail = "상단 팝업 정보 노드 최초 감지")
        }
        val popupDetectedAtElapsedMs = activePopupFirstDetectedAtElapsedMs
        val popupAnalysisStartedAtElapsedMs = SystemClock.elapsedRealtime()
        val info = analyzeTopPopup(popupNode)
        if (info == null) {
            val analysisFailedAt = SystemClock.elapsedRealtime()
            val failedElapsedMs = (analysisFailedAt - popupDetectedAtElapsedMs).coerceAtLeast(0L)
            val analysisAttemptMs = (analysisFailedAt - popupAnalysisStartedAtElapsedMs).coerceAtLeast(0L)
            val failedItems = mutableListOf<TextItem>()
            collectTextItems(popupNode, failedItems)
            val failureSignature = failedItems.joinToString("|") { it.text } +
                "|" + popupNode.childCount
            val failureKey = failureSignature.hashCode().toString()
            if (failureKey != lastPopupFailureTimingSignature) {
                lastPopupFailureTimingSignature = failureKey
                val failureTiming = "발견유형=상단 팝업; 최초 감지→분석 실패 ${failedElapsedMs}ms, 이번 분석 시도=${analysisAttemptMs}ms"
                Log.i(TAG_ACTION, "[팝업 처리시간] $failureTiming")
                appendAutomationReport(
                    "POPUP_PARSE_TIMING", detail = failureTiming +
                        "; 원인=필수 콜 정보 추출/판정 실패"
                )
            }
            captureTopPopupDiagnostics(popupNode, null, "팝업 노드 발견, 정보 분석 실패")
            return true
        }
        // 상세 2차 판정에서 이미 탈락한 동일 콜이면 재진입하지 않는다.
        // 현재 동작은 팝업 X를 누르지 않고 재상세 진입만 차단하므로 이 상황을 별도 기록한다.
        val fingerprint = createFingerprint(info)
        if (isRejectedDetailVersion(info)) {
            val afterDetailCloseMs =
                if (lastDetailRejectedPopupFingerprint == fingerprint && lastDetailClosedAtElapsedMs > 0L) {
                    (SystemClock.elapsedRealtime() - lastDetailClosedAtElapsedMs).coerceAtLeast(0L)
                } else -1L
            val detail = if (afterDetailCloseMs >= 0L) {
                "상세페이지 닫기 후 동일 상단 팝업이 다시 감지됨. 재상세 진입 방지로 분석 후 차단, X는 누르지 않음. 상세 닫기→재감지=${afterDetailCloseMs}ms"
            } else {
                "이전에 상세 2차 판정에서 탈락한 동일 콜이므로 재상세 진입 차단. X 동작은 실행하지 않음"
            }
            appendAutomationReport(
                "POPUP_BLOCKED_AFTER_DETAIL_REJECTION",
                info.origin, info.destination, info.fare, info.decision, detail, fingerprint
            )
            return true
        }

        // 상단 팝업 목적지가 한 글자 이하라면 정상 인식으로 간주하지 않는다.
        // 잘못 추출한 목적지를 근거로 자동수락/닫기 동작이 실행되는 것을 차단한다.
        if (info.destination.trim().length < 2) {
            val rejectedElapsedMs =
                (SystemClock.elapsedRealtime() - popupDetectedAtElapsedMs).coerceAtLeast(0L)
            val rejectedTiming =
                "발견유형=상단 팝업; 정보 추출 후 목적지 검증 실패 ${rejectedElapsedMs}ms"
            Log.i(TAG_ACTION, "[팝업 처리시간] $rejectedTiming")
            appendAutomationReport(
                "POPUP_PARSE_TIMING", info.origin, info.destination, info.fare,
                "목적지 추출값 비정상", rejectedTiming, "POPUP_INVALID_DESTINATION"
            )
            captureTopPopupDiagnostics(
                popupNode,
                null,
                "목적지 추출값 비정상(1글자 이하): [${info.destination}] - 자동 동작 보류"
            )
            appendAutomationReport(
                "POPUP_PARSE_REJECTED",
                info.origin,
                info.destination,
                info.fare,
                "목적지 추출값 비정상",
                "목적지가 한 글자 이하로 추출되어 팝업 자동 동작을 보류함. 추출값=[${info.destination}]",
                "POPUP_INVALID_DESTINATION"
            )
            return true
        }
        captureTopPopupDiagnostics(popupNode, info, "팝업 정보 분석 성공")
        rememberCallDetection(fingerprint, popupDetectedAtElapsedMs)
        rememberCallDecisionCompleted(fingerprint)
        if (fingerprint != lastPopupTimingFingerprint) {
            lastPopupTimingFingerprint = fingerprint
            lastPopupFailureTimingSignature = ""
            val analysisCompletedAt = SystemClock.elapsedRealtime()
            val analysisElapsedMs =
                (analysisCompletedAt - popupAnalysisStartedAtElapsedMs).coerceAtLeast(0L)
            val detectionToAnalysisMs =
                (analysisCompletedAt - popupDetectedAtElapsedMs).coerceAtLeast(0L)
            val analysisTiming =
                "발견유형=상단 팝업; 최초 감지→정보 분석/판정 완료 ${detectionToAnalysisMs}ms, " +
                "실제 분석 처리=${analysisElapsedMs}ms"
            Log.i(TAG_ACTION, "[팝업 처리시간] $analysisTiming")
            appendAutomationReport(
                "CALL_TIMING", info.origin, info.destination, info.fare,
                info.decision, analysisTiming, fingerprint
            )
        }
        val bounds = Rect()
        popupNode.getBoundsInScreen(bounds)
        val rootBounds = Rect()
        root.getBoundsInScreen(rootBounds)

        // 상단 팝업은 화면 상단 55% 안에 있는 독립 콜 블록만 인정한다.
        if (bounds.isEmpty || bounds.top > rootBounds.top + rootBounds.height() * 0.55f) return true

        if (fingerprint != lastPopupFingerprint) {
            lastPopupFingerprint = fingerprint
            // 이전 팝업의 닫기 대기 상태가 새 팝업의 판단을 막지 않도록 초기화한다.
            popupActionInProgress = false
            Log.d(TAG_ACTION, "상단 팝업 감지: ${info.origin} → ${info.destination}, " +
                    "${info.fare ?: 0}원, 판정=${info.decision}, bounds=$bounds")
            appendAutomationReport(
                "POPUP_DETECTED", info.origin, info.destination, info.fare,
                info.decision, "상단 근거리 팝업 최초 감지, bounds=$bounds", fingerprint
            )
        }

        if (!allowAction || !automationEnabled) return true

        // 정보 인식 실패/출발지 확인 중처럼 판단이 불확실한 경우는 자동으로 닫지 않는다.
        val shouldDismiss = info.decision.startsWith("제외:") &&
            !info.decision.contains("금액 확인 실패") &&
            !info.decision.contains("콜 거리 확인 실패") &&
            !info.decision.contains("현재 출발지 확인 중")

        if (shouldDismiss) {
            // 동일 팝업에는 터치를 반복하지 않는다. 실제 닫힘은 터치 후 화면에서 확인한다.
            if (fingerprint == lastPopupActionFingerprint || popupCloseGestureInProgress) {
                return true
            }

            // 제외 판정이 실제 X 닫기 루틴까지 전달됐는지 콜별로 명확히 기록한다.
            val detailCloseToPopupXMs =
                if (lastDetailRejectedPopupFingerprint == fingerprint && lastDetailClosedAtElapsedMs > 0L) {
                    (SystemClock.elapsedRealtime() - lastDetailClosedAtElapsedMs).coerceAtLeast(0L)
                } else -1L
            val closeRoutineDetail = if (detailCloseToPopupXMs >= 0L) {
                "상세페이지 닫기→같은 상단 팝업 X 루틴 진입=${detailCloseToPopupXMs}ms"
            } else {
                "제외 판정 후 X 닫기 루틴 진입. fingerprint=$fingerprint, popupBounds=$bounds"
            }
            appendAutomationReport(
                "POPUP_CLOSE_ROUTINE_ENTERED", info.origin, info.destination, info.fare,
                info.decision, closeRoutineDetail, fingerprint
            )
            Log.w(TAG_ACTION, "팝업 X 닫기 루틴 진입: ${info.origin} → ${info.destination}, 판정=${info.decision}")

            val dispatched = clickPopupClose(rootBounds, popupNode, info, fingerprint)
            if (dispatched) {
                if (detailCloseToPopupXMs >= 0L) {
                    appendAutomationReport(
                        "DETAIL_CLOSE_THEN_POPUP_X", info.origin, info.destination, info.fare,
                        info.decision,
                        "상세 닫기 후 동일 콜의 상단 팝업 X 동작 전송. 경과=${(SystemClock.elapsedRealtime() - lastDetailClosedAtElapsedMs).coerceAtLeast(0L)}ms",
                        fingerprint
                    )
                    lastDetailRejectedPopupFingerprint = ""
                    lastDetailClosedAtElapsedMs = 0L
                }
                lastPopupActionFingerprint = fingerprint
                popupActionInProgress = true
                popupActionSince = System.currentTimeMillis()
            }
            // 팝업이 화면을 가린 상태에서 아래 콜을 잘못 누르지 않도록 이번 주기는 보류한다.
            return true
        }

        if (info.decision.startsWith("수락 후보")) {
            if (fingerprint == lastPopupActionFingerprint) return true
            val instantMode = isInstantStrategy()
            if (instantMode) {
                val clickTarget = "조건 충족 팝업 본체"
                Log.w(TAG_ACTION, "상단 팝업 선택 클릭 시도: 대상=$clickTarget, bounds=$bounds")
                appendAutomationReport(
                    "POPUP_SELECT_CLICK_ATTEMPT", info.origin, info.destination, info.fare,
                    info.decision, "조건 충족 후 팝업 본체 클릭 시도, bounds=$bounds", fingerprint
                )
                val popupClickStartedAt = SystemClock.elapsedRealtime()
                // 상단 팝업에는 별도 수락 버튼이 없다. 조건 충족 시 팝업 본체를 눌러 상세페이지로 진입한다.
                val clicked = clickNodeOrClickableAncestor(popupNode, root)
                val popupClickCompletedAt = SystemClock.elapsedRealtime()
                val popupDecisionAt =
                    callDecisionCompletedAt[fingerprint] ?: popupClickStartedAt
                val decisionToClickAttemptMs =
                    (popupClickStartedAt - popupDecisionAt).coerceAtLeast(0L)
                val popupClickActionMs =
                    (popupClickCompletedAt - popupClickStartedAt).coerceAtLeast(0L)
                val clickResultTiming =
                    "발견유형=상단 팝업; 판정 완료→팝업 선택 클릭 시도 ${decisionToClickAttemptMs}ms, " +
                    "클릭 명령 처리 ${popupClickActionMs}ms, 결과=" +
                    (if (clicked) "성공" else "실패")
                Log.i(TAG_ACTION, "[팝업 처리시간] $clickResultTiming")
                appendAutomationReport(
                    "CALL_TIMING", info.origin, info.destination, info.fare,
                    info.decision, clickResultTiming, fingerprint
                )
                if (clicked) {
                    lastPopupActionFingerprint = fingerprint
                    activeCallDetectedAtElapsedMs =
                        callFirstDetectedAt[fingerprint] ?: SystemClock.elapsedRealtime()
                    val clickAtElapsedMs = SystemClock.elapsedRealtime()
                    val decisionAtElapsedMs =
                        callDecisionCompletedAt[fingerprint] ?: activeCallDetectedAtElapsedMs
                    val detectionToDecisionMs =
                        (decisionAtElapsedMs - activeCallDetectedAtElapsedMs).coerceAtLeast(0L)
                    val decisionToClickMs =
                        (clickAtElapsedMs - decisionAtElapsedMs).coerceAtLeast(0L)
                    val detectionToPopupClickMs =
                        (clickAtElapsedMs - activeCallDetectedAtElapsedMs).coerceAtLeast(0L)
                    val timingMessage =
                        "발견유형=상단 팝업; 최초 발견→판정 완료 ${detectionToDecisionMs}ms, " +
                        "판정 완료→선택 클릭 ${decisionToClickMs}ms, " +
                        "감지→선택 클릭 합계 ${detectionToPopupClickMs}ms"
                    Log.i(TAG_ACTION, "[처리시간] $timingMessage")
                    appendAutomationReport(
                        "CALL_TIMING", info.origin, info.destination, info.fare, info.decision,
                        timingMessage, fingerprint
                    )
                    Log.w(TAG_ACTION, "상단 팝업 즉시 전략 콜 선택: ${info.destination}, ${info.fare}원")
                    appendAutomationReport("POPUP_ACCEPT_CLICKED", info.origin, info.destination, info.fare,
                        info.decision, "상단 팝업 선택 클릭 성공, 대상=$clickTarget", fingerprint)
                    // 팝업은 상세페이지 뒤에 가려지므로 상세 진입 전 팝업 감지 구간을 종료한다.
                    activePopupFirstDetectedAtElapsedMs = 0L
                    pendingAutoAccept = true
                    pendingSince = System.currentTimeMillis()
                    pendingDetailEntryAtElapsedMs = SystemClock.elapsedRealtime()
                    pendingDetailAddressReadCostMs = 0L
                    pendingDetailAddressCapturedAtElapsedMs = 0L
                    pendingDetailDecisionCompletedAtElapsedMs = 0L
                    pendingDetailAddressCaptured = false
                    pendingDetailAddressAttempts = 0
                    pendingDetailOrigin = ""
                    pendingDetailDestination = ""
                    pendingActualOrigin = currentOrigin
                    pendingCallOrigin = info.origin
                    pendingCallDestination = info.destination
                    pendingCallFare = info.fare
                    pendingCallFingerprint = createFingerprint(info)
                    pendingCallInfo = info
                    pendingDetailFinalDecisionPassed = false
                    popupActionInProgress = true
                    popupActionSince = pendingSince
                    return true
                } else {
                    appendAutomationReport(
                        "POPUP_SELECT_CLICK_FAILED", info.origin, info.destination, info.fare,
                        info.decision, "상단 팝업 선택 클릭 시도가 실패함, 대상=$clickTarget", fingerprint
                    )
                    // 팝업 본체 클릭 실패 시에도 같은 콜이 깔린 하단 카드를 대신 누르지 않는다.
                    return true
                }
            }
            // 상세확인 전략에서는 기존처럼 팝업을 하단 목록 후보와 비교한다.
            return false
        }
        // 상단 팝업이 화면에 있는 동안은 하단의 동일 콜카드를 자동 처리하지 않는다.
        return true
    }

    private fun handleTopPopupByMarker(
        popupNode: AccessibilityNodeInfo,
        root: AccessibilityNodeInfo,
        allowAction: Boolean
    ): Boolean {
        val detectedAt = SystemClock.elapsedRealtime()
        if (activePopupFirstDetectedAtElapsedMs <= 0L) {
            activePopupFirstDetectedAtElapsedMs = detectedAt
            appendAutomationReport("POPUP_FIRST_DETECTED", detail = "운행 표식 감지로 상단 팝업 확정")
        }
        val items = mutableListOf<TextItem>()
        collectTextItems(popupNode, items)
        val rawText = items.joinToString(" | ") { it.text }
        val isAffiliate = items.any { it.text.contains("제휴", ignoreCase = true) }
        val bounds = Rect()
        popupNode.getBoundsInScreen(bounds)
        val markerIdentity = (rawText + "|" + bounds.toShortString()).hashCode().toString()
        val markerDestination = "상단팝업_$markerIdentity"
        val fare = items.firstNotNullOfOrNull { item ->
            Regex("""(?<!\d)(\d{1,3}(?:,\d{3})+|\d{4,})(?:원|P)?(?!\d)""")
                .find(item.text.trim())?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull()
        }
        val distance = items.firstNotNullOfOrNull { item ->
            Regex("""(\d+(?:\.\d+)?\s?km)""", RegexOption.IGNORE_CASE)
                .find(item.text.trim())?.groupValues?.get(1)?.replace(" ", "")
        }.orEmpty()
        val info = CallInfo(
            origin = currentOrigin, destination = markerDestination, fare = fare,
            isAffiliate = isAffiliate,
            hasWaypoint = items.any { it.text.contains("경유") },
            isRecommendedFare = items.any { it.text.contains("추천가") },
            distance = distance,
            decision = if (isAffiliate && decisionSettings.excludeAffiliate)
                "제외: 제휴 콜 (상단 팝업 1차 차단)"
            else "수락 후보: 상단 팝업 상세 확인"
        )
        val fingerprint = createFingerprint(info)
        captureTopPopupDiagnostics(
            popupNode, info,
            "운행 표식으로 상단 팝업 확정; 제휴=${if (isAffiliate) "있음" else "없음"}; " +
                "금액/거리/목적지 완전 추출을 기다리지 않고 다음 단계 진행"
        )
        appendAutomationReport(
            "POPUP_MARKER_DECISION", origin = currentOrigin, fare = fare,
            decision = info.decision,
            detail = "운행 표식 감지; 제휴=${if (isAffiliate) "있음" else "없음"}; 본문 상세 진입 여부 즉시 결정. 원본 텍스트=[$rawText]",
            fingerprint = fingerprint
        )
        val screenBounds = Rect()
        root.getBoundsInScreen(screenBounds)
        if (bounds.isEmpty || screenBounds.isEmpty ||
            bounds.top > screenBounds.top + screenBounds.height() * 0.55f
        ) {
            appendAutomationReport(
                "POPUP_MARKER_BOUNDS_INVALID", decision = "상단 팝업 위치 확인 실패",
                detail = "운행 표식은 있으나 팝업 클릭 영역이 유효하지 않음: $bounds",
                fingerprint = fingerprint
            )
            return true
        }
        if (!allowAction || !automationEnabled) return true
        if (lastPopupFingerprint != fingerprint) {
            lastPopupFingerprint = fingerprint
            popupActionInProgress = false
        }
        if (lastDetailRejectedPopupFingerprint == fingerprint && lastDetailClosedAtElapsedMs > 0L) {
            appendAutomationReport(
                "POPUP_BLOCKED_AFTER_DETAIL_REJECTION", origin = currentOrigin, fare = fare,
                decision = "이전 상세 판정에서 제외된 동일 팝업",
                detail = "상세페이지에서 이미 제외된 동일 상단 팝업이므로 재진입하지 않음",
                fingerprint = fingerprint
            )
            return true
        }
        if (isAffiliate && decisionSettings.excludeAffiliate) {
            if (fingerprint == lastPopupActionFingerprint || popupCloseGestureInProgress) return true
            appendAutomationReport(
                "POPUP_CLOSE_ROUTINE_ENTERED", origin = currentOrigin, fare = fare,
                decision = info.decision, detail = "운행 표식 확인 후 제휴 텍스트 감지. X 닫기 실행",
                fingerprint = fingerprint
            )
            val dispatched = clickPopupClose(screenBounds, popupNode, info, fingerprint)
            if (dispatched) {
                lastPopupActionFingerprint = fingerprint
                popupActionInProgress = true
                popupActionSince = System.currentTimeMillis()
            }
            return true
        }
        if (fingerprint == lastPopupActionFingerprint) return true
        appendAutomationReport(
            "POPUP_SELECT_CLICK_ATTEMPT", origin = currentOrigin, fare = fare,
            decision = info.decision,
            detail = "운행 표식 확인 및 제휴 없음. 금액/거리/목적지 파싱 대기 없이 팝업 본문 클릭",
            fingerprint = fingerprint
        )
        val clicked = clickNodeOrClickableAncestor(popupNode, root)
        if (!clicked) {
            appendAutomationReport(
                "POPUP_SELECT_CLICK_FAILED", origin = currentOrigin, fare = fare,
                decision = info.decision, detail = "운행 표식 확인 후 상단 팝업 본문 클릭 실패",
                fingerprint = fingerprint
            )
            return true
        }
        val now = SystemClock.elapsedRealtime()
        appendAutomationReport(
            "POPUP_ACCEPT_CLICKED", origin = currentOrigin, fare = fare,
            decision = info.decision,
            detail = "제휴 없음 확인 후 상단 팝업 본문 클릭 성공. 상세페이지 진입 대기",
            fingerprint = fingerprint
        )
        activePopupFirstDetectedAtElapsedMs = 0L
        pendingAutoAccept = true
        pendingSince = System.currentTimeMillis()
        pendingDetailEntryAtElapsedMs = now
        pendingDetailAddressReadCostMs = 0L
        pendingDetailAddressCapturedAtElapsedMs = 0L
        pendingDetailDecisionCompletedAtElapsedMs = 0L
        pendingDetailAddressCaptured = false
        pendingDetailAddressAttempts = 0
        pendingDetailOrigin = ""
        pendingDetailDestination = ""
        pendingActualOrigin = currentOrigin
        pendingCallOrigin = info.origin
        pendingCallDestination = ""
        pendingCallFare = fare
        pendingCallFingerprint = fingerprint
        pendingCallInfo = info
        pendingDetailFinalDecisionPassed = false
        lastPopupActionFingerprint = fingerprint
        popupActionInProgress = true
        popupActionSince = pendingSince
        return true
    }

    private fun findTopPopupCandidateNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val rootBounds = Rect()
        root.getBoundsInScreen(rootBounds)
        if (rootBounds.isEmpty) return null

        var best: AccessibilityNodeInfo? = null
        var bestArea = Int.MAX_VALUE

        fun walk(node: AccessibilityNodeInfo) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (!bounds.isEmpty &&
                node.isClickable && node.isEnabled &&
                bounds.top <= rootBounds.top + rootBounds.height() * 0.55f &&
                hasTopPopupDurationMarker(node)
            ) {
                val area = bounds.width().coerceAtLeast(0) * bounds.height().coerceAtLeast(0)
                if (area > 0 && area < bestArea) {
                    best = node
                    bestArea = area
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child)
            }
        }

        walk(root)
        return best
    }

    private fun captureTopPopupDiagnostics(
        popupNode: AccessibilityNodeInfo,
        info: CallInfo?,
        parseMessage: String
    ) {
        if (!getSharedPreferences("DaeriSettings", MODE_PRIVATE)
                .getBoolean("unifiedDiagnosticsCollectionEnabled", false)
        ) return

        val popupBounds = Rect()
        popupNode.getBoundsInScreen(popupBounds)
        val tree = StringBuilder()
        var nodeCount = 0
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (nodeCount >= 100 || tree.length >= 9000) return
            nodeCount++
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val text = node.text?.toString().orEmpty().replace('\n', ' ').take(180)
            val desc = node.contentDescription?.toString().orEmpty().replace('\n', ' ').take(180)
            tree.append(
                "NODE#" + nodeCount + " depth=" + depth +
                    " class=" + node.className +
                    " id=" + node.viewIdResourceName.orEmpty() +
                    " text=[" + text + "] desc=[" + desc + "] bounds=" + bounds +
                    " clickable=" + node.isClickable + " enabled=" + node.isEnabled +
                    " actions=" + node.actionList + "\n"
            )
            for (i in 0 until node.childCount) {
                if (nodeCount >= 100 || tree.length >= 9000) break
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
            }
        }
        walk(popupNode, 0)

        val signature = (tree.toString() + "|" + popupBounds).hashCode().toString()
        if (signature == lastPopupRawSignature) return
        lastPopupRawSignature = signature

        val rawItems = mutableListOf<TextItem>()
        collectTextItems(popupNode, rawItems)
        val rawText = rawItems.joinToString(" | ") { it.text }.take(2500)
        val fingerprint = if (info != null) createFingerprint(info) else "POPUP_RAW_" + signature
        val origin = info?.origin.orEmpty()
        val destination = info?.destination.orEmpty()
        val fare = info?.fare

        val popupDiagnosticMessage =
            "수집경로=자동수락; 팝업 후보=감지; parse=" + parseMessage +
                "; popupBounds=" + popupBounds +
                "; nodeCount=" + nodeCount +
                "; 텍스트노드수=" + rawItems.size +
                "; 출발지=" + origin.ifBlank { "인식 안 됨" } +
                "; 도착지=" + destination.ifBlank { "인식 안 됨" } +
                "; 금액=" + (fare?.toString() ?: "인식 안 됨") +
                "; 원본텍스트=[" + rawText +
                "]; ACCESSIBILITY_TREE=[" + tree.toString().take(9000) + "]"

        // 콜수집기와 자동수락 화면이 동일한 팝업 로그 목록을 보도록 공용 DB에 저장.
        try {
            // 공통 접근성 트리 진단과 구분해 파서 결과는 별도 단계로 보존한다.
            popupDiagnosticsDatabase.addCollectorLog(
                if (info == null) "WARN" else "INFO",
                "팝업파싱",
                popupDiagnosticMessage
            )
        } catch (e: Exception) {
            Log.e(TAG_RESULT, "공용 팝업 진단 로그 저장 실패: ${e.message}", e)
        }

        appendAutomationReport(
            "POPUP_RAW_CAPTURE", origin, destination, fare,
            info?.decision ?: "팝업 후보 - 판정 불가",
            popupDiagnosticMessage,
            fingerprint
        )
        appendAutomationReport(
            if (info == null) "POPUP_PARSE_FAILED" else "POPUP_PARSE_SUCCEEDED",
            origin, destination, fare,
            info?.decision ?: "정보 인식 실패 - 자동 동작 보류",
            "팝업 파싱 결과: " + parseMessage +
                "; 텍스트노드수=" + rawItems.size +
                "; 출발지=" + origin.ifBlank { "인식 안 됨" } +
                "; 도착지=" + destination.ifBlank { "인식 안 됨" } +
                "; 금액=" + (fare?.toString() ?: "인식 안 됨"),
            fingerprint
        )
        if (info != null) {
            appendAutomationReport(
                "POPUP_DECISION_DETAIL", origin, destination, fare, info.decision,
                "팝업 판정 완료. 최종 판정=" + info.decision + "; 원본 텍스트=[" + rawText + "]",
                fingerprint
            )
        }
    }

    // 상단 팝업의 유일한 화면 식별 표식: '약 ○○분 운행'.
    // 하단 콜카드에는 '운행'이 붙지 않으므로 다른 제목/열 이름은 식별 조건으로 사용하지 않는다.
    private fun hasTopPopupDurationMarker(node: AccessibilityNodeInfo): Boolean {
        val items = mutableListOf<TextItem>()
        collectTextItems(node, items)
        return items.any { item ->
            Regex("""\d+\s*분\s*운행""")
                .containsMatchIn(item.text.replace('\u00A0', ' ').replace('\n', ' ').trim())
        }
    }

    private fun findTopPopupNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val rootBounds = Rect()
        root.getBoundsInScreen(rootBounds)
        if (rootBounds.isEmpty) return null

        var best: AccessibilityNodeInfo? = null
        var bestArea = Int.MAX_VALUE

        fun walk(node: AccessibilityNodeInfo) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (!bounds.isEmpty &&
                node.isClickable &&
                bounds.top <= rootBounds.top + rootBounds.height() * 0.55f &&
                hasTopPopupDurationMarker(node)
            ) {
                val items = mutableListOf<TextItem>()
                collectTextItems(node, items)

                // 금액/거리는 팝업 식별 조건이 아니라 기존 콜 정보 분석에 필요한 값이다.
                // 이 값들이 함께 들어 있는 가장 작은 노드 묶음을 분석 대상으로 선택한다.
                if (hasPopupFare(items) && hasPopupDistance(items)) {
                    val area = bounds.width().coerceAtLeast(0) * bounds.height().coerceAtLeast(0)
                    if (area > 0 && area < bestArea) {
                        best = node
                        bestArea = area
                    }
                }
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child)
            }
        }

        walk(root)
        return best
    }

    /**
     * 팝업 내부 우측 상단의 X 후보 노드를 찾는다.
     * 클릭 가능한 노드를 우선하고, 없으면 해당 위치의 작은 이미지/뷰 노드를 후보로 사용한다.
     * 팝업 본체나 팝업 바깥의 부모 노드는 절대 클릭 대상으로 반환하지 않는다.
     */
    private fun findPopupCloseNode(popupNode: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val popupBounds = Rect()
        popupNode.getBoundsInScreen(popupBounds)
        if (popupBounds.isEmpty) return null

        var best: AccessibilityNodeInfo? = null
        var bestScore = Int.MAX_VALUE

        fun walk(node: AccessibilityNodeInfo) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (!bounds.isEmpty) {
                val centerX = bounds.centerX()
                val centerY = bounds.centerY()
                val relativeX = (centerX - popupBounds.left).toFloat() / popupBounds.width().coerceAtLeast(1)
                val relativeY = (centerY - popupBounds.top).toFloat() / popupBounds.height().coerceAtLeast(1)
                // 실제 팝업 X 노드(NODE#41)는 168x154 Bounds로 기록되어 160 제한에 걸린다.
                val maxSide = 220
                val smallEnough = bounds.width() in 1..maxSide && bounds.height() in 1..maxSide
                val inCloseArea = relativeX >= 0.76f && relativeY <= 0.42f
                val label = listOf(
                    node.text?.toString().orEmpty(),
                    node.contentDescription?.toString().orEmpty(),
                    node.viewIdResourceName.orEmpty()
                ).joinToString(" ").lowercase()
                val closeLabel = label.contains("닫기") || label.contains("close") ||
                    label == "x" || label.contains("close_button")
                // 명백히 다른 기능 버튼은 X 후보에서 제외한다.
                val knownNonCloseLabel = label.contains("리스트 설정") ||
                    label.contains("목록 설정") || label.contains("list setting")
                if (!knownNonCloseLabel && smallEnough && inCloseArea &&
                    (node.isClickable || closeLabel || node.childCount == 0)
                ) {
                    val area = bounds.width() * bounds.height()
                    val score = area + if (node.isClickable) 0 else 100000
                    if (score < bestScore) {
                        best = node
                        bestScore = score
                    }
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child)
            }
        }

        walk(popupNode)
        return best
    }

    /**
     * X 버튼 노드의 실제 Bounds를 우선 사용한다.
     * 후보 노드가 클릭 가능하면 해당 노드만 클릭하고, 그렇지 않으면 그 노드 Bounds 중앙을 터치한다.
     * X 후보를 찾지 못하면 잘못된 고정 좌표를 누르지 않고 실패를 기록한다.
     */
    private fun clickPopupClose(
        screenBounds: Rect,
        popupNode: AccessibilityNodeInfo,
        info: CallInfo,
        fingerprint: String
    ): Boolean {
        if (screenBounds.isEmpty || screenBounds.width() < 300 || screenBounds.height() < 500) {
            Log.w(TAG_ACTION, "팝업 X 처리 보류: 화면 영역이 비정상적임: $screenBounds")
            appendAutomationReport(
                "POPUP_CLOSE_NODE_NOT_FOUND", info.origin, info.destination, info.fare,
                info.decision, "화면 영역이 비정상적이어서 X 버튼 탐색을 중단함: $screenBounds",
                fingerprint
            )
            return false
        }

        val closeNode = findPopupCloseNode(popupNode)
        if (closeNode == null) {
            val popupBounds = Rect()
            popupNode.getBoundsInScreen(popupBounds)
            Log.w(TAG_ACTION, "팝업 X 접근성 노드 미발견: popup=$popupBounds, screen=$screenBounds")
            appendAutomationReport(
                "POPUP_CLOSE_NODE_NOT_FOUND", info.origin, info.destination, info.fare,
                info.decision,
                "팝업 내부 우측 상단에서 X 접근성 노드를 찾지 못함. 임의 좌표 터치는 안전을 위해 실행하지 않음. popup=$popupBounds",
                fingerprint
            )
            return false
        }

        val closeBounds = Rect()
        closeNode.getBoundsInScreen(closeBounds)
        val closeText = closeNode.text?.toString().orEmpty()
        val closeDescription = closeNode.contentDescription?.toString().orEmpty()
        val closeViewId = closeNode.viewIdResourceName.orEmpty()
        val closeClass = closeNode.className?.toString().orEmpty()
        val closeCandidateDetail =
            "text=[$closeText], desc=[$closeDescription], viewId=[$closeViewId], " +
                "class=[$closeClass], bounds=$closeBounds, clickable=${closeNode.isClickable}, " +
                "enabled=${closeNode.isEnabled}, childCount=${closeNode.childCount}"
        Log.i(TAG_ACTION, "팝업 X 후보 선택: $closeCandidateDetail")
        appendAutomationReport(
            "POPUP_CLOSE_NODE_SELECTED", info.origin, info.destination, info.fare,
            info.decision, "X 후보로 선택된 노드 상세: $closeCandidateDetail", fingerprint
        )
        if (closeBounds.isEmpty) {
            appendAutomationReport(
                "POPUP_CLOSE_NODE_INVALID", info.origin, info.destination, info.fare,
                info.decision, "X 후보 노드의 Bounds가 비어 있어 터치하지 않음", fingerprint
            )
            return false
        }

        popupCloseGestureInProgress = true
        val clickedByNode = closeNode.isClickable &&
            closeNode.isEnabled &&
            closeNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        if (clickedByNode) {
            Log.w(TAG_ACTION, "팝업 X 접근성 노드 클릭 성공: bounds=$closeBounds")
            appendAutomationReport(
                "POPUP_CLOSE_NODE_CLICK_SENT", info.origin, info.destination, info.fare,
                info.decision, "X 접근성 노드 ACTION_CLICK 전송 성공, bounds=$closeBounds",
                fingerprint
            )
            popupCloseGestureInProgress = false
            verifyPopupCloseAfterAction(info, fingerprint, "X 접근성 노드 클릭")
            return true
        }

        val x = closeBounds.centerX()
        val y = closeBounds.centerY()
        val path = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
            lineTo(x.toFloat(), y.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 80L))
            .build()

        Log.w(TAG_ACTION, "팝업 X Bounds 중앙 터치 전송: x=$x, y=$y, node=$closeBounds, clickable=${closeNode.isClickable}")
        appendAutomationReport(
            "POPUP_CLOSE_COORDINATE_SENT", info.origin, info.destination, info.fare,
            info.decision,
            "고정좌표 대신 X 후보 노드 Bounds 중앙 터치 x=$x, y=$y, node=$closeBounds, clickable=${closeNode.isClickable}",
            fingerprint
        )

        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    popupCloseGestureInProgress = false
                    verifyPopupCloseAfterAction(info, fingerprint, "X Bounds 중앙 터치")
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    popupCloseGestureInProgress = false
                    popupActionInProgress = false
                    Log.w(TAG_ACTION, "팝업 X Bounds 중앙 터치 취소")
                    appendAutomationReport(
                        "POPUP_CLOSE_CANCELLED", info.origin, info.destination, info.fare,
                        info.decision, "X 후보 Bounds 중앙 터치 제스처가 시스템에서 취소됨",
                        fingerprint
                    )
                }
            },
            handler
        )

        if (!dispatched) {
            popupCloseGestureInProgress = false
            popupActionInProgress = false
            Log.e(TAG_ACTION, "팝업 X Bounds 중앙 터치 전달 실패")
            appendAutomationReport(
                "POPUP_CLOSE_DISPATCH_FAILED", info.origin, info.destination, info.fare,
                info.decision, "X 후보 Bounds 중앙 터치 dispatchGesture 전달 실패: $closeBounds",
                fingerprint
            )
            return false
        }
        return true
    }

    private fun verifyPopupCloseAfterAction(
        info: CallInfo,
        fingerprint: String,
        actionDescription: String
    ) {
        handler.postDelayed({
            val currentRoot = rootInActiveWindow
            if (currentRoot == null || currentRoot.packageName?.toString() != TARGET_PACKAGE) {
                Log.w(TAG_ACTION, "팝업 X 동작 후 확인 불가: 콜 화면을 확인할 수 없음")
                appendAutomationReport(
                    "POPUP_CLOSE_VERIFY_UNAVAILABLE", info.origin, info.destination, info.fare,
                    info.decision, "$actionDescription 후 콜 화면을 확인할 수 없어 닫힘 여부 판정 불가",
                    fingerprint
                )
                popupActionInProgress = false
                return@postDelayed
            }

            val currentPopup = findTopPopupNode(currentRoot)
            val currentInfo = currentPopup?.let {
                analyzeTopPopup(it)
            }

            // 팝업 노드는 찾았지만 내용을 다시 판독하지 못한 경우, 닫혔다고 단정하지 않는다.
            if (currentPopup != null && currentInfo == null) {
                Log.w(TAG_ACTION, "팝업 X 동작 후 확인 불확실: 팝업 노드는 남아 있으나 내용 재판독 실패")
                appendAutomationReport(
                    "POPUP_CLOSE_VERIFY_UNCERTAIN", info.origin, info.destination, info.fare,
                    info.decision, "$actionDescription 후 팝업 노드는 감지됐지만 콜 정보를 재판독하지 못해 닫힘 여부를 확정할 수 없음",
                    fingerprint
                )
                popupActionInProgress = false
                return@postDelayed
            }

            val samePopupStillVisible =
                currentInfo != null && createFingerprint(currentInfo) == fingerprint

            if (!samePopupStillVisible) {
                Log.w(TAG_ACTION, "팝업 X 닫힘 확인: ${info.origin} → ${info.destination}")
                appendAutomationReport(
                    "POPUP_DISMISSED", info.origin, info.destination, info.fare,
                    info.decision, "$actionDescription 후 기존 팝업이 사라진 것을 확인",
                    fingerprint
                )
            } else {
                Log.w(TAG_ACTION, "팝업 X 동작 후에도 동일 팝업이 남아 있음")
                appendAutomationReport(
                    "POPUP_CLOSE_STILL_VISIBLE", info.origin, info.destination, info.fare,
                    info.decision, "$actionDescription 후에도 동일 팝업이 남아 있음. X 노드 탐색 위치 또는 클릭 동작 확인 필요",
                    fingerprint
                )
            }
            popupActionInProgress = false
        }, 350L)
    }

    // 상세 2차 판정 탈락 시 닫고 목록 탐색으로 복귀한다.
    // 같은 콜/같은 금액은 건너뛰지만 금액이 바뀌면 다시 상세 판정한다.
    private fun closeRejectedDetail(
        root: AccessibilityNodeInfo,
        reason: String,
        rememberRejected: Boolean = true
    ) {
        val info = pendingCallInfo
        val detailScreenLikely =
            findTextNode(root, "수락") != null ||
                (findTextNode(root, "출발") != null && findTextNode(root, "도착") != null)

        if (!detailScreenLikely) {
            // 클릭 직후 화면 전환 중이거나 상세 진입이 실패한 상태일 수 있다.
            // 목록 화면에서 시스템 뒤로가기를 실행하지 않도록 상세 화면 표식이 확인될 때까지 기다린다.
            if (reason.contains("시간 초과")) {
                pendingAutoAccept = false
                pendingSince = 0L
                pendingDetailAddressCaptured = false
                pendingDetailAddressAttempts = 0
                pendingDetailOrigin = ""
                pendingDetailDestination = ""
                pendingDetailFinalDecisionPassed = false
                pendingActualOrigin = ""
                pendingCallOrigin = ""
                pendingCallDestination = ""
                pendingCallFare = null
                pendingCallInfo = null
                pendingCallFingerprint = ""
                acceptSearchStartedAtElapsedMs = 0L
                acceptButtonFoundAtElapsedMs = 0L
                resetScanState("상세 화면 진입 확인 실패 후 목록 탐색 복귀")
            }
            scheduleNextTick()
            return
        }

        val closeText = findTextNode(root, "닫기")
        val closeTarget = when {
            closeText == null -> null
            closeText.isClickable && closeText.isEnabled -> closeText
            else -> findClickableAncestor(closeText, root, 0.95f)
        }

        var closed = closeTarget?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        var closeMethod = if (closed) "상세 닫기 버튼" else ""

        // 닫기 텍스트가 접근성 트리에 없거나 클릭이 실패한 경우 시스템 뒤로가기를 안전망으로 사용한다.
        if (!closed) {
            closed = performGlobalAction(GLOBAL_ACTION_BACK)
            if (closed) closeMethod = "시스템 뒤로가기 안전망"
        }

        if (!closed) {
            appendAutomationReport(
                "DETAIL_CLOSE_FAILED",
                pendingCallOrigin,
                pendingDetailDestination,
                pendingCallFare,
                reason,
                "상세 닫기 버튼 및 뒤로가기 동작 실패. 수락은 실행하지 않고 재시도",
                pendingCallFingerprint
            )
            scheduleNextTick()
            return
        }

        val detailClosedAtElapsedMs = SystemClock.elapsedRealtime()
        val decisionToCloseMs = if (pendingDetailDecisionCompletedAtElapsedMs > 0L) {
            (detailClosedAtElapsedMs - pendingDetailDecisionCompletedAtElapsedMs).coerceAtLeast(0L)
        } else -1L
        val entryToCloseMs = if (pendingDetailEntryAtElapsedMs > 0L) {
            (detailClosedAtElapsedMs - pendingDetailEntryAtElapsedMs).coerceAtLeast(0L)
        } else -1L
        val closeTimingMessage = "2차 판정 완료→닫기 클릭=${decisionToCloseMs}ms, " +
            "상세 진입→닫기 클릭=${entryToCloseMs}ms, 닫기방식=$closeMethod"
        Log.i(TAG_ACTION, "[상세 처리시간 D/전체] $closeTimingMessage")
        appendAutomationReport(
            stage = "DETAIL_CLOSE_TIMING",
            origin = pendingCallOrigin,
            destination = pendingDetailDestination,
            fare = pendingCallFare,
            decision = reason,
            detail = closeTimingMessage,
            fingerprint = pendingCallFingerprint,
            actualOrigin = pendingActualOrigin,
            detailOrigin = pendingDetailOrigin,
            detailDestination = pendingDetailDestination
        )
        if (info != null) {
            lastDetailRejectedPopupFingerprint = createFingerprint(info)
            lastDetailClosedAtElapsedMs = detailClosedAtElapsedMs
            if (rememberRejected) {
                if (rejectedDetailVersions.size >= 500) rejectedDetailVersions.clear()
                rejectedDetailVersions.add(detailDecisionVersionKey(info))
            }
            // 상단 팝업 fingerprint에는 금액이 없으므로 가격 변경 후 재검토할 수 있게 기존 클릭 기록을 해제한다.
            if (createFingerprint(info) == lastPopupActionFingerprint) {
                lastPopupActionFingerprint = ""
            }
        }

        appendAutomationReport(
            "DETAIL_REJECTED_CLOSED",
            pendingCallOrigin,
            pendingDetailDestination,
            pendingCallFare,
            reason,
            if (rememberRejected) {
                "2차 판정 탈락 콜 닫기 완료: $closeMethod. 동일 금액은 재진입 제외, 금액 변경 시 재판정"
            } else {
                "상세 처리 시간 초과로 닫기 완료: $closeMethod. 동일 금액도 다음 탐색에서 재확인 가능"
            },
            pendingCallFingerprint,
            actualOrigin = pendingActualOrigin,
            detailOrigin = pendingDetailOrigin,
            detailDestination = pendingDetailDestination
        )

        pendingAutoAccept = false
        pendingSince = 0L
        pendingDetailAddressCaptured = false
        pendingDetailAddressAttempts = 0
        pendingDetailOrigin = ""
        pendingDetailDestination = ""
        pendingDetailFinalDecisionPassed = false
        pendingActualOrigin = ""
        pendingCallOrigin = ""
        pendingCallDestination = ""
        pendingCallFare = null
        pendingCallFingerprint = ""
        pendingCallInfo = null
        acceptSearchStartedAtElapsedMs = 0L
        acceptButtonFoundAtElapsedMs = 0L
        activeCallDetectedAtElapsedMs = 0L
        popupActionInProgress = false
        resetScanState("상세 2차 판정 탈락 후 닫기")
        scheduleNextTick()
    }

    // --------------------------------------------------
    // 수락 성공 즉시 자동화 종료
    // --------------------------------------------------

    private fun stopAutomationAfterAcceptance() {
        automationEnabled = false
        refreshCount = 0

        getSharedPreferences("DaeriSettings", MODE_PRIVATE)
            .edit()
            .putBoolean("automationEnabled", false)
            .apply()

        handler.removeCallbacks(automationRunnable)

        automationScheduled = false
        pendingAutoAccept = false
        pendingSince = 0L
        pendingDetailAddressCaptured = false
        pendingDetailAddressAttempts = 0
        pendingDetailOrigin = ""
        pendingDetailDestination = ""
        pendingDetailFinalDecisionPassed = false
        pendingCallInfo = null
        acceptSearchStartedAtElapsedMs = 0L
        acceptButtonFoundAtElapsedMs = 0L
        refreshGestureInProgress = false
        activeCallDetectedAtElapsedMs = 0L

        resetScanState("콜 수락 완료 - 자동화 종료")

        updateStopOverlay()

        Log.w(
            TAG_ACTION,
            "========== 콜 수락 완료 =========="
        )
        Log.w(
            TAG_ACTION,
            "수락 버튼 클릭 성공으로 자동화를 자동 정지했습니다. 추가 새로고침 및 탐색은 실행하지 않습니다."
        )
    }

    // --------------------------------------------------
    // 전체 화면 콜 검사
    // --------------------------------------------------

    private fun scanForwardPage(
        root: AccessibilityNodeInfo,
        cards: List<AccessibilityNodeInfo>
    ) {
        if (!automationEnabled || scanPhase == ScanPhase.RETURN) return
        if (scanPhase == null) {
            resetScanState("상세확인 새 탐색")
            scanPhase = ScanPhase.FORWARD
        }

        val viewportSignature = buildViewportSignature(cards)

        if (scanLastViewportSignature.isBlank()) {
            scanLastViewportSignature = viewportSignature
            scanSameViewportCount = 0
            Log.d(TAG_ACTION, "상세확인 첫 화면 검사 시작")
            inspectVisibleCards(root, cards)

            // 한 화면의 모든 카드를 검사한 뒤에만 후보 목표 개수를 확인한다.
            if (scanCandidates.size >= 3) {
                finishForwardScan()
            } else {
                swipeCallList(forward = true)
            }
            return
        }

        if (viewportSignature != scanLastViewportSignature) {
            scanPageIndex++
            scanLastViewportSignature = viewportSignature
            scanSameViewportCount = 0
            scanRetryCount = 0

            Log.d(
                TAG_ACTION,
                "상세확인 다음 화면 감지: ${scanPageIndex + 1}번째 화면, 화면 콜 ${cards.size}개"
            )
            inspectVisibleCards(root, cards)

            if (scanCandidates.size >= 3) {
                Log.d(TAG_ACTION, "상세확인 목표 후보 3개 확보: 현재 화면 전체 검사 완료")
                finishForwardScan()
                return
            }

            if (scanPageIndex >= SCAN_MAX_PAGES - 1) {
                Log.w(TAG_ACTION, "상세확인 최대 탐색 화면 수 도달")
                finishForwardScan()
                return
            }

            swipeCallList(forward = true)
            return
        }

        scanSameViewportCount++
        Log.d(
            TAG_ACTION,
            "상세확인 화면 변화 대기: ${scanSameViewportCount}/$SCAN_END_STABLE_COUNT"
        )

        if (scanSameViewportCount < SCAN_END_STABLE_COUNT) {
            swipeCallList(forward = true)
        } else {
            Log.d(TAG_ACTION, "상세확인 목록 끝 도달 확인")
            finishForwardScan()
        }
    }

    private fun inspectVisibleCards(
        root: AccessibilityNodeInfo,
        cards: List<AccessibilityNodeInfo>
    ) {
        var affiliateCount = 0
        var normalCount = 0
        var eligibleCount = 0

        // 현재 화면에 보이는 하단 콜을 빠짐없이 판정한다.
        cards.forEachIndexed { index, card ->
            val signature = lowerCardContentSignature(card)
            if (signature.isNotBlank() && lowerCardAnalysisCache.containsKey(signature)) {
                return@forEachIndexed
            }
            val detectedAtElapsedMs = SystemClock.elapsedRealtime()
            val info = analyzeLowerCallCardOnce(card) ?: return@forEachIndexed
            val fingerprint = createFingerprint(info)

            val sessionDecisionKey = fingerprint + "|" + (info.fare ?: -1)
            if (automationSessionDecisionKeys.add(sessionDecisionKey)) {
                if (automationSessionDecisionKeys.size > 3000) automationSessionDecisionKeys.clear()
                appendAutomationReport(
                    stage = "AUTOMATION_CALL_DECISION",
                    origin = info.origin,
                    destination = info.destination,
                    fare = info.fare,
                    decision = info.decision,
                    detail = "상세확인 탐색 중 콜 분석. 거리=" + info.distance +
                        ", 제휴=" + info.isAffiliate + ", 경유=" + info.hasWaypoint +
                        ", 추천가=" + info.isRecommendedFare + "; 판정=" + info.decision +
                        "; 발견유형=하단 일반 콜카드",
                    fingerprint = fingerprint,
                    source = "하단 일반 콜카드",
                    actualOrigin = currentOrigin
                )
            }

            if (lowerCardTimingFingerprints.add(fingerprint)) {
                if (lowerCardTimingFingerprints.size > 1000) lowerCardTimingFingerprints.clear()
                val elapsed = (SystemClock.elapsedRealtime() - detectedAtElapsedMs).coerceAtLeast(0L)
                val timingMessage =
                    "발견유형=하단 일반 콜카드; 하단 콜카드 발견→정보 추출 및 판정 완료 ${elapsed}ms"
                Log.i(TAG_ACTION, "[처리시간] $timingMessage")
                appendAutomationReport(
                    "CALL_TIMING", info.origin, info.destination, info.fare,
                    info.decision, timingMessage, fingerprint
                )
            }

            if (info.isAffiliate) affiliateCount++ else normalCount++
            if (!info.decision.startsWith("수락 후보")) return@forEachIndexed
            val fare = info.fare ?: return@forEachIndexed

            eligibleCount++
            val existing = scanCandidates[fingerprint]
            if (existing == null) {
                scanCandidates[fingerprint] = ScanCandidate(
                    fingerprint = fingerprint,
                    pageIndex = scanPageIndex,
                    fare = fare,
                    isWaypoint = info.hasWaypoint,
                    isAffiliate = info.isAffiliate,
                    destination = info.destination
                )
            } else if (fare > existing.fare) {
                existing.fare = fare
            }

            Log.d(
                TAG_ACTION,
                "상세확인 후보 ${index + 1}: ${info.origin} → ${info.destination}, " +
                    "${fare}원, 경유=${info.hasWaypoint}, 추천가=${info.isRecommendedFare}"
            )
        }

        // 상단 팝업도 매 화면 검사 시 기존 판정 결과로 후보에 포함한다.
        // 제외 팝업은 inspectTopPopup()에서 먼저 닫기 처리되고, 그동안 하단 탐색은 보류된다.
        val popupNode = findTopPopupNode(root)
        if (popupNode != null) {
            val popupBounds = Rect()
            val rootBounds = Rect()
            popupNode.getBoundsInScreen(popupBounds)
            root.getBoundsInScreen(rootBounds)
            val isTopPopup = !popupBounds.isEmpty &&
                popupBounds.top <= rootBounds.top + rootBounds.height() * 0.55f
            if (isTopPopup) {
                val popupInfo = analyzeTopPopup(popupNode)
                if (popupInfo != null && popupInfo.decision.startsWith("수락 후보")) {
                    val popupFare = popupInfo.fare
                    val popupFingerprint = createFingerprint(popupInfo)
                    if (popupFare != null) {
                        val existing = scanCandidates[popupFingerprint]
                        if (existing == null) {
                            scanCandidates[popupFingerprint] = ScanCandidate(
                                fingerprint = popupFingerprint,
                                pageIndex = scanPageIndex,
                                fare = popupFare,
                                isWaypoint = popupInfo.hasWaypoint,
                                isAffiliate = popupInfo.isAffiliate,
                                destination = popupInfo.destination,
                                isPopup = true
                            )
                        } else {
                            existing.fare = maxOf(existing.fare, popupFare)
                        }
                    }
                }
            }
        }

        Log.d(
            TAG_ACTION,
            "상세확인 화면 검사 완료: 전체=${cards.size}, 제휴=${affiliateCount}, " +
                "일반=${normalCount}, 조건충족=${eligibleCount}, 누적후보=${scanCandidates.size}"
        )
    }

    // 카드의 표시 텍스트와 현재 출발지로 세션 내 캐시 키를 만든다.
    // 같은 카드가 스크롤 후 다시 나타나면 저장된 1차 판정 결과를 재사용한다.
    private fun lowerCardContentSignature(card: AccessibilityNodeInfo): String {
        val items = mutableListOf<TextItem>()
        collectTextItems(card, items)
        val content = items.joinToString("#") {
            it.text.replace("\\s+".toRegex(), " ").trim()
        }
        if (content.isBlank()) return ""
        return currentOrigin.replace(" ", "").trim() + "|" + content
    }

    private fun analyzeLowerCallCardOnce(card: AccessibilityNodeInfo): CallInfo? {
        val signature = lowerCardContentSignature(card)
        if (signature.isBlank()) return analyzeLowerCallCard(card)

        if (lowerCardAnalysisCache.containsKey(signature)) {
            return lowerCardAnalysisCache[signature]
        }

        val info = analyzeLowerCallCard(card)
        if (lowerCardAnalysisCache.size >= 3000) {
            lowerCardAnalysisCache.clear()
        }
        lowerCardAnalysisCache[signature] = info
        return info
    }

    private fun buildViewportSignature(
        cards: List<AccessibilityNodeInfo>
    ): String {
        if (cards.isEmpty()) return "EMPTY"

        // 화면이 바뀌었는지만 확인하는 서명은 원문 텍스트로 만든다.
        // 판정 함수를 다시 호출하면 카드마다 분석/보고서 기록이 중복되고 탐색도 느려진다.
        return cards.map { card ->
            val items = mutableListOf<TextItem>()
            collectTextItems(card, items)
            items.joinToString("#") { it.text.replace("\\s+".toRegex(), " ").trim() }
        }.joinToString("||").ifBlank { "EMPTY" }
    }

    // --------------------------------------------------
    // 상세확인 탐색 종료 및 기존 우선순위로 최종 선정
    // --------------------------------------------------

    private fun finishForwardScan() {
        if (!automationEnabled) {
            resetScanState("자동화 OFF")
            return
        }

        val waypointPriorityEnabled = getSharedPreferences("DaeriSettings", MODE_PRIVATE)
            .getBoolean(PREF_WAYPOINT_PRIORITY, true)
        val hasWaypointCandidate = waypointPriorityEnabled &&
            scanCandidates.values.any { it.isWaypoint && !it.isAffiliate }

        val best = scanCandidates.values.maxWithOrNull(
            compareBy<ScanCandidate> {
                if (hasWaypointCandidate && it.isWaypoint && !it.isAffiliate) 1 else 0
            }.thenBy {
                getDestinationPriority(it.destination)
            }.thenBy {
                it.fare
            }
        )

        if (best == null) {
            Log.d(TAG_ACTION, "상세확인 탐색 결과 수락 후보 없음")
            resetScanState("상세확인 후보 없음")
            refreshCount = 0
            scheduleNextTick()
            return
        }

        scanBestCandidate = best
        scanPhase = ScanPhase.RETURN

        Log.d(
            TAG_ACTION,
            "상세확인 탐색 종료: 후보=${scanCandidates.size}, 선택=${best.fingerprint}, " +
                "금액=${best.fare}원, 목적지우선순위=${getDestinationPriority(best.destination)}, " +
                "탐색화면=${scanPageIndex + 1}, 대상화면=${best.pageIndex + 1}, 팝업=${best.isPopup}"
        )

        // 상단 팝업은 화면 상단에 계속 표시되므로 목록 복귀 스크롤 없이 바로 재확인한다.
        scanReturnRemaining = if (best.isPopup) {
            0
        } else {
            (scanPageIndex - best.pageIndex).coerceAtLeast(0)
        }
        if (scanReturnRemaining == 0) {
            verifyAndClickBestCandidate()
        } else {
            swipeCallList(forward = false)
        }
    }

    // --------------------------------------------------
    // 최고 금액 콜이 있는 화면으로 복귀
    // --------------------------------------------------

    private fun scanReturnPage(
        root: AccessibilityNodeInfo,
        cards: List<AccessibilityNodeInfo>
    ) {
        if (!automationEnabled || scanPhase != ScanPhase.RETURN) return

        if (scanReturnRemaining > 0) {
            Log.d(
                TAG_ACTION,
                "최고 금액 콜 화면으로 복귀 중: 남은 스크롤=$scanReturnRemaining"
            )

            swipeCallList(forward = false)
            return
        }

        verifyAndClickBestCandidate()
    }

    // --------------------------------------------------
    // 최종 콜 재확인 후 클릭
    // --------------------------------------------------

    private fun verifyAndClickBestCandidate() {
        if (!automationEnabled) {
            resetScanState("최종 확인 전 자동화 OFF")
            return
        }

        val candidate = scanBestCandidate

        if (candidate == null) {
            refreshCount = 0
            resetScanState("최종 후보 없음")
            scheduleNextTick()
            return
        }

        val root = rootInActiveWindow

        if (root == null || root.packageName?.toString() != TARGET_PACKAGE) {
            refreshCount = 0
            resetScanState("최종 확인 중 화면 변경")
            scheduleNextTick()
            return
        }

        if (candidate.isPopup) {
            val popupNode = findTopPopupNode(root)
            val popupInfo = popupNode?.let { analyzeTopPopup(it) }
            if (popupNode == null || popupInfo == null ||
                createFingerprint(popupInfo) != candidate.fingerprint ||
                !popupInfo.decision.startsWith("수락 후보") ||
                popupInfo.fare != candidate.fare
            ) {
                resetScanState("상단 팝업 최종 재확인 실패")
                scheduleNextTick()
                return
            }

            val clicked = clickNodeOrClickableAncestor(popupNode, root)
            if (clicked) {
                pendingAutoAccept = true
                pendingSince = System.currentTimeMillis()
                pendingDetailEntryAtElapsedMs = SystemClock.elapsedRealtime()
                pendingDetailAddressReadCostMs = 0L
                pendingDetailAddressCapturedAtElapsedMs = 0L
                pendingDetailDecisionCompletedAtElapsedMs = 0L
                pendingDetailAddressCaptured = false
                pendingDetailAddressAttempts = 0
                pendingDetailOrigin = ""
                pendingDetailDestination = ""
                pendingActualOrigin = currentOrigin
                pendingCallOrigin = popupInfo.origin
                pendingCallDestination = popupInfo.destination
                pendingCallFare = popupInfo.fare
                pendingCallFingerprint = createFingerprint(popupInfo)
                pendingCallInfo = popupInfo
                pendingDetailFinalDecisionPassed = false
                appendAutomationReport(
                    "CANDIDATE_SELECTED",
                    popupInfo.origin,
                    popupInfo.destination,
                    popupInfo.fare,
                    popupInfo.decision,
                    "상세확인 전체 탐색 최종 선택. 상단 팝업 우선 확인 후 선택, " +
                        "목적지 우선순위 점수=${getDestinationPriority(popupInfo.destination)}, " +
                        "금액=${popupInfo.fare}원, 누적 후보수=${scanCandidates.size}",
                    candidate.fingerprint
                )
                appendAutomationReport(
                    "POPUP_ACCEPT_CLICKED", popupInfo.origin, popupInfo.destination,
                    popupInfo.fare, popupInfo.decision,
                    "상세확인 탐색 최종 후보로 상단 팝업 선택 클릭 성공",
                    candidate.fingerprint
                )
                resetScanState("상단 팝업 후보 선택 완료")
                scheduleNextTick()
            } else {
                resetScanState("상단 팝업 후보 클릭 실패")
                scheduleNextTick()
            }
            return
        }

        val cards = mutableListOf<AccessibilityNodeInfo>()
        findCallCards(root, cards)

        var matchedCard: AccessibilityNodeInfo? = null
        var matchedInfo: CallInfo? = null

        for (card in cards) {
            val info = analyzeLowerCallCard(card) ?: continue

            if (createFingerprint(info) == candidate.fingerprint) {
                matchedCard = card
                matchedInfo = info
                break
            }
        }

        if (matchedCard == null || matchedInfo == null) {
            Log.w(
                TAG_ACTION,
                "최고 금액 콜을 현재 화면에서 찾지 못했습니다. " +
                        "오수락 방지를 위해 새로고침 5회부터 다시 시작합니다."
            )

            refreshCount = 0
            resetScanState("최종 후보 카드 미발견")
            scheduleNextTick()
            return
        }

        val currentInfo = matchedInfo
        val currentFare = currentInfo.fare

        if (
            !currentInfo.decision.startsWith("수락 후보") ||
            currentFare == null ||
            currentFare != candidate.fare
        ) {
            Log.w(
                TAG_ACTION,
                "최종 후보 재검사 실패: " +
                        "판정=${currentInfo.decision}, " +
                        "현재금액=$currentFare, 저장금액=${candidate.fare}"
            )

            refreshCount = 0
            resetScanState("최종 후보 조건 또는 금액 변경")
            scheduleNextTick()
            return
        }

        val waypointPriorityEnabled = getSharedPreferences("DaeriSettings", MODE_PRIVATE)
            .getBoolean(PREF_WAYPOINT_PRIORITY, true)
        appendAutomationReport(
            "CANDIDATE_SELECTED",
            currentInfo.origin,
            currentInfo.destination,
            currentFare,
            currentInfo.decision,
            "상세확인 전체 탐색 최종 선택. 기존 우선순위 적용: " +
                "경유우선=${waypointPriorityEnabled}, " +
                "목적지 우선순위 점수=${getDestinationPriority(currentInfo.destination)}, " +
                "금액=${currentFare}원, 누적 후보수=${scanCandidates.size}",
            candidate.fingerprint
        )

        val card = matchedCard

        if (!card.isClickable || !card.isEnabled) {
            Log.w(TAG_ACTION, "최종 후보 카드 클릭 불가")

            refreshCount = 0
            resetScanState("최종 후보 클릭 불가")
            scheduleNextTick()
            return
        }

        val clicked = card.performAction(
            AccessibilityNodeInfo.ACTION_CLICK
        )

        if (clicked) {
            Log.d(
                TAG_ACTION,
                "최고 금액 콜 선택 성공: " +
                        "${currentInfo.origin} → ${currentInfo.destination}, " +
                        "${currentFare}원"
            )

            pendingAutoAccept = true
            pendingSince = System.currentTimeMillis()
            pendingDetailEntryAtElapsedMs = SystemClock.elapsedRealtime()
            pendingDetailAddressReadCostMs = 0L
            pendingDetailAddressCapturedAtElapsedMs = 0L
            pendingDetailDecisionCompletedAtElapsedMs = 0L
            pendingDetailAddressCaptured = false
            pendingDetailAddressAttempts = 0
            pendingDetailOrigin = ""
            pendingDetailDestination = ""
            pendingActualOrigin = currentOrigin
            pendingCallOrigin = currentInfo.origin
            pendingCallDestination = currentInfo.destination
            pendingCallFare = currentFare
            pendingCallFingerprint = createFingerprint(currentInfo)
            pendingCallInfo = currentInfo
            pendingDetailFinalDecisionPassed = false

            resetScanState("최고 금액 콜 선택 완료")
            scheduleNextTick()
        } else {
            Log.w(TAG_ACTION, "최고 금액 콜 선택 실패")

            refreshCount = 0
            resetScanState("최고 금액 콜 클릭 실패")
            scheduleNextTick()
        }
    }

    // --------------------------------------------------
    // 목록 스크롤
    // --------------------------------------------------

    private fun swipeCallList(forward: Boolean) {
        if (!automationEnabled || scanGestureInProgress) return

        val metrics = resources.displayMetrics
        val width = metrics.widthPixels.toFloat()
        val height = metrics.heightPixels.toFloat()

        val x = width * 0.50f

        val startY: Float
        val endY: Float

        if (forward) {
            startY = height * 0.76f
            endY = height * 0.30f
        } else {
            startY = height * 0.30f
            endY = height * 0.76f
        }

        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }

        val gesture = GestureDescription.Builder()
            .addStroke(
                GestureDescription.StrokeDescription(
                    path,
                    0L,
                    SCAN_SWIPE_DURATION
                )
            )
            .build()

        scanGestureInProgress = true

        Log.d(
            TAG_ACTION,
            "목록 ${if (forward) "아래쪽 탐색" else "위쪽 복귀"} 스크롤 시작: " +
                    "X=$x, 시작Y=$startY, 종료Y=$endY"
        )

        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(
                    gestureDescription: GestureDescription?
                ) {
                    scanGestureInProgress = false

                    if (!automationEnabled) {
                        resetScanState("스크롤 완료 전 자동화 OFF")
                        return
                    }

                    if (
                        scanPhase == ScanPhase.RETURN &&
                        scanReturnRemaining > 0 &&
                        !forward
                    ) {
                        scanReturnRemaining--
                    }

                    Log.d(TAG_ACTION, "목록 스크롤 동작 완료")

                    scheduleScanTick(SCAN_SETTLE_DELAY)
                }

                override fun onCancelled(
                    gestureDescription: GestureDescription?
                ) {
                    scanGestureInProgress = false

                    Log.w(TAG_ACTION, "목록 스크롤 동작 취소")

                    if (automationEnabled) {
                        scheduleScanTick(250L)
                    }
                }
            },
            handler
        )

        if (!dispatched) {
            scanGestureInProgress = false
            Log.e(TAG_ACTION, "목록 스크롤 명령 전달 실패")

            if (automationEnabled) {
                scheduleScanTick(300L)
            }
        }
    }

    // --------------------------------------------------
    // 새로고침
    // --------------------------------------------------

    private fun refreshCallList() {
        if (!automationEnabled || refreshGestureInProgress) return

        if (!isAutoRefreshEnabled()) {
            scheduleNextTick()
            return
        }

        val root = rootInActiveWindow

        if (root == null || root.packageName?.toString() != TARGET_PACKAGE) {
            scheduleNextTick()
            return
        }

        val refreshText = findTextNode(root, "새로고침")

        if (refreshText != null) {
            val bounds = Rect()
            refreshText.getBoundsInScreen(bounds)

            if (bounds.width() > 0 && bounds.height() > 0) {
                performRealTouch(
                    bounds.centerX().toFloat(),
                    bounds.centerY().toFloat()
                )
            } else {
                Log.w(TAG_ACTION, "새로고침 좌표가 올바르지 않습니다.")
                scheduleNextTick()
            }
        } else {
            Log.w(TAG_ACTION, "새로고침 텍스트를 찾지 못했습니다.")
            scheduleNextTick()
        }
    }

    private fun performRealTouch(x: Float, y: Float) {
        if (!automationEnabled || !isAutoRefreshEnabled() || refreshGestureInProgress) return

        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 100L))
            .build()

        refreshGestureInProgress = true
        Log.d(TAG_ACTION, "새로고침 터치 명령 전달 시도: X=$x, Y=$y")

        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(
                    gestureDescription: GestureDescription?
                ) {
                    refreshGestureInProgress = false

                    if (!automationEnabled) return

                    Log.d(TAG_ACTION, "새로고침 터치 완료")
                    scheduleNextTick()
                }

                override fun onCancelled(
                    gestureDescription: GestureDescription?
                ) {
                    refreshGestureInProgress = false
                    Log.w(TAG_ACTION, "새로고침 터치 취소")

                    if (automationEnabled) {
                        // 실패한 터치는 횟수에 포함하지 않음
                        scheduleNextTick()
                    }
                }
            },
            handler
        )

        if (dispatched) {
            Log.d(TAG_ACTION, "터치 명령 전달 성공")
        } else {
            refreshGestureInProgress = false
            Log.e(TAG_ACTION, "터치 명령 전달 실패")

            // 실패한 터치는 횟수에 포함하지 않음
            scheduleNextTick()
        }
    }

    // --------------------------------------------------
    // 빠른 다음 탐색 예약
    // --------------------------------------------------

    private fun scheduleScanTick(delay: Long) {
        handler.removeCallbacks(automationRunnable)

        if (!automationEnabled) {
            automationScheduled = false
            return
        }

        automationScheduled = true
        handler.postDelayed(automationRunnable, delay)
    }

    private fun scheduleNextTick() {
        // 상세확인 모드를 제거했으므로 즉시처리 주기만 사용한다.
        val delayMs = 150L

        handler.removeCallbacks(automationRunnable)

        if (!automationEnabled) {
            automationScheduled = false
            return
        }

        automationScheduled = true

        handler.postDelayed(automationRunnable, delayMs)
    }

    // --------------------------------------------------
    // 화면 텍스트 / 버튼 탐색
    // --------------------------------------------------

    private fun findTextNode(
        root: AccessibilityNodeInfo,
        target: String
    ): AccessibilityNodeInfo? {
        val text = root.text?.toString().orEmpty()
        val description = root.contentDescription?.toString().orEmpty()

        if (text.contains(target) || description.contains(target)) return root

        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findTextNode(child, target)
            if (found != null) return found
        }

        return null
    }

    private fun findClickableAncestor(
        node: AccessibilityNodeInfo,
        root: AccessibilityNodeInfo,
        maxWidthRatio: Float
    ): AccessibilityNodeInfo? {
        val rootBounds = Rect()
        root.getBoundsInScreen(rootBounds)

        var parent = node.parent
        var depth = 0

        while (parent != null && depth < 5) {
            val bounds = Rect()
            parent.getBoundsInScreen(bounds)

            val widthRatio = bounds.width().toFloat() /
                    rootBounds.width().coerceAtLeast(1)

            if (
                parent.isClickable &&
                parent.isEnabled &&
                parent.actionList.any {
                    it.id == AccessibilityNodeInfo.ACTION_CLICK
                } &&
                widthRatio <= maxWidthRatio
            ) {
                return parent
            }

            parent = parent.parent
            depth++
        }

        return null
    }

    private fun logButtonNodes(root: AccessibilityNodeInfo) {
        val targets = listOf("새로고침", "수락", "닫기")
        val dump = StringBuilder()

        fun search(node: AccessibilityNodeInfo, depth: Int) {
            val text = node.text?.toString().orEmpty()
            val description = node.contentDescription?.toString().orEmpty()

            if (targets.any { text.contains(it) || description.contains(it) }) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)

                dump.append(
                    """
                    버튼 후보 발견
                    TEXT=[$text]
                    DESC=[$description]
                    CLASS=[${node.className}]
                    CLICKABLE=[${node.isClickable}]
                    ENABLED=[${node.isEnabled}]
                    ACTIONS=[${node.actionList}]
                    BOUNDS=[$bounds]
                    DEPTH=[$depth]

                    """.trimIndent()
                ).append('\n')

                var parent = node.parent
                var parentDepth = 1

                while (parent != null && parentDepth <= 4) {
                    val parentBounds = Rect()
                    parent.getBoundsInScreen(parentBounds)

                    dump.append(
                        """
                        부모 노드 $parentDepth
                        CLASS=[${parent.className}]
                        TEXT=[${parent.text}]
                        CLICKABLE=[${parent.isClickable}]
                        ENABLED=[${parent.isEnabled}]
                        ACTIONS=[${parent.actionList}]
                        BOUNDS=[$parentBounds]

                        """.trimIndent()
                    ).append('\n')

                    parent = parent.parent
                    parentDepth++
                }
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                search(child, depth + 1)
            }
        }

        search(root, 0)

        val currentDump = dump.toString()

        if (currentDump.isNotBlank() && currentDump != lastButtonDump) {
            lastButtonDump = currentDump

            currentDump.lines().forEach {
                if (it.isNotBlank()) Log.d("BUTTON_DEBUG", it)
            }
        }
    }

    // --------------------------------------------------
    // 콜 카드 탐색
    // --------------------------------------------------

    private fun findCallCards(
        node: AccessibilityNodeInfo,
        result: MutableList<AccessibilityNodeInfo>
    ) {
        val items = mutableListOf<TextItem>()
        collectTextItems(node, items)

        val isCallCard = hasFare(items) && hasDistance(items) && items.size >= 4

        if (!isCallCard) {
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                findCallCards(child, result)
            }
            return
        }

        val childCards = mutableListOf<AccessibilityNodeInfo>()

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findCallCards(child, childCards)
        }

        if (childCards.isEmpty()) {
            // 예약콜은 카드에 "57분 후"처럼 출발까지 남은 시간이 표시된다.
            // 일반 콜의 운행 소요시간("11분")과 구분해 예약콜만 자동화 검사에서 제외한다.
            val isReservationCall = items.any { item ->
                Regex("\\d+\\s*분\\s*후").containsMatchIn(item.text)
            }
            if (!isReservationCall) {
                result.add(node)
            }
        } else {
            result.addAll(childCards)
        }
    }

    // --------------------------------------------------
    // 목적지 블랙리스트 불러오기
    // --------------------------------------------------

    private fun normalizeBlacklistText(text: String): String {
        return text
            .replace('\u00A0', ' ')
            .replace(" ", "")
            .trim()
    }

    private fun getDestinationBlacklist(): List<String> =
        decisionSettings.destinationBlacklist

    // --------------------------------------------------
    // 출발지별 KM 허용 거리
    // --------------------------------------------------

    private fun normalizeOriginText(text: String): String {
        return text
            .replace('\u00A0', ' ')
            .replace(" ", "")
            .trim()
    }

    private fun getOriginDistanceRules(): List<OriginDistanceRule> =
        decisionSettings.originDistanceRules

    private fun getAllowedDistanceKm(
        origin: String,
        rules: List<OriginDistanceRule> = getOriginDistanceRules()
    ): Double {
        val normalizedOrigin = normalizeOriginText(origin)

        val matchedSpecificRule = if (normalizedOrigin.isNotBlank()) {
            rules
                .filter { rule ->
                    rule.origin.isNotBlank() &&
                            normalizedOrigin.contains(rule.origin)
                }
                .maxByOrNull { it.origin.length }
        } else {
            null
        }

        val defaultRule = rules.lastOrNull {
            it.origin.isBlank()
        }

        val selectedRule = matchedSpecificRule ?: defaultRule
        val allowedDistance = selectedRule?.distanceKm
            ?: DEFAULT_ORIGIN_DISTANCE

        val settingSource = when {
            matchedSpecificRule != null ->
                "특정 출발지 설정 [${matchedSpecificRule.origin}]"

            defaultRule != null ->
                "공란 출발지 공통 설정"

            else ->
                "앱 기본값"
        }

        val message =
            "출발지 KM 기준: " +
                    "현재출발지=${normalizedOrigin.ifBlank { "확인 안 됨" }}, " +
                    "설정방식=$settingSource, " +
                    "허용거리=${allowedDistance}km"

        if (message != lastOriginDistanceLog) {
            lastOriginDistanceLog = message
            Log.d(TAG_RESULT, message)
        }

        return allowedDistance
    }

    private fun parseDistanceKm(distance: String): Double? {
        return Regex(
            """(\d+(?:\.\d+)?)\s*km""",
            RegexOption.IGNORE_CASE
        )
            .find(distance.trim())
            ?.groupValues
            ?.get(1)
            ?.toDoubleOrNull()
    }

    // --------------------------------------------------
    // 출발지 / 목적지 금액 규칙 불러오기
    // --------------------------------------------------

    private fun getLongDistanceRules(): List<LongDistanceRule> =
        decisionSettings.longDistanceRules

    // 설정 변경 시에만 저장소를 읽고 JSON을 해석한다.
    // 완성된 불변 설정 묶음을 한 번에 교체해 판정 중 설정이 섞이지 않게 한다.
    private fun refreshDecisionSettings() {
        val preferences = registeredPreferences
            ?: getSharedPreferences("DaeriSettings", MODE_PRIVATE)

        val longDistanceRules = mutableListOf<LongDistanceRule>()
        val savedRules = preferences.getString("longDistanceRules", "[]") ?: "[]"
        try {
            val array = JSONArray(savedRules)
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val origin = item.optString("origin", "")
                    .trim().replace(" ", "").replace('\u00A0', ' ')
                val destination = item.optString("destination", "")
                    .trim().replace(" ", "").replace('\u00A0', ' ')
                val price = item.optString("price").toIntOrNull()
                val enabled = item.optBoolean("enabled", true)
                val priority = item.optInt("priority", 2).let {
                    if (it == 1 || it == 2) it else 2
                }
                if (enabled && price != null && price >= 0) {
                    longDistanceRules.add(
                        LongDistanceRule(origin, destination, price, priority)
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG_RESULT, "출발지/도착지 설정 읽기 실패", e)
        }

        val blacklist = mutableListOf<String>()
        val blacklistEnabled = preferences.getBoolean(PREF_BLACKLIST_ENABLED, true)
        val savedBlacklist = preferences.getString(PREF_BLACKLIST, "[]") ?: "[]"
        if (blacklistEnabled) {
            try {
                val array = JSONArray(savedBlacklist)
                for (i in 0 until array.length()) {
                    val word = normalizeBlacklistText(array.optString(i, ""))
                    if (word.isNotBlank()) blacklist.add(word)
                }
            } catch (e: Exception) {
                Log.e(TAG_RESULT, "목적지 블랙리스트 읽기 실패", e)
            }
        }

        val originDistanceRules = mutableListOf<OriginDistanceRule>()
        val savedDistances = preferences.getString(PREF_ORIGIN_DISTANCES, "[]") ?: "[]"
        if (savedDistances != lastOriginDistanceSettingsLog) {
            lastOriginDistanceSettingsLog = savedDistances
            Log.d(TAG_RESULT, "출발지 거리 원본 설정값: $savedDistances")
        }
        try {
            val array = JSONArray(savedDistances)
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val origin = normalizeOriginText(item.optString("origin", ""))
                val distanceValue = item.optString("distance", "")
                    .replace("km", "", ignoreCase = true)
                    .trim()
                    .toDoubleOrNull()
                if (distanceValue != null && distanceValue >= 0) {
                    originDistanceRules.add(OriginDistanceRule(origin, distanceValue))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG_RESULT, "출발지별 KM 설정 읽기 실패", e)
        }

        val waypointMinPrice = preferences.getString("waypointMinPrice", "0")
            ?.toIntOrNull()?.coerceAtLeast(0) ?: 0

        decisionSettings = DecisionSettings(
            longDistanceRules = longDistanceRules.toList(),
            destinationBlacklist = blacklist.distinct(),
            originDistanceRules = originDistanceRules.toList(),
            excludeAffiliate = preferences.getBoolean("excludeAffiliate", true),
            recommendedFareEnabled = preferences.getBoolean(PREF_RECOMMENDED_FARE, false),
            waypointMinPrice = waypointMinPrice
        )

        Log.d(
            TAG_RESULT,
            "콜 판정 설정 메모리 갱신 완료: 규칙=${longDistanceRules.size}, " +
                "블랙리스트=${blacklist.distinct().size}, 거리규칙=${originDistanceRules.size}"
        )
    }

    // --------------------------------------------------
    // 콜 조건 분석 및 판정
    // --------------------------------------------------

    // --------------------------------------------------
    // 자동화 판정 보고서
    //  - 동일 콜은 상단/하단 출처와 관계없이 한 번만 기록한다.
    //  - 출발지/목적지/금액이 같고 거리가 1km 이내로 차이나면 중복 처리한다.
    //  - 동일 콜 재노출은 기존 10분 반복 억제 시간을 유지한다.
    //  - 기록은 메모리에 모았다가 2초에 한 번 저장해 속도를 지킨다.
    // --------------------------------------------------

    private data class ReportMemo(val decision: String, val time: Long)

    private fun normalizedReportValue(value: String): String =
        value.lowercase(java.util.Locale.ROOT).replace(Regex("""[\s,，]"""), "")

    private val reportMemos = mutableMapOf<String, ReportMemo>()
    private var reportBuffer: MutableList<JSONObject>? = null
    private var lastWrittenReportJson = ""
    private var reportFlushScheduled = false
    private val reportFlushRunnable = Runnable { flushReports() }

    // 반복 기록을 줄여도 되는 단계 (판정 결과 기록)
    private val reportCollapseStages = setOf(
        "CALL_DECISION",
        "PARSE_INCOMPLETE",
        "LOWER_CARD_SCAN",
        "LOWER_CARD_ANALYSIS_NULL",
        "LOWER_CARD_NOT_ENABLED",
        "CANDIDATE_SELECTED",
        "CANDIDATE_NOT_SELECTED"
    )

    private val reportRepeatWindowMs = 10 * 60 * 1000L
    private val reportActionDedupMs = 5000L
    private val reportFlushDelayMs = 2000L
    private val reportMaxCount = 3000

    private fun loadReportBuffer(): MutableList<JSONObject> {
        reportBuffer?.let { return it }

        val list = mutableListOf<JSONObject>()

        try {
            val saved = getSharedPreferences("DaeriSettings", MODE_PRIVATE)
                .getString("automationReports", "[]") ?: "[]"

            lastWrittenReportJson = saved

            val array = JSONArray(saved)
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { list.add(it) }
            }
        } catch (e: Exception) {
            Log.e(TAG_RESULT, "자동화 보고서 불러오기 실패: ${e.message}")
        }

        reportBuffer = list
        return list
    }

    private fun flushReports() {
        reportFlushScheduled = false
        handler.removeCallbacks(reportFlushRunnable)

        val buffer = reportBuffer ?: return

        try {
            val array = JSONArray()
            buffer.forEach { array.put(it) }

            val json = array.toString()
            if (json == lastWrittenReportJson) return

            lastWrittenReportJson = json

            getSharedPreferences("DaeriSettings", MODE_PRIVATE)
                .edit()
                .putString("automationReports", json)
                .apply()
        } catch (e: Exception) {
            Log.e(TAG_RESULT, "자동화 보고서 저장 실패: ${e.message}")
        }
    }

    private fun scheduleReportFlush() {
        if (reportFlushScheduled) return

        reportFlushScheduled = true
        handler.postDelayed(reportFlushRunnable, reportFlushDelayMs)
    }

    /** 자동화 판정 보고서를 DaeriSettings에 보관한다. 콜 수집기 DB와 완전히 분리된다. */
    private fun appendAutomationReport(
        stage: String,
        origin: String = "",
        destination: String = "",
        fare: Int? = null,
        decision: String = "",
        detail: String = "",
        fingerprint: String = "",
        source: String = "",
        actualOrigin: String = currentOrigin,
        detailOrigin: String = "",
        detailDestination: String = ""
    ) {
        try {
            val now = System.currentTimeMillis()
            val collapse = stage in reportCollapseStages
            val repeatWindow =
                if (collapse) reportRepeatWindowMs else reportActionDedupMs
            val prefs = getSharedPreferences("DaeriSettings", MODE_PRIVATE)
            val strategy = prefs.getString("automationStrategy", "INSTANT") ?: "INSTANT"

            val effectiveSource = source.ifBlank {
                if (stage.startsWith("POPUP_")) "상단 팝업" else ""
            }

            // 같은 출처 안에서만 동일 콜 판정을 중복 제거한다.
            // 상단 팝업과 하단 콜카드는 각각 별도 기록으로 보존한다.
            // 거리만 1km 이내로 달라진 경우에도 같은 출처의 콜은 중복으로 본다.
            if (stage == "CALL_DECISION" && fingerprint.isNotBlank()) {
                val parts = fingerprint.split("|")
                val currentDistance = Regex("""(\d+(?:\.\d+)?)\s*km""", RegexOption.IGNORE_CASE)
                    .find(parts.lastOrNull().orEmpty())?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                fun normalized(value: String): String =
                    value.lowercase(java.util.Locale.ROOT).replace(Regex("""[\s,，]"""), "")

                val buffer = loadReportBuffer()
                val duplicate = buffer.asReversed().any { saved ->
                    if (saved.optString("stage") != "CALL_DECISION") return@any false
                    if (saved.optString("source") != effectiveSource) return@any false
                    val age = now - saved.optLong("time", 0L)
                    if (age < 0L || age >= reportRepeatWindowMs) return@any false
                    // origin은 콜 픽업 주소가 아니라 화면의 '내 위치'라 이동 중 바뀔 수 있다.
                    if (normalized(saved.optString("destination")) != normalized(destination)) return@any false
                    if (saved.optInt("fare", -1) != (fare ?: -1)) return@any false

                    val savedParts = saved.optString("fingerprint").split("|")
                    val savedDistance = Regex("""(\d+(?:\.\d+)?)\s*km""", RegexOption.IGNORE_CASE)
                        .find(savedParts.lastOrNull().orEmpty())?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                    if (currentDistance != null && savedDistance != null) {
                        kotlin.math.abs(currentDistance - savedDistance) <= 1.0
                    } else {
                        saved.optString("fingerprint") == fingerprint
                    }
                }
                if (duplicate) {
                    Log.d(TAG_RESULT, "동일 콜 판정보고서 중복 억제(상/하단 통합, 거리 1km 허용): ${origin} → ${destination}, ${fare ?: 0}원")
                    return
                }
            }

            val key = if (stage == "CALL_DECISION" && fingerprint.isNotBlank()) {
                val distanceKey = fingerprint.substringAfterLast("|")
                "CALL_DECISION|${effectiveSource}|${normalizedReportValue(origin)}|${normalizedReportValue(destination)}|${fare ?: -1}|${distanceKey}"
            } else {
                listOf(
                    stage, fingerprint, origin, destination, fare?.toString() ?: "",
                    decision, detail, strategy
                ).joinToString("|")
            }
            val memo = reportMemos[key]

            if (memo != null && now - memo.time < repeatWindow) return

            // 기억 목록이 너무 커지지 않게 오래된 것부터 정리
            if (reportMemos.size >= 3000) {
                reportMemos.entries.removeAll {
                    now - it.value.time > reportRepeatWindowMs
                }
                if (reportMemos.size >= 3000) reportMemos.clear()
            }

            reportMemos[key] = ReportMemo(decision, now)

            val item = JSONObject().apply {
                put("time", now)
                put("stage", stage)
                put("source", effectiveSource)
                put("origin", origin)
                put("destination", destination)
                put("actualOrigin", actualOrigin)
                put("detailOrigin", detailOrigin)
                put("detailDestination", detailDestination)
                if (fare != null) put("fare", fare) else put("fare", JSONObject.NULL)
                put("decision", decision)
                put("detail", detail)
                put("fingerprint", fingerprint)
                put("strategy", strategy)
            }

            val buffer = loadReportBuffer()
            buffer.add(item)

            // 현장 진단에 필요한 기록을 보존하되 저장공간 보호를 위해 최근 3,000건 유지
            while (buffer.size > reportMaxCount) buffer.removeAt(0)

            if (collapse) {
                scheduleReportFlush()
            } else {
                // 클릭 같은 행동 기록은 바로 저장
                flushReports()
            }
        } catch (e: Exception) {
            Log.e(TAG_RESULT, "자동화 보고서 저장 실패: ${e.message}")
        }
    }

    /** 목록에서는 등록 그룹에 해당하는지 확인하고 최종 조건은 상세페이지에서 판정한다. */
    private fun analyzeLowerCallCard(card: AccessibilityNodeInfo): CallInfo? {
        val info = analyzeCallInternal(
            card, allowEmbeddedPopupValues = false,
            source = "하단 콜카드 1차 진입 판정", entryOnly = true
        ) ?: return null
        return info.takeUnless { isRejectedDetailVersion(it) }
    }

    /** 상단 팝업도 목록과 동일하게 1차 진입 여부만 판정한다. */
    private fun analyzeTopPopup(popup: AccessibilityNodeInfo): CallInfo? {
        val info = analyzeCallInternal(
            popup, allowEmbeddedPopupValues = true,
            source = "상단 팝업 1차 진입 판정", entryOnly = true
        ) ?: return null
        return info
    }

    /** 두 화면 경로가 공유하는 최종 콜 조건 판정 엔진. */
    private fun analyzeCallInternal(
        card: AccessibilityNodeInfo,
        allowEmbeddedPopupValues: Boolean = false,
        source: String = "하단 콜카드",
        entryOnly: Boolean = false,
        baseInfo: CallInfo? = null,
        destinationOverride: String? = null
    ): CallInfo? {
        val items = mutableListOf<TextItem>()
        collectTextItems(card, items)

        val hasFareValue = baseInfo != null ||
            (if (allowEmbeddedPopupValues) hasPopupFare(items) else hasFare(items))
        val hasDistanceValue = baseInfo != null ||
            (if (allowEmbeddedPopupValues) hasPopupDistance(items) else hasDistance(items))
        if (!hasFareValue || !hasDistanceValue) {
            appendAutomationReport(
                stage = "PARSE_INCOMPLETE",
                origin = currentOrigin,
                decision = "콜 정보 인식 불완전",
                detail = "금액인식=$hasFareValue, 거리인식=$hasDistanceValue, 화면텍스트=${items.joinToString(" | ") { it.text }.take(700)}",
                source = source
            )
            return null
        }

        val allText = items.joinToString(" ") { it.text }

        // '콜밭도착'은 카드의 유형 표시이므로 콜 자체를 1차 분석에서 제외하지 않는다.

        val cardBounds = Rect()
        card.getBoundsInScreen(cardBounds)

        val isAffiliate = baseInfo?.isAffiliate ?: allText.contains("제휴")
        val hasWaypoint = baseInfo?.hasWaypoint ?: allText.contains("경유")
        val isRecommendedFare = baseInfo?.isRecommendedFare ?: allText.contains("추천가")

        val exactFareText = items.map { it.text.trim() }.firstOrNull {
            Regex("""^\d{1,3}(?:,\d{3})+(?:원)?$|^\d{4,}원?$""").matches(it)
        }
        val embeddedFareText = if (allowEmbeddedPopupValues) {
            items.firstNotNullOfOrNull { item ->
                Regex("""(?<!\d)(\d{1,3}(?:,\d{3})+|\d{4,})(?:원|P)?(?!\d)""")
                    .find(item.text.trim())?.groupValues?.get(1)
            }
        } else null
        val fareText = exactFareText ?: embeddedFareText

        val fare = baseInfo?.fare ?: fareText
            ?.replace(",", "")
            ?.replace("원", "")
            ?.toIntOrNull()

        val exactDistance = items.map { it.text.trim() }.firstOrNull {
            Regex("""^\d+(?:\.\d+)?\s?km$""", RegexOption.IGNORE_CASE).matches(it)
        }
        val embeddedDistance = if (allowEmbeddedPopupValues) {
            items.firstNotNullOfOrNull { item ->
                Regex("""(\d+(?:\.\d+)?\s?km)""", RegexOption.IGNORE_CASE)
                    .find(item.text.trim())?.groupValues?.get(1)?.replace(" ", "")
            }
        } else null
        val distance = baseInfo?.distance?.takeIf { it.isNotBlank() } ?: exactDistance ?: embeddedDistance.orEmpty()

        // 팝업의 '도착' 라벨 자체나 한 글자짜리 조각을 목적지로 오인하지 않는다.
        // 실제 목적지 값은 보통 도착 라벨 오른쪽 같은 행에 배치되므로 좌표 관계를 우선 사용한다.
        fun normalizedItemText(item: TextItem): String =
            item.text.replace('\u00A0', ' ').replace('\n', ' ').trim()

        fun isPopupMetaText(value: String): Boolean {
            return value.isBlank() ||
                value == "출발" || value == "도착" ||
                value == "출발지" || value == "도착지" ||
                value == "실제수익" ||
                Regex("""^\d+(?:\.\d+)?\s?km$""").matches(value) ||
                Regex("""^\d{1,3}(?:,\d{3})+(?:원|P)?$|^\d{4,}(?:원|P)?$""").matches(value) ||
                Regex("""^약?\s*\d+\s*분(?:운행)?$""").matches(value.replace(" ", "")) ||
                value.contains("제휴") || value.contains("경유") ||
                value.contains("추천가") || value.contains("콜밭도착") ||
                value.contains("실제수익") || value.contains("현금") ||
                value.contains("카드") || value.contains("확정")
        }

        val destinationLabel = items.firstOrNull { item ->
            normalizedItemText(item) == "도착" ||
                normalizedItemText(item) == "도착지"
        }

        val destinationByLabelPosition = destinationLabel?.let { label ->
            val labelBounds = label.bounds
            items.filter { item ->
                val value = normalizedItemText(item)
                val bounds = item.bounds
                val sameRow = kotlin.math.abs(bounds.centerY() - labelBounds.centerY()) <=
                    (labelBounds.height().coerceAtLeast(1) * 2)
                val toRight = bounds.centerX() > labelBounds.centerX()
                val plausibleLength = value.length >= 2
                sameRow && toRight && plausibleLength && !isPopupMetaText(value)
            }.maxByOrNull { normalizedItemText(it).length }
                ?.let { normalizedItemText(it) }
        }

        val locationCandidates = items.filter { item ->
            val centerX = item.bounds.centerX()
            val centerY = item.bounds.centerY()
            val inMiddleColumn =
                centerX > cardBounds.left + cardBounds.width() * 0.20 &&
                    centerX < cardBounds.left + cardBounds.width() * 0.90
            val inUpperArea =
                centerY < cardBounds.top + cardBounds.height() * 0.70
            val value = normalizedItemText(item)
            inMiddleColumn && inUpperArea && value.length >= 2 &&
                !isPopupMetaText(value)
        }.distinctBy { normalizedItemText(it) }

        val popupDestination = items.firstNotNullOfOrNull { item ->
            Regex("""도착\s*[:：]\s*(.+)""").find(normalizedItemText(item))
                ?.groupValues?.get(1)?.trim()?.takeIf { it.length >= 2 }
        }
        val parsedDestination = popupDestination
            ?: destinationByLabelPosition
            ?: locationCandidates.maxByOrNull { normalizedItemText(it).length }
                ?.let { normalizedItemText(it) }
                .orEmpty()
        val destination = destinationOverride?.takeIf { it.isNotBlank() }
            ?: baseInfo?.destination
            ?: parsedDestination

        val origin = baseInfo?.origin ?: currentOrigin
        val settings = decisionSettings

        val excludeAffiliate = settings.excludeAffiliate
        val recommendedFareEnabled = settings.recommendedFareEnabled
        val waypointMinPrice = settings.waypointMinPrice

        val allRules = settings.longDistanceRules

        val normalizedOrigin = origin
            .replace(" ", "")
            .replace('\u00A0', ' ')
            .trim()

        val normalizedDestination = normalizeBlacklistText(destination)

        val allowedDistanceKm = getAllowedDistanceKm(origin, settings.originDistanceRules)
        val actualDistanceKm = parseDistanceKm(distance)

        val isDistanceExceeded = actualDistanceKm != null &&
                actualDistanceKm > allowedDistanceKm

        val matchedBlacklistWord = settings.destinationBlacklist
            .firstOrNull { word ->
                normalizedDestination.contains(word)
            }

        val originSpecificRules = allRules.filter {
            it.origin.isNotBlank() &&
                    normalizedOrigin.isNotBlank() &&
                    normalizedOrigin.contains(it.origin)
        }

        val defaultRules = allRules.filter { it.origin.isBlank() }

        fun destinationKeywords(value: String): List<String> {
            return value
                .split(',', '，')
                .map { normalizeBlacklistText(it) }
                .filter { it.isNotBlank() }
        }

        // 천안·아산 주소의 행정구역 요소만 추출한다.
        // 건물명은 이 목록에 넣지 않으므로 '아산탕정대광로제비앙아파트'의 '아산'은
        // 기본그룹 행정구역 매칭에 영향을 주지 않는다.
        fun administrativeDestinationKeywords(value: String): List<String> {
            val parts = value
                .replace('\u00A0', ' ')
                .trim()
                .split(Regex("""\s+"""))
                .filter { it.isNotBlank() }
            if (parts.isEmpty()) return emptyList()

            val compact = parts.map { normalizeBlacklistText(it) }
            val cityIndex = compact.indexOfFirst {
                it == "천안" || it == "천안시" || it == "아산" || it == "아산시"
            }
            if (cityIndex < 0) return emptyList()

            val city = compact[cityIndex]
            val isCheonan = city.startsWith("천안")
            val result = mutableListOf<String>()

            if (isCheonan) {
                result += listOf("천안", "천안시")
            } else {
                result += listOf("아산", "아산시")
            }

            var nextIndex = cityIndex + 1
            if (isCheonan && nextIndex < compact.size &&
                (compact[nextIndex] == "서북구" || compact[nextIndex] == "동남구")
            ) {
                result += compact[nextIndex]
                nextIndex++
            }

            val localUnits = if (isCheonan) {
                setOf(
                    "성환읍", "성거읍", "직산읍", "목천읍",
                    "입장면", "풍세면", "광덕면", "북면", "성남면", "수신면",
                    "병천면", "동면",
                    "중앙동", "문성동", "원성1동", "원성2동",
                    "성정1동", "성정2동", "봉명동", "쌍용1동", "쌍용2동", "쌍용3동",
                    "백석동", "불당1동", "불당2동", "일봉동", "신방동", "청룡동",
                    "신안동", "부성1동", "부성2동",
                    "쌍용동", "불당동", "두정동", "성정동", "차암동", "업성동",
                    "성성동", "백석동", "신당동", "부대동", "직산읍", "성거읍",
                    "청당동", "청수동", "구성동", "원성동", "다가동", "봉명동",
                    "신방동", "용곡동", "일봉동", "삼룡동", "구룡동", "청룡동",
                    "안서동", "유량동", "문화동", "대흥동", "오룡동", "영성동",
                    "사직동", "성황동", "신부동", "와촌동"
                )
            } else {
                setOf(
                    "염치읍", "배방읍", "송악면", "탕정면", "음봉면", "둔포면",
                    "영인면", "인주면", "선장면", "도고면", "신창면",
                    "온양1동", "온양2동", "온양3동", "온양4동", "온양5동", "온양6동",
                    "온천동", "모종동", "권곡동", "용화동", "풍기동", "배미동",
                    "실옥동", "방축동", "득산동", "점양동", "읍내동", "좌부동",
                    "장존동", "법곡동", "신인동", "초사동", "남동", "기산동", "신동"
                )
            }

            val localIndex = (nextIndex until compact.size).firstOrNull {
                compact[it] in localUnits
            }
            if (localIndex != null) {
                result += compact[localIndex]
                // 읍·면 안에 주소에 명시된 리 또는 도로명이 있으면 개별 요소로 인식한다.
                // 아파트명은 '아파트' 등 건물 표기로 끝나므로 이 단계에서 행정구역으로 취급하지 않는다.
                for (part in compact.drop(localIndex + 1)) {
                    if (part.endsWith("리") || part.endsWith("로") || part.endsWith("길")) {
                        result += part
                    }
                }
            } else {
                // 시·구 다음에 바로 도로명/리 주소가 오는 형태도 처리한다.
                for (part in compact.drop(nextIndex)) {
                    if (part.endsWith("리") || part.endsWith("로") || part.endsWith("길")) {
                        result += part
                    }
                }
            }

            return result.distinct()
        }

        val administrativeDestinationParts =
            administrativeDestinationKeywords(destination)

        // 1차에서는 블랙리스트와 제휴콜 제외만 적용한다.
        // 그 외 일반 콜은 목적지 그룹/금액/거리와 관계없이 모두 상세페이지로 진입시킨다.
        // 상세주소를 확보한 뒤 2차에서 그룹·최소금액·거리 등 전체 조건을 최종 판정한다.
        if (entryOnly) {
            val entryDecision = when {
                matchedBlacklistWord != null ->
                    "제외: 목적지 블랙리스트 ($matchedBlacklistWord)"
                isAffiliate && excludeAffiliate ->
                    "제외: 제휴 콜 (1차 상세 진입 차단)"
                else ->
                    "수락 후보: 일반 콜 상세 확인"
            }

            Log.d(
                TAG_RESULT,
                "[1차 진입 게이트] 출처=$source, 목적지=$destination, 결과=$entryDecision"
            )

            return CallInfo(
                origin = origin,
                destination = destination,
                fare = fare,
                isAffiliate = isAffiliate,
                hasWaypoint = hasWaypoint,
                isRecommendedFare = isRecommendedFare,
                distance = distance,
                decision = entryDecision
            )
        }

        fun selectRule(rules: List<LongDistanceRule>): RuleSelection {
            val specificMatches = rules.mapNotNull { rule ->
                if (rule.destination.isBlank()) return@mapNotNull null

                val ruleKeywords = destinationKeywords(rule.destination)
                val matchedKeyword = ruleKeywords
                    .filter { keyword ->
                        if (rule.priority == 1) {
                            administrativeDestinationParts.any { part -> part.contains(keyword) }
                        } else {
                            normalizedDestination.contains(keyword)
                        }
                    }
                    .maxByOrNull { keyword ->
                        if (rule.priority == 1) {
                            administrativeDestinationParts.indexOfLast { it.contains(keyword) }
                        } else {
                            normalizedDestination.lastIndexOf(keyword) + keyword.length
                        }
                    }
                    ?: return@mapNotNull null

                val matchedKeywordEnd = if (rule.priority == 1) {
                    administrativeDestinationParts.indexOfLast { it.contains(matchedKeyword) }
                } else {
                    normalizedDestination.lastIndexOf(matchedKeyword) + matchedKeyword.length
                }

                Triple(rule, matchedKeywordEnd, matchedKeyword.length)
            }

            // 2번 개별 규칙이 여러 줄 동시에 맞으면 임의로 금액을 고르지 않는다.
            val individualMatches = specificMatches.filter { it.first.priority == 2 }
            if (individualMatches.size > 1) {
                val names = individualMatches.joinToString(", ") { it.first.destination }
                return RuleSelection(
                    priority = 2,
                    conflict = "개별 규칙 중복: $names"
                )
            }
            if (individualMatches.size == 1) {
                return RuleSelection(
                    rule = individualMatches.first().first,
                    priority = 2
                )
            }

            // 1번 기본 규칙끼리 겹치면 주소에서 더 구체적인 키워드를 적용한다.
            val basicMatches = specificMatches.filter { it.first.priority == 1 }
            if (basicMatches.isNotEmpty()) {
                // 주소는 보통 넓은 지역에서 세부 지역 순서로 적히므로,
                // 가장 뒤에서 끝나는 키워드를 더 구체적인 기본 규칙으로 본다.
                val latestMatchEnd = basicMatches.maxOf { it.second }
                val latestMatches = basicMatches.filter { it.second == latestMatchEnd }
                val longestKeyword = latestMatches.maxOf { it.third }
                val mostSpecific = latestMatches.filter { it.third == longestKeyword }

                if (mostSpecific.size > 1) {
                    val names = mostSpecific.joinToString(", ") { it.first.destination }
                    return RuleSelection(
                        priority = 1,
                        conflict = "기본 규칙 중복: $names"
                    )
                }

                return RuleSelection(
                    rule = mostSpecific.first().first,
                    priority = 1
                )
            }

            // 목적지 공란 규칙은 구체적인 목적지 규칙이 없을 때만 안전망으로 사용한다.
            // 공란 규칙끼리는 개별(priority=2)을 기본(priority=1)보다 우선한다.
            val fallback = rules.firstOrNull {
                it.destination.isBlank() && it.priority == 2
            } ?: rules.firstOrNull {
                it.destination.isBlank() && it.priority == 1
            }
            return RuleSelection(
                rule = fallback,
                priority = 0
            )
        }

        val specificOriginSelection = selectRule(originSpecificRules)
        val defaultSelection = selectRule(defaultRules)

        // 분류 2는 출발지 공통/전용 여부와 관계없이 분류 1보다 먼저 적용한다.
        // 같은 분류라면 기존처럼 현재 출발지 전용 규칙을 우선한다.
        val selectedRule = when {
            specificOriginSelection.priority == 2 &&
                    (specificOriginSelection.rule != null || specificOriginSelection.conflict != null) ->
                specificOriginSelection

            defaultSelection.priority == 2 &&
                    (defaultSelection.rule != null || defaultSelection.conflict != null) ->
                defaultSelection

            specificOriginSelection.priority == 1 &&
                    (specificOriginSelection.rule != null || specificOriginSelection.conflict != null) ->
                specificOriginSelection

            defaultSelection.priority == 1 &&
                    (defaultSelection.rule != null || defaultSelection.conflict != null) ->
                defaultSelection

            specificOriginSelection.rule != null && defaultSelection.rule != null -> {
                // 목적지 지정 규칙이 하나도 없을 때 공란 규칙끼리는
                // 개별그룹(priority=2)을 기본그룹(priority=1)보다 우선한다.
                if (specificOriginSelection.rule.priority >= defaultSelection.rule.priority) {
                    specificOriginSelection
                } else {
                    defaultSelection
                }
            }

            specificOriginSelection.rule != null ->
                specificOriginSelection

            else -> defaultSelection
        }

        val specificOriginRule = specificOriginSelection.rule
        val defaultRule = defaultSelection.rule
        val matchedRule = selectedRule.rule
        val ruleConflict = selectedRule.conflict

        // 특정 목적지 규칙이 선택된 경우 공란 목적지 규칙으로 그 최소금액을 우회할 수 없다.
        // 예: 기본그룹 '도고 4만원'이 선택됐다면 개별그룹 공란 2만원은 추가 통과 조건이 아니다.
        // 특정 목적지 규칙이 선택되지 않은 경우에만 공란 규칙을 기본 안전망으로 적용한다.
        val blankRuleForAmount = if (matchedRule != null && matchedRule.destination.isNotBlank()) {
            null
        } else {
            val originBlankRule = originSpecificRules
                .filter { it.destination.isBlank() }
                .maxByOrNull { it.priority }
            val defaultBlankRule = defaultRules
                .filter { it.destination.isBlank() }
                .maxByOrNull { it.priority }

            when {
                originBlankRule == null -> defaultBlankRule
                defaultBlankRule == null -> originBlankRule
                originBlankRule.priority >= defaultBlankRule.priority -> originBlankRule
                else -> defaultBlankRule
            }
        }

        // 목적지 입력란에 저장된 금액을 그대로 실제 최소 수락 금액으로 사용한다.
        val adjustedMinPrice = matchedRule?.minPrice
        val blankRuleFareMet = blankRuleForAmount != null &&
                fare != null && fare >= blankRuleForAmount.minPrice
        val lowestApplicableMinPrice = listOfNotNull(
            adjustedMinPrice,
            blankRuleForAmount?.minPrice
        ).minOrNull()

        val ruleDiagnostic =
            "규칙 진단: 경유=$hasWaypoint, " +
                    "경유최소금액=${waypointMinPrice}원, " +
                    "현재출발지=$normalizedOrigin, " +
                    "목적지=$normalizedDestination, " +
                    "출발지규칙=${specificOriginRule?.origin}/${specificOriginRule?.destination}/${specificOriginRule?.minPrice}, " +
                    "공통규칙=${defaultRule?.origin}/${defaultRule?.destination}/${defaultRule?.minPrice}, " +
                    "최종선택=${matchedRule?.origin}/${matchedRule?.destination}, " +
                    "분류=${matchedRule?.priority ?: "없음"}, " +
                    "충돌=${ruleConflict ?: "없음"}, " +
                    "목적지최소금액=${adjustedMinPrice ?: "없음"}원, " +
                    "공란추가규칙=${blankRuleForAmount?.minPrice ?: "없음"}원"

        val ruleDiagnosticKey = listOf(
            normalizedOrigin,
            normalizedDestination,
            distance.replace(" ", ""),
            isAffiliate.toString(),
            hasWaypoint.toString(),
            isRecommendedFare.toString()
        ).joinToString("|")

        if (lastRuleDiagnosticByCall[ruleDiagnosticKey] != ruleDiagnostic) {
            if (lastRuleDiagnosticByCall.size >= 500) {
                lastRuleDiagnosticByCall.clear()
            }

            lastRuleDiagnosticByCall[ruleDiagnosticKey] = ruleDiagnostic

            Log.d(TAG_RESULT, ruleDiagnostic)
        }

        val hasAnyDestinationMatch = allRules.any { rule ->
            rule.destination.isBlank() ||
                    destinationKeywords(rule.destination).any { keyword ->
                        if (rule.priority == 1) {
                            administrativeDestinationParts.any { part -> part.contains(keyword) }
                        } else {
                            normalizedDestination.contains(keyword)
                        }
                    }
        }

        // 이 지점은 entryOnly가 아닌 상세 2차 최종 판정 전용이다.
        val decision = when {
            actualDistanceKm == null ->
                "제외: 콜 거리 확인 실패"

            isDistanceExceeded ->
                "제외: 출발지 허용 거리 초과 " +
                        "(${actualDistanceKm}km / 기준 ${allowedDistanceKm}km)"

            matchedBlacklistWord != null ->
                "제외: 목적지 블랙리스트 ($matchedBlacklistWord)"

            isAffiliate && excludeAffiliate ->
                "제외: 제휴 콜"

            hasWaypoint && fare == null ->
                "제외: 경유 콜 금액 확인 실패"

            hasWaypoint && fare!! >= waypointMinPrice ->
                "수락 후보: 경유 콜 최소 금액 충족"

            hasWaypoint ->
                "제외: 경유 콜 최소 금액 미달 (기준 ${"%,d".format(waypointMinPrice)}원)"

            ruleConflict != null ->
                "제외: 목적지 규칙 충돌 ($ruleConflict)"

            matchedRule == null && !hasAnyDestinationMatch ->
                "제외: 목적지 조건 불일치"

            normalizedOrigin.isBlank() &&
                    originSpecificRules.isNotEmpty() &&
                    defaultRule == null ->
                "제외: 현재 출발지 확인 중"

            matchedRule == null ->
                "제외: 출발지 조건 불일치"

            fare == null ->
                "제외: 금액 확인 실패"

            isRecommendedFare && recommendedFareEnabled ->
                "수락 후보: 추천가 적용 (최소 금액 제한 해제)"

            (adjustedMinPrice != null && fare >= adjustedMinPrice) || blankRuleFareMet ->
                if (blankRuleFareMet && (adjustedMinPrice == null || fare < adjustedMinPrice)) {
                    "수락 후보: 공란 목적지 추가 최소 금액 조건 충족"
                } else {
                    "수락 후보: 출발지/도착지 및 최소 금액 조건 충족"
                }

            else ->
                "제외: 최소 금액 미달 (적용 기준 ${"%,d원".format(lowestApplicableMinPrice ?: matchedRule.minPrice)}원)"
        }

        appendAutomationReport(
            stage = "CALL_DECISION",
            origin = origin,
            destination = destination,
            fare = fare,
            decision = decision,
            detail = buildString {
                append("거리=$distance, 제휴=$isAffiliate, 경유=$hasWaypoint, 추천가=$isRecommendedFare; ")
                append("블랙리스트=${matchedBlacklistWord ?: "없음"}; ")
                append("출발지일치=${specificOriginRule?.origin}/${specificOriginRule?.destination}/${specificOriginRule?.minPrice}; ")
                append("공통일치=${defaultRule?.origin}/${defaultRule?.destination}/${defaultRule?.minPrice}; ")
                append("최종규칙=${matchedRule?.origin}/${matchedRule?.destination}; ")
                append("최종분류=${matchedRule?.priority ?: "없음"}; ")
                append("규칙충돌=${ruleConflict ?: "없음"}; ")
                append("목적지최소=${adjustedMinPrice ?: "없음"}; ")
                append("공란추가규칙=${blankRuleForAmount?.minPrice ?: "없음"}; ")
                append("공란금액충족=$blankRuleFareMet; ")
                append("허용거리=${allowedDistanceKm}km; 실제거리=${actualDistanceKm}km; ")
                append("발견유형=$source")
            },
            fingerprint = listOf(normalizedOrigin, normalizedDestination, fare ?: -1, distance).joinToString("|"),
            source = source,
            actualOrigin = currentOrigin
        )

        return CallInfo(
            origin = origin,
            destination = destination,
            fare = fare,
            isAffiliate = isAffiliate,
            hasWaypoint = hasWaypoint,
            isRecommendedFare = isRecommendedFare,
            distance = distance,
            decision = decision
        )
    }

    // --------------------------------------------------
    // 콜 중복 확인
    // --------------------------------------------------

    private fun detailDecisionVersionKey(info: CallInfo): String =
        createFingerprint(info) + "|fare=" + (info.fare ?: -1)

    private fun isRejectedDetailVersion(info: CallInfo): Boolean =
        detailDecisionVersionKey(info) in rejectedDetailVersions

    private fun createFingerprint(info: CallInfo): String {
        val origin = info.origin.replace(" ", "").trim()
        val destination = info.destination
            .replace(" ", "")
            .replace('\u00A0', ' ')
            .trim()

        return listOf(
            origin,
            destination,
            info.distance.replace(" ", ""),
            info.isAffiliate.toString(),
            info.hasWaypoint.toString(),
            info.isRecommendedFare.toString()
        ).joinToString("|")
    }

    private fun formatResult(info: CallInfo, number: Int): String {
        return """
            콜 $number
            출발지: ${info.origin.ifBlank { "내 위치 확인 중" }}
            도착지: ${info.destination.ifBlank { "도착지 정보 없음" }}
            금액: ${info.fare?.let { "%,d원".format(it) } ?: "확인 실패"}
            거리: ${info.distance.ifBlank { "확인 실패" }}
            제휴: ${if (info.isAffiliate) "있음" else "없음"}
            경유: ${if (info.hasWaypoint) "있음" else "없음"}
            추천가: ${if (info.isRecommendedFare) "있음" else "없음"}
            판정: ${info.decision}
        """.trimIndent()
    }

    // --------------------------------------------------
    // 콜 카드 금액 / 거리 확인
    // --------------------------------------------------

    private fun hasFare(items: List<TextItem>): Boolean {
        return items.any {
            Regex("""^\d{1,3}(?:,\d{3})+(?:원|P)?$|^\d{4,}(?:원|P)?$""", RegexOption.IGNORE_CASE)
                .matches(it.text.trim())
        }
    }

    private fun hasDistance(items: List<TextItem>): Boolean {
        return items.any {
            Regex("""^\d+(?:\.\d+)?\s?km$""").matches(it.text.trim())
        }
    }

    // 상단 팝업에서 실제 관찰된 결합 텍스트(예: '구성동 1.4km', '카드 | 확정 | 20,800원') 대응.
    // 일반 하단 콜카드의 hasFare/hasDistance 판정은 변경하지 않는다.
    private fun hasPopupFare(items: List<TextItem>): Boolean {
        return hasFare(items) || items.any { item ->
            Regex("""(?<!\d)(?:\d{1,3}(?:,\d{3})+|\d{4,})(?:원|P)?(?!\d)""")
                .containsMatchIn(item.text.trim())
        }
    }

    private fun hasPopupDistance(items: List<TextItem>): Boolean {
        return hasDistance(items) || items.any { item ->
            Regex("""\d+(?:\.\d+)?\s?km""", RegexOption.IGNORE_CASE)
                .containsMatchIn(item.text.trim())
        }
    }

    private fun collectTextItems(
        node: AccessibilityNodeInfo,
        result: MutableList<TextItem>
    ) {
        val text = node.text?.toString()?.trim().orEmpty()
        val description = node.contentDescription?.toString()?.trim().orEmpty()

        val bounds = Rect()
        node.getBoundsInScreen(bounds)

        if (text.isNotBlank()) result.add(TextItem(text, Rect(bounds)))
        if (description.isNotBlank() && description != text) {
            result.add(TextItem(description, Rect(bounds)))
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectTextItems(child, result)
        }
    }

    // --------------------------------------------------
    // 접근성 화면 구조 로그
    // --------------------------------------------------

    private fun readNodeTree(
        node: AccessibilityNodeInfo,
        builder: StringBuilder,
        depth: Int,
        onNodeRead: () -> Unit
    ) {
        onNodeRead()

        val indent = "  ".repeat(depth)
        val className = node.className?.toString() ?: ""
        val viewId = node.viewIdResourceName ?: ""
        val text = node.text?.toString() ?: ""
        val description = node.contentDescription?.toString() ?: ""

        val rect = Rect()
        node.getBoundsInScreen(rect)

        builder.append(
            "$indent CLASS=[$className] ID=[$viewId] " +
                    "TEXT=[$text] DESC=[$description] " +
                    "BOUNDS=[$rect] CLICKABLE=[${node.isClickable}] " +
                    "ENABLED=[${node.isEnabled}] ACTIONS=[${node.actionList}]\n"
        )

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            readNodeTree(child, builder, depth + 1, onNodeRead)
        }
    }

    // --------------------------------------------------
    // 서비스 종료
    // --------------------------------------------------

    override fun onInterrupt() {
        handler.removeCallbacks(automationRunnable)
        handler.removeCallbacks(settingsRefreshRunnable)

        automationScheduled = false
        refreshGestureInProgress = false
        refreshCount = 0
        pendingAutoAccept = false
        pendingSince = 0L
        popupActionInProgress = false
        popupCloseGestureInProgress = false

        resetScanState("접근성 서비스 중단")
        flushReports()

        hideExitTargetOverlay()
        Log.d("DaeriManager", "접근성 서비스 중단")
    }

    override fun onDestroy() {
        handler.removeCallbacks(automationRunnable)
        handler.removeCallbacks(settingsRefreshRunnable)

        registeredPreferences?.unregisterOnSharedPreferenceChangeListener(
            preferenceChangeListener
        )
        registeredPreferences = null

        automationScheduled = false
        refreshGestureInProgress = false
        refreshCount = 0
        pendingAutoAccept = false
        pendingSince = 0L
        popupActionInProgress = false

        resetScanState("서비스 종료")
        flushReports()

        hideExitTargetOverlay()
        removeStopOverlay()

        super.onDestroy()
    }
}
