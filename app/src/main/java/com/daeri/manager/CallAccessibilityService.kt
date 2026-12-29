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
        private const val PREF_ORIGIN_EXCLUSIONS = "originExclusionAreas"
        private const val PREF_AUTO_REFRESH_ENABLED = "autoRefreshEnabled"
        private const val PREF_SHORT_TIME_ENABLED = "shortTimeHoneyEnabled"
        private const val PREF_SHORT_TIME_MINUTES = "shortTimeHoneyMinutes"
        private const val PREF_SHORT_TIME_FARE = "shortTimeHoneyFare"
        private const val DEFAULT_ORIGIN_DISTANCE = 3.0


        private const val REQUIRED_REFRESH_COUNT = 5
    }

    private data class TextItem(val text: String, val bounds: Rect)

    // 자동수락에서 감지한 상단 팝업도 콜수집기와 같은 DB에 기록한다.
    private val popupDiagnosticsDatabase by lazy { CollectorDatabase(this) }

    private data class AutomationCandidate(
        val node: AccessibilityNodeInfo,
        val info: CallInfo,
        val fare: Int,
        val fingerprint: String
    )

    private data class CallInfo(
        val origin: String,
        val destination: String,
        val fare: Int?,
        val isAffiliate: Boolean,
        val hasWaypoint: Boolean,
        val isRecommendedFare: Boolean,
        val distance: String,
        val decision: String,
        val customerOrigin: String = "",
        val durationMinutes: Int? = null,
        val isShortTimeHoney: Boolean = false
    )

    private data class ProcessedCallIdentity(
        val customerOrigin: String,
        val destination: String,
        val fare: Int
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
        val originExclusionAreas: List<String> = emptyList(),
        val excludeAffiliate: Boolean = true,
        val recommendedFareEnabled: Boolean = false,
        val waypointMinPrice: Int = 0
    )

    @Volatile
    private var decisionSettings = DecisionSettings()

    private val handler = Handler(Looper.getMainLooper())

    private var lastTreeDump = ""
    private var lastButtonDump = ""
    private var lastOriginDistanceLog = ""
    private var lastOriginDistanceSettingsLog = ""
    // 상단 팝업과 하단 콜카드의 고객 출발지 추출 진단은 동일 화면에서 반복 기록하지 않는다.
    private val callOriginExtractionLogs = mutableSetOf<String>()

    private val lastRuleDiagnosticByCall = mutableMapOf<String, String>()

    private var currentOrigin = ""
    private var automationScheduled = false
    private var pendingAutoAccept = false
    // 수락 버튼 클릭 직후 서버 응답 토스트를 기다리는 동안 중복 클릭을 막는다.
    private var awaitingAcceptResult = false
    private var acceptResultWaitStartedAt = 0L
    private val acceptResultWaitTimeoutMs = 2500L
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
    private var pendingCallSource = ""
    private var pendingCallDestination = ""
    private var pendingCallFare: Int? = null
    private var pendingCallFingerprint = ""
    private var pendingCallInfo: CallInfo? = null
    private var pendingDetailFinalDecisionPassed = false
    private val rejectedDetailVersions = mutableListOf<CallInfo>()
    private var refreshGestureInProgress = false
    private var automationEnabled = false

    // 새로고침 완료 횟수
    private var refreshCount = 0

    private var permanentlyClosed = false

    private var stopOverlay: TextView? = null
    private var stopOverlayParams: WindowManager.LayoutParams? = null
    private var refreshOverlay: TextView? = null
    private var refreshOverlayParams: WindowManager.LayoutParams? = null
    private var shortTimeHoneyOverlay: TextView? = null
    private var shortTimeHoneyOverlayParams: WindowManager.LayoutParams? = null
    private var exitTargetOverlay: TextView? = null
    private var exitTargetParams: WindowManager.LayoutParams? = null

    private var touchStartRawX = 0f
    private var touchStartRawY = 0f
    private var touchStartButtonX = 0
    private var touchStartButtonY = 0
    private var overlayDragging = false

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
    // 고객 출발지+목적지+금액이 같은 콜은 한 자동화 세션에서 상세 진입을 한 번만 허용한다.
    private val processedCallIdentities = mutableListOf<ProcessedCallIdentity>()
    // 상세 재진입 원인 추적용 순번. 실제 상세 진입/중복 기준 등록 때만 증가한다.
    private var duplicateTraceSequence = 0L
    private val duplicateGuardBlockedTraceKeys = mutableSetOf<String>()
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



    // --------------------------------------------------
    // 설정 변경 감지 및 기존 콜 재판정
    // --------------------------------------------------

    private var registeredPreferences: SharedPreferences? = null

    private val settingsRefreshRunnable = Runnable {
        refreshDecisionSettings()
        lastOriginDistanceLog = ""
        lastOriginDistanceSettingsLog = ""
        lastRuleDiagnosticByCall.clear()

        refreshCount = 0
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
        awaitingAcceptResult = false
        acceptResultWaitStartedAt = 0L
        pendingSince = 0L
        refreshGestureInProgress = false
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

        // 카카오 앱 토스트는 화면 트리와 별도 접근성 이벤트로 전달될 수 있다.
        // 수락 버튼 클릭 직후에도 자동화를 유지한 채 결과 토스트를 먼저 확인한다.
        if (automationEnabled && event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val toastText = readToastText(event)
            if (toastText.isNotBlank()) {
                val unavailableToast = detectUnavailableCallToast(event)
                val successToast = detectSuccessfulCallToast(event)
                val toastResult = when {
                    unavailableToast != null -> "수락 실패/콜 사용 불가"
                    successToast != null -> "수락 성공"
                    else -> "결과 미분류"
                }
                appendAutomationReport(
                    stage = "TOAST_DETECTED",
                    origin = pendingCallOrigin,
                    destination = pendingCallDestination,
                    fare = pendingCallFare,
                    decision = toastResult,
                    detail = "토스트 원문=$toastText; 감지 단계=${if (awaitingAcceptResult) "수락 버튼 클릭 후 결과 대기" else if (pendingAutoAccept) "상세 진입/판정 중" else "자동화 실행 중"}",
                    fingerprint = pendingCallFingerprint,
                    source = pendingCallSource,
                    actualOrigin = pendingActualOrigin,
                    detailOrigin = pendingDetailOrigin,
                    detailDestination = pendingDetailDestination
                )
                if (awaitingAcceptResult) {
                    when {
                        unavailableToast != null -> {
                            handleUnavailableCallNotice(unavailableToast)
                            return
                        }
                        successToast != null -> {
                            appendAutomationReport(
                                stage = "ACCEPT_CONFIRMED_TOAST",
                                origin = pendingCallOrigin,
                                destination = pendingCallDestination,
                                fare = pendingCallFare,
                                decision = "수락 성공 확인",
                                detail = "수락 버튼 클릭 후 성공 토스트 확인: $successToast",
                                fingerprint = pendingCallFingerprint,
                                source = pendingCallSource,
                                actualOrigin = pendingActualOrigin,
                                detailOrigin = pendingDetailOrigin,
                                detailDestination = pendingDetailDestination
                            )
                            stopAutomationAfterAcceptance("성공 토스트 확인: $successToast")
                            return
                        }
                    }
                } else if (pendingAutoAccept && unavailableToast != null) {
                    handleUnavailableCallNotice(unavailableToast)
                    return
                }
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
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            // 두 상태 문구 중 더 넓은 쪽을 기준으로 버튼 너비를 고정한다.
            val labelPaint = android.text.TextPaint(paint)
            minWidth = maxOf(
                labelPaint.measureText("■  자동화 정지"),
                labelPaint.measureText("▶  다시 시작")
            ).toInt() + paddingLeft + paddingRight + 2
            isClickable = true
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
            createShortTimeHoneyOverlay(savedX, savedY)
            Log.d(TAG_ACTION, "자동 새로고침 플로팅 버튼 표시")
        } catch (e: Exception) {
            Log.e(TAG_ACTION, "자동 새로고침 플로팅 버튼 표시 실패", e)
        }
    }

    private fun isShortTimeHoneyEnabled(): Boolean =
        getSharedPreferences("DaeriSettings", MODE_PRIVATE)
            .getBoolean(PREF_SHORT_TIME_ENABLED, false)

    private fun createShortTimeHoneyOverlay(savedX: Int, savedY: Int) {
        if (shortTimeHoneyOverlay != null || permanentlyClosed) return
        val button = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(24, 8, 24, 8)
            gravity = Gravity.CENTER
            isClickable = true
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            elevation = 10f
            setOnClickListener { toggleShortTimeHoney() }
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
            shortTimeHoneyOverlay = button
            shortTimeHoneyOverlayParams = params
            button.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                updateRefreshOverlayPosition()
            }
            updateShortTimeHoneyOverlay()
            updateRefreshOverlayPosition()
        } catch (e: Exception) {
            Log.e(TAG_ACTION, "단시간 꿀카드 플로팅 버튼 표시 실패", e)
        }
    }

    private fun toggleShortTimeHoney() {
        val next = !isShortTimeHoneyEnabled()
        getSharedPreferences("DaeriSettings", MODE_PRIVATE)
            .edit().putBoolean(PREF_SHORT_TIME_ENABLED, next).apply()
        updateShortTimeHoneyOverlay()
        Log.w(TAG_ACTION, "단시간 꿀카드 " + if (next) "ON" else "OFF")
    }

    private fun updateShortTimeHoneyOverlay() {
        shortTimeHoneyOverlay?.post {
            val button = shortTimeHoneyOverlay ?: return@post
            val enabled = isShortTimeHoneyEnabled()
            button.text = if (enabled) "O" else "X"
            button.background = GradientDrawable().apply {
                setColor(if (enabled) Color.rgb(35, 145, 90) else Color.rgb(95, 95, 100))
                cornerRadius = 14f * resources.displayMetrics.density
                setStroke(2, if (enabled) Color.rgb(120, 225, 175) else Color.rgb(175, 175, 180))
            }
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
                button.text = "새로고침"
                button.background = GradientDrawable().apply {
                    setColor(Color.rgb(35, 115, 85))
                    cornerRadius = 40f
                    setStroke(2, Color.rgb(115, 210, 170))
                }
            } else {
                button.text = "새로고침"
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
        val gapBetweenButtons = (6 * resources.displayMetrics.density).toInt()
        val refreshWidth = if (refreshButton.width > 0) refreshButton.width else {
            refreshButton.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(
                    0, android.view.View.MeasureSpec.UNSPECIFIED
                ),
                android.view.View.MeasureSpec.makeMeasureSpec(
                    0, android.view.View.MeasureSpec.UNSPECIFIED
                )
            )
            refreshButton.measuredWidth
        }
        val honeyButton = shortTimeHoneyOverlay
        val honeyParams = shortTimeHoneyOverlayParams
        val honeyWidth = if (honeyButton == null) 0 else {
            if (honeyButton.width > 0) honeyButton.width else {
                honeyButton.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(
                        0, android.view.View.MeasureSpec.UNSPECIFIED
                    ),
                    android.view.View.MeasureSpec.makeMeasureSpec(
                        0, android.view.View.MeasureSpec.UNSPECIFIED
                    )
                )
                honeyButton.measuredWidth
            }
        }
        // 두 버튼 묶음의 왼쪽 끝을 '다시 시작' 버튼의 왼쪽 끝에 맞춘다.
        // Gravity.END 기준이므로 refreshParams.x를 보정해 빈 공간 없이 정렬한다.
        // 새로고침과 O/X를 합친 전체 너비를 위쪽 버튼 너비와 동일하게 맞춘다.
        val lowerLineWidth = (stopButton.width - honeyWidth - gapBetweenButtons).coerceAtLeast(refreshWidth)
        val newX = (stopParams.x + honeyWidth + gapBetweenButtons).coerceAtLeast(0)
        val newY = stopParams.y + stopHeight + gap
        val sizeChanged = refreshParams.width != lowerLineWidth
        val positionChanged = refreshParams.x != newX || refreshParams.y != newY
        refreshParams.width = lowerLineWidth
        refreshParams.x = newX
        refreshParams.y = newY
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            if (positionChanged || sizeChanged) wm.updateViewLayout(refreshButton, refreshParams)
            if (honeyButton != null && honeyParams != null) {
                // Gravity.END에서 더 작은 x가 화면 오른쪽이므로 O/X를 새로고침 오른쪽에 둔다.
                val honeyX = (refreshParams.x - honeyWidth - gapBetweenButtons).coerceAtLeast(0)
                val honeyY = refreshParams.y
                if (honeyParams.x != honeyX || honeyParams.y != honeyY) {
                    honeyParams.x = honeyX
                    honeyParams.y = honeyY
                    wm.updateViewLayout(honeyButton, honeyParams)
                }
            }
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
            awaitingAcceptResult = false
            acceptResultWaitStartedAt = 0L
            pendingSince = 0L
            refreshGestureInProgress = false

            Log.w(TAG_ACTION, "사용자가 긴급 정지를 실행했습니다.")
        } else {
            getSharedPreferences("DaeriSettings", MODE_PRIVATE)
                .edit()
                .putBoolean("automationEnabled", true)
                .apply()

            automationEnabled = true
            automationSessionDecisionKeys.clear()
            rejectedDetailVersions.clear()
            refreshCount = 0
            pendingAutoAccept = false
            pendingSince = 0L
            refreshGestureInProgress = false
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

        shortTimeHoneyOverlay?.let { button ->
            try {
                wm.removeViewImmediate(button)
            } catch (e: Exception) {
                Log.e(TAG_ACTION, "단시간 꿀카드 플로팅 버튼 제거 실패", e)
            }
        }
        shortTimeHoneyOverlay = null
        shortTimeHoneyOverlayParams = null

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

    // 토스트 원문을 한 줄로 모아 자동화 보고서에 남긴다.
    private fun readToastText(event: AccessibilityEvent): String {
        return buildString {
            event.text.forEach { append(it).append(' ') }
            event.contentDescription?.toString()?.let { append(it).append(' ') }
        }.replace('\u00A0', ' ').replace(Regex("\\s+"), " ").trim()
    }

    // 다른 기사가 먼저 배정했거나 콜이 취소된 경우의 실패 토스트.
    private fun detectUnavailableCallToast(event: AccessibilityEvent): String? {
        if (event.eventType != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) return null
        val normalized = readToastText(event).filterNot { it.isWhitespace() }
        return when {
            normalized.contains("배정완료된콜입니다") -> "배정 완료된 콜입니다"
            normalized.contains("이미배정된콜입니다") -> "이미 배정된 콜입니다"
            normalized.contains("취소된콜입니다") -> "취소된 콜입니다"
            normalized.contains("취소되었습니다") -> "취소되었습니다"
            normalized.contains("이미배정되었습니다") -> "이미 배정되었습니다"
            else -> null
        }
    }

    // 실제 배정/수락 성공을 알리는 토스트는 실패 안내와 분리한다.
    private fun detectSuccessfulCallToast(event: AccessibilityEvent): String? {
        if (event.eventType != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) return null
        val normalized = readToastText(event).filterNot { it.isWhitespace() }
        return when {
            normalized.contains("배정완료되었습니다") -> "배정 완료되었습니다"
            normalized.contains("배정되었습니다") -> "배정되었습니다"
            normalized.contains("수락되었습니다") -> "수락되었습니다"
            normalized.contains("콜이배정되었습니다") -> "콜이 배정되었습니다"
            else -> null
        }
    }

    // 사용 불가 안내를 받으면 현재 상세 처리만 폐기하고 다음 콜 탐색으로 복귀한다.
    private fun handleUnavailableCallNotice(unavailableNotice: String) {
        val info = pendingCallInfo
        if (info != null) {
            if (rejectedDetailVersions.size >= 500) rejectedDetailVersions.clear()
            rejectedDetailVersions.add(info)
        }

        val wasAcceptAttempted = awaitingAcceptResult
        Log.i(TAG_ACTION, "콜 사용 불가 토스트 감지: $unavailableNotice; 수락 버튼 클릭 여부=$wasAcceptAttempted. 다음 콜 탐색으로 복귀합니다.")
        appendAutomationReport(
            stage = if (wasAcceptAttempted) "ACCEPT_REJECTED_TOAST" else "DETAIL_CALL_UNAVAILABLE",
            origin = pendingCallOrigin,
            destination = pendingCallDestination,
            fare = pendingCallFare,
            decision = "제외: $unavailableNotice",
            detail = if (wasAcceptAttempted) {
                "수락 버튼 클릭 후 실패 토스트 확인. 수락 실패로 처리하고 자동화를 계속 실행"
            } else {
                "상세 진입/판정 중 콜이 이미 배정되었거나 취소됨. 해당 콜을 건너뛰고 다음 콜 탐색"
            },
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
        pendingCallSource = ""
        pendingCallDestination = ""
        pendingCallFare = null
        pendingCallFingerprint = ""
        pendingCallInfo = null
        pendingDetailFinalDecisionPassed = false
        awaitingAcceptResult = false
        acceptResultWaitStartedAt = 0L
        acceptSearchStartedAtElapsedMs = 0L
        acceptButtonFoundAtElapsedMs = 0L
        activeCallDetectedAtElapsedMs = 0L
        popupActionInProgress = false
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
            normalized.contains("취소되었습니다") -> "취소되었습니다"
            normalized.contains("이미배정되었습니다") -> "이미 배정되었습니다"
            else -> null
        }
    }

    private fun automationTick() {
        automationScheduled = false

        if (!automationEnabled) {
            return
        }

        // 수락 버튼 클릭 후에는 화면이 전환되거나 root가 잠시 비어도 결과 토스트 대기시간을 계산한다.
        if (awaitingAcceptResult) {
            val waitedMs = SystemClock.elapsedRealtime() - acceptResultWaitStartedAt
            if (waitedMs >= acceptResultWaitTimeoutMs) {
                appendAutomationReport(
                    stage = "ACCEPT_RESULT_UNCONFIRMED",
                    origin = pendingCallOrigin,
                    destination = pendingCallDestination,
                    fare = pendingCallFare,
                    decision = "수락 결과 토스트 미확인",
                    detail = "수락 버튼 클릭 후 ${waitedMs}ms 동안 성공/실패 토스트가 감지되지 않음. 클릭 명령 성공만 확인되어 자동화를 정지",
                    fingerprint = pendingCallFingerprint,
                    source = pendingCallSource,
                    actualOrigin = pendingActualOrigin,
                    detailOrigin = pendingDetailOrigin,
                    detailDestination = pendingDetailDestination
                )
                stopAutomationAfterAcceptance("결과 토스트 미확인")
            } else {
                scheduleNextTick()
            }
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

            // 목록 화면의 '출발지/도착지' 헤더를 상세주소로 오인하지 않도록
            // 실제 상세화면의 수락 버튼이 확인된 뒤에만 주소를 읽고 2차 판정한다.
            if (!isDetailScreen(root)) {
                if (now - pendingSince > 15000L) {
                    appendAutomationReport(
                        stage = "DETAIL_ENTRY_TIMEOUT",
                        origin = pendingCallOrigin,
                        destination = pendingCallDestination,
                        fare = pendingCallFare,
                        decision = "제외: 상세화면 진입 확인 실패",
                        detail = "콜카드 클릭 후 15초 동안 상세화면의 수락 버튼을 확인하지 못함. 목록 화면에서 뒤로가기를 실행하지 않고 탐색으로 복귀",
                        fingerprint = pendingCallFingerprint,
                        source = pendingCallSource,
                        actualOrigin = pendingActualOrigin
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
                    pendingCallSource = ""
                    pendingCallDestination = ""
                    pendingCallFare = null
                    pendingCallFingerprint = ""
                    pendingCallInfo = null
                    pendingDetailEntryAtElapsedMs = 0L
                    pendingDetailAddressReadCostMs = 0L
                    pendingDetailAddressCapturedAtElapsedMs = 0L
                    pendingDetailDecisionCompletedAtElapsedMs = 0L
                    acceptSearchStartedAtElapsedMs = 0L
                    acceptButtonFoundAtElapsedMs = 0L
                    popupActionInProgress = false
                }
                scheduleNextTick()
                return
            }

            // 상세화면에 실제 진입한 시점에 콜 식별값을 먼저 등록해
            // 2차 판정 중 화면이 갱신되더라도 같은 콜을 다시 누르지 않게 한다.
            val entryInfo = pendingCallInfo
            if (entryInfo != null &&
                createProcessedCallIdentity(entryInfo) != null &&
                !isProcessedCallDuplicate(entryInfo)
            ) {
                rememberProcessedCall(entryInfo)
            }

            if (now - pendingSince > 15000L) {
                Log.w(TAG_ACTION, "상세 화면 처리 시간 초과. 수락하지 않고 상세 화면을 닫습니다.")
                if (!pendingDetailFinalDecisionPassed) {
                    appendAutomationReport(
                        stage = "DETAIL_SECOND_STAGE_FINAL",
                        origin = pendingCallOrigin,
                        destination = pendingDetailDestination.ifBlank { pendingCallDestination },
                        fare = pendingCallFare,
                        decision = "제외: 상세 처리 시간 초과",
                        detail = "상세 화면에서 2차 판정 완료 전 처리 시간 초과",
                        fingerprint = pendingCallFingerprint,
                        source = pendingCallSource,
                        actualOrigin = pendingActualOrigin,
                        detailOrigin = pendingDetailOrigin,
                        detailDestination = pendingDetailDestination
                    )
                }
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

                // 목록 카드에서 고객 출발지를 얻지 못한 경우 상세 출발지를 대체값으로 사용해
                // 상세주소 추출이 완료되는 즉시 동일 콜을 중복 목록에 등록한다.
                val identityInfo = pendingCallInfo
                if (identityInfo != null &&
                    createProcessedCallIdentity(identityInfo, pendingDetailOrigin) != null &&
                    !isProcessedCallDuplicate(identityInfo, pendingDetailOrigin)
                ) {
                    rememberProcessedCall(identityInfo, pendingDetailOrigin)
                }

                // 출발지와 목적지를 모두 읽은 경우에만 주소 추출 완료로 처리한다.
                if (pendingDetailOrigin.isNotBlank() && pendingDetailDestination.isNotBlank()) {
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
                    val missing = buildList {
                        if (pendingDetailOrigin.isBlank()) add("출발지")
                        if (pendingDetailDestination.isBlank()) add("목적지")
                    }.joinToString(" 및 ")
                    Log.w(TAG_ACTION, "[상세주소] $missing 주소 추출 실패. 수락하지 않고 닫습니다.")
                    appendAutomationReport(
                        stage = "DETAIL_SECOND_STAGE_FINAL",
                        origin = pendingCallOrigin,
                        destination = pendingDetailDestination.ifBlank { pendingCallDestination },
                        fare = pendingCallFare,
                        decision = "제외: 상세주소 추출 실패",
                        detail = "2차 상세주소 확인 실패: $missing 주소 추출 실패",
                        fingerprint = pendingCallFingerprint,
                        source = pendingCallSource,
                        actualOrigin = pendingActualOrigin,
                        detailOrigin = pendingDetailOrigin,
                        detailDestination = pendingDetailDestination
                    )
                    closeRejectedDetail(root, "상세 $missing 주소 추출 실패")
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
                    appendAutomationReport(
                        stage = "DETAIL_SECOND_STAGE_FINAL",
                        origin = pendingCallOrigin,
                        destination = pendingDetailDestination.ifBlank { pendingCallDestination },
                        fare = pendingCallFare,
                        decision = "제외: 상세 원본 콜 정보 없음",
                        detail = "상세 화면 2차 판정에 필요한 원본 콜 정보가 없음",
                        fingerprint = pendingCallFingerprint,
                        source = pendingCallSource,
                        actualOrigin = pendingActualOrigin,
                        detailOrigin = pendingDetailOrigin,
                        detailDestination = pendingDetailDestination
                    )
                    closeRejectedDetail(root, "상세 2차 판정에 필요한 원본 콜 정보 없음")
                    return
                }

                val finalInfo = analyzeCallInternal(
                    root,
                    allowEmbeddedPopupValues = true,
                    source = pendingCallSource.ifBlank { "하단 일반 콜카드" },
                    baseInfo = baseInfo,
                    destinationOverride = pendingDetailDestination,
                    finalStage = true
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
                    // 거절 버전은 목록의 오래된 값이 아니라 상세 화면에서 다시 읽은 값으로 저장한다.
                    if (finalInfo != null) {
                        rememberProcessedCall(finalInfo, pendingDetailOrigin)
                        pendingCallInfo = finalInfo
                        pendingCallFare = finalInfo.fare
                        pendingCallOrigin = finalInfo.origin
                        pendingCallDestination = finalInfo.destination
                    } else {
                        val traceId = ++duplicateTraceSequence
                        appendAutomationReport(
                            stage = "DUPLICATE_GUARD_REGISTER_FAILED",
                            origin = pendingCallOrigin,
                            destination = pendingDetailDestination.ifBlank { pendingCallDestination },
                            fare = pendingCallFare,
                            decision = "2차 판정 정보가 없어 중복 기준 미등록",
                            detail = "추적번호=$traceId; 출처=${pendingCallSource.ifBlank { "미확인" }}; 2차 판정 결과가 null이라 rememberProcessedCall 호출 불가; 고객출발지 후보=${pendingDetailOrigin.ifBlank { "비어 있음" }}; 목적지=${pendingDetailDestination.ifBlank { "비어 있음" }}; 금액=${pendingCallFare ?: "없음"}; 저장된 중복 기준 수=${processedCallIdentities.size}",
                            fingerprint = pendingCallFingerprint,
                            source = pendingCallSource,
                            actualOrigin = pendingActualOrigin,
                            detailOrigin = pendingDetailOrigin,
                            detailDestination = pendingDetailDestination
                        )
                    }
                    val reason = finalInfo?.decision ?: "상세 콜 정보 분석 실패"
                    if (finalInfo == null) {
                        appendAutomationReport(
                            stage = "DETAIL_SECOND_STAGE_FINAL",
                            origin = pendingCallOrigin,
                            destination = pendingDetailDestination.ifBlank { pendingCallDestination },
                            fare = pendingCallFare,
                            decision = "제외: 상세 콜 정보 분석 실패",
                            detail = "상세주소 기준 2차 최종 판정 중 콜 정보 분석 실패",
                            fingerprint = pendingCallFingerprint,
                            source = pendingCallSource,
                            actualOrigin = pendingActualOrigin,
                            detailOrigin = pendingDetailOrigin,
                            detailDestination = pendingDetailDestination
                        )
                    }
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

                rememberProcessedCall(finalInfo, pendingDetailOrigin)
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
                    appendAutomationReport("ACCEPT_CLICKED", detail = "상세 화면 수락 버튼 ACTION_CLICK 성공. 서버 결과 토스트 확인 대기 시작")
                    awaitingAcceptResult = true
                    acceptResultWaitStartedAt = SystemClock.elapsedRealtime()
                    scheduleNextTick()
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

        if (refreshGestureInProgress) {
            scheduleNextTick()
            return
        }

        // 기존 5회 새로고침 및 왕복 전체 스캔을 제거하고 매 주기 현재 화면을 바로 판정한다.
        forceInstantStrategyPreference()
        val cards = mutableListOf<AccessibilityNodeInfo>()
        findCallCards(root, cards)

        val candidates = mutableListOf<AutomationCandidate>()

        for (card in cards) {
            // 같은 카드라도 매 스캔마다 현재 접근성 트리의 값을 다시 읽는다.
            // 콜 정보가 갱신됐는데 이전 캐시 결과 때문에 재분석을 건너뛰는 일을 방지한다.
            val detectedAtElapsedMs = SystemClock.elapsedRealtime()
            val info = analyzeLowerCallCard(card) ?: continue
            val fingerprint = createFingerprint(info)
            if (isProcessedCallDuplicate(info)) {
                Log.d(
                    TAG_RESULT,
                    "동일 콜 중복 진입 차단: 고객출발지=${info.customerOrigin}, 목적지=${info.destination}, 금액=${info.fare}원"
                )
                val blockedIdentity = createProcessedCallIdentity(info)
                val blockedKey = blockedIdentity?.let { "${it.customerOrigin}|${it.destination}|${it.fare}" }
                if (blockedKey != null && duplicateGuardBlockedTraceKeys.add(blockedKey)) {
                    if (duplicateGuardBlockedTraceKeys.size > 1000) duplicateGuardBlockedTraceKeys.clear()
                    appendAutomationReport(
                        stage = "DUPLICATE_GUARD_BLOCKED",
                        origin = info.origin,
                        destination = info.destination,
                        fare = info.fare,
                        decision = "기존 중복 기준과 일치하여 상세 진입 차단",
                        detail = "고객출발지=${blockedIdentity.customerOrigin}; 목적지=${blockedIdentity.destination}; 금액=${blockedIdentity.fare}; 저장된 중복 기준 수=${processedCallIdentities.size}",
                        fingerprint = fingerprint,
                        source = "하단 일반 콜카드",
                        actualOrigin = currentOrigin
                    )
                }
                continue
            }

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
                    detail = "매크로 실행 중 콜 분석. 운행시간=" +
                        (info.durationMinutes?.let { "${it}분" } ?: "인식 실패") +
                        ", 거리=" + info.distance + ", 제휴=" + info.isAffiliate +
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
            if (!info.decision.startsWith("수락 후보")) continue
            val fare = info.fare ?: continue
            rememberCallDetection(fingerprint, detectedAtElapsedMs)
            rememberCallDecisionCompleted(fingerprint)
            if (candidates.none { areSameCallIdentity(it.info, info) }) {
                candidates.add(
                    AutomationCandidate(card, info, fare, fingerprint)
                )
            }
            if (info.isShortTimeHoney) break
        }

        if (candidates.isEmpty()) {
            refreshCallList()
            return
        }

        val waypointPriorityEnabled = getSharedPreferences("DaeriSettings", MODE_PRIVATE)
            .getBoolean(PREF_WAYPOINT_PRIORITY, true)
        val honeyCandidate = candidates.firstOrNull { it.info.isShortTimeHoney }
        val hasWaypointCandidate = waypointPriorityEnabled &&
            candidates.any { it.info.hasWaypoint && !it.info.isAffiliate }

        val selected = honeyCandidate ?: if (hasWaypointCandidate) {
            candidates.first { it.info.hasWaypoint && !it.info.isAffiliate }
        } else {
            candidates.first()
        }

        val card = selected.node
        val info = selected.info
        val fare = selected.fare
        appendAutomationReport(
            "CANDIDATE_SELECTED", info.origin, info.destination, fare,
            info.decision,
            if (selected.info.isShortTimeHoney) {
                "탐색 중 단시간 꿀카드 발견 즉시 선택. 운행시간=${selected.info.durationMinutes}분"
            } else {
                "즉시처리 모드에서 최종 선택. 선택출처=하단 목록, 후보수=${candidates.size}"
            },
            selected.fingerprint
        )
        candidates.filter { it.fingerprint != selected.fingerprint }.forEach { candidate ->
            appendAutomationReport(
                "CANDIDATE_NOT_SELECTED", candidate.info.origin, candidate.info.destination,
                candidate.fare, candidate.info.decision,
                "다른 후보가 최종 선택됨. 선택된 목적지=${info.destination}, 선택된 금액=${fare}원",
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
                "즉시 전략 후보 진입: " +
                        "${info.origin} → ${info.destination}, ${fare}원"
            )
            appendAutomationReport(
                "DETAIL_ENTER_CLICKED", info.origin, info.destination, fare,
                info.decision, "즉시처리 모드에서 콜 카드 클릭 성공",
                createFingerprint(info)
            )
            val entryIdentity = createProcessedCallIdentity(info)
            val entryTraceId = ++duplicateTraceSequence
            appendAutomationReport(
                stage = "DETAIL_ENTRY_IDENTITY_TRACE",
                origin = info.origin,
                destination = info.destination,
                fare = fare,
                decision = if (entryIdentity == null) "중복 식별값 생성 실패" else "중복 식별값 생성 성공 · 기존 목록과 미일치",
                detail = "추적번호=$entryTraceId; 출처=하단 일반 콜카드; 고객출발지=${info.customerOrigin.ifBlank { "비어 있음" }}; 목적지=${info.destination}; 금액=${info.fare}; 식별값=${entryIdentity?.let { "${it.customerOrigin}|${it.destination}|${it.fare}" } ?: "생성 실패"}; 저장된 중복 기준 수=${processedCallIdentities.size}; 최근 저장 기준=${processedCallIdentities.takeLast(5).joinToString(" || ") { "${it.customerOrigin}|${it.destination}|${it.fare}" }.ifBlank { "없음" }}; 식별 실패 항목=${if (entryIdentity == null) buildList { if (info.customerOrigin.isBlank()) add("고객출발지"); if (info.destination.isBlank()) add("목적지"); if (info.fare == null) add("금액") }.joinToString(",").ifBlank { "주소 정규화/생성 경로 확인 필요" } else "없음"}",
                fingerprint = createFingerprint(info),
                source = "하단 일반 콜카드",
                actualOrigin = currentOrigin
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
            pendingCallSource = "하단 일반 콜카드"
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

    /** 이전 버전에 저장된 상세확인 설정을 즉시처리 설정으로 한 번에 정규화한다. */
    private fun forceInstantStrategyPreference() {
        val preferences = getSharedPreferences("DaeriSettings", MODE_PRIVATE)
        val configured = preferences.getString("automationStrategy", "INSTANT") ?: "INSTANT"
        if (!configured.equals("INSTANT", true)) {
            preferences.edit().putString("automationStrategy", "INSTANT").apply()
        }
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
            if (isProcessedCallDuplicate(info)) {
                Log.d(
                    TAG_RESULT,
                    "상단 팝업 동일 콜 중복 진입 차단: 고객출발지=${info.customerOrigin}, 목적지=${info.destination}, 금액=${info.fare}원"
                )
                return true
            }
            if (fingerprint == lastPopupActionFingerprint) return true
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
                    pendingCallSource = "상단 팝업"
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
        val durationMinutes = items.firstNotNullOfOrNull { item ->
            Regex("""(?:약\s*)?(\d+)\s*분\s*운행""")
                .find(item.text.replace('\u00A0', ' '))
                ?.groupValues?.get(1)?.toIntOrNull()
        }
        val info = CallInfo(
            origin = currentOrigin, destination = markerDestination, fare = fare,
            isAffiliate = isAffiliate,
            hasWaypoint = items.any { it.text.contains("경유") },
            isRecommendedFare = items.any { it.text.contains("추천가") },
            distance = distance,
            decision = if (isAffiliate && decisionSettings.excludeAffiliate)
                "제외: 제휴 콜 (상단 팝업 1차 차단)"
            else "수락 후보: 상단 팝업 상세 확인",
            durationMinutes = durationMinutes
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
            detail = "운행 표식 감지; 운행시간=${durationMinutes?.let { "${it}분" } ?: "인식 실패"}; " +
                "제휴=${if (isAffiliate) "있음" else "없음"}; 본문 상세 진입 여부 즉시 결정. 원본 텍스트=[$rawText]",
            fingerprint = fingerprint
        )
        if (info.decision.startsWith("제외")) {
            appendAutomationReport(
                stage = "FIRST_STAGE_REJECTED",
                origin = currentOrigin,
                fare = fare,
                decision = info.decision,
                detail = "상단 팝업 1차 제휴 제외; 제휴=${isAffiliate}; 원본 텍스트=[${rawText}]",
                fingerprint = fingerprint,
                source = "상단 팝업",
                actualOrigin = currentOrigin,
                detailOrigin = info.customerOrigin
            )
        }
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
        pendingCallSource = "상단 팝업"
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
        val detailScreenLikely = isDetailScreen(root)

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
                pendingCallSource = ""
                pendingCallDestination = ""
                pendingCallFare = null
                pendingCallInfo = null
                pendingCallFingerprint = ""
                acceptSearchStartedAtElapsedMs = 0L
                acceptButtonFoundAtElapsedMs = 0L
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
                rejectedDetailVersions.add(info)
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
        val exitTraceId = ++duplicateTraceSequence
        val exitIdentity = pendingCallInfo?.let { createProcessedCallIdentity(it, pendingDetailOrigin) }
        appendAutomationReport(
            stage = "DETAIL_EXIT_TRACE",
            origin = pendingCallOrigin,
            destination = pendingDetailDestination.ifBlank { pendingCallDestination },
            fare = pendingCallFare,
            decision = reason,
            detail = "추적번호=$exitTraceId; 출처=${pendingCallSource.ifBlank { "미확인" }}; 닫기방식=$closeMethod; 동일 콜 재진입 차단용 식별값=${exitIdentity?.let { "${it.customerOrigin}|${it.destination}|${it.fare}" } ?: "생성 실패"}; 상세출발지=${pendingDetailOrigin.ifBlank { "비어 있음" }}; 상세목적지=${pendingDetailDestination.ifBlank { "비어 있음" }}; 등록된 중복 기준 수=${processedCallIdentities.size}; 거절버전 저장=${rememberRejected}",
            fingerprint = pendingCallFingerprint,
            source = pendingCallSource,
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
        pendingCallSource = ""
        pendingCallDestination = ""
        pendingCallFare = null
        pendingCallFingerprint = ""
        pendingCallInfo = null
        acceptSearchStartedAtElapsedMs = 0L
        acceptButtonFoundAtElapsedMs = 0L
        activeCallDetectedAtElapsedMs = 0L
        popupActionInProgress = false
        scheduleNextTick()
    }

    // --------------------------------------------------
    // 수락 결과 토스트 확인 후 자동화 종료
    // --------------------------------------------------

    private fun stopAutomationAfterAcceptance(reason: String) {
        automationEnabled = false
        refreshCount = 0

        getSharedPreferences("DaeriSettings", MODE_PRIVATE)
            .edit()
            .putBoolean("automationEnabled", false)
            .apply()

        handler.removeCallbacks(automationRunnable)

        automationScheduled = false
        pendingAutoAccept = false
        awaitingAcceptResult = false
        acceptResultWaitStartedAt = 0L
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
        updateStopOverlay()

        Log.w(
            TAG_ACTION,
            "========== 콜 수락 처리 종료 =========="
        )
        Log.w(
            TAG_ACTION,
            "자동화 정지 사유: $reason. 추가 새로고침 및 탐색은 실행하지 않습니다."
        )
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
    // 다음 자동화 주기 예약
    // --------------------------------------------------


    private fun scheduleNextTick() {
        // 즉시처리 주기만 사용한다.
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

    // 일반 콜 목록에도 '출발지/도착지' 헤더가 있으므로
    // 그 문구만으로 상세화면이라고 판단하지 않는다.
    // 일반 수락/수락하기/예약 수락 버튼을 상세화면 식별 대상으로 인정한다.
    private fun isDetailScreen(root: AccessibilityNodeInfo): Boolean {
        fun hasAcceptButton(node: AccessibilityNodeInfo): Boolean {
            val text = node.text?.toString().orEmpty()
                .replace('\u00A0', ' ')
                .filterNot { it.isWhitespace() }
            val description = node.contentDescription?.toString().orEmpty()
                .replace('\u00A0', ' ')
                .filterNot { it.isWhitespace() }

            if (
                (text == "수락" || text == "수락하기" || text == "예약수락" ||
                    text == "단독배정수락" ||
                    description == "수락" || description == "수락하기" || description == "예약수락" ||
                    description == "단독배정수락") &&
                node.isEnabled && node.isVisibleToUser
            ) {
                return true
            }

            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                if (hasAcceptButton(child)) return true
            }
            return false
        }

        return hasAcceptButton(root)
    }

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

    // 목적지 금액 규칙은 주소의 띄어쓰기를 보존해 단어 경계를 유지한다.
    private fun normalizeDestinationRuleText(text: String): String {
        return text.replace('\u00A0', ' ').trim()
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
                val destination = normalizeDestinationRuleText(
                    item.optString("destination", "")
                )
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

        val originExclusionAreas = mutableListOf<String>()
        val savedOriginExclusions = preferences.getString(PREF_ORIGIN_EXCLUSIONS, "[]") ?: "[]"
        try {
            val array = JSONArray(savedOriginExclusions)
            for (i in 0 until array.length()) {
                val area = normalizeBlacklistText(array.optString(i, ""))
                if (area.isNotBlank()) originExclusionAreas.add(area)
            }
        } catch (e: Exception) {
            Log.e(TAG_RESULT, "출발지 예외 지역 설정 읽기 실패", e)
        }

        val waypointMinPrice = preferences.getString("waypointMinPrice", "0")
            ?.toIntOrNull()?.coerceAtLeast(0) ?: 0

        decisionSettings = DecisionSettings(
            longDistanceRules = longDistanceRules.toList(),
            destinationBlacklist = blacklist.distinct(),
            originDistanceRules = originDistanceRules.toList(),
            originExclusionAreas = originExclusionAreas.distinct(),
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
        "FIRST_STAGE_REJECTED",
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

            // 1차 거절은 같은 콜이 반복 스캔되어도 10분 동안 한 건만 표시한다.
            if (stage == "FIRST_STAGE_REJECTED" && fingerprint.isNotBlank()) {
                val buffer = loadReportBuffer()
                val duplicate = buffer.asReversed().any { saved ->
                    if (saved.optString("stage") != stage) return@any false
                    if (saved.optString("source") != effectiveSource) return@any false
                    if (saved.optString("decision") != decision) return@any false
                    if (saved.optString("fingerprint") != fingerprint) return@any false
                    val age = now - saved.optLong("time", 0L)
                    age in 0 until reportRepeatWindowMs
                }
                if (duplicate) return
            }

            // 같은 출처 안에서만 동일 콜 판정을 중복 제거한다.
            // 상단 팝업과 하단 콜카드는 각각 별도 기록으로 보존한다.
            // 거리만 1km 이내로 달라진 경우에도 같은 출처의 콜은 중복으로 본다.
            if (stage == "CALL_DECISION" && fingerprint.isNotBlank()) {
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
                    // 거리 변화나 최종 판정 변화가 있는 갱신 기록은 중복으로 취급하지 않는다.
                    if (saved.optString("decision") != decision) return@any false
                    saved.optString("fingerprint") == fingerprint
                }
                if (duplicate) {
                    Log.d(TAG_RESULT, "동일 콜 판정보고서 중복 억제(동일 판정·동일 정보): ${origin} → ${destination}, ${fare ?: 0}원")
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
                put("device", SupabaseReportSync.deviceLabel())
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
            Thread { SupabaseReportSync.upload(this, item) }.start()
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
        destinationOverride: String? = null,
        finalStage: Boolean = false
    ): CallInfo? {
        val items = mutableListOf<TextItem>()
        collectTextItems(card, items)

        val hasFareValue = (if (allowEmbeddedPopupValues) hasPopupFare(items) else hasFare(items)) ||
            (baseInfo?.fare != null)
        val hasDistanceValue = (if (allowEmbeddedPopupValues) hasPopupDistance(items) else hasDistance(items)) ||
            (baseInfo?.distance?.isNotBlank() == true)
        // 목록 진입 단계는 목적지/제휴 등 진입 조건만 확인한다.
        // 요금과 거리는 상세 화면에서 새로 읽어 최종 판정한다.
        if (!entryOnly && (!hasFareValue || !hasDistanceValue)) {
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
        val durationMinutes = items.firstNotNullOfOrNull { item ->
            Regex("""(?:약\s*)?(\d+)\s*분(?:\s*운행)?(?=\s|$)""")
                .find(item.text.replace('\u00A0', ' ').trim())
                ?.groupValues?.get(1)?.toIntOrNull()
        }

        // '콜밭도착'은 카드의 유형 표시이므로 콜 자체를 1차 분석에서 제외하지 않는다.

        val cardBounds = Rect()
        card.getBoundsInScreen(cardBounds)

        val isAffiliate = allText.contains("제휴") || baseInfo?.isAffiliate == true
        val hasWaypoint = allText.contains("경유") || baseInfo?.hasWaypoint == true
        val isRecommendedFare = allText.contains("추천가") || baseInfo?.isRecommendedFare == true

        // 금액은 10,000원 이상만 유효하게 인정한다.
        // 상세 주소에 포함된 연도(예: 2025년)나 3~4자리 숫자가 금액으로 잡히는 것을 막는다.
        fun isValidFareText(value: String): Boolean {
            val amount = value
                .replace(",", "")
                .replace("원", "")
                .replace("P", "")
                .toIntOrNull()
            return amount != null && amount >= 10_000
        }

        val exactFareText = items.map { it.text.trim() }.firstOrNull {
            Regex("""^\d{1,3}(?:,\d{3})+(?:원)?$|^\d{4,}원?$""").matches(it) &&
                isValidFareText(it)
        }
        val embeddedFareText = if (allowEmbeddedPopupValues) {
            items.firstNotNullOfOrNull { item ->
                Regex("""(?<!\d)(\d{1,3}(?:,\d{3})+|\d{4,})(?:원|P)?(?!\d)""")
                    .findAll(item.text.trim())
                    .firstOrNull { match -> isValidFareText(match.groupValues[1]) }
                    ?.groupValues?.get(1)
            }
        } else null
        val fareText = exactFareText ?: embeddedFareText

        val parsedFare = fareText
            ?.replace(",", "")
            ?.replace("원", "")
            ?.replace("P", "")
            ?.toIntOrNull()
            ?.takeIf { it >= 10_000 }
        // 상세 화면에서 유효한 새 금액을 못 찾으면 콜카드에서 읽은 금액을 유지한다.
        val fare = parsedFare ?: baseInfo?.fare

        val exactDistance = items.map { it.text.trim() }.firstOrNull {
            Regex("""^\d+(?:\.\d+)?\s?km$""", RegexOption.IGNORE_CASE).matches(it)
        }
        val embeddedDistance = if (allowEmbeddedPopupValues) {
            items.firstNotNullOfOrNull { item ->
                Regex("""(\d+(?:\.\d+)?\s?km)""", RegexOption.IGNORE_CASE)
                    .find(item.text.trim())?.groupValues?.get(1)?.replace(" ", "")
            }
        } else null
        val parsedDistance = exactDistance ?: embeddedDistance.orEmpty()
        val distance = parsedDistance.takeIf { it.isNotBlank() }
            ?: baseInfo?.distance.orEmpty()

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
            ?: parsedDestination.takeIf { it.isNotBlank() }
            ?: baseInfo?.destination.orEmpty()

        // 콜카드 왼쪽 열의 거리 텍스트 바로 아래에 표시되는 고객 출발지(축약 주소)를 추출한다.
        // 예: 6.4km 아래의 쌍용동. 출발/출발지 라벨은 실제 카드에 표시되지 않는다.
        val distanceAnchor = items.filter { item ->
            Regex("""^\d+(?:\.\d+)?\s?km$""", RegexOption.IGNORE_CASE)
                .matches(normalizedItemText(item))
        }.minByOrNull { it.bounds.left }

        val customerOriginItem = distanceAnchor?.let { anchor ->
            val leftAlignmentTolerance = maxOf(24, anchor.bounds.width() / 3)
            items.filter { item ->
                val value = normalizedItemText(item)
                val bounds = item.bounds
                val belowDistance = bounds.top >= anchor.bounds.centerY()
                val sameLeftColumn =
                    kotlin.math.abs(bounds.left - anchor.bounds.left) <= leftAlignmentTolerance
                val isDistanceText =
                    Regex("""^\d+(?:\.\d+)?\s?km$""", RegexOption.IGNORE_CASE)
                        .matches(value)
                belowDistance &&
                    sameLeftColumn &&
                    value.length >= 2 &&
                    !isDistanceText &&
                    !isPopupMetaText(value)
            }.minWithOrNull(
                compareBy<TextItem> {
                    kotlin.math.abs(it.bounds.top - anchor.bounds.bottom)
                }.thenBy {
                    kotlin.math.abs(it.bounds.left - anchor.bounds.left)
                }
            )
        }
        val customerOrigin = customerOriginItem?.let { normalizedItemText(it) }
            ?.takeIf { it.isNotBlank() }
            ?: baseInfo?.customerOrigin.orEmpty()

        // 150ms 자동화 반복 중 로그가 쌓이지 않도록 화면 원문이 바뀐 경우에만 기록한다.
        if (entryOnly &&
            (source == "하단 콜카드 1차 진입 판정" ||
                source == "상단 팝업 1차 진입 판정")
        ) {
            val extractionLogKey = source + "|" + items.joinToString("|") {
                it.text + "@" + it.bounds.toShortString()
            }
            if (callOriginExtractionLogs.add(extractionLogKey)) {
                if (callOriginExtractionLogs.size > 1000) {
                    callOriginExtractionLogs.clear()
                }
                val rawScreenItems = items.joinToString(" | ") {
                    "${it.text}@${it.bounds.toShortString()}"
                }.take(1500)
                Log.d(
                    TAG_RESULT,
                    "${source} 고객 출발지 추출 위치: " +
                        "추출값=${customerOrigin.ifBlank { "추출 실패" }}, " +
                        "거리기준텍스트좌표=${distanceAnchor?.bounds?.toShortString() ?: "거리 텍스트 없음"}, " +
                        "추출텍스트좌표=${customerOriginItem?.bounds?.toShortString() ?: "위치 없음"}, " +
                        "화면원문=$rawScreenItems"
                )
            }
        }

        val origin = baseInfo?.origin?.takeIf { it.isNotBlank() } ?: currentOrigin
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
        val normalizedCustomerOrigin = normalizeBlacklistText(customerOrigin)
        val matchedOriginExclusion = settings.originExclusionAreas.firstOrNull { area ->
            normalizedCustomerOrigin.contains(area)
        }
        val normalizedRuleDestination = normalizeDestinationRuleText(destination)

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

        fun destinationKeywords(value: String, priority: Int): List<String> {
            return value
                .split(',', '，')
                .map {
                    if (priority == 1) {
                        normalizeBlacklistText(it)
                    } else {
                        normalizeDestinationRuleText(it)
                    }
                }
                .filter { it.isNotBlank() }
        }

        // 천안·아산 주소의 행정구역 요소만 추출한다.
        // 건물명은 이 목록에 넣지 않으므로 '아산탕정대광로제비앙아파트'의 '아산'은
        // 기본그룹 행정구역 매칭에 영향을 주지 않는다.
        fun administrativeDestinationKeywords(value: String): List<String> =
            AdministrativeAreaDictionary.addressKeywords(value)

        val administrativeDestinationParts =
            administrativeDestinationKeywords(destination)

        // 1차에서는 블랙리스트와 제휴콜 제외만 적용한다.
        // 그 외 일반 콜은 목적지 그룹/금액/거리와 관계없이 모두 상세페이지로 진입시킨다.
        // 상세주소를 확보한 뒤 2차에서 그룹·최소금액·거리 등 전체 조건을 최종 판정한다.
        if (entryOnly) {
            val honeyPreferences = getSharedPreferences("DaeriSettings", MODE_PRIVATE)
            val honeyEnabled = honeyPreferences.getBoolean(PREF_SHORT_TIME_ENABLED, false)
            val honeyMinutes = honeyPreferences.getInt(PREF_SHORT_TIME_MINUTES, 5)
            val honeyFare = honeyPreferences.getInt(PREF_SHORT_TIME_FARE, 12000)
            val isShortTimeHoney = honeyEnabled && durationMinutes != null &&
                durationMinutes <= honeyMinutes && fare != null && fare > honeyFare &&
                actualDistanceKm != null && !isDistanceExceeded &&
                matchedOriginExclusion == null && matchedBlacklistWord == null &&
                !(isAffiliate && excludeAffiliate)

            val entryDecision = when {
                matchedOriginExclusion != null ->
                    "제외: 출발지 예외 지역 ($matchedOriginExclusion)"
                matchedBlacklistWord != null ->
                    "제외: 목적지 블랙리스트 ($matchedBlacklistWord)"
                isAffiliate && excludeAffiliate ->
                    "제외: 제휴 콜 (1차 상세 진입 차단)"
                isShortTimeHoney ->
                    "수락 후보: 단시간 꿀카드 조건 충족 (${durationMinutes}분 / ${fare}원)"
                else ->
                    "수락 후보: 일반 콜 상세 확인"
            }

            Log.d(
                TAG_RESULT,
                "[1차 진입 게이트] 출처=$source, 목적지=$destination, 결과=$entryDecision"
            )

            val entryInfo = CallInfo(
                origin = origin,
                destination = destination,
                fare = fare,
                isAffiliate = isAffiliate,
                hasWaypoint = hasWaypoint,
                isRecommendedFare = isRecommendedFare,
                distance = distance,
                decision = entryDecision,
                customerOrigin = customerOrigin,
                durationMinutes = durationMinutes,
                isShortTimeHoney = isShortTimeHoney
            )

            if (entryDecision.startsWith("제외")) {
                appendAutomationReport(
                    stage = "FIRST_STAGE_REJECTED",
                    origin = origin,
                    destination = destination,
                    fare = fare,
                    decision = entryDecision,
                    detail = "1차 진입 단계에서 제외됨; 제휴=${isAffiliate}; 블랙리스트=${matchedBlacklistWord ?: "없음"}; 거리=${distance}; 발견유형=${source}",
                    fingerprint = createFingerprint(entryInfo),
                    source = source,
                    actualOrigin = currentOrigin,
                    detailOrigin = customerOrigin
                )
            }

            return entryInfo
        }

        fun selectRule(rules: List<LongDistanceRule>): RuleSelection {
            val specificMatches = rules.mapNotNull { rule ->
                if (rule.destination.isBlank()) return@mapNotNull null

                val ruleKeywords = destinationKeywords(rule.destination, rule.priority)
                val matchedKeyword = ruleKeywords
                    .filter { keyword ->
                        if (rule.priority == 1) {
                            administrativeDestinationParts.any { part -> part.contains(keyword) }
                        } else {
                            normalizedRuleDestination.contains(keyword)
                        }
                    }
                    .maxByOrNull { keyword ->
                        if (rule.priority == 1) {
                            administrativeDestinationParts.indexOfLast { it.contains(keyword) }
                        } else {
                            normalizedRuleDestination.lastIndexOf(keyword) + keyword.length
                        }
                    }
                    ?: return@mapNotNull null

                val matchedKeywordEnd = if (rule.priority == 1) {
                    administrativeDestinationParts.indexOfLast { it.contains(matchedKeyword) }
                } else {
                    normalizedRuleDestination.lastIndexOf(matchedKeyword) + matchedKeyword.length
                }

                Triple(rule, matchedKeywordEnd, matchedKeyword.length)
            }

            // 개별 규칙이 여러 개 일치하면 가장 높은 최소 수락 금액을 적용한다.
            val individualMatches = specificMatches.filter { it.first.priority == 2 }
            if (individualMatches.isNotEmpty()) {
                val highestPriceMatch = individualMatches.maxByOrNull { it.first.minPrice }!!
                return RuleSelection(
                    rule = highestPriceMatch.first,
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
                    destinationKeywords(rule.destination, rule.priority).any { keyword ->
                        if (rule.priority == 1) {
                            administrativeDestinationParts.any { part -> part.contains(keyword) }
                        } else {
                            normalizedRuleDestination.contains(keyword)
                        }
                    }
        }

        // 이 지점은 entryOnly가 아닌 상세 2차 최종 판정 전용이다.
        val honeyPreferences = getSharedPreferences("DaeriSettings", MODE_PRIVATE)
        val honeyEnabled = honeyPreferences.getBoolean(PREF_SHORT_TIME_ENABLED, false)
        val honeyMinutes = honeyPreferences.getInt(PREF_SHORT_TIME_MINUTES, 5)
        val honeyFare = honeyPreferences.getInt(PREF_SHORT_TIME_FARE, 12000)
        val effectiveDurationMinutes = durationMinutes ?: baseInfo?.durationMinutes
        val isShortTimeHoney = honeyEnabled && matchedOriginExclusion == null &&
            effectiveDurationMinutes != null && effectiveDurationMinutes <= honeyMinutes &&
            fare != null && fare > honeyFare

        val decision = when {
            matchedOriginExclusion != null ->
                "제외: 출발지 예외 지역 ($matchedOriginExclusion)"

            actualDistanceKm == null ->
                "제외: 콜 거리 확인 실패"

            isDistanceExceeded ->
                "제외: 출발지 허용 거리 초과 " +
                        "(${actualDistanceKm}km / 기준 ${allowedDistanceKm}km)"

            matchedBlacklistWord != null ->
                "제외: 목적지 블랙리스트 ($matchedBlacklistWord)"

            isAffiliate && excludeAffiliate ->
                "제외: 제휴 콜"

            isShortTimeHoney ->
                "수락 후보: 단시간 꿀카드 조건 충족 (${durationMinutes ?: baseInfo?.durationMinutes}분 / ${fare}원)"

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
            stage = if (finalStage) "DETAIL_SECOND_STAGE_FINAL" else "CALL_DECISION",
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
            fingerprint = if (finalStage && baseInfo != null) {
                createFingerprint(baseInfo)
            } else {
                listOf(normalizedOrigin, normalizedDestination, fare ?: -1, distance).joinToString("|")
            },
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
            decision = decision,
            customerOrigin = customerOrigin,
            durationMinutes = durationMinutes ?: baseInfo?.durationMinutes,
            isShortTimeHoney = isShortTimeHoney
        )
    }

    // --------------------------------------------------
    // 콜 중복 확인
    // --------------------------------------------------

    /**
     * 하단 카드의 축약 주소와 상세페이지의 전체 주소를 같은 주소로 비교한다.
     * 읍/면/동/리 또는 도로명 단위가 포함된 축약 주소만 부분 일치를 허용해
     * 시·구처럼 범위가 넓은 지역명만으로 다른 콜이 묶이지 않게 한다.
     */
    private fun isSameCallAddress(first: String, second: String): Boolean {
        fun normalize(value: String): String =
            value.replace('\u00A0', ' ').filterNot { it.isWhitespace() }.trim()

        val normalizedFirst = normalize(first)
        val normalizedSecond = normalize(second)
        if (normalizedFirst.isBlank() || normalizedSecond.isBlank()) return false
        if (normalizedFirst == normalizedSecond) return true

        val shorter = if (normalizedFirst.length <= normalizedSecond.length) {
            normalizedFirst
        } else {
            normalizedSecond
        }
        val longer = if (normalizedFirst.length > normalizedSecond.length) {
            normalizedFirst
        } else {
            normalizedSecond
        }

        val hasSpecificAddressUnit =
            Regex("(동|읍|면|리|로|길)").containsMatchIn(shorter)
        return shorter.length >= 3 && hasSpecificAddressUnit && longer.contains(shorter)
    }

    /**
     * 거절 이력은 주소(축약/전체 주소 허용), 요금, 콜 옵션과 거리 오차로 비교한다.
     * 요금이 바뀌면 반드시 재상세 판정한다.
     */
    private fun isRejectedDetailVersion(info: CallInfo): Boolean {
        val currentDistanceKm = parseDistanceKm(info.distance) ?: return false
        return rejectedDetailVersions.any { rejected ->
            val rejectedDistanceKm = parseDistanceKm(rejected.distance)
            rejected.fare == info.fare &&
                isSameCallAddress(rejected.origin, info.origin) &&
                isSameCallAddress(rejected.destination, info.destination) &&
                rejected.isAffiliate == info.isAffiliate &&
                rejected.hasWaypoint == info.hasWaypoint &&
                rejected.isRecommendedFare == info.isRecommendedFare &&
                rejectedDistanceKm != null &&
                kotlin.math.abs(rejectedDistanceKm - currentDistanceKm) <= 0.5
        }
    }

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

    private fun createProcessedCallIdentity(
        info: CallInfo,
        fallbackCustomerOrigin: String = ""
    ): ProcessedCallIdentity? {
        val customerOrigin = info.customerOrigin.ifBlank { fallbackCustomerOrigin }
            .replace('\u00A0', ' ')
            .trim()
        val destination = info.destination.replace('\u00A0', ' ').trim()
        val fare = info.fare ?: return null
        if (customerOrigin.isBlank() || destination.isBlank()) return null
        return ProcessedCallIdentity(customerOrigin, destination, fare)
    }

    private fun areSameCallIdentity(first: CallInfo, second: CallInfo): Boolean {
        val firstIdentity = createProcessedCallIdentity(first) ?: return false
        val secondIdentity = createProcessedCallIdentity(second) ?: return false
        return firstIdentity.fare == secondIdentity.fare &&
            isSameCallAddress(firstIdentity.customerOrigin, secondIdentity.customerOrigin) &&
            isSameCallAddress(firstIdentity.destination, secondIdentity.destination)
    }

    private fun isProcessedCallDuplicate(
        info: CallInfo,
        fallbackCustomerOrigin: String = ""
    ): Boolean {
        val identity = createProcessedCallIdentity(info, fallbackCustomerOrigin) ?: return false
        return processedCallIdentities.any { saved ->
            saved.fare == identity.fare &&
                isSameCallAddress(saved.customerOrigin, identity.customerOrigin) &&
                isSameCallAddress(saved.destination, identity.destination)
        }
    }

    private fun rememberProcessedCall(
        info: CallInfo,
        fallbackCustomerOrigin: String = ""
    ) {
        val identity = createProcessedCallIdentity(info, fallbackCustomerOrigin)
        val traceId = ++duplicateTraceSequence
        val traceSource = pendingCallSource.ifBlank { "상세 판정" }
        if (identity == null) {
            val missing = buildList {
                if (info.customerOrigin.isBlank() && fallbackCustomerOrigin.isBlank()) add("고객출발지")
                if (info.destination.isBlank()) add("목적지")
                if (info.fare == null) add("금액")
            }.joinToString(",").ifBlank { "식별값 생성 결과 확인 필요" }
            appendAutomationReport(
                stage = "DUPLICATE_GUARD_REGISTER_FAILED",
                origin = info.origin,
                destination = info.destination,
                fare = info.fare,
                decision = "중복 기준 등록 실패",
                detail = "추적번호=$traceId; 출처=$traceSource; info고객출발지=${info.customerOrigin.ifBlank { "비어 있음" }}; 상세출발지대체값=${fallbackCustomerOrigin.ifBlank { "비어 있음" }}; 목적지=${info.destination.ifBlank { "비어 있음" }}; 금액=${info.fare ?: "없음"}; 누락/확인항목=$missing; 저장된 중복 기준 수=${processedCallIdentities.size}",
                fingerprint = createFingerprint(info),
                source = traceSource,
                actualOrigin = pendingActualOrigin
            )
            Log.w(TAG_RESULT, "콜 중복 기준 등록 실패: 추적번호=$traceId, 확인항목=$missing")
            return
        }

        val alreadyRegistered = processedCallIdentities.any { saved ->
            saved.fare == identity.fare &&
                isSameCallAddress(saved.customerOrigin, identity.customerOrigin) &&
                isSameCallAddress(saved.destination, identity.destination)
        }
        if (!alreadyRegistered) {
            if (processedCallIdentities.size >= 3000) processedCallIdentities.removeAt(0)
            processedCallIdentities.add(identity)
        }
        val registerStage = if (alreadyRegistered) {
            "DUPLICATE_GUARD_ALREADY_REGISTERED"
        } else {
            "DUPLICATE_GUARD_REGISTERED"
        }
        appendAutomationReport(
            stage = registerStage,
            origin = info.origin,
            destination = info.destination,
            fare = info.fare,
            decision = if (alreadyRegistered) "동일 중복 기준이 이미 저장되어 있음" else "중복 기준 등록 완료",
            detail = "추적번호=$traceId; 출처=$traceSource; 등록 식별값=${identity.customerOrigin}|${identity.destination}|${identity.fare}; 저장된 중복 기준 수=${processedCallIdentities.size}; 최근 저장 기준=${processedCallIdentities.takeLast(5).joinToString(" || ") { "${it.customerOrigin}|${it.destination}|${it.fare}" }}; 상세출발지대체값=${fallbackCustomerOrigin.ifBlank { "사용 안 함" }}",
            fingerprint = createFingerprint(info),
            source = traceSource,
            actualOrigin = pendingActualOrigin
        )
        Log.d(
            TAG_RESULT,
            "콜 중복 기준 ${if (alreadyRegistered) "기존 등록 확인" else "등록"}: 고객출발지=${identity.customerOrigin}, 목적지=${identity.destination}, 금액=${identity.fare}원"
        )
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
        awaitingAcceptResult = false
        acceptResultWaitStartedAt = 0L
        pendingSince = 0L
        popupActionInProgress = false
        popupCloseGestureInProgress = false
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
        awaitingAcceptResult = false
        acceptResultWaitStartedAt = 0L
        pendingSince = 0L
        popupActionInProgress = false
        flushReports()

        hideExitTargetOverlay()
        removeStopOverlay()

        super.onDestroy()
    }
}
