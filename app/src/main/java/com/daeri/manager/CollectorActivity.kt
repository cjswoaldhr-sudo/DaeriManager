
package com.daeri.manager

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CollectorActivity : Activity() {

    private lateinit var database: CollectorDatabase
    private lateinit var statusText: TextView
    private lateinit var summaryText: TextView
    private lateinit var toggleButton: Button
    private lateinit var dateListContainer: LinearLayout
    private lateinit var logListContainer: LinearLayout
    private var logsExpanded = false

    private val expandedDates = mutableSetOf<String>()
    private var pendingExportDate: String? = null
    private var popupExportRequested = false

    private val prefs by lazy {
        getSharedPreferences("DaeriCollector", MODE_PRIVATE)
    }

    companion object {
        private const val COLLECT_ENABLED = "collectEnabled"
        private const val CYCLE_PAUSED = "cyclePaused"
        private const val CSV_REQUEST_CODE = 1001
        private const val POPUP_CSV_REQUEST_CODE = 1002
    }

    // 데이터 조회 및 저장용 날짜 형식
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)

    // 화면 표시용 날짜 형식
    private val displayDateFormat =
        SimpleDateFormat("yyyy-MM-dd (EEEE)", Locale.KOREA)

    private val timeFormat =
        SimpleDateFormat("HH:mm:ss", Locale.KOREA)

    private val colorBackground = Color.rgb(244, 247, 251)
    private val colorCard = Color.WHITE
    private val colorPrimary = Color.rgb(39, 105, 202)
    private val colorText = Color.rgb(32, 48, 70)
    private val colorSubText = Color.rgb(125, 140, 160)
    private val colorLine = Color.rgb(232, 237, 244)

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private fun roundedBackground(
        color: Int,
        radius: Int = 16,
        strokeColor: Int? = null
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()

            if (strokeColor != null) {
                setStroke(dp(1), strokeColor)
            }
        }
    }

    private fun displayDate(date: String): String {
        return try {
            val parsedDate = dateFormat.parse(date) ?: return date
            displayDateFormat.format(parsedDate)
        } catch (e: Exception) {
            date
        }
    }

    private fun createText(
        text: String,
        size: Float,
        color: Int = colorText,
        bold: Boolean = false
    ): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)

            if (bold) {
                setTypeface(null, Typeface.BOLD)
            }
        }
    }

    private fun createButton(
        text: String,
        backgroundColor: Int,
        textColor: Int = Color.WHITE
    ): Button {
        return Button(this).apply {
            this.text = text
            this.textSize = 14f
            setTextColor(textColor)
            setTypeface(null, Typeface.BOLD)
            isAllCaps = false
            background = roundedBackground(backgroundColor, 12)
            minHeight = dp(48)
            stateListAnimator = null
        }
    }

    private fun createCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = roundedBackground(colorCard, 18)
            elevation = dp(2).toFloat()
        }
    }

    private fun addSectionTitle(
        parent: LinearLayout,
        title: String,
        subtitle: String? = null
    ) {
        val titleText = createText(title, 18f, colorText, true)

        val titleParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        titleParams.bottomMargin = dp(5)
        parent.addView(titleText, titleParams)

        if (subtitle != null) {
            val subText = createText(subtitle, 12f, colorSubText)

            val subParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            subParams.bottomMargin = dp(12)
            parent.addView(subText, subParams)
        }
    }

    private fun addDivider(parent: LinearLayout) {
        val divider = View(this).apply {
            setBackgroundColor(colorLine)
        }

        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(1)
        )
        params.topMargin = dp(12)
        params.bottomMargin = dp(12)

        parent.addView(divider, params)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        database = CollectorDatabase(this)
        expandedDates.add(database.getCurrentWorkDate())

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colorBackground)
        }

        val scrollView = ScrollView(this).apply {
            setFillViewport(true)
            clipToPadding = false
            setPadding(dp(18), dp(18), dp(18), dp(24))
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 상단 제목
        val brandText = createText(
            "DAERI COLLECTOR",
            12f,
            colorPrimary,
            true
        ).apply {
            letterSpacing = 0.12f
            gravity = Gravity.CENTER
        }

        content.addView(
            brandText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val titleText = createText(
            "대리운전 콜 수집기",
            25f,
            colorText,
            true
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, dp(4))
        }

        content.addView(titleText)

        val descriptionText = createText(
            "수집된 콜 정보를 날짜별로 확인하고 관리하세요.",
            12f,
            colorSubText
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(20))
        }

        content.addView(descriptionText)

        // 수집 제어 카드
        val controlCard = createCard()

        addSectionTitle(controlCard, "수집 컨트롤")

        statusText = createText(
            "수집 상태 확인 중...",
            14f,
            colorPrimary,
            true
        ).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(14), dp(12), dp(14))
            background = roundedBackground(
                Color.rgb(235, 243, 255),
                12
            )
        }

        controlCard.addView(
            statusText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        toggleButton = createButton(
            "수집 시작",
            colorPrimary
        )

        val toggleParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(54)
        )
        toggleParams.topMargin = dp(12)

        controlCard.addView(toggleButton, toggleParams)

        toggleButton.setOnClickListener {
            val enabled = prefs.getBoolean(COLLECT_ENABLED, false)
            val paused = prefs.getBoolean(CYCLE_PAUSED, false)

            when {
                !enabled -> {
                    prefs.edit()
                        .putBoolean(COLLECT_ENABLED, true)
                        .putBoolean(CYCLE_PAUSED, false)
                        .apply()
                }

                !paused -> {
                    prefs.edit()
                        .putBoolean(CYCLE_PAUSED, true)
                        .apply()
                }

                else -> {
                    prefs.edit()
                        .putBoolean(COLLECT_ENABLED, true)
                        .putBoolean(CYCLE_PAUSED, false)
                        .apply()
                }
            }

            updateStatus()

            Toast.makeText(
                this,
                if (prefs.getBoolean(CYCLE_PAUSED, false)) {
                    "수집을 일시정지했습니다."
                } else {
                    "수집을 시작/재개했습니다."
                },
                Toast.LENGTH_SHORT
            ).show()
        }

        val accessibilityButton = createButton(
            "접근성 설정 열기",
            Color.rgb(235, 240, 247),
            Color.rgb(61, 83, 112)
        )

        val accessibilityParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(48)
        )
        accessibilityParams.topMargin = dp(8)

        controlCard.addView(accessibilityButton, accessibilityParams)

        accessibilityButton.setOnClickListener {
            startActivity(
                Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
            )
        }

        content.addView(
            controlCard,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(16)
            }
        )

        // 오늘 수집 현황 카드
        val summaryCard = createCard()

        addSectionTitle(summaryCard, "오늘 수집 현황")

        summaryText = createText(
            "",
            14f,
            colorText
        ).apply {
            setLineSpacing(dp(5).toFloat(), 1f)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = roundedBackground(
                Color.rgb(246, 249, 253),
                12
            )
        }

        summaryCard.addView(
            summaryText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        content.addView(
            summaryCard,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(20)
            }
        )


        // 날짜별 수집 목록
        val listTitle = createText(
            "날짜별 수집 목록",
            19f,
            colorText,
            true
        ).apply {
            setPadding(dp(2), 0, 0, dp(5))
        }

        content.addView(listTitle)

        val listSubtitle = createText(
            "날짜를 누르면 해당 날짜의 수집 내역을 확인할 수 있습니다.",
            12f,
            colorSubText
        ).apply {
            setPadding(dp(2), 0, 0, dp(12))
        }

        content.addView(listSubtitle)

        dateListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        content.addView(dateListContainer)

        // 전체 삭제 버튼
        val deleteButton = createButton(
            "전체 수집 데이터 삭제",
            Color.rgb(255, 239, 239),
            Color.rgb(195, 63, 63)
        )

        val deleteParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(50)
        )
        deleteParams.topMargin = dp(12)
        deleteParams.bottomMargin = dp(12)

        content.addView(deleteButton, deleteParams)

        deleteButton.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("전체 데이터 삭제")
                .setMessage("저장된 모든 콜 데이터를 삭제할까요?")
                .setNegativeButton("취소", null)
                .setPositiveButton("삭제") { _, _ ->
                    database.deleteAll()

                    expandedDates.clear()
                    expandedDates.add(database.getCurrentWorkDate())

                    refreshList()

                    Toast.makeText(
                        this,
                        "전체 데이터가 삭제되었습니다.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                .show()
        }

        // 수집 진단 로그: 화면 맨 아래, 기본 접힘
        val logCard = createCard().apply {
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFFF7F9FC.toInt())
                setStroke(dp(1), 0xFFB8C9E0.toInt())
                cornerRadius = dp(10).toFloat()
            }
            elevation = 0f
        }
        val logContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val logHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logTitle = createText("상단 팝업 진단 로그  ▾", 12f, colorSubText, true).apply {
            setPadding(0, dp(4), 0, dp(4))
            isClickable = true
            setOnClickListener {
                logsExpanded = !logsExpanded
                logContent.visibility = if (logsExpanded) View.VISIBLE else View.GONE
                text = if (logsExpanded) "상단 팝업 진단 로그  ▴" else "상단 팝업 진단 로그  ▾"
            }
        }
        logHeader.addView(
            logTitle,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )

        val refreshLogsButton = Button(this).apply {
            text = "새로고침"
            textSize = 10f
            minHeight = dp(32)
            minimumHeight = dp(32)
            setPadding(dp(5), 0, dp(5), 0)
        }
        logHeader.addView(refreshLogsButton)
        refreshLogsButton.setOnClickListener { refreshLogs() }

        val clearLogsButton = Button(this).apply {
            text = "로그 비우기"
            textSize = 10f
            minHeight = dp(32)
            minimumHeight = dp(32)
            setPadding(dp(5), 0, dp(5), 0)
        }
        logHeader.addView(clearLogsButton)
        clearLogsButton.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("상단 팝업 진단 로그 비우기")
                .setMessage("상단 팝업 진단 로그만 삭제할까요? 콜 데이터와 다른 진단 로그는 유지됩니다.")
                .setNegativeButton("취소", null)
                .setPositiveButton("비우기") { _, _ ->
                    database.clearPopupLogs()
                    refreshLogs()
                }
                .show()
        }

        val exportPopupLogsButton = Button(this).apply {
            text = "CSV 내보내기"
            textSize = 10f
            minHeight = dp(32)
            minimumHeight = dp(32)
            setPadding(dp(5), 0, dp(5), 0)
        }
        logHeader.addView(exportPopupLogsButton)
        exportPopupLogsButton.setOnClickListener { exportPopupLogs() }
        logCard.addView(logHeader)

        val logDescription = createText(
            "자동수락과 콜수집 양쪽에서 기록한 상단 팝업 진단 로그입니다.",
            11f,
            colorSubText
        )
        logDescription.setPadding(0, dp(5), 0, dp(10))
        logContent.addView(logDescription)

        logListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        logContent.addView(logListContainer)
        logCard.addView(logContent)

        content.addView(
            logCard,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
                bottomMargin = dp(18)
            }
        )

        scrollView.addView(content)

        root.addView(
            scrollView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        setContentView(root)

        refreshList()
        refreshLogs()
        updateStatus()
    }

    override fun onResume() {
        super.onResume()

        if (::database.isInitialized) {
            updateStatus()
            refreshList()
            refreshLogs()
        }
    }

    private fun updateStatus() {
        val enabled = prefs.getBoolean(COLLECT_ENABLED, false)
        val paused = prefs.getBoolean(CYCLE_PAUSED, false)

        statusText.text = when {
            !enabled -> "● 현재 상태: 수집 비활성화"
            paused -> "● 현재 상태: 수집 일시정지"
            else -> "● 현재 상태: 수집 작동 중"
        }

        when {
            !enabled -> {
                statusText.setTextColor(Color.rgb(120, 130, 145))
                statusText.background = roundedBackground(
                    Color.rgb(242, 244, 247),
                    12
                )
            }

            paused -> {
                statusText.setTextColor(Color.rgb(180, 120, 35))
                statusText.background = roundedBackground(
                    Color.rgb(255, 247, 230),
                    12
                )
            }

            else -> {
                statusText.setTextColor(Color.rgb(35, 135, 85))
                statusText.background = roundedBackground(
                    Color.rgb(232, 248, 239),
                    12
                )
            }
        }

        toggleButton.text = when {
            !enabled -> "▶ 수집 시작"
            paused -> "▶ 수집 다시 시작"
            else -> "Ⅱ 수집 일시정지"
        }

        toggleButton.background = roundedBackground(
            when {
                !enabled -> colorPrimary
                paused -> Color.rgb(39, 105, 202)
                else -> Color.rgb(220, 145, 48)
            },
            12
        )
    }

    private fun refreshList() {
        val today = database.getCurrentWorkDate()
        val calls = database.getCallsForDate(today)

        val totalFare = calls.sumOf { it.fare }
        val averageFare =
            if (calls.isNotEmpty()) totalFare / calls.size else 0

        summaryText.text = buildString {
            append("수집 날짜\n")
            append(displayDate(today))
            append("\n\n")

            append("수집 건수       ${calls.size}건\n")
            append("총 금액          ${String.format("%,d", totalFare)}원\n")
            append("평균 금액       ${String.format("%,d", averageFare)}원")
        }

        refreshDateSections()
        refreshLogs()
    }

    private fun refreshLogs() {
        if (!::logListContainer.isInitialized) return
        logListContainer.removeAllViews()

        val logs = database.getRecentPopupLogs(100)
        if (logs.isEmpty()) {
            val empty = createText(
                "아직 팝업 진단 기록이 없습니다. 상단 팝업이 감지되면 여기에 기록됩니다.",
                12f,
                colorSubText
            )
            empty.setPadding(0, dp(8), 0, dp(8))
            logListContainer.addView(empty)
            return
        }

        val logTimeFormat = SimpleDateFormat("MM-dd HH:mm:ss", Locale.KOREA)
        for (entry in logs) {
            val color = when (entry.level) {
                "ERROR" -> Color.rgb(190, 55, 55)
                "WARN" -> Color.rgb(180, 120, 35)
                else -> colorText
            }
            val line = createText(
                "[${logTimeFormat.format(Date(entry.logTime))}] [${entry.stage}] ${entry.message}",
                11f,
                color
            )
            line.setPadding(0, dp(5), 0, dp(5))
            logListContainer.addView(line)
            addDivider(logListContainer)
        }
    }

    private fun refreshDateSections() {
        dateListContainer.removeAllViews()

        val dates = database.getAvailableDates()

        if (dates.isEmpty()) {
            val emptyCard = createCard()

            val emptyText = createText(
                "아직 수집된 콜이 없습니다.\n\n콜 수집을 시작하면 이곳에 내역이 표시됩니다.",
                14f,
                colorSubText
            ).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(24), dp(12), dp(24))
                setLineSpacing(dp(4).toFloat(), 1f)
            }

            emptyCard.addView(emptyText)

            dateListContainer.addView(
                emptyCard,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(10)
                }
            )

            return
        }

        val today = database.getCurrentWorkDate()

        for (date in dates) {
            val calls = database.getCallsForDate(date)
            val expanded = expandedDates.contains(date)

            val totalFare = calls.sumOf { it.fare }
            val averageFare =
                if (calls.isNotEmpty()) totalFare / calls.size else 0

            val dateLabel = when (date) {
                today -> "${displayDate(date)} (오늘)"
                else -> displayDate(date)
            }

            val dateCard = createCard()

            // 날짜 제목과 CSV 버튼
            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val headerButton = TextView(this).apply {
                text = "$dateLabel\n${calls.size}건 수집"
                textSize = 14f
                setTextColor(colorText)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), dp(8), dp(8))

                setOnClickListener {
                    if (expandedDates.contains(date)) {
                        expandedDates.remove(date)
                    } else {
                        expandedDates.add(date)
                    }

                    refreshDateSections()
                }
            }

            headerRow.addView(
                headerButton,
                LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            )

            val csvButton = createButton(
                "CSV 저장",
                if (calls.isNotEmpty()) {
                    Color.rgb(232, 241, 255)
                } else {
                    Color.rgb(240, 242, 245)
                },
                if (calls.isNotEmpty()) {
                    colorPrimary
                } else {
                    colorSubText
                }
            ).apply {
                textSize = 12f
                isEnabled = calls.isNotEmpty()
                minWidth = dp(85)
                minHeight = dp(42)

                setOnClickListener {
                    exportCsv(date)
                }
            }

            headerRow.addView(
                csvButton,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )

            dateCard.addView(headerRow)

            // 펼침 상태 표시
            val expandText = createText(
                if (expanded) "▲ 내역 접기" else "▼ 내역 보기",
                12f,
                colorPrimary,
                true
            ).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(4))

                setOnClickListener {
                    if (expandedDates.contains(date)) {
                        expandedDates.remove(date)
                    } else {
                        expandedDates.add(date)
                    }

                    refreshDateSections()
                }
            }

            dateCard.addView(expandText)

            if (expanded) {
                addDivider(dateCard)

                val statsText = createText(
                    buildString {
                        append("수집 건수     ${calls.size}건\n")
                        append("총 매출        ${String.format("%,d", totalFare)}원\n")
                        append("평균 금액     ${String.format("%,d", averageFare)}원")
                    },
                    13f,
                    colorText
                ).apply {
                    setLineSpacing(dp(5).toFloat(), 1f)
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                    background = roundedBackground(
                        Color.rgb(246, 249, 253),
                        12
                    )
                }

                dateCard.addView(statsText)

                // 개별 콜 내역
                for ((index, call) in calls.withIndex()) {
                    val callCard = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(12), dp(12), dp(12))
                        background = roundedBackground(
                            Color.rgb(248, 250, 253),
                            12
                        )
                    }

                    val numberText = createText(
                        "CALL ${index + 1}   ·   ${timeFormat.format(Date(call.callTime))}",
                        12f,
                        colorPrimary,
                        true
                    )

                    callCard.addView(numberText)

                    val routeText = createText(
                        "${call.origin}  →  ${call.destination}",
                        15f,
                        colorText,
                        true
                    ).apply {
                        setPadding(0, dp(8), 0, dp(8))
                    }

                    callCard.addView(routeText)

                    val detailError = database.getDetailError(
                        call.origin,
                        call.destination,
                        call.isAffiliate,
                        call.hasWaypoint
                    )
                    val detailStatusText = when {
                        call.isAffiliate -> "상세주소 수집: 제휴 콜(수집 대상 제외)"
                        call.detailStatus == 1 && call.detailDestination.isNotBlank() ->
                            "상세주소 수집: 성공"
                        call.detailStatus == 2 ->
                            "상세주소 수집: 실패" +
                                    if (detailError.isNotBlank()) " / $detailError" else ""
                        detailError.isNotBlank() ->
                            "상세주소 수집: 진행 중 또는 미완료 / $detailError"
                        else -> "상세주소 수집: 미시도"
                    }
                    val detailStatusColor = when {
                        call.detailStatus == 1 && call.detailDestination.isNotBlank() ->
                            Color.rgb(35, 135, 85)
                        call.detailStatus == 2 -> Color.rgb(190, 75, 55)
                        else -> colorSubText
                    }
                    val detailStatusView = createText(
                        detailStatusText,
                        11f,
                        detailStatusColor,
                        call.detailStatus == 1
                    )
                    callCard.addView(detailStatusView)

                    if (call.detailDestination.isNotBlank()) {
                        val detailDestinationText = createText(
                            "상세 도착지: ${call.detailDestination}",
                            13f,
                            Color.rgb(35, 135, 85),
                            true
                        ).apply {
                            setPadding(0, 0, 0, dp(6))
                        }
                        callCard.addView(detailDestinationText)
                    }

                    val fareText = createText(
                        "${String.format("%,d", call.fare)}원",
                        19f,
                        Color.rgb(35, 105, 190),
                        true
                    )

                    callCard.addView(fareText)

                    val detailText = createText(
                        "거리: ${call.distance}\n" +
                                "제휴: ${if (call.isAffiliate) "예" else "아니오"}   ·   " +
                                "경유: ${if (call.hasWaypoint) "있음" else "없음"}",
                        12f,
                        colorSubText
                    ).apply {
                        setPadding(0, dp(8), 0, 0)
                        setLineSpacing(dp(3).toFloat(), 1f)
                    }

                    callCard.addView(detailText)

                    val callParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    callParams.topMargin = dp(9)

                    dateCard.addView(callCard, callParams)
                }
            }

            dateListContainer.addView(
                dateCard,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(12)
                }
            )
        }
    }

    private fun exportPopupLogs() {
        val logs = database.getRecentPopupLogs(500)
        if (logs.isEmpty()) {
            Toast.makeText(this, "내보낼 팝업 진단 로그가 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }

        popupExportRequested = true
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/csv"
            putExtra(Intent.EXTRA_TITLE, "상단_팝업_진단로그.csv")
        }
        startActivityForResult(intent, POPUP_CSV_REQUEST_CODE)
    }

    private fun exportPopupLogsToCsv(uri: Uri) {
        try {
            val logs = database.getRecentPopupLogs(500)
            fun csv(value: String): String =
                "\"" + value.replace("\"", "\"\"") + "\""

            val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)
            val preciseTimeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.KOREA)
            contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { writer ->
                writer.write("\uFEFF")
                writer.write(listOf("날짜", "시간", "수준", "단계", "원본 진단 내용").joinToString(",") { csv(it) })
                writer.write("\r\n")
                logs.asReversed().forEach { log ->
                    val date = Date(log.logTime)
                    val row = listOf(
                        dateFormat.format(date),
                        preciseTimeFormat.format(date),
                        log.level,
                        log.stage,
                        log.message
                    )
                    writer.write(row.joinToString(",") { csv(it) })
                    writer.write("\r\n")
                }
            } ?: throw IllegalStateException("파일을 저장할 수 없습니다.")
            Toast.makeText(this, "상단 팝업 진단 로그 ${logs.size}건을 CSV로 저장했습니다.", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "팝업 진단 로그 CSV 저장 실패: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun exportCsv(date: String) {
        val calls = database.getCallsForDate(date)

        if (calls.isEmpty()) {
            Toast.makeText(
                this,
                "내보낼 데이터가 없습니다.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        pendingExportDate = date

        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/csv"
            putExtra(Intent.EXTRA_TITLE, "daeri_calls_$date.csv")
        }

        startActivityForResult(intent, CSV_REQUEST_CODE)
    }

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == POPUP_CSV_REQUEST_CODE) {
            popupExportRequested = false
            if (resultCode == RESULT_OK) {
                val uri = data?.data
                if (uri != null) exportPopupLogsToCsv(uri)
            }
            return
        }

        if (requestCode == CSV_REQUEST_CODE && resultCode == RESULT_OK) {
            val uri: Uri = data?.data ?: return
            val exportDate = pendingExportDate ?: return

            try {
                val calls = database.getCallsForDate(exportDate)

                contentResolver.openOutputStream(uri)
                    ?.bufferedWriter(Charsets.UTF_8)
                    ?.use { writer ->

                        writer.write("\uFEFF")
                        writer.write("시간,출발지,일반 도착지,상세 도착지,상세주소 수집상태,상세주소 수집오류,금액,거리,제휴,경유\n")

                        calls.forEach { call ->
                            val detailError = database.getDetailError(
                                call.origin,
                                call.destination,
                                call.isAffiliate,
                                call.hasWaypoint
                            )
                            val detailStatus = when {
                                call.isAffiliate -> "제휴 콜(수집 대상 제외)"
                                call.detailStatus == 1 && call.detailDestination.isNotBlank() -> "성공"
                                call.detailStatus == 2 -> "실패"
                                detailError.isNotBlank() -> "진행 중 또는 미완료"
                                else -> "미시도"
                            }
                            val row = listOf(
                                timeFormat.format(Date(call.callTime)),
                                call.origin,
                                call.destination,
                                call.detailDestination,
                                detailStatus,
                                detailError,
                                call.fare.toString(),
                                call.distance,
                                if (call.isAffiliate) "예" else "아니오",
                                if (call.hasWaypoint) "있음" else "없음"
                            )

                            writer.write(
                                row.joinToString(",") {
                                    "\"${it.replace("\"", "\"\"")}\""
                                }
                            )

                            writer.write("\n")
                        }
                    }

                Toast.makeText(
                    this,
                    "$exportDate 데이터 CSV를 저장했습니다.",
                    Toast.LENGTH_SHORT
                ).show()

            } catch (e: Exception) {
                Toast.makeText(
                    this,
                    "CSV 저장 실패: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                pendingExportDate = null
            }

        } else if (requestCode == CSV_REQUEST_CODE) {
            pendingExportDate = null
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        database.close()
    }
}
