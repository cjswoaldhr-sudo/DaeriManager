
package com.daeri.manager

import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.ColorFilter
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.DecimalFormat

class MainActivity : AppCompatActivity() {

    companion object {
        private const val ACCESS_KEY = "MT20261117"
        private const val SETTINGS_FORMAT = "DaeriManagerSettings"
        private const val SETTINGS_VERSION = 1
        private const val PREF_RECOMMENDED_FARE = "recommendedFareEnabled"
        private const val PREF_WAYPOINT_PRIORITY = "waypointPriorityEnabled"
        private const val PREF_BLACKLIST_ENABLED = "destinationBlacklistEnabled"
        private const val PREF_BLACKLIST = "destinationBlacklist"
        private const val PREF_ORIGIN_DISTANCES = "originAcceptanceDistances"
        private const val PREF_ORIGIN_EXCLUSIONS = "originExclusionAreas"
        private const val PREF_SHORT_TIME_ENABLED = "shortTimeHoneyEnabled"
        private const val PREF_SHORT_TIME_MINUTES = "shortTimeHoneyMinutes"
        private const val PREF_SHORT_TIME_FARE = "shortTimeHoneyFare"

        private const val DEFAULT_ACCEPTANCE_DISTANCE = "3.0"
        private const val MIN_ACCEPTANCE_DISTANCE = 0.1
        private const val MAX_ACCEPTANCE_DISTANCE = 100.0

        private const val CHECKBOX_BLUE = 0xFF246BCE.toInt()
        private const val CHECKBOX_TEXT = 0xFF26374A.toInt()
    }

    private var accessibilityDialogShowing = false
    private var loginDialogShowing = false
    private var isLoadingSettings = false

    private lateinit var preferences: SharedPreferences
    private lateinit var intervalInput: EditText
    private lateinit var waypointMinPriceInput: EditText
    private lateinit var shortTimeMinutesInput: EditText
    private lateinit var shortTimeFareInput: EditText
    private lateinit var groupsContainer: LinearLayout


    private val collectorDatabase by lazy { CollectorDatabase(this) }

    private lateinit var exportSettingsLauncher: ActivityResultLauncher<String>
    private lateinit var exportAutomationCsvLauncher: ActivityResultLauncher<String>
    private lateinit var exportUnifiedDiagnosticsCsvLauncher: ActivityResultLauncher<String>
    private lateinit var importSettingsLauncher: ActivityResultLauncher<Array<String>>

    private data class DestinationViews(
        val row: LinearLayout,
        val enabled: androidx.appcompat.widget.SwitchCompat,
        val priority: Button,
        val destination: EditText,
        val price: EditText
    )

    private data class SavedDestination(
        val destination: String,
        val price: String,
        val enabled: Boolean,
        val priority: Int
    )

    private data class GroupViews(
        val container: LinearLayout,
        val origin: EditText,
        val acceptanceDistance: EditText,
        val destinationsContainer: LinearLayout,
        val destinationsToggle: Button,
        val destinations: MutableList<DestinationViews>,
        val isGlobal: Boolean = false
    )

    private data class DestinationPreset(
        var name: String,
        var destinations: MutableList<String>,
        var separateLines: Boolean = false
    )

    private val groups = mutableListOf<GroupViews>()

    // 삭제 버튼: 원래 버튼 모양과 크기는 그대로 두고 색만 빨갛게
    private fun styleDeleteButton(button: Button) {
        button.backgroundTintList = android.content.res.ColorStateList.valueOf(
            android.graphics.Color.parseColor("#D32F2F")
        )
        button.setTextColor(android.graphics.Color.WHITE)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun normalizeOrigin(value: String): String =
        value.replace(" ", "").replace('\u00A0', ' ').trim()

    // --------------------------------------------------
    // 체크박스 직접 그리기
    // --------------------------------------------------

    private inner class CheckboxIconDrawable(
        private val iconSize: Int,
        private val blue: Int
    ) : Drawable() {

        private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun draw(canvas: Canvas) {
            val bounds = bounds

            val size = minOf(
                iconSize,
                bounds.width(),
                bounds.height()
            )

            if (size <= 0) return

            val left = bounds.left + (bounds.width() - size) / 2f
            val top = bounds.top + (bounds.height() - size) / 2f

            val rect = RectF(
                left,
                top,
                left + size,
                top + size
            )

            val checked = state.contains(android.R.attr.state_checked)

            backgroundPaint.style = Paint.Style.FILL
            backgroundPaint.color =
                if (checked) blue else Color.WHITE

            canvas.drawRoundRect(
                rect,
                dp(4).toFloat(),
                dp(4).toFloat(),
                backgroundPaint
            )

            if (checked) {
                checkPaint.style = Paint.Style.STROKE
                checkPaint.color = Color.WHITE
                checkPaint.strokeWidth = dp(2).toFloat()
                checkPaint.strokeCap = Paint.Cap.ROUND
                checkPaint.strokeJoin = Paint.Join.ROUND

                val path = Path().apply {
                    moveTo(left + size * 0.23f, top + size * 0.52f)
                    lineTo(left + size * 0.43f, top + size * 0.70f)
                    lineTo(left + size * 0.78f, top + size * 0.31f)
                }

                canvas.drawPath(path, checkPaint)
            } else {
                backgroundPaint.style = Paint.Style.STROKE
                backgroundPaint.color = blue
                backgroundPaint.strokeWidth = dp(2).toFloat()

                canvas.drawRoundRect(
                    rect,
                    dp(4).toFloat(),
                    dp(4).toFloat(),
                    backgroundPaint
                )
            }
        }

        override fun isStateful(): Boolean = true

        override fun onStateChange(state: IntArray): Boolean {
            invalidateSelf()
            return true
        }

        override fun getIntrinsicWidth(): Int = iconSize

        override fun getIntrinsicHeight(): Int = iconSize

        override fun setAlpha(alpha: Int) {
            backgroundPaint.alpha = alpha
            checkPaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            backgroundPaint.colorFilter = colorFilter
            checkPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    // --------------------------------------------------
    // 체크박스 스타일
    // --------------------------------------------------

    private fun applyCheckboxStyle(checkBox: CheckBox) {
        checkBox.setButtonDrawable(null)
        checkBox.buttonDrawable = null

        checkBox.setCompoundDrawablesRelative(null, null, null, null)
        checkBox.compoundDrawablePadding = 0
        checkBox.buttonTintList = null

        checkBox.setButtonDrawable(
            CheckboxIconDrawable(dp(22), CHECKBOX_BLUE)
        )

        checkBox.setTextColor(CHECKBOX_TEXT)
        checkBox.textSize = 13f
        checkBox.gravity = Gravity.CENTER_VERTICAL
        checkBox.minHeight = dp(42)
        checkBox.setPadding(dp(4), dp(4), dp(4), dp(4))
        checkBox.refreshDrawableState()
    }

    // --------------------------------------------------
    // 숫자 콤마 처리
    // --------------------------------------------------

    private fun cleanNumber(value: String): String =
        value.replace(",", "").trim()

    private fun formatNumber(value: String): String {
        val digits = cleanNumber(value).filter { it.isDigit() }
        if (digits.isEmpty()) return ""

        return try {
            DecimalFormat("#,###").format(digits.toLong())
        } catch (e: Exception) {
            digits
        }
    }

    private fun addCommaFormatter(editText: EditText) {
        editText.addTextChangedListener(object : TextWatcher {
            private var formatting = false

            override fun beforeTextChanged(
                s: CharSequence?, start: Int, count: Int, after: Int
            ) {}

            override fun onTextChanged(
                s: CharSequence?, start: Int, before: Int, count: Int
            ) {}

            override fun afterTextChanged(s: Editable?) {
                if (formatting || s == null) return

                val original = s.toString()
                val cursor = editText.selectionStart
                    .coerceAtLeast(0)
                    .coerceAtMost(original.length)

                val digitsBeforeCursor =
                    original.substring(0, cursor).count { it.isDigit() }

                val formatted = formatNumber(original)
                if (original == formatted) return

                formatting = true
                editText.setText(formatted)

                var newCursor = 0
                var digitCount = 0

                while (newCursor < formatted.length &&
                    digitCount < digitsBeforeCursor
                ) {
                    if (formatted[newCursor].isDigit()) digitCount++
                    newCursor++
                }

                editText.setSelection(newCursor.coerceIn(0, formatted.length))
                formatting = false
                saveTextSettings()
            }
        })

        val current = editText.text.toString()
        val formatted = formatNumber(current)

        if (current != formatted) {
            editText.setText(formatted)
            editText.setSelection(formatted.length)
        }
    }

    // --------------------------------------------------
    // 초기화 및 파일 선택기
    // --------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        preferences = getSharedPreferences("DaeriSettings", MODE_PRIVATE)

        exportSettingsLauncher = registerForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) { uri ->
            if (uri != null) exportSettingsToFile(uri)
        }

        exportAutomationCsvLauncher = registerForActivityResult(
            ActivityResultContracts.CreateDocument("text/csv")
        ) { uri ->
            if (uri != null) exportAutomationReportsToCsv(uri)
        }



        exportUnifiedDiagnosticsCsvLauncher = registerForActivityResult(
            ActivityResultContracts.CreateDocument("text/csv")
        ) { uri ->
            if (uri != null) exportUnifiedDiagnosticsToCsv(uri)
        }

        importSettingsLauncher = registerForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) confirmImportSettings(uri)
        }

        if (preferences.getBoolean("accessGranted", false)) {
            showMainScreen()
        } else {
            showLoginScreen()
        }
    }

    // --------------------------------------------------
    // 설정 내보내기
    // --------------------------------------------------

    private fun connectCloudReports() {
        val savedToken = preferences.getString("supabase_access_token", "").orEmpty()
        if (savedToken.isBlank()) {
            showCloudReportLoginDialog()
            return
        }

        Thread {
            val valid = SupabaseReportSync.ensureValidSession(this)
            val sessionError = SupabaseReportSync.lastError
            if (valid) {
                val saved = try {
                    JSONArray(preferences.getString("automationReports", "[]") ?: "[]")
                } catch (_: Exception) { JSONArray() }
                val uploaded = SupabaseReportSync.uploadHistorical(this, saved)
                val syncError = SupabaseReportSync.lastError
                runOnUiThread {
                    if (uploaded >= 0) {
                        val message = if (uploaded > 0)
                            "클라우드 연결 완료\n기존 보고서 ${uploaded}건 업로드 완료"
                        else "클라우드 연결 완료\n기존 보고서는 이미 동기화됐거나 기록이 없습니다."
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    } else {
                        AlertDialog.Builder(this)
                            .setTitle("클라우드 연결 실패")
                            .setMessage(syncError.ifBlank { "보고서 연결에 실패했습니다." })
                            .setPositiveButton("확인", null)
                            .show()
                    }
                }
            } else {
                runOnUiThread {
                    if (sessionError.contains("최초 1회") || sessionError.contains("다시 로그인")) {
                        AlertDialog.Builder(this)
                            .setTitle("최초 1회 로그인 필요")
                            .setMessage(sessionError)
                            .setPositiveButton("로그인") { _, _ -> showCloudReportLoginDialog() }
                            .setNegativeButton("취소", null)
                            .show()
                    } else {
                        AlertDialog.Builder(this)
                            .setTitle("클라우드 연결 실패")
                            .setMessage(sessionError.ifBlank { "로그인 상태를 확인할 수 없습니다." })
                            .setPositiveButton("확인", null)
                            .show()
                    }
                }
            }
        }.start()
    }

    private fun showCloudReportLoginDialog() {
        val email = EditText(this).apply { hint = "이메일"; inputType = 33 }
        val password = EditText(this).apply { hint = "비밀번호"; inputType = 129 }
        val publishable = EditText(this).apply { hint = "Supabase Publishable key (sb_publishable_...)"; setText(preferences.getString("supabase_publishable_key", "")) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(email); addView(password); addView(publishable)
        }
        AlertDialog.Builder(this).setTitle("PC 보고서 로그인")
            .setMessage("PC 웹페이지에서 먼저 만든 계정으로 로그인하세요.\nPublishable key는 기존 설정을 그대로 사용하면 됩니다.")
            .setView(box)
            .setPositiveButton("로그인") { _, _ ->
                val emailValue = email.text.toString().trim()
                val passwordValue = password.text.toString()
                val keyValue = publishable.text.toString().trim()
                Thread {
                    preferences.edit().putString("supabase_publishable_key", keyValue).apply()
                    val ok = SupabaseReportSync.signIn(this, emailValue, passwordValue)
                    val error = SupabaseReportSync.lastError
                    if (ok) {
                        val saved = try {
                            JSONArray(preferences.getString("automationReports", "[]") ?: "[]")
                        } catch (_: Exception) { JSONArray() }
                        val uploaded = SupabaseReportSync.uploadHistorical(this, saved)
                        val syncError = SupabaseReportSync.lastError
                        runOnUiThread {
                            if (uploaded >= 0) {
                                val message = if (uploaded > 0)
                                    "클라우드 연결 완료\n기존 보고서 ${uploaded}건 업로드 완료"
                                else "클라우드 연결 완료\n기존 보고서는 이미 동기화됐거나 기록이 없습니다."
                                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                            } else {
                                AlertDialog.Builder(this)
                                    .setTitle("기존 기록 업로드 실패")
                                    .setMessage("클라우드 로그인은 성공했지만 기존 기록 전송이 거부됐습니다.\n\n오류 내용:\n${syncError.ifBlank { "서버 응답을 확인할 수 없습니다." }}")
                                    .setPositiveButton("확인", null)
                                    .show()
                            }
                        }
                    } else {
                        runOnUiThread {
                            AlertDialog.Builder(this).setTitle("로그인 실패")
                                .setMessage(error.ifBlank { "이메일과 비밀번호를 확인해 주세요." })
                                .setPositiveButton("확인", null).show()
                        }
                    }
                }.start()
            }
            .setNegativeButton("취소", null).show()
    }

    private fun createSettingsJson(): JSONObject {
        saveTextSettings()

        val settings = JSONObject().apply {
            put(
                "intervalSeconds",
                preferences.getString("intervalSeconds", "0.5") ?: "0.5"
            )
            put(
                "waypointMinPrice",
                preferences.getString("waypointMinPrice", "0") ?: "0"
            )
            put(
                "excludeAffiliate",
                preferences.getBoolean("excludeAffiliate", true)
            )
            put(
                PREF_RECOMMENDED_FARE,
                preferences.getBoolean(PREF_RECOMMENDED_FARE, false)
            )
            put(
                PREF_WAYPOINT_PRIORITY,
                preferences.getBoolean(PREF_WAYPOINT_PRIORITY, true)
            )
            put(
                PREF_BLACKLIST_ENABLED,
                preferences.getBoolean(PREF_BLACKLIST_ENABLED, true)
            )
            put(
                PREF_BLACKLIST,
                JSONArray(
                    preferences.getString(PREF_BLACKLIST, "[]") ?: "[]"
                )
            )
            put(
                "longDistanceRules",
                JSONArray(
                    preferences.getString("longDistanceRules", "[]") ?: "[]"
                )
            )
            put(
                PREF_ORIGIN_DISTANCES,
                JSONArray(
                    preferences.getString(PREF_ORIGIN_DISTANCES, "[]") ?: "[]"
                )
            )
            put(
                PREF_ORIGIN_EXCLUSIONS,
                JSONArray(
                    preferences.getString(PREF_ORIGIN_EXCLUSIONS, "[]") ?: "[]"
                )
            )
            put(
                "destinationPresets",
                JSONArray(
                    preferences.getString("destinationPresets", "[]") ?: "[]"
                )
            )
            put(PREF_SHORT_TIME_MINUTES, preferences.getInt(PREF_SHORT_TIME_MINUTES, 5))
            put(PREF_SHORT_TIME_FARE, preferences.getInt(PREF_SHORT_TIME_FARE, 12000))
            put(PREF_SHORT_TIME_ENABLED, preferences.getBoolean(PREF_SHORT_TIME_ENABLED, false))
        }

        return JSONObject().apply {
            put("format", SETTINGS_FORMAT)
            put("version", SETTINGS_VERSION)
            put("exportedAt", System.currentTimeMillis())
            put("settings", settings)
        }
    }

    private fun startExportSettings() {
        try {
            saveTextSettings()
            exportSettingsLauncher.launch("DaeriManager_설정.json")
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "설정 내보내기를 시작하지 못했습니다.",
                Toast.LENGTH_LONG
            ).show()
            android.util.Log.e("DaeriManager", "설정 내보내기 시작 실패", e)
        }
    }

    private fun exportSettingsToFile(uri: Uri) {
        try {
            val json = createSettingsJson()

            contentResolver.openOutputStream(uri)?.use { output ->
                output.write(json.toString(2).toByteArray(Charsets.UTF_8))
                output.flush()
            } ?: throw Exception("파일을 저장할 수 없습니다.")

            Toast.makeText(
                this, "설정 파일을 저장했습니다.", Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Toast.makeText(
                this, "설정 저장 실패: ${e.message}", Toast.LENGTH_LONG
            ).show()
            android.util.Log.e("DaeriManager", "설정 파일 저장 실패", e)
        }
    }

    // --------------------------------------------------
    // 설정 가져오기
    // --------------------------------------------------

    private fun startImportSettings() {
        importSettingsLauncher.launch(
            arrayOf(
                "application/json",
                "text/json",
                "application/octet-stream"
            )
        )
    }

    private fun confirmImportSettings(uri: Uri) {
        AlertDialog.Builder(this)
            .setTitle("설정 가져오기")
            .setMessage(
                "가져온 설정으로 현재 설정을 모두 교체할까요?\n\n" +
                        "출발지, 목적지, 금액, 체크 상태, 블랙리스트, " +
                        "목적지 그룹 및 기타 설정이 교체됩니다.\n\n" +
                        "현재 설정을 먼저 내보내 두는 것을 권장합니다."
            )
            .setPositiveButton("가져오기") { _, _ ->
                importSettingsFromFile(uri)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun importSettingsFromFile(uri: Uri) {
        try {
            val jsonText = contentResolver.openInputStream(uri)?.use {
                it.bufferedReader(Charsets.UTF_8).readText()
            } ?: throw Exception("파일을 읽을 수 없습니다.")

            val root = JSONObject(jsonText)

            if (root.optString("format") != SETTINGS_FORMAT) {
                throw Exception("DaeriManager 설정 파일이 아닙니다.")
            }

            if (root.optInt("version", -1) != SETTINGS_VERSION) {
                throw Exception("지원하지 않는 설정 파일 버전입니다.")
            }

            val settings = root.optJSONObject("settings")
                ?: throw Exception("설정 데이터가 없습니다.")

            val rules = settings.optJSONArray("longDistanceRules")
                ?: throw Exception("출발지 및 목적지 데이터가 없습니다.")

            val presets = settings.optJSONArray("destinationPresets") ?: JSONArray()

            for (i in 0 until rules.length()) {
                val item = rules.optJSONObject(i)
                    ?: throw Exception("출발지 설정 데이터가 올바르지 않습니다.")

                if (
                    item.optString("origin", "").length > 500 ||
                    item.optString("destination", "").length > 500 ||
                    item.optString("price", "").length > 30
                ) {
                    throw Exception("설정 데이터의 길이가 올바르지 않습니다.")
                }

                val priority = if (item.has("priority")) {
                    item.optInt("priority", -1)
                } else {
                    2
                }
                if (priority != 1 && priority != 2) {
                    throw Exception("목적지 규칙 분류는 1 또는 2만 사용할 수 있습니다.")
                }
            }

            for (i in 0 until presets.length()) {
                val item = presets.optJSONObject(i)
                    ?: throw Exception("목적지 그룹 데이터가 올바르지 않습니다.")

                if (item.optString("name", "").length > 200) {
                    throw Exception("목적지 그룹 이름이 너무 깁니다.")
                }
            }

            // 출발지별 자동 수락 거리
            // 구버전 설정 파일에는 항목이 없을 수 있으므로 빈 배열 허용
            val distanceArray =
                settings.optJSONArray(PREF_ORIGIN_DISTANCES) ?: JSONArray()

            val validatedDistances = JSONArray()
            val seenOrigins = mutableSetOf<String>()

            for (i in 0 until distanceArray.length()) {
                val item = distanceArray.optJSONObject(i)
                    ?: throw Exception("출발지 거리 설정 데이터가 올바르지 않습니다.")

                val origin = item.optString("origin", "").trim()
                val distanceText = item.optString(
                    "distance",
                    item.optString("distanceKm", DEFAULT_ACCEPTANCE_DISTANCE)
                ).trim()

                if (origin.length > 500) {
                    throw Exception("출발지 이름이 너무 깁니다.")
                }

                val distance = distanceText.toDoubleOrNull()
                    ?: throw Exception("출발지 거리가 올바른 숫자가 아닙니다.")

                if (
                    !distance.isFinite() ||
                    distance < MIN_ACCEPTANCE_DISTANCE ||
                    distance > MAX_ACCEPTANCE_DISTANCE
                ) {
                    throw Exception("출발지 거리는 0.1~100km 범위여야 합니다.")
                }

                val normalizedOrigin = normalizeOrigin(origin)

                if (!seenOrigins.add(normalizedOrigin)) {
                    throw Exception("같은 출발지의 거리 설정이 중복되어 있습니다.")
                }

                validatedDistances.put(JSONObject().apply {
                    put("origin", origin)
                    put("distance", distance.toString())
                })
            }

            val originExclusionArray =
                settings.optJSONArray(PREF_ORIGIN_EXCLUSIONS) ?: JSONArray()
            val originExclusionAreas = mutableListOf<String>()
            for (i in 0 until originExclusionArray.length()) {
                val area = originExclusionArray.optString(i, "").trim()
                if (area.length > 100) {
                    throw Exception("출발지 예외 지역은 하나당 100자 이하로 입력해주세요.")
                }
                if (area.isNotBlank()) originExclusionAreas.add(area)
            }

            val interval = settings.optString("intervalSeconds", "0.5")
            val waypointPrice = settings.optString("waypointMinPrice", "0")
            val excludeAffiliate = settings.optBoolean("excludeAffiliate", true)
            val recommendedFareEnabled =
                settings.optBoolean(PREF_RECOMMENDED_FARE, false)
            val waypointPriorityEnabled =
                settings.optBoolean(PREF_WAYPOINT_PRIORITY, true)
            val shortTimeMinutes = settings.optInt(PREF_SHORT_TIME_MINUTES, 5)
            val shortTimeFare = settings.optInt(PREF_SHORT_TIME_FARE, 12000)
            val shortTimeEnabled = settings.optBoolean(PREF_SHORT_TIME_ENABLED, false)

            if (shortTimeMinutes !in 1..60 || shortTimeFare !in 0..1000000) {
                throw Exception("단시간 꿀카드 시간은 1~60분, 금액은 0~1,000,000원 범위여야 합니다.")
            }

            val blacklistEnabled =
                settings.optBoolean(PREF_BLACKLIST_ENABLED, true)

            val blacklistArray =
                settings.optJSONArray(PREF_BLACKLIST) ?: JSONArray()

            val blacklistWords = mutableListOf<String>()

            for (i in 0 until blacklistArray.length()) {
                val word = blacklistArray.optString(i, "").trim()

                if (word.length > 100) {
                    throw Exception("블랙리스트 단어가 너무 깁니다.")
                }

                if (word.isNotBlank()) {
                    blacklistWords.add(word)
                }
            }

            val intervalNumber = interval.toDoubleOrNull()
                ?: throw Exception("새로고침 간격이 올바르지 않습니다.")

            if (intervalNumber !in 0.1..10.0) {
                throw Exception("새로고침 간격은 0.1~10초 범위여야 합니다.")
            }

            val waypointNumber = cleanNumber(waypointPrice).toIntOrNull()
                ?: throw Exception("경유 최소 금액이 올바르지 않습니다.")

            if (waypointNumber < 0) {
                throw Exception("경유 최소 금액은 0 이상이어야 합니다.")
            }

            preferences.edit()
                .putString("intervalSeconds", interval)
                .putString("waypointMinPrice", cleanNumber(waypointPrice))
                .putBoolean("excludeAffiliate", excludeAffiliate)
                .putBoolean(PREF_RECOMMENDED_FARE, recommendedFareEnabled)
                .putBoolean(PREF_WAYPOINT_PRIORITY, waypointPriorityEnabled)
                .putBoolean(PREF_BLACKLIST_ENABLED, blacklistEnabled)
                .putInt(PREF_SHORT_TIME_MINUTES, shortTimeMinutes)
                .putInt(PREF_SHORT_TIME_FARE, shortTimeFare)
                .putBoolean(PREF_SHORT_TIME_ENABLED, shortTimeEnabled)
                .putString(
                    PREF_BLACKLIST,
                    JSONArray(blacklistWords.distinctBy {
                        it.replace(" ", "").replace('\u00A0', ' ')
                    }).toString()
                )
                .putString("longDistanceRules", rules.toString())
                .putString(PREF_ORIGIN_DISTANCES, validatedDistances.toString())
                .putString(
                    PREF_ORIGIN_EXCLUSIONS,
                    JSONArray(originExclusionAreas.distinctBy { normalizeOrigin(it) }).toString()
                )
                .putString("destinationPresets", presets.toString())
                .apply()

            showMainScreen()

            Toast.makeText(
                this, "설정을 성공적으로 가져왔습니다.", Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Toast.makeText(
                this, "설정 가져오기 실패: ${e.message}", Toast.LENGTH_LONG
            ).show()
            android.util.Log.e("DaeriManager", "설정 파일 가져오기 실패", e)
        }
    }

    // --------------------------------------------------
    // 설정 파일 버튼 추가
    // --------------------------------------------------

    private fun addSettingsTransferButtons() {
        val parent = groupsContainer.parent as? ViewGroup ?: return

        val transferRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val exportButton = Button(this).apply {
            text = "설정 내보내기"
            textSize = 13f
            minHeight = dp(48)
            setOnClickListener { startExportSettings() }
        }

        val importButton = Button(this).apply {
            text = "설정 가져오기"
            textSize = 13f
            minHeight = dp(48)
            setOnClickListener { startImportSettings() }
        }

        transferRow.addView(
            exportButton,
            LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(4)
            }
        )
        transferRow.addView(
            importButton,
            LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginStart = dp(4)
            }
        )

        val index = parent.indexOfChild(groupsContainer)
        parent.addView(
            transferRow,
            index + 1,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
        )
    }

    // --------------------------------------------------
    // 인증 화면
    // --------------------------------------------------

    private fun showLoginScreen() {
        if (loginDialogShowing || isFinishing) return
        loginDialogShowing = true

        val input = EditText(this).apply {
            hint = "인증키 입력"
            setSingleLine(true)
            inputType =
                android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
            addView(
                input,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(55)
                )
            )
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("카카오 대리매니저 인증")
            .setMessage("허가된 사용자만 이용할 수 있습니다.\n인증키를 입력하세요.")
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("인증", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val enteredKey = input.text.toString()

                if (enteredKey.isNotEmpty() &&
                    secureCompare(enteredKey, ACCESS_KEY)
                ) {
                    preferences.edit().putBoolean("accessGranted", true).apply()
                    loginDialogShowing = false
                    dialog.dismiss()
                    showMainScreen()
                } else {
                    input.text.clear()
                    input.error = "인증키가 올바르지 않습니다."
                }
            }
        }

        dialog.setOnDismissListener { loginDialogShowing = false }
        dialog.show()
        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        )
    }

    private fun secureCompare(a: String, b: String): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        return MessageDigest.isEqual(
            digest.digest(a.toByteArray(Charsets.UTF_8)),
            digest.digest(b.toByteArray(Charsets.UTF_8))
        )
    }

    // --------------------------------------------------
    // 메인 화면
    // --------------------------------------------------

    private fun showMainScreen() {
        isLoadingSettings = true

        setContentView(R.layout.activity_main)

        val startButton = findViewById<Button>(R.id.startButton)
        val statusText = findViewById<TextView>(R.id.statusText)
        findViewById<TextView>(R.id.appVersionText).text =
            "현재 앱 버전 ${BuildConfig.VERSION_NAME}"
        val excludeAffiliate = findViewById<CheckBox>(R.id.excludeAffiliate)
        val addGroupButton = findViewById<Button>(R.id.addGroupButton)
        val helpButton = findViewById<Button>(R.id.helpButton)

        intervalInput = findViewById(R.id.intervalInput)
        waypointMinPriceInput = findViewById(R.id.waypointMinPriceInput)
        groupsContainer = findViewById(R.id.groupsContainer)

        val waypointSettingsSection =
            findViewById<LinearLayout>(R.id.waypointSettingsSection)
        waypointSettingsSection?.apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(245, 248, 252))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.rgb(210, 220, 232))
            }
        }
        findViewById<TextView>(R.id.waypointSettingsTitle).apply {
            text = "▶ 경유콜 설정"
            textSize = 14f
            setTextColor(Color.rgb(35, 55, 80))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        findViewById<TextView>(R.id.waypointSettingsDescription).apply {
            textSize = 11f
            setTextColor(Color.rgb(125, 135, 148))
        }
        findViewById<TextView>(R.id.waypointMinPriceLabel).apply {
            textSize = 12f
            setTextColor(Color.rgb(82, 97, 118))
        }
        waypointMinPriceInput.apply {
            layoutParams = layoutParams.apply { height = dp(44) }
            setTextColor(Color.BLACK)
            setHintTextColor(Color.rgb(145, 155, 168))
            textSize = 13f
        }

        applyCheckboxStyle(excludeAffiliate)
        excludeAffiliate.isChecked =
            preferences.getBoolean("excludeAffiliate", true)

        excludeAffiliate.text = "제휴콜 제외"

        val waypointPriorityCheckBox = CheckBox(this).apply {
            text = "경유콜 우선수락"
            contentDescription = "비제휴 경유콜 우선순위 설정"
            applyCheckboxStyle(this)
            isChecked = preferences.getBoolean(PREF_WAYPOINT_PRIORITY, true)
            refreshDrawableState()
        }

        val recommendedFareCheckBox = CheckBox(this).apply {
            text = "추천가콜 활성"
            contentDescription = "추천가 콜 설정"
            applyCheckboxStyle(this)
            isChecked = preferences.getBoolean(PREF_RECOMMENDED_FARE, false)
            refreshDrawableState()
        }

        val blacklistCheckBox = CheckBox(this).apply {
            text = "목적지 블랙리스트사용"
            contentDescription = "목적지 블랙리스트 설정"
            applyCheckboxStyle(this)
            isChecked = preferences.getBoolean(PREF_BLACKLIST_ENABLED, true)
            refreshDrawableState()
        }

        val blacklistButton = Button(this).apply {
            text = "블랙리스트 단어 관리"
            textSize = 13f
            minHeight = dp(42)
            setOnClickListener { showBlacklistEditor() }
        }

        val originExclusionButton = Button(this).apply {
            text = "출발지 예외 지역 관리"
            textSize = 13f
            minHeight = dp(42)
            setOnClickListener { showOriginExclusionEditor() }
        }

        val areaDictionaryButton = Button(this).apply {
            text = "천안·아산 행정구역 사전 보기"
            textSize = 12f
            minHeight = dp(38)
            setOnClickListener { showAdministrativeAreaDictionary() }
        }

        val areaMapButton = Button(this).apply {
            text = "천안·아산 행정구역 지도 보기"
            textSize = 12f
            minHeight = dp(38)
            setOnClickListener { AdministrativeAreaMapDialog(this@MainActivity).show() }
        }

        val shortTimeHoneySection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(245, 248, 252))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.rgb(210, 220, 232))
            }
        }
        shortTimeHoneySection.addView(TextView(this).apply {
            text = "▶ 단시간 꿀카드"
            textSize = 14f
            setTextColor(Color.rgb(35, 55, 80))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        val shortTimeInputsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        shortTimeMinutesInput = EditText(this).apply {
            hint = ""
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            textSize = 13f
            setTextColor(Color.BLACK)
            setHintTextColor(Color.rgb(145, 155, 168))
        }
        shortTimeFareInput = EditText(this).apply {
            hint = ""
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            textSize = 13f
            setTextColor(Color.BLACK)
            setHintTextColor(Color.rgb(145, 155, 168))
        }
        val shortTimeMinutesField = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(shortTimeMinutesInput, LinearLayout.LayoutParams(0, dp(44), 1f))
            addView(TextView(this@MainActivity).apply {
                text = "(분 운행)"
                textSize = 11f
                setTextColor(Color.rgb(125, 135, 148))
            })
        }
        val shortTimeFareField = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(shortTimeFareInput, LinearLayout.LayoutParams(0, dp(44), 1f))
            addView(TextView(this@MainActivity).apply {
                text = "(최소가격)"
                textSize = 11f
                setTextColor(Color.rgb(125, 135, 148))
            })
        }
        shortTimeInputsRow.addView(shortTimeMinutesField, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
            marginEnd = dp(6)
        })
        shortTimeInputsRow.addView(shortTimeFareField, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
            marginStart = dp(6)
        })
        shortTimeHoneySection.addView(shortTimeInputsRow)

        (excludeAffiliate.parent as? ViewGroup)?.let { parent ->
            val index = parent.indexOfChild(excludeAffiliate)

            if (index >= 0) {
                parent.removeView(excludeAffiliate)

                val firstRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val secondRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                fun createOptionCellParams() = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                )

                firstRow.addView(excludeAffiliate, createOptionCellParams())
                firstRow.addView(recommendedFareCheckBox, createOptionCellParams())
                secondRow.addView(waypointPriorityCheckBox, createOptionCellParams())
                secondRow.addView(blacklistCheckBox, createOptionCellParams())

                parent.addView(firstRow, index)
                parent.addView(
                    secondRow,
                    index + 1,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(2)
                    }
                )
                parent.addView(
                    blacklistButton,
                    index + 2,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(44)
                    ).apply {
                        topMargin = dp(4)
                    }
                )

                parent.addView(
                    originExclusionButton,
                    index + 3,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(42)
                    ).apply {
                        topMargin = dp(4)
                    }
                )

                parent.addView(
                    areaDictionaryButton,
                    index + 4,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(38)
                    ).apply {
                        topMargin = dp(3)
                    }
                )

                parent.addView(
                    areaMapButton,
                    index + 5,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(38)
                    ).apply {
                        topMargin = dp(3)
                    }
                )
                parent.addView(
                    shortTimeHoneySection,
                    index + 6,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(8)
                    }
                )
            }
        }

        intervalInput.setText(preferences.getString("intervalSeconds", "0.5"))
        waypointMinPriceInput.setText(
            formatNumber(preferences.getString("waypointMinPrice", "0") ?: "0")
        )

        addCommaFormatter(waypointMinPriceInput)
        shortTimeMinutesInput.setText(
            preferences.getInt(PREF_SHORT_TIME_MINUTES, 5).toString()
        )
        shortTimeFareInput.setText(
            formatNumber(preferences.getInt(PREF_SHORT_TIME_FARE, 12000).toString())
        )
        addCommaFormatter(shortTimeFareInput)

        // 저장된 출발지와 목적지 설정을 먼저 복원
        loadRules()

        // 화면 복원이 끝났으므로 자동 저장 허용
        isLoadingSettings = false

        // 복원된 설정을 정상적인 형식으로 저장
        saveTextSettings()

        addSettingsTransferButtons()

        helpButton.setOnClickListener { showHelpDialog() }

        val reportsButton = Button(this).apply {
            text = "자동화 판정 보고서"
            textSize = 13f
            minHeight = dp(44)
            setOnClickListener { showAutomationReportsDialog() }
        }
        (helpButton.parent as? ViewGroup)?.let { parent ->
            val index = parent.indexOfChild(helpButton)
            if (index >= 0) {
                parent.addView(reportsButton, index + 1, ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
                ))
            }
        }

        val cloudButton = Button(this).apply {
            text = "PC 보고서 연결"
            textSize = 13f
            minHeight = dp(44)
            setOnClickListener { connectCloudReports() }
        }
        (helpButton.parent as? ViewGroup)?.let { parent ->
            val index = parent.indexOfChild(reportsButton)
            if (index >= 0) parent.addView(cloudButton, index + 1, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
            ))
        }

        excludeAffiliate.setOnCheckedChangeListener { _, isChecked ->
            preferences.edit().putBoolean("excludeAffiliate", isChecked).apply()
            Thread {
                SupabaseReportSync.uploadAffiliateSetting(this, isChecked)
            }.start()

            Toast.makeText(
                this,
                if (isChecked) "제휴 콜 제외: ON" else "제휴 콜 제외: OFF",
                Toast.LENGTH_SHORT
            ).show()
        }

        waypointPriorityCheckBox.setOnCheckedChangeListener { _, isChecked ->
            preferences.edit()
                .putBoolean(PREF_WAYPOINT_PRIORITY, isChecked)
                .apply()

            Toast.makeText(
                this,
                if (isChecked) "비제휴 경유콜 우선 수락: ON" else "경유콜 우선순위: OFF",
                Toast.LENGTH_SHORT
            ).show()
        }

        recommendedFareCheckBox.setOnCheckedChangeListener { _, isChecked ->
            preferences.edit()
                .putBoolean(PREF_RECOMMENDED_FARE, isChecked)
                .apply()

            Toast.makeText(
                this,
                if (isChecked) "추천가 콜: ON" else "추천가 콜: OFF",
                Toast.LENGTH_SHORT
            ).show()
        }

        blacklistCheckBox.setOnCheckedChangeListener { _, isChecked ->
            preferences.edit()
                .putBoolean(PREF_BLACKLIST_ENABLED, isChecked)
                .apply()

            Toast.makeText(
                this,
                if (isChecked) "목적지 블랙리스트: ON" else "목적지 블랙리스트: OFF",
                Toast.LENGTH_SHORT
            ).show()
        }

        intervalInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?, start: Int, count: Int, after: Int
            ) {}

            override fun onTextChanged(
                s: CharSequence?, start: Int, before: Int, count: Int
            ) {
                saveTextSettings()
            }

            override fun afterTextChanged(s: Editable?) {}
        })

        waypointMinPriceInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?, start: Int, count: Int, after: Int
            ) {}

            override fun onTextChanged(
                s: CharSequence?, start: Int, before: Int, count: Int
            ) {
                saveTextSettings()
            }

            override fun afterTextChanged(s: Editable?) {}
        })

        shortTimeMinutesInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val minutes = s?.toString()?.toIntOrNull()
                if (!isLoadingSettings && minutes != null && minutes in 1..60) {
                    preferences.edit().putInt(PREF_SHORT_TIME_MINUTES, minutes).apply()
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        shortTimeFareInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val fare = cleanNumber(s?.toString().orEmpty()).toIntOrNull()
                if (!isLoadingSettings && fare != null && fare in 0..1000000) {
                    preferences.edit().putInt(PREF_SHORT_TIME_FARE, fare).apply()
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        addGroupButton.setOnClickListener {
            addGroup("", emptyList())
            saveTextSettings()
        }

        startButton.setOnClickListener {
            saveTextSettings()

            val interval = intervalInput.text.toString().toDoubleOrNull()
            if (interval == null || interval < 0.1 || interval > 10.0) {
                Toast.makeText(
                    this, "갱신 간격은 0.1초~10초로 입력해주세요.",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }

            val waypointMinPrice =
                cleanNumber(waypointMinPriceInput.text.toString()).toIntOrNull()

            if (waypointMinPrice == null || waypointMinPrice < 0) {
                Toast.makeText(
                    this, "경유 콜 최소 금액은 0 이상의 숫자로 입력해주세요.",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }

            // 출발지별 자동 수락 거리 검사
            for (group in groups) {
                if (group.isGlobal) continue
                val distanceText =
                    group.acceptanceDistance.text.toString().trim()
                val distance = distanceText.toDoubleOrNull()

                if (
                    distance == null ||
                    !distance.isFinite() ||
                    distance < MIN_ACCEPTANCE_DISTANCE ||
                    distance > MAX_ACCEPTANCE_DISTANCE
                ) {
                    val originName =
                        group.origin.text.toString().trim().ifBlank { "기본 출발지" }

                    Toast.makeText(
                        this,
                        "$originName 자동 수락 거리를 0.1~100km로 입력해주세요.",
                        Toast.LENGTH_LONG
                    ).show()

                    group.acceptanceDistance.requestFocus()
                    return@setOnClickListener
                }
            }

            var validRuleCount = 0

            for (group in groups) {
                for (destination in group.destinations) {
                    val destinationText =
                        destination.destination.text.toString().trim()
                    val priceText = cleanNumber(destination.price.text.toString())

                    if (destinationText.isBlank() && priceText.isBlank()) continue

                    val price = priceText.toIntOrNull()
                    if (price == null || price < 0) {
                        val message = if (destinationText.isBlank()) {
                            "전체 도착지 적용 금액을 숫자로 입력해주세요."
                        } else {
                            "$destinationText 최소 금액을 숫자로 입력해주세요."
                        }

                        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }

                    validRuleCount++
                }
            }

            if (validRuleCount == 0) {
                Toast.makeText(
                    this, "최소 금액을 하나 이상 입력해주세요.",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }

            if (!isAccessibilityEnabled()) {
                showAccessibilityDialog()
                return@setOnClickListener
            }

            preferences.edit().putBoolean("automationEnabled", true).apply()
            statusText.text = "자동화 실행 설정 완료"

            Toast.makeText(
                this, "자동화가 시작됩니다. 대리 앱으로 이동하세요.",
                Toast.LENGTH_LONG
            ).show()
        }
        // 진단로그는 출발지 추가 버튼 바로 아래, 화면의 가장 마지막에 배치한다.
        (addGroupButton.parent as? ViewGroup)?.let { parent ->
            val insertIndex = parent.indexOfChild(addGroupButton) + 1
            addUnifiedDiagnosticsSection(parent, insertIndex)
        }

    }

    // --------------------------------------------------
    // 통합 진단 로그: 자동화 판정 기록 표시 및 CSV 내보내기
    // --------------------------------------------------

    private data class UnifiedDiagnosticRow(
        val time: Long,
        val source: String,
        val level: String,
        val stage: String,
        val origin: String,
        val destination: String,
        val fare: String,
        val decision: String,
        val detail: String
    )

    private var unifiedDiagnosticsSummary: TextView? = null
    private var unifiedDiagnosticsList: LinearLayout? = null
    private var unifiedDiagnosticsExpanded = false
    private var pendingExportStartTime: Long? = null
    private var pendingExportEndTime: Long? = null

    private fun getUnifiedDiagnosticRows(
        startTime: Long? = null,
        endTime: Long? = null
    ): List<UnifiedDiagnosticRow> {
        val rows = mutableListOf<UnifiedDiagnosticRow>()

        val reports = try {
            JSONArray(preferences.getString("automationReports", "[]") ?: "[]")
        } catch (_: Exception) {
            JSONArray()
        }

        for (i in 0 until reports.length()) {
            val item = reports.optJSONObject(i) ?: continue
            val itemTime = item.optLong("time", 0L)
            if (startTime != null && itemTime < startTime) continue
            if (endTime != null && itemTime >= endTime) continue
            rows.add(
                UnifiedDiagnosticRow(
                    time = itemTime,
                    source = "자동화",
                    level = "INFO",
                    stage = item.optString("stage"),
                    origin = item.optString("origin").takeUnless { it == "null" }.orEmpty(),
                    destination = item.optString("destination").takeUnless { it == "null" }.orEmpty(),
                    fare = if (item.isNull("fare")) "" else item.optString("fare"),
                    decision = item.optString("decision"),
                    detail = buildString {
                        val callSource = item.optString("source")
                        if (callSource.isNotBlank()) append("콜출처=$callSource; ")
                        append(item.optString("detail"))
                    }
                )
            )
        }


        val popupLogs = try {
            if (startTime != null && endTime != null) {
                collectorDatabase.getPopupLogsBetween(startTime, endTime)
            } else {
                collectorDatabase.getRecentPopupLogs(2000)
            }
        } catch (_: Exception) {
            emptyList()
        }

        popupLogs.forEach { log ->
            rows.add(
                UnifiedDiagnosticRow(
                    time = log.logTime,
                    source = "팝업접근성",
                    level = log.level,
                    stage = log.stage,
                    origin = "",
                    destination = "",
                    fare = "",
                    decision = "",
                    detail = log.message
                )
            )
        }

        return rows.sortedByDescending { it.time }
    }

    private fun addUnifiedDiagnosticsSection(parent: ViewGroup, insertIndex: Int) {
        unifiedDiagnosticsExpanded = false
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFFF7F9FC.toInt())
                setStroke(dp(1), 0xFFB8C9E0.toInt())
                cornerRadius = dp(10).toFloat()
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "통합 진단 로그  ▾"
            textSize = 12f
            setTextColor(0xFF68778C.toInt())
            setTypeface(null, android.graphics.Typeface.BOLD)
            isClickable = true
            setPadding(0, dp(4), 0, dp(4))
        }
        header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val refreshButton = Button(this).apply {
            text = "새로고침"
            textSize = 10f
            minHeight = dp(32)
            minimumHeight = dp(32)
            setPadding(dp(5), 0, dp(5), 0)
            setOnClickListener { refreshUnifiedDiagnostics() }
        }
        header.addView(refreshButton)

        val clearButton = Button(this).apply {
            text = "로그 비우기"
            textSize = 10f
            minHeight = dp(32)
            minimumHeight = dp(32)
            setPadding(dp(5), 0, dp(5), 0)
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("통합 진단 로그 비우기")
                    .setMessage("자동화 진단 기록 전체를 삭제할까요? 콜 수집 데이터와 설정은 유지됩니다.")
                    .setPositiveButton("삭제") { _, _ ->
                        try {
                            // 자동화 진단 기록만 삭제한다. 콜 수집 데이터와 앱 설정은 유지한다.
                            preferences.edit().putString("automationReports", "[]").apply()
                            refreshUnifiedDiagnostics()
                            Toast.makeText(this@MainActivity, "통합 진단 로그 전체를 비웠습니다.", Toast.LENGTH_SHORT).show()
                        } catch (e: Exception) {
                            Toast.makeText(this@MainActivity, "로그 삭제 실패: ${e.message ?: "오류"}", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton("취소", null)
                    .show()
            }
        }
        header.addView(clearButton)

        val exportButton = Button(this).apply {
            text = "CSV 내보내기"
            textSize = 10f
            minHeight = dp(32)
            minimumHeight = dp(32)
            setPadding(dp(5), 0, dp(5), 0)
            setOnClickListener {
                showHourlyExportPicker(
                    title = "통합 진단로그 내보내기",
                    timestamps = getUnifiedDiagnosticRows().map { it.time }
                ) { start, end, fileLabel ->
                    pendingExportStartTime = start
                    pendingExportEndTime = end
                    exportUnifiedDiagnosticsCsvLauncher.launch("통합_진단로그_$fileLabel.csv")
                }
            }
        }
        header.addView(exportButton)
        card.addView(header)

        val diagnosticsCollectionToggle = CheckBox(this).apply {
            text = "통합진단로그 수집 (문제 발생 시에만 켜기)"
            textSize = 11f
            setTextColor(0xFF68778C.toInt())
            isChecked = preferences.getBoolean("unifiedDiagnosticsCollectionEnabled", false)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit()
                    .putBoolean("unifiedDiagnosticsCollectionEnabled", checked)
                    .apply()
                Toast.makeText(
                    this@MainActivity,
                    if (checked) "통합진단로그 수집을 켰습니다." else "통합진단로그 수집을 껐습니다.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        card.addView(diagnosticsCollectionToggle)

        val summary = TextView(this).apply {
            textSize = 11f
            setTextColor(0xFF68778C.toInt())
            setPadding(0, dp(5), 0, dp(5))
            visibility = android.view.View.GONE
        }
        unifiedDiagnosticsSummary = summary
        card.addView(summary)

        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        unifiedDiagnosticsList = list

        val scroll = ScrollView(this).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            addView(list)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(280)
            )
            visibility = android.view.View.GONE
        }
        card.addView(scroll)

        title.setOnClickListener {
            unifiedDiagnosticsExpanded = !unifiedDiagnosticsExpanded
            summary.visibility = if (unifiedDiagnosticsExpanded) android.view.View.VISIBLE else android.view.View.GONE
            scroll.visibility = if (unifiedDiagnosticsExpanded) android.view.View.VISIBLE else android.view.View.GONE
            title.text = if (unifiedDiagnosticsExpanded) "통합 진단 로그  ▴" else "통합 진단 로그  ▾"
        }

        parent.addView(
            card,
            insertIndex.coerceIn(0, parent.childCount),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
        )
        refreshUnifiedDiagnostics()
    }

    private fun refreshUnifiedDiagnostics() {
        val summary = unifiedDiagnosticsSummary ?: return
        val list = unifiedDiagnosticsList ?: return
        // 화면에는 자동화 판정 기록만 표시한다.
        // 상단 팝업 원본/파싱 기록은 통합진단로그 CSV 내보내기에만 포함한다.
        val rows = getUnifiedDiagnosticRows()
        val visibleRows = rows.filter { it.source == "자동화" }

        summary.text = "자동화 진단 기록 ${visibleRows.size}건 · 최근 기록 100건 표시"

        list.removeAllViews()
        if (visibleRows.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "화면에 표시할 자동화 진단 기록이 없습니다. 접근성 서비스를 켜고 카카오T대리 화면에서 테스트하세요."
                textSize = 12f
                setTextColor(0xFF8491A3.toInt())
                setPadding(0, dp(12), 0, dp(12))
            })
            return
        }

        val timeFormat = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.KOREA)
        visibleRows.take(100).forEach { row ->
            val item = TextView(this).apply {
                text = buildString {
                    append("[${timeFormat.format(java.util.Date(row.time))}] [${row.source}] ${row.stage}")
                    if (row.origin.isNotBlank() || row.destination.isNotBlank()) {
                        append("\n${row.origin.ifBlank { "출발지 미확인" }} → ${row.destination.ifBlank { "도착지 미확인" }}")
                    }
                    if (row.fare.isNotBlank()) append(" · ${row.fare}원")
                    if (row.decision.isNotBlank()) append("\n판정: ${row.decision}")
                    if (row.detail.isNotBlank()) append("\n${row.detail}")
                }
                textSize = 11f
                setTextColor(if (row.level == "ERROR") 0xFFD04444.toInt() else 0xFF26374A.toInt())
                setPadding(dp(8), dp(8), dp(8), dp(8))
                setTextIsSelectable(true)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.WHITE)
                    setStroke(dp(1), 0xFFE6EAF0.toInt())
                    cornerRadius = dp(7).toFloat()
                }
            }
            list.addView(item, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) })
        }
    }

    private fun showHourlyExportPicker(
        title: String,
        timestamps: List<Long>,
        onSelected: (Long, Long, String) -> Unit
    ) {
        val calendar = java.util.Calendar.getInstance()
        val buckets = timestamps.distinct().map { timestamp ->
            calendar.timeInMillis = timestamp
            calendar.set(java.util.Calendar.MINUTE, 0)
            calendar.set(java.util.Calendar.SECOND, 0)
            calendar.set(java.util.Calendar.MILLISECOND, 0)
            calendar.timeInMillis
        }.distinct().sortedDescending()
        if (buckets.isEmpty()) {
            Toast.makeText(this, "내보낼 기록이 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = buckets.map { start ->
            val end = start + 60L * 60L * 1000L
            val format = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.KOREA)
            "${format.format(java.util.Date(start))} ~ ${format.format(java.util.Date(end))}"
        }
        AlertDialog.Builder(this)
            .setTitle("$title\n내보낼 시간대를 선택해줘. 한 번에 1시간 분량만 저장해.")
            .setItems(labels.toTypedArray()) { _, which ->
                val start = buckets[which]
                val end = start + 60L * 60L * 1000L
                val fileLabel = java.text.SimpleDateFormat("yyyyMMdd_HH", java.util.Locale.KOREA)
                    .format(java.util.Date(start))
                onSelected(start, end, fileLabel)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    // 대리운전 근무일 기준: 당일 19:00부터 다음 날 05:00까지
    private fun showShiftExportPicker(
        title: String,
        timestamps: List<Long>,
        onSelected: (Long, Long, String) -> Unit
    ) {
        val calendar = java.util.Calendar.getInstance()

        fun shiftStart(timestamp: Long): Long? {
            calendar.timeInMillis = timestamp
            val hour = calendar.get(java.util.Calendar.HOUR_OF_DAY)
            if (hour !in 0..4 && hour < 19) return null
            if (hour < 5) calendar.add(java.util.Calendar.DAY_OF_MONTH, -1)
            calendar.set(java.util.Calendar.HOUR_OF_DAY, 19)
            calendar.set(java.util.Calendar.MINUTE, 0)
            calendar.set(java.util.Calendar.SECOND, 0)
            calendar.set(java.util.Calendar.MILLISECOND, 0)
            return calendar.timeInMillis
        }

        val shiftStarts = timestamps.mapNotNull { shiftStart(it) }.distinct().sortedDescending()
        if (shiftStarts.isEmpty()) {
            Toast.makeText(this, "19:00~다음 날 05:00 사이에 내보낼 기록이 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }

        fun showPeriods(weekly: Boolean) {
            val periods = if (!weekly) {
                shiftStarts.map { start -> start to (start + 10L * 60L * 60L * 1000L) }
            } else {
                shiftStarts.map { shiftDayStart ->
                    calendar.timeInMillis = shiftDayStart
                    val dayOfWeek = calendar.get(java.util.Calendar.DAY_OF_WEEK)
                    val daysSinceMonday = (dayOfWeek + 5) % 7
                    calendar.add(java.util.Calendar.DAY_OF_MONTH, -daysSinceMonday)
                    calendar.set(java.util.Calendar.HOUR_OF_DAY, 19)
                    calendar.set(java.util.Calendar.MINUTE, 0)
                    calendar.set(java.util.Calendar.SECOND, 0)
                    calendar.set(java.util.Calendar.MILLISECOND, 0)
                    val start = calendar.timeInMillis
                    calendar.add(java.util.Calendar.DAY_OF_MONTH, 7)
                    calendar.set(java.util.Calendar.HOUR_OF_DAY, 5)
                    start to calendar.timeInMillis
                }
            }.distinctBy { it.first }.sortedByDescending { it.first }

            val dayFormat = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.KOREA)
            val labels = periods.map { (start, end) ->
                if (weekly) {
                    "${dayFormat.format(java.util.Date(start))} 주간  (월 19:00 ~ 다음 주 월 05:00)"
                } else {
                    "${dayFormat.format(java.util.Date(start))}  (19:00 ~ 다음 날 05:00)"
                }
            }

            AlertDialog.Builder(this)
                .setTitle(if (weekly) "$title\n내보낼 주간 근무일을 선택해줘." else "$title\n내보낼 근무일을 선택해줘.")
                .setItems(labels.toTypedArray()) { _, which ->
                    val (start, end) = periods[which]
                    val fileLabel = if (weekly) {
                        java.text.SimpleDateFormat("yyyyMMdd_주간", java.util.Locale.KOREA)
                            .format(java.util.Date(start))
                    } else {
                        java.text.SimpleDateFormat("yyyyMMdd_근무일", java.util.Locale.KOREA)
                            .format(java.util.Date(start))
                    }
                    onSelected(start, end, fileLabel)
                }
                .setNegativeButton("취소", null)
                .show()
        }

        AlertDialog.Builder(this)
            .setTitle("$title\n추출 단위를 선택해줘.")
            .setItems(arrayOf("하루 단위 (19:00 ~ 다음 날 05:00)", "일주일 단위 (월요일 19:00 ~ 다음 주 월요일 05:00)")) { _, which ->
                showPeriods(weekly = which == 1)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun exportUnifiedDiagnosticsToCsv(uri: Uri) {
        try {
            val start = pendingExportStartTime
            val end = pendingExportEndTime
            val rows = getUnifiedDiagnosticRows(start, end).sortedBy { it.time }
            fun csv(value: String): String = "\"" + value.replace("\"", "\"\"") + "\""
            val dateFormat = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.KOREA)
            val timeFormat = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.KOREA)
            contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { writer ->
                writer.write("\uFEFF")
                writer.write(listOf("날짜", "시간", "로그종류", "수준", "단계", "출발지", "도착지", "금액(원)", "판정결과", "원본/세부내용")
                    .joinToString(",") { csv(it) })
                rows.forEach { row ->
                    val date = java.util.Date(row.time)
                    writer.newLine()
                    writer.write(listOf(
                        dateFormat.format(date),
                        timeFormat.format(date),
                        row.source,
                        row.level,
                        row.stage,
                        row.origin,
                        row.destination,
                        row.fare,
                        row.decision,
                        row.detail
                    ).joinToString(",") { csv(it) })
                }
            } ?: throw IllegalStateException("파일을 저장할 수 없습니다.")

            Toast.makeText(this, "선택한 1시간 통합 진단 로그 ${rows.size}건을 CSV로 저장했습니다.", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "통합 진단 로그 CSV 내보내기 실패: ${e.message ?: "오류"}", Toast.LENGTH_LONG).show()
        }
    }

    // 사용자 보고서에는 상세 화면에서 완료된 2차 최종 판정만 표시한다.
    // 1차 진입 판정과 그 외 진단 기록은 저장소에 남겨 상세 진단에 사용한다.
    private fun isUserFacingAutomationReport(item: JSONObject): Boolean {
        val stage = item.optString("stage")
        val isFirstStageRejected = stage == "FIRST_STAGE_REJECTED"
        val isLegacyFinalDecision =
            stage == "CALL_DECISION" &&
                item.optString("source") == "상세페이지 2차 최종 판정"
        if (!isFirstStageRejected && stage != "DETAIL_SECOND_STAGE_FINAL" && !isLegacyFinalDecision) {
            return false
        }
        // 1차 거절 기록은 제휴콜 제외 설정과 블랙리스트 여부에 관계없이 감사용으로 표시한다.
        if (isFirstStageRejected) return true
        // 목적지 블랙리스트는 1차 상세 진입 게이트에서 제외되므로 사용자 보고서에는 표시하지 않는다.
        val decisionText = item.optString("decision") + " " + item.optString("secondStageDecision")
        if (decisionText.contains("목적지 블랙리스트")) return false
        val detail = item.optString("detail")
        val isAffiliate = Regex("""(?:^|[;,])\s*제휴\s*=\s*true(?:[;,]|$)""")
            .containsMatchIn(detail) || item.optString("decision").contains("제외: 제휴 콜")
        val excludeAffiliate = preferences.getBoolean("excludeAffiliate", true)
        return !(excludeAffiliate && isAffiliate)
    }

    /**
     * 상세 주소와 상세 처리시간 기록을 최초 콜 판정 행에 합쳐 표시한다.
     * 세부 단계 원본은 저장소에 유지하되 보고서 화면에는 콜 한 건으로 묶는다.
     */
    private fun enrichAutomationReport(
        item: JSONObject,
        allReports: List<JSONObject>
    ): JSONObject {
        val enriched = JSONObject(item.toString())
        fun matchingStage(stage: String): JSONObject? {
            val itemFingerprint = item.optString("fingerprint")
            val itemFare = item.optInt("fare", -1)
            val itemDestination = item.optString("destination").trim().replace(" ", "")
            return allReports.asSequence()
                .filter { it.optString("stage") == stage }
                .filter { kotlin.math.abs(it.optLong("time", 0L) - item.optLong("time", 0L)) <= 60_000L }
                .filter { it.optInt("fare", -1) == itemFare }
                .map { candidate ->
                    val savedFingerprint = candidate.optString("fingerprint")
                    val exactFingerprint = savedFingerprint.isNotBlank() &&
                        itemFingerprint.isNotBlank() && savedFingerprint == itemFingerprint
                    val sameDestination = candidate.optString("destination").trim()
                        .replace(" ", "") == itemDestination && itemDestination.isNotBlank()
                    // 실제 출발지(origin)는 여러 콜에서 같을 수 있으므로 주소 보조 매칭에 사용하지 않는다.
                    Triple(candidate, exactFingerprint, sameDestination)
                }
                .filter { it.second || it.third }
                .minByOrNull { (candidate, exactFingerprint, sameRoute) ->
                    val fingerprintPenalty = if (exactFingerprint) 0L else 1_000_000L
                    val routePenalty = if (sameRoute) 0L else 1_000_000L
                    fingerprintPenalty + routePenalty +
                        kotlin.math.abs(candidate.optLong("time", 0L) - item.optLong("time", 0L))
                }?.first
        }

        val address = matchingStage("DETAIL_ADDRESSES_CAPTURED")
        if (address != null) {
            enriched.put("detailOrigin", address.optString("detailOrigin"))
            enriched.put("detailDestination", address.optString("detailDestination"))
            if (enriched.optString("actualOrigin").isBlank()) {
                enriched.put("actualOrigin", address.optString("actualOrigin"))
            }
        }

        listOf(
            "DETAIL_ADDRESS_TIMING" to "detailAddressTiming",
            "DETAIL_DECISION_TIMING" to "detailDecisionTiming",
            "DETAIL_CLOSE_TIMING" to "detailCloseTiming"
        ).forEach { (stage, field) ->
            matchingStage(stage)?.let { enriched.put(field, it.optString("detail")) }
        }
        return enriched
    }

    // 메인 화면의 자동화 진단 요약/진단 CSV는 기존 상세 기록을 계속 사용한다.
    private fun isAutomationDiagnosticRow(item: JSONObject): Boolean =
        item.optString("stage") in setOf(
            "CALL_DECISION", "AUTOMATION_CALL_DECISION", "DETAIL_SECOND_STAGE_FINAL",
            "FIRST_STAGE_REJECTED",
            "DETAIL_SECOND_STAGE_REJECTED", "DETAIL_SECOND_STAGE_ACCEPT_CANDIDATE",
            "CALL_TIMING", "DETAIL_ENTER_CLICKED", "DETAIL_ENTER_FAILED",
            "ACCEPT_CLICKED", "POPUP_ACCEPT_CLICKED", "POPUP_SELECT_CLICK_FAILED",
            "DETAIL_TIMEOUT", "PARSE_INCOMPLETE", "CANDIDATE_SELECTED",
            "CANDIDATE_NOT_SELECTED", "POPUP_PARSE_FAILED", "POPUP_PARSE_REJECTED",
            "POPUP_PARSE_TIMING"
        )

    private fun reportDistanceKm(item: JSONObject): Double? {
        val parts = item.optString("fingerprint").split("|")
        val raw = parts.lastOrNull().orEmpty()
        return Regex("""(\d+(?:\.\d+)?)\s*km""", RegexOption.IGNORE_CASE)
            .find(raw)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
    }

    private fun sameAutomationReportCall(a: JSONObject, b: JSONObject): Boolean {
        // 상단 팝업과 하단 콜카드는 같은 콜이어도 각각 별도 행으로 표시한다.
        if (isTopPopupAutomationReport(a) != isTopPopupAutomationReport(b)) return false
        fun normalize(value: String): String =
            value.lowercase(java.util.Locale.ROOT).replace(Regex("""[\s,，]"""), "")
        // origin은 운행 중 바뀌는 '내 위치'이므로 중복 판정 기준에서 제외한다.
        if (normalize(a.optString("destination")) != normalize(b.optString("destination"))) return false
        if (a.optInt("fare", -1) != b.optInt("fare", -1)) return false
        if (kotlin.math.abs(a.optLong("time", 0L) - b.optLong("time", 0L)) > 10 * 60 * 1000L) return false
        // 같은 목적지·금액·시간대의 콜은 거리/지문이 달라도 같은 콜로 본다.
        // 상세 진입 전후에 거리 문자열이 달라져 중복 카드가 생기는 것을 방지한다.
        return true
    }

    private fun isTopPopupAutomationReport(item: JSONObject): Boolean {
        val source = item.optString("source")
        val detail = item.optString("detail")
        return item.optString("stage").startsWith("POPUP_") ||
                source.contains("상단 팝업") ||
                detail.contains("선택출처=상단 팝업") ||
                detail.contains("발견유형=상단 팝업")
    }

    /**
     * 1차 상세 진입 판정과 상세 화면의 2차 최종 판정을 한 콜 보고서로 합친다.
     * 원본 진단 로그는 변경하지 않고 화면 표시용 JSONObject만 합성한다.
     */
    private fun mergeTwoStageAutomationReports(items: List<JSONObject>): List<JSONObject> {
        val merged = items.map { JSONObject(it.toString()) }.toMutableList()
        val consumed = mutableSetOf<Int>()

        fun normalize(value: String): String =
            value.lowercase(java.util.Locale.ROOT).replace(Regex("""[\\s,，]"""), "")

        for (secondIndex in merged.indices) {
            if (secondIndex in consumed) continue
            val second = merged[secondIndex]
            val secondDecision = second.optString("decision")
            if (secondDecision.contains("상세 확인")) continue

            val secondDestination = normalize(second.optString("destination"))
            if (secondDestination.isBlank()) continue
            val secondFare = second.optInt("fare", -1)

            val firstIndex = merged.indices
                .filter { it != secondIndex && it !in consumed }
                .filter { first ->
                    val candidate = merged[first]
                    val firstDecision = candidate.optString("decision")
                    isTopPopupAutomationReport(candidate) == isTopPopupAutomationReport(second) &&
                        firstDecision.contains("수락 후보") &&
                        firstDecision.contains("상세 확인") &&
                        candidate.optInt("fare", -1) == secondFare &&
                        kotlin.math.abs(second.optLong("time", 0L) - candidate.optLong("time", 0L)) <= 120_000L &&
                        normalize(candidate.optString("destination")).let { firstDestination ->
                            firstDestination.isNotBlank() &&
                                (firstDestination == secondDestination ||
                                    firstDestination.contains(secondDestination) ||
                                    secondDestination.contains(firstDestination))
                        }
                }
                .minByOrNull { first ->
                    kotlin.math.abs(second.optLong("time", 0L) - merged[first].optLong("time", 0L))
                } ?: continue

            val first = merged[firstIndex]
            first.put("secondStageDecision", secondDecision)
            first.put("secondStageTime", second.optLong("time", 0L))
            if (second.optString("detail").isNotBlank()) {
                first.put("secondStageDetail", second.optString("detail"))
            }
            if (second.optString("detailDestination").isNotBlank()) {
                first.put("detailDestination", second.optString("detailDestination"))
            }
            if (second.optString("detailOrigin").isNotBlank()) {
                first.put("detailOrigin", second.optString("detailOrigin"))
            }
            consumed.add(secondIndex)
        }

        return merged.filterIndexed { index, _ -> index !in consumed }
    }

    private fun uniqueAutomationReports(items: List<JSONObject>): List<JSONObject> {
        val unique = mutableListOf<JSONObject>()
        items.forEach { item ->
            val duplicateIndex = unique.indexOfFirst { previous ->
                sameAutomationReportCall(previous, item)
            }

            if (duplicateIndex < 0) {
                unique.add(item)
            } else {
                // 같은 콜이 상단 팝업과 하단 목록 양쪽에서 잡혔다면 상단 기록을 대표로 표시한다.
                val previous = unique[duplicateIndex]
                val itemIsPopup = isTopPopupAutomationReport(item)
                val previousIsPopup = isTopPopupAutomationReport(previous)
                val itemIsNewer = item.optLong("time", 0L) > previous.optLong("time", 0L)
                val preferred = if ((itemIsPopup && !previousIsPopup) ||
                    (itemIsPopup == previousIsPopup && itemIsNewer)
                ) item else previous
                val other = if (preferred === item) previous else item
                val combined = JSONObject(preferred.toString())

                // 중복 행을 하나로 줄이더라도 서로 다른 단계에서 수집한 판정 정보는 보존한다.
                if (combined.optString("secondStageDecision").isBlank() &&
                    other.optString("secondStageDecision").isNotBlank()
                ) {
                    combined.put("secondStageDecision", other.optString("secondStageDecision"))
                    combined.put("secondStageTime", other.optLong("secondStageTime", other.optLong("time", 0L)))
                }
                if (combined.optString("secondStageDetail").isBlank() &&
                    other.optString("secondStageDetail").isNotBlank()
                ) {
                    combined.put("secondStageDetail", other.optString("secondStageDetail"))
                }
                if (combined.optString("detailDestination").isBlank()) {
                    combined.put("detailDestination", other.optString("detailDestination"))
                }
                if (combined.optString("detailOrigin").isBlank()) {
                    combined.put("detailOrigin", other.optString("detailOrigin"))
                }
                val preferredDetail = combined.optString("detail")
                val otherDetail = other.optString("detail")
                if (otherDetail.isNotBlank() && otherDetail != preferredDetail) {
                    combined.put("detail", listOf(otherDetail, preferredDetail)
                        .filter { it.isNotBlank() }.distinct().joinToString(";"))
                }
                unique[duplicateIndex] = combined
            }
        }
        return unique
    }

    private fun automationReportDisplayDetail(item: JSONObject): String =
        when (item.optString("stage")) {
            "POPUP_PARSE_FAILED" -> "상단 팝업에서 콜 정보를 읽지 못해 자동 처리를 보류함."
            "POPUP_PARSE_REJECTED" -> "목적지 정보가 정상적으로 인식되지 않아 자동 처리를 보류함."
            else -> item.optString("detail")
        }

    // --------------------------------------------------
    // 목적지 블랙리스트 단어 관리
    // --------------------------------------------------

    private fun showBlacklistEditor() {
        val savedWords = mutableListOf<String>()

        try {
            val saved = preferences.getString(PREF_BLACKLIST, "[]") ?: "[]"
            val array = JSONArray(saved)

            for (i in 0 until array.length()) {
                val word = array.optString(i, "").trim()
                if (word.isNotBlank()) savedWords.add(word)
            }
        } catch (e: Exception) {
            android.util.Log.e("DaeriManager", "블랙리스트 읽기 실패", e)
        }

        val input = EditText(this).apply {
            hint = "제외할 도착지 단어를 입력하세요.\n쉼표 또는 줄바꿈으로 구분"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.BLACK)
            textSize = 15f
            gravity = Gravity.TOP
            inputType =
                android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 5
            maxLines = 10
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundResource(android.R.drawable.edit_text)
            setText(savedWords.joinToString("\n"))
        }

        val description = TextView(this).apply {
            text = "등록된 단어가 도착지에 포함되면 금액과 관계없이 제외합니다.\n" +
                    "출발지는 검사하지 않습니다.\n\n" +
                    "예시: 천안, 병천, 목천"
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(CHECKBOX_BLUE)
            setPadding(dp(8), dp(6), dp(8), dp(10))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
            addView(description)
            addView(
                input,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(180)
                )
            )
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("목적지 블랙리스트 관리")
            .setView(container)
            .setPositiveButton("저장", null)
            .setNegativeButton("취소", null)
            .setNeutralButton("전체 삭제", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val words = input.text.toString()
                    .split(Regex("[,，\\n]+"))
                    .map { it.trim() }
                    .filter { it.isNotBlank() }

                if (words.any { it.length > 100 }) {
                    input.error = "단어는 하나당 100자 이하로 입력해주세요."
                    return@setOnClickListener
                }

                val uniqueWords = words.distinctBy {
                    it.replace(" ", "").replace('\u00A0', ' ')
                }

                val array = JSONArray()
                uniqueWords.forEach { array.put(it) }

                preferences.edit()
                    .putString(PREF_BLACKLIST, array.toString())
                    .apply()

                Toast.makeText(
                    this,
                    "블랙리스트 ${uniqueWords.size}개 저장 완료",
                    Toast.LENGTH_SHORT
                ).show()

                dialog.dismiss()
            }

            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle("블랙리스트 전체 삭제")
                    .setMessage("등록된 블랙리스트 단어를 모두 삭제할까요?")
                    .setPositiveButton("삭제") { _, _ ->
                        preferences.edit()
                            .putString(PREF_BLACKLIST, "[]")
                            .apply()

                        Toast.makeText(
                            this, "블랙리스트를 모두 삭제했습니다.",
                            Toast.LENGTH_SHORT
                        ).show()

                        dialog.dismiss()
                    }
                    .setNegativeButton("취소", null)
                    .show()
            }
        }

        dialog.show()
    }

    // --------------------------------------------------
    // 출발지 예외 지역 관리
    // --------------------------------------------------

    private fun showOriginExclusionEditor() {
        val savedAreas = mutableListOf<String>()
        try {
            val array = JSONArray(
                preferences.getString(PREF_ORIGIN_EXCLUSIONS, "[]") ?: "[]"
            )
            for (i in 0 until array.length()) {
                val area = array.optString(i, "").trim()
                if (area.isNotBlank()) savedAreas.add(area)
            }
        } catch (e: Exception) {
            android.util.Log.e("DaeriManager", "출발지 예외 지역 읽기 실패", e)
        }

        val input = EditText(this).apply {
            hint = "제외할 출발지 동네를 입력하세요.\n쉼표 또는 줄바꿈으로 구분"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.BLACK)
            textSize = 15f
            gravity = Gravity.TOP
            inputType =
                android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 4
            maxLines = 8
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundResource(android.R.drawable.edit_text)
            setText(savedAreas.joinToString("\n"))
        }

        val description = TextView(this).apply {
            text = "등록한 동네에서 출발하는 콜은 거리와 관계없이 상세 분석 전에 제외합니다.\n" +
                "등록하지 않은 지역은 기존 허용 거리 설정을 그대로 적용합니다.\n\n" +
                "예시: 신부, 병천"
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(CHECKBOX_BLUE)
            setPadding(dp(8), dp(6), dp(8), dp(10))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
            addView(description)
            addView(input, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(160)
            ))
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("출발지 예외 지역 관리")
            .setView(container)
            .setPositiveButton("저장", null)
            .setNegativeButton("취소", null)
            .setNeutralButton("전체 삭제", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val areas = input.text.toString()
                    .split(Regex("[,，、;\\n]+"))
                    .map { it.trim() }
                    .filter { it.isNotBlank() }

                if (areas.any { it.length > 100 }) {
                    input.error = "지역 이름은 하나당 100자 이하로 입력해주세요."
                    return@setOnClickListener
                }

                val uniqueAreas = areas.distinctBy { normalizeOrigin(it) }
                val array = JSONArray()
                uniqueAreas.forEach { array.put(it) }

                preferences.edit()
                    .putString(PREF_ORIGIN_EXCLUSIONS, array.toString())
                    .apply()

                Toast.makeText(
                    this, "출발지 예외 지역 " + uniqueAreas.size + "개 저장 완료",
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
            }

            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle("출발지 예외 지역 전체 삭제")
                    .setMessage("등록된 출발지 예외 지역을 모두 삭제할까요?")
                    .setPositiveButton("삭제") { _, _ ->
                        preferences.edit()
                            .putString(PREF_ORIGIN_EXCLUSIONS, "[]")
                            .apply()
                        Toast.makeText(
                            this, "출발지 예외 지역을 모두 삭제했습니다.",
                            Toast.LENGTH_SHORT
                        ).show()
                        dialog.dismiss()
                    }
                    .setNegativeButton("취소", null)
                    .show()
            }
        }
        dialog.show()
    }

    // --------------------------------------------------
    // 도움말 화면
    // --------------------------------------------------

    // --------------------------------------------------
    // 자동화 판정 보고서 CSV 내보내기
    // --------------------------------------------------

    private fun exportAutomationReportsToCsv(uri: Uri) {
        try {
            val raw = preferences.getString("automationReports", "[]") ?: "[]"
            val reports = JSONArray(raw)

            fun csv(value: String): String =
                "\"" + value.replace("\"", "\"\"") + "\""

            fun stageName(stage: String): String = when (stage) {
                "DETAIL_SECOND_STAGE_FINAL" -> "2차 최종 판정"
                "FIRST_STAGE_REJECTED" -> "1차 진입 차단"
                "CALL_DECISION", "AUTOMATION_CALL_DECISION" -> "콜 판정"
                "CALL_TIMING" -> "처리시간"
                "DETAIL_ENTER_CLICKED" -> "상세 진입 시도"
                "DETAIL_ENTER_FAILED" -> "상세 진입 실패"
                "ACCEPT_CLICKED" -> "수락 처리 성공"
                "POPUP_ACCEPT_CLICKED" -> "상단 콜 선택 성공"
                "POPUP_SELECT_CLICK_FAILED" -> "콜 선택 클릭 실패"
                "DETAIL_TIMEOUT" -> "상세 화면 시간초과"
                "PARSE_INCOMPLETE" -> "콜 정보 인식 불완전"
                "CANDIDATE_SELECTED" -> "자동 처리 대상 선정"
                "CANDIDATE_NOT_SELECTED" -> "다른 콜 우선 처리"
                "POPUP_PARSE_FAILED" -> "상단 팝업 콜 정보 인식 실패"
                "POPUP_PARSE_REJECTED" -> "상단 팝업 목적지 인식 오류"
                else -> stage.ifBlank { "판정 기록" }
            }

            var exportedCount = 0

            val dateFormat = java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss",
                java.util.Locale.KOREA
            )

            // Excel에서 한글이 깨지지 않도록 UTF-8 BOM을 붙이고 한 줄씩 기록한다.
            val allItems = (0 until reports.length()).mapNotNull { reports.optJSONObject(it) }
            contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { writer ->
                writer.write("\uFEFF")
                writer.write(listOf("시간", "콜출처", "처리방식", "단계", "실제 출발지", "출발지", "목적지(콜카드)", "상세 목적지", "금액(원)", "판정결과", "세부내용")
                    .joinToString(",") { csv(it) })
                for (i in 0 until reports.length()) {
                    val rawItem = reports.optJSONObject(i) ?: continue
                    if (!isUserFacingAutomationReport(rawItem)) continue
                    val item = enrichAutomationReport(rawItem, allItems)
                    val timestamp = item.optLong("time")
                    val start = pendingExportStartTime
                    val end = pendingExportEndTime
                    if (start != null && timestamp < start) continue
                    if (end != null && timestamp >= end) continue
                    val time = dateFormat.format(java.util.Date(timestamp))
                    val strategy = if (item.optString("strategy") == "SELECTIVE") "상세확인" else "즉시처리"
                    val stage = stageName(item.optString("stage"))
                    val actualOrigin = item.optString("actualOrigin").takeUnless { it == "null" }.orEmpty()
                        .ifBlank { "확인 불가" }
                    // 상세 화면 주소가 없으면 최초 콜카드에서 읽은 출발지(origin)를 사용한다.
                    // 상세 출발지를 읽지 못했을 때 실제 출발지(current origin)를 콜 출발지로 오표시하지 않는다.
                    val detailOrigin = item.optString("detailOrigin").takeUnless { it == "null" }.orEmpty()
                        .ifBlank { "확인 불가" }
                    val destination = item.optString("destination").takeUnless { it == "null" }.orEmpty()
                    val detailDestination = item.optString("detailDestination").takeUnless { it == "null" }.orEmpty()
                    val fare = if (item.isNull("fare")) "" else item.optString("fare")
                    val decision = item.optString("decision")
                    val detail = automationReportDisplayDetail(item)
                    val reportDetail = item.optString("detail")
                    val callSource = item.optString("source").ifBlank {
                        when {
                            item.optString("stage").startsWith("POPUP_") -> "상단 팝업"
                            reportDetail.contains("선택출처=상단 팝업") ||
                                reportDetail.contains("발견유형=상단 팝업") -> "상단 팝업"
                            reportDetail.contains("선택출처=하단 목록") ||
                                reportDetail.contains("출처=하단 목록") -> "하단 콜카드"
                            else -> "출처 미기록"
                        }
                    }
                    writer.newLine()
                    writer.write(listOf(time, callSource, strategy, stage, actualOrigin, detailOrigin, destination, detailDestination, fare, decision, detail)
                        .joinToString(",") { csv(it) })
                    exportedCount++
                }
            } ?: throw IllegalStateException("파일을 저장할 수 없습니다.")

            Toast.makeText(
                this,
                "선택한 근무일 기준 자동화 판정 보고서 ${exportedCount}건을 CSV로 저장했습니다.",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "CSV 내보내기에 실패했습니다: ${e.message ?: "알 수 없는 오류"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showAutomationReportsDialog() {
        val raw = preferences.getString("automationReports", "[]") ?: "[]"
        val reports = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }

        if (reports.length() == 0) {
            AlertDialog.Builder(this)
                .setTitle("자동화 판정 보고서")
                .setMessage("아직 저장된 판정 기록이 없습니다. 자동화가 콜을 감지하면 여기에 기록됩니다.")
                .setPositiveButton("확인", null)
                .show()
            return
        }

        fun clean(value: String): String = value.trim().takeUnless {
            it.isBlank() || it.equals("null", ignoreCase = true) || it == "없음"
        } ?: ""

        fun isNoRule(value: String): Boolean {
            val v = value.trim()
            return v.isBlank() || v.equals("null", ignoreCase = true) ||
                    v.split('/').all { it.trim().equals("null", ignoreCase = true) || it.isBlank() }
        }

        fun ruleDescription(rawRule: String, isCommon: Boolean = false): String {
            if (isNoRule(rawRule)) return "일치하는 규칙 없음"
            val parts = rawRule.split('/')
            val origin = parts.getOrNull(0)?.let { clean(it) }.orEmpty()
            val destination = parts.getOrNull(1)?.let { clean(it) }.orEmpty()
            val price = parts.getOrNull(2)?.let { clean(it) }.orEmpty()
            val scope = if (isCommon || origin.isBlank()) "전국 공통" else origin
            val target = destination.ifBlank { "모든 목적지" }
            val amount = price.takeIf { it.isNotBlank() }?.let { " · 최소 ${it}원" }.orEmpty()
            return "$scope / $target$amount"
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.WHITE)
        }

        val allReportItems = (0 until reports.length()).mapNotNull { reports.optJSONObject(it) }
        val visibleReports = uniqueAutomationReports(
            allReportItems
                .filter { isUserFacingAutomationReport(it) }
                .map { enrichAutomationReport(it, allReportItems) }
        )
        if (visibleReports.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("자동화 판정 보고서")
                .setMessage("아직 저장된 판정 기록이 없습니다. 자동화가 콜을 감지하면 여기에 기록됩니다.")
                .setPositiveButton("확인", null)
                .show()
            return
        }

        val start = (visibleReports.size - 500).coerceAtLeast(0)
        var shownCount = 0
        for (i in visibleReports.size - 1 downTo start) {
            val item = visibleReports[i]
            val time = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.KOREA)
                .format(java.util.Date(item.optLong("time")))
            val strategy = if (item.optString("strategy") == "SELECTIVE") "상세확인" else "즉시처리"
            val stage = when (item.optString("stage")) {
                "DETAIL_SECOND_STAGE_FINAL" -> "2차 최종 판정"
                "FIRST_STAGE_REJECTED" -> "1차 진입 차단"
                "CALL_DECISION", "AUTOMATION_CALL_DECISION" -> "콜 판정"
                "CALL_TIMING" -> "처리시간"
                "CANDIDATE_SELECTED" -> "자동 처리 대상 선정"
                "CANDIDATE_NOT_SELECTED" -> "다른 콜 우선 처리"
                "DETAIL_ENTER_CLICKED" -> "상세 화면 진입 시도"
                "DETAIL_ENTER_FAILED" -> "상세 화면 진입 실패"
                "POPUP_ACCEPT_CLICKED" -> "상단 콜 선택 성공"
                "POPUP_SELECT_CLICK_FAILED" -> "콜 선택 클릭 실패"
                "ACCEPT_CLICKED" -> "수락 처리 성공"
                "DETAIL_TIMEOUT" -> "상세 화면 대기 시간 초과"
                "PARSE_INCOMPLETE" -> "콜 정보 인식 불완전"
                "POPUP_PARSE_FAILED" -> "상단 팝업 콜 정보 인식 실패"
                "POPUP_PARSE_REJECTED" -> "상단 팝업 목적지 인식 오류"
                else -> item.optString("stage").ifBlank { "판정 기록" }
            }

            val actualOrigin = item.optString("actualOrigin").takeUnless { it == "null" }.orEmpty()
                .ifBlank { "확인 불가" }
            // 상세 출발지를 읽지 못했으면 실제 출발지를 대신 표시하지 않는다.
            val detailOrigin = item.optString("detailOrigin").takeUnless { it == "null" }.orEmpty()
                .ifBlank {
                    if (item.optString("stage") == "FIRST_STAGE_REJECTED") {
                        item.optString("origin").ifBlank { "확인 불가" }
                    } else "확인 불가"
                }
            val destination = item.optString("destination").takeUnless { it == "null" }.orEmpty()
            val detailDestination = item.optString("detailDestination").takeUnless { it == "null" }.orEmpty()
            val fare = if (item.isNull("fare")) "금액 미확인" else "%,d원".format(item.optInt("fare"))
            // 1차/2차 판정의 상세 문자열을 함께 해석해 규칙·거리 정보가 빠지지 않게 한다.
            val firstDetail = automationReportDisplayDetail(item)
            val secondDetail = item.optString("secondStageDetail")
            val detail = listOf(firstDetail, secondDetail)
                .filter { it.isNotBlank() }.distinct().joinToString(";")
            val values = mutableMapOf<String, String>()
            Regex("(?:^|[;,])\\s*([^=;,]+?)\\s*=\\s*([^;,]*)").findAll(detail).forEach { match ->
                values[match.groupValues[1].trim()] = match.groupValues[2].trim()
            }
            fun value(key: String): String = values[key].orEmpty()
            fun yesNo(key: String): String = when (value(key).lowercase(java.util.Locale.ROOT)) {
                "true" -> "예"
                "false" -> "아니요"
                else -> "확인 불가"
            }

            val firstStageDecision = item.optString("decision").ifBlank { "판정 내용 없음" }
            // 2차 판정이 있으면 카드 상단의 최종 판정결과는 반드시 2차 결과를 사용한다.
            val decision = item.optString("secondStageDecision").ifBlank { firstStageDecision }
            val detailLines = mutableListOf<String>()
            if (item.optString("stage") == "DETAIL_SECOND_STAGE_FINAL") {
                detailLines.add("2차 최종 판정: $decision")
            } else if (item.optString("secondStageDecision").isNotBlank()) {
                detailLines.add("2차 최종 판정: ${item.optString("secondStageDecision")}")
            }
            if (item.optString("stage") == "FIRST_STAGE_REJECTED") {
                detailLines.add("판정 단계: 1차 진입 차단")
            }
            detailLines.add("발견유형: ${item.optString("source").ifBlank { "확인 불가" }}")
            if (values.containsKey("제휴")) detailLines.add("제휴콜: ${yesNo("제휴")}")
            if (values.containsKey("경유")) detailLines.add("경유: ${yesNo("경유")}")
            if (values.containsKey("추천가")) detailLines.add("추천요금: ${yesNo("추천가")}")
            // 사용자가 확인할 시간은 상세 진입부터 2차 최종 판정 완료까지다.
            val finalDecisionTiming = item.optString("detailDecisionTiming")
            val finalDecisionMs = Regex("""상세 진입→2차 최종 판정 완료=(\d+)ms""")
                .find(finalDecisionTiming)
                ?.groupValues
                ?.getOrNull(1)
            if (!finalDecisionMs.isNullOrBlank()) {
                detailLines.add("최종 판정까지 소요시간: ${finalDecisionMs}ms")
            }

            // 닫기 동작까지의 시간은 기존 전체 상세 처리시간으로 보조 표시한다.
            val totalDetailTiming = item.optString("detailCloseTiming")
            val totalDetailMs = Regex("""상세 진입→닫기 클릭=(\d+)ms""")
                .find(totalDetailTiming)
                ?.groupValues
                ?.getOrNull(1)
            if (!totalDetailMs.isNullOrBlank()) {
                detailLines.add("상세 진입→닫기까지: ${totalDetailMs}ms")
            }

            if (values.containsKey("블랙리스트")) {
                val rawBlacklist = value("블랙리스트")
                val matchedWord = clean(rawBlacklist)
                val blacklistResult = when {
                    rawBlacklist.equals("없음", ignoreCase = true) -> "해당 없음"
                    matchedWord.isNotBlank() -> "$matchedWord 일치"
                    else -> "확인 불가"
                }
                detailLines.add("블랙리스트: $blacklistResult")
            }

            if (values.containsKey("출발지일치")) {
                detailLines.add(
                    "출발지 전용 규칙: " + if (isNoRule(value("출발지일치"))) "없음" else ruleDescription(value("출발지일치"))
                )
            }
            if (values.containsKey("공통일치")) {
                detailLines.add("전국 공통 규칙: ${ruleDescription(value("공통일치"), true)}")
            }
            if (values.containsKey("최종규칙")) {
                detailLines.add("실제 적용된 규칙: ${ruleDescription(value("최종규칙"))}")
            }

            if (value("허용거리").isNotBlank()) detailLines.add("허용 거리: ${value("허용거리")}")
            val actualDistance = value("실제거리").trim()

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.WHITE)
                    setStroke(dp(1), 0xFFD8DDE5.toInt())
                    cornerRadius = dp(10).toFloat()
                }
            }

            fun addReportText(
                text: String,
                color: Int = Color.BLACK,
                size: Float = 13f,
                bold: Boolean = false,
                top: Int = 0
            ): TextView {
                return TextView(this).apply {
                    this.text = text
                    textSize = size
                    setTextColor(color)
                    if (bold) setTypeface(null, android.graphics.Typeface.BOLD)
                    setLineSpacing(dp(2).toFloat(), 1f)
                    if (top > 0) setPadding(0, dp(top), 0, 0)
                    card.addView(this, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ))
                }
            }

            val reportDetail = item.optString("detail")
            val reportSource = item.optString("source").ifBlank {
                when {
                    item.optString("stage").startsWith("POPUP_") -> "상단 팝업"
                    reportDetail.contains("선택출처=상단 팝업") ||
                        reportDetail.contains("발견유형=상단 팝업") -> "상단 팝업"
                    reportDetail.contains("선택출처=하단 목록") ||
                        reportDetail.contains("출처=하단 목록") -> "하단 콜카드"
                    else -> "출처 미기록"
                }
            }
            val reportDateTime = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.KOREA)
                .format(java.util.Date(item.optLong("time")))
            val reportStageLabel = if (item.optString("stage") == "FIRST_STAGE_REJECTED") "1차 진입 차단" else "콜 판정 완료"
            addReportText("[$reportDateTime] $strategy · $reportStageLabel · $reportSource", 0xFF687385.toInt(), 11f, true)
            addReportText("단가: $fare", 0xFF202A38.toInt(), 16f, true, 5)
            addReportText("실제출발지 : $actualOrigin", 0xFF687385.toInt(), 13f, true, 8)
            addReportText("출   발   지 : ${detailOrigin.ifBlank { "확인 불가" }}", 0xFF65A844.toInt(), 13f, true, 4)
            if (destination.isNotBlank()) {
                val destinationLine = if (actualDistance.isNotBlank()) {
                    "목   적   지 : $destination ($actualDistance)"
                } else {
                    "목   적   지 : $destination"
                }
                addReportText(destinationLine, 0xFF2878D0.toInt(), 13f, true, 4)
            }
            if (detailDestination.isNotBlank()) {
                addReportText("상세목적지 : $detailDestination", 0xFF2878D0.toInt(), 13f, true, 4)
            }

            val decisionColor = when {
                decision.contains("제외") -> 0xFFD93025.toInt()
                decision.contains("허용") || decision.contains("수락") || decision.contains("통과") -> 0xFF65A844.toInt()
                else -> 0xFF263238.toInt()
            }
            val decisionParts = decision.split(":", limit = 2)
            val decisionResult = decisionParts.firstOrNull()?.trim().orEmpty().ifBlank { decision }
            val decisionReason = decisionParts.getOrNull(1)?.trim().orEmpty()
            addReportText("★ 판정결과 ★: $decisionResult", decisionColor, 14f, true, 12)
            if (decisionReason.isNotBlank()) {
                addReportText("사유: $decisionReason", 0xFFD93025.toInt(), 12f, false, 4)
            }

            if (detailLines.isNotEmpty()) {
                addReportText("▶ 세부판정내역", 0xFF26374A.toInt(), 13f, true, 12)
                detailLines.forEach { line ->
                    val splitAt = line.indexOf(':')
                    val label = if (splitAt >= 0) line.substring(0, splitAt).trim() else line
                    val result = if (splitAt >= 0) line.substring(splitAt + 1).trim() else ""
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        setPadding(0, dp(3), 0, dp(3))
                    }
                    val labelView = TextView(this).apply {
                        text = label
                        textSize = 12f
                        setTextColor(0xFF596579.toInt())
                        setTypeface(null, android.graphics.Typeface.BOLD)
                    }
                    row.addView(labelView, LinearLayout.LayoutParams(dp(116), ViewGroup.LayoutParams.WRAP_CONTENT))
                    val resultView = TextView(this).apply {
                        text = if (result.isBlank()) "-" else ": $result"
                        textSize = 12f
                        setTextColor(Color.BLACK)
                    }
                    row.addView(resultView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    card.addView(row, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ))
                }
            } else if (detail.isNotBlank()) {
                addReportText("▶ 추가 정보", 0xFF26374A.toInt(), 13f, true, 12)
                addReportText(detail, 0xFF596579.toInt(), 11f, false, 4)
            }

            content.addView(card, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) })
            shownCount++
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.WHITE)
            addView(content)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("자동화 판정 보고서 · 최근 ${shownCount}건")
            .setView(scroll)
            .setPositiveButton("닫기", null)
            .setNegativeButton("CSV 내보내기", null)
            .setNeutralButton("기록 삭제") { _, _ ->
                AlertDialog.Builder(this)
                    .setMessage("저장된 자동화 판정 보고서를 모두 삭제할까요?")
                    .setNegativeButton("취소", null)
                    .setPositiveButton("삭제") { _, _ ->
                        preferences.edit().remove("automationReports").apply()
                        Toast.makeText(this, "자동화 보고서를 삭제했습니다.", Toast.LENGTH_SHORT).show()
                    }
                    .show()
            }
            .create()

        dialog.setOnShowListener {
            // 사용자 지정 보고서 영역이 반투명하게 보이지 않도록 완전한 흰색으로 고정
            dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.WHITE))
            dialog.window?.setDimAmount(0.35f)

            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                val times = (0 until reports.length()).mapNotNull { index ->
                    reports.optJSONObject(index)?.takeIf { isUserFacingAutomationReport(it) }
                        ?.optLong("time")?.takeIf { it > 0L }
                }
                showShiftExportPicker(
                    title = "자동화 판정 보고서 내보내기",
                    timestamps = times
                ) { start, end, fileLabel ->
                    pendingExportStartTime = start
                    pendingExportEndTime = end
                    exportAutomationCsvLauncher.launch("자동화판정보고서_$fileLabel.csv")
                }
            }
        }
        dialog.show()
    }

    private fun showHelpDialog() {
        val helpText = """
━━━━━━━━━━━━━━━━━━━━
       카카오대리운전 콜관리APP 사용 설명서
━━━━━━━━━━━━━━━━━━━━

■ 1. 기본 설정 방법

[새로고침 간격]
콜 목록을 다시 확인하는 간격입니다.

• 0.1초 ~ 10초 입력 가능
• 기본값은 0.5초
• 너무 짧게 설정하면 실제 간격은 더 길어질 수 있습니다.

[출발지 설정]
출발지별로 목적지, 최소 수락 금액, 자동 수락 거리를 설정합니다.

※ 출발지는 손님이 타는 곳이 아니라
   카카오 앱 화면의 '내 위치'(지금 기사님이 있는 곳)입니다.

예시)
출발지 (3.0 km): 배방읍
  불당동 / 18,000
  두정동 / 15,000
  천안역 / 13,000

출발지 (4.5 km): 세교리
  불당동 / 18,000
  두정동 / 15,000

출발지 옆의 거리는 해당 출발지 그룹의 자동 수락 거리입니다.

• 기본값은 3.0km입니다.
• 출발지별로 서로 다른 거리를 설정할 수 있습니다.
• 출발지를 비워둔 그룹의 거리는 기본 자동 수락 거리로 사용합니다.
• 출발지 그룹이 없거나 별도 설정이 없는 경우 3.0km가 기본값입니다.
• 이 거리는 카카오 대리 앱의 콜 검색 반경과 별개입니다.
• 출발지 칸에도 쉼표로 여러 동네를 쓸 수 있습니다.
  예) 불당, 두정 → 둘 중 하나라도 내 위치에 있으면 적용

[자동 수락 거리 적용 방식]
• 콜 카드에 적힌 km(내 위치에서 손님까지)가 허용 거리를 넘으면 제외합니다.
• 허용 거리와 정확히 같으면 통과합니다.
• 이 검사는 가장 먼저 실행되며 경유 콜, 추천가 콜에도 똑같이 적용됩니다.
• 내 위치에 여러 설정이 맞으면 더 구체적인(긴) 단어의 설정을 따릅니다.

■ 2. 목적지 설정 방법

목적지는 입력한 글자가 실제 목적지에 포함되는지 확인합니다.
띄어쓰기는 무시합니다.

• 불당 입력 → 불당동과 일치 가능
• 두정 입력 → 두정동과 일치 가능

[규칙 분류 숫자]
목적지 줄 맨 앞의 숫자를 눌러 1과 2를 전환합니다.
• 1 = 시·읍 단위 기본 금액 (예: 천안, 아산, 배방)
• 2 = 개별 목적지 금액 (예: 직산, 북수리, 모종동)
• 2번이 하나라도 일치하면 1번 금액은 적용하지 않습니다.
• 기존 저장 규칙은 안전을 위해 처음에는 모두 2번으로 표시됩니다.
  천안·아산·배방처럼 기본으로 쓸 규칙만 1번으로 바꿔주세요.

[권역(쉼표로 여러 동네 묶기)]
목적지 칸에 쉼표로 여러 단어를 쓰면
그중 하나라도 주소에 있으면 일치합니다.
금액은 한 번만 입력하면 됩니다.

예) 공수리, 북수리, 북수로 / 15,000

• 쉼표는 , ， 、 ; 모두 사용할 수 있습니다.
• 단어가 짧으면 엉뚱한 주소에 걸릴 수 있습니다.
  예) 안서 → 천안서북구에도 걸림 → 안서동으로 쓰세요.

[목적지 공란 + 금액 입력]
목적지를 비우고 금액만 입력하면 해당 출발지의 모든 목적지에 적용합니다.
단, 목적지가 구체적으로 맞는 규칙이 있으면 그 규칙이 먼저입니다.

[목적지 그룹 불러오기]
그룹 안의 단어들이 쉼표로 묶여 한 줄로 추가됩니다.
금액은 비어 있으니 한 번만 입력하세요.

• 불러온 뒤에 그룹 관리에서 단어를 고쳐도
  이미 불러온 줄에는 반영되지 않습니다.
  그 줄을 지우고 다시 불러오세요.

[안전망(넓은 권역)]
배방 같은 넓은 단어를 가장 낮은 금액으로 한 줄 만들어 두면
세부 권역에 없는 주소도 받아줍니다.
반드시 가장 낮은 금액으로 두세요.
(여러 규칙이 맞으면 금액이 높은 쪽이 적용되기 때문입니다.)

■ 3. 제휴 콜 제외

[제휴 콜 제외 ON]
제휴 표시가 있는 콜은 제외합니다.

[제휴 콜 제외 OFF]
제휴 콜도 다른 조건에 따라 판정합니다.

기본값은 ON입니다.

■ 4. 추천가 콜

[추천가 콜 ON]
콜 카드에 '추천가' 표시가 있고 목적지 조건이 일치하면
일반 최소 금액보다 낮아도 수락 후보로 판정합니다.

[추천가 콜 OFF]
추천가 표시가 있어도 일반 최소 금액을 적용합니다.

기본값은 OFF입니다.
추천가 설정은 목적지 조건을 대신하지 않습니다.

• 건너뛰는 것은 최소 금액뿐입니다.
• 허용 거리(km), 블랙리스트, 제휴 제외는 그대로 적용됩니다.
• 안전망에 걸리는 주소도 규칙이 있는 목적지이므로
  추천가 ON이면 최소 금액 없이 수락 후보가 됩니다.

■ 5. 목적지 블랙리스트

[목적지 블랙리스트 사용 ON]
등록한 단어가 도착지에 포함되면 금액과 관계없이 제외합니다.

[목적지 블랙리스트 사용 OFF]
등록한 단어가 있어도 다른 조건으로 판정합니다.

• 여러 단어 등록 가능
• 쉼표 또는 줄바꿈으로 구분
• 출발지는 검사하지 않고 도착지만 검사
• 기본값은 ON

예시)
천안
병천
목천

목적지가 '천안시 목천읍'이면 목천이 포함되어 제외됩니다.

블랙리스트는 허용 거리 검사 다음에,
제휴, 경유, 추천가, 일반 금액 규칙보다 먼저 적용됩니다.

■ 6. 경유 콜 최소 금액

경유 콜은 일반 출발지·목적지 금액 규칙과 별도로 판정합니다.

• 0원: 경유 콜 금액 제한 없음
• 20,000원: 20,000원 이상인 경유 콜만 수락 후보
• 입력한 금액보다 낮으면 경유 콜은 제외됩니다.

경유 콜 판정 순서:
1) 콜 거리가 허용 km 이하인지 확인
2) 목적지 블랙리스트 확인
3) 제휴 콜 제외가 ON이고 제휴 콜이면 제외
4) 경유 콜인지 확인
5) 경유 콜 금액이 설정한 최소 금액 이상인지 확인
6) 금액 조건을 통과하면 수락 후보

경유 콜은 일반 출발지·목적지 규칙이나 추천가 예외를 사용하지 않습니다.

■ 7. 콜밭도착 표시

콜 카드에 '콜밭도착' 표시가 있는 항목은 수집과 판정에서 제외합니다.
자동 수락 후보에도 포함하지 않습니다.

■ 8. 일반 콜 판정 순서

콜 하나는 아래 순서로 확인하며,
먼저 걸리는 항목에서 결과가 정해집니다.

① 콜 거리(km) 확인 → 허용 거리 초과면 제외
② 목적지 블랙리스트 확인 → 해당되면 제외
③ 제휴 콜 확인 → 제휴 제외 ON이면 제외
④ 경유 콜이면 경유 최소 금액으로만 판정하고 끝
⑤ 목적지가 어떤 규칙에도 없으면 제외
⑥ 현재 출발지(내 위치) 확인 후 적용할 규칙 선택
⑦ 추천가 콜 + 추천가 ON → 수락 후보
⑧ 금액이 최소 금액 이상이면 수락 후보, 미만이면 제외

[규칙을 고르는 방법]
• 분류 2는 출발지 공통/전용 규칙과 관계없이 분류 1보다 먼저입니다.
• 같은 분류 안에서는 기존 출발지 전용 규칙을 공통 규칙보다 먼저 적용합니다.
• 분류 2가 여러 줄 동시에 맞으면 임의로 금액을 고르지 않고 충돌로 제외합니다.
• 분류 1끼리 여러 줄 맞으면 주소에서 더 뒤에 나오는 세부 지역을 적용합니다.
• 분류 2가 하나라도 맞으면 분류 1은 적용하지 않습니다.
• 분류 2가 여러 줄 동시에 맞으면 충돌로 제외합니다.
• 분류 1끼리 여러 줄 맞으면 주소에서 더 뒤에 나오는 세부 지역을 적용합니다.
• 목적지 공란 규칙은 구체적으로 맞는 규칙이 없을 때만 사용합니다.
• 어떤 규칙에도 안 맞는 주소는 자동 제외됩니다.

■ 9. 자동 수락 과정

① 대리 앱의 콜 목록을 확인합니다.
② 콜 카드에서 금액, 거리, 출발·도착 관련 글자 등을 읽습니다.
③ 콜밭도착 표시를 제외합니다.
④ 허용 거리와 목적지 블랙리스트를 확인합니다.
⑤ 제휴 여부와 경유 여부를 확인합니다.
⑥ 설정된 조건으로 판정합니다.
⑦ 목록 끝까지 넘기며 수락 후보를 모두 모읍니다.
   그중 금액이 가장 높은 콜을 선택합니다.
   (금액이 같으면 경유 콜이 먼저)
⑧ 그 콜이 있는 화면으로 돌아가 다시 확인한 뒤 클릭합니다.
⑨ 상세 화면에서 수락 버튼을 찾아 누릅니다.
⑩ 후보가 없으면 새로고침 버튼을 눌러 다시 확인합니다.

경유, 일반 규칙, 추천가, 안전망 사이에 순위는 없습니다.
수락 후보가 되면 금액만 비교합니다.

상세 화면 진입 후 수락 버튼 대기 시간은 최대 15초입니다.

■ 10. 긴급 정지 버튼

화면의 긴급 정지 버튼으로 자동화를 멈추거나 다시 시작할 수 있습니다.
버튼 위치는 이동할 수 있으며 위치가 저장됩니다.
버튼을 화면 하단 X 영역에 놓으면 자동화와 플로팅 버튼을 종료합니다.

■ 11. 콜 중복 확인

이미 확인한 콜은 일정 시간 동안 중복 처리하지 않도록 추적합니다.

콜 구분 정보:
• 출발지
• 목적지
• 거리
• 제휴 여부
• 경유 여부

금액이 변경되면 같은 콜도 다시 판정할 수 있습니다.
추적 정보는 약 5분이 지나면 정리됩니다.

■ 12. 로그 확인

Android Studio Logcat 태그:

CALL_RESULT - 콜 판정 결과와 이유
AUTO_ACTION - 자동 클릭 및 동작 기록
CALL_TREE, BUTTON_DEBUG - 화면 구조 확인용
  (속도를 위해 평소에는 꺼져 있습니다)

콜이 왜 제외되었는지 확인할 때는 CALL_RESULT부터 확인하면 됩니다.
어떤 거리 설정이 적용됐는지는 '출발지 KM 기준'으로 검색하세요.

[제외 메시지 뜻]
• 콜 거리 확인 실패: 카드의 km 글자를 못 읽음
• 출발지 허용 거리 초과: 콜이 허용 km보다 멀음
• 목적지 블랙리스트: 블랙리스트 단어가 있음
• 제휴 콜: 제휴 제외가 ON
• 경유 콜 최소 금액 미달: 경유 최소 금액보다 낮음
• 목적지 조건 불일치: 어떤 규칙에도 없는 주소
• 현재 출발지 확인 중: 내 위치를 아직 못 읽음
• 출발지 조건 불일치: 맞는 출발지 규칙이 없음
• 최소 금액 미달: 해당 규칙의 최소 금액보다 낮음

■ 13. 경우의 수 (예시)

[예시 설정]
• 허용 거리: 공통 3km / 출발지 세교리는 4km
• 경유 최소 금액 30,000원
• 제휴 제외 ON, 블랙리스트 '서울', 추천가 OFF
• 금액 규칙 (출발지 비움)
  A: 성정, 두정, 부대동, 부성 / 12,000
  B: 백석동, 백석3로, 쌍용동, 불당, 성성 / 14,000
  C: 배방, 공수리, 북수리 / 15,000
  D(안전망): 동남구, 서북구 / 11,000
• 출발지별 규칙: 출발지 불당 → 목적지 불당 / 10,000

[거리]
1) 내 위치 불당, 콜 3.0km
   → 통과 (허용 3km와 같음)
2) 내 위치 불당, 콜 3.4km, 두정동 13,000원
   → 제외 (금액이 충분해도 거리 초과)
3) 내 위치 세교리, 콜 3.8km
   → 통과 (세교리는 4km)

[금액 규칙]
4) 서북구 두정동 13,000원
   → 수락 후보 (A 12,000원 이상)
   D도 맞지만 금액이 높은 A를 적용
5) 서북구 두정동 11,500원
   → 제외 (A 기준 12,000원 미달)
6) 서북구 불당동 13,000원
   → 제외 (B 14,000원과 D 11,000원이 같이 맞아
      높은 B 적용, 13,000원은 미달)
7) 동남구 통정1로 28-5, 11,500원
   → 수락 후보 (동 이름이 없어 D만 맞음)
8) 아산 배방읍(리 이름 없음) 15,500원
   → 수락 후보 ('배방'으로 C에 걸림)
9) 평택시 ○○동 25,000원
   → 제외 (어떤 규칙에도 없는 주소)
10) 목적지에 '서울' 포함 40,000원
   → 제외 (블랙리스트, 금액 무관)
11) 제휴 콜 두정동 20,000원
   → 제외 (제휴 제외 ON)

[출발지별 규칙]
12) 내 위치 불당, 목적지 불당동 10,500원
   → 수락 후보 (출발지별 10,000원이 기본 B보다 먼저)
13) 내 위치 불당, 목적지 두정동 13,000원
   → 수락 후보 (출발지별 규칙은 목적지가 달라서
      기본 규칙 A 12,000원 적용)

[경유 콜]
14) 경유 콜, 평택, 32,000원
   → 수락 후보 (경유 최소 30,000원 이상,
      목적지 규칙은 보지 않음)
15) 경유 콜, 두정동, 28,000원
   → 제외 (일반 규칙으로는 충분해도
      경유 최소 금액 미달)

[추천가 콜]
16) 추천가 표시, 두정동 9,000원
   → 추천가 OFF: 제외 / 추천가 ON: 수락 후보
17) 추천가 표시, 평택시, 추천가 ON
   → 제외 (목적지가 어떤 규칙에도 없음)

[후보가 여러 개일 때]
18) 화면에 두정 13,000원 / 경유 31,000원 / 배방 16,000원
   → 경유 31,000원 선택 (금액이 가장 높음)
19) 배방 33,000원 / 경유 33,000원
   → 경유 먼저 (금액이 같으면 경유 우선)

━━━━━━━━━━━━━━━━━━━━
          카카오대리운전 콜관리APP
━━━━━━━━━━━━━━━━━━━━
        """.trimIndent()

        val textView = TextView(this).apply {
            text = helpText
            textSize = 14f
            setTextColor(android.graphics.Color.BLACK)
            setBackgroundColor(android.graphics.Color.WHITE)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            setLineSpacing(dp(4).toFloat(), 1.0f)
        }

        val scrollView = ScrollView(this).apply {
            setBackgroundColor(android.graphics.Color.WHITE)
            isFillViewport = true
            addView(
                textView,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.WHITE)
            addView(
                scrollView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(520)
                )
            )
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("카카오 대리운전 콜관리 도움말")
            .setView(container)
            .setPositiveButton("닫기", null)
            .create()

        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawableResource(android.R.color.white)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setTextColor(android.graphics.Color.BLACK)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).textSize = 15f
        }

        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    // --------------------------------------------------
    // 출발지별 거리 설정 불러오기
    // --------------------------------------------------

    private fun loadOriginDistances(): Map<String, String> {
        val result = mutableMapOf<String, String>()

        val saved = preferences.getString(PREF_ORIGIN_DISTANCES, "[]") ?: "[]"

        try {
            val array = JSONArray(saved)

            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val origin = normalizeOrigin(item.optString("origin", ""))

                val distanceText = item.optString(
                    "distance",
                    item.optString("distanceKm", DEFAULT_ACCEPTANCE_DISTANCE)
                )

                val distance = distanceText.toDoubleOrNull() ?: continue

                if (
                    distance.isFinite() &&
                    distance in MIN_ACCEPTANCE_DISTANCE..MAX_ACCEPTANCE_DISTANCE
                ) {
                    result[origin] = distance.toString()
                }
            }
        } catch (e: Exception) {
            android.util.Log.e(
                "DaeriManager",
                "출발지별 거리 설정 읽기 실패",
                e
            )
        }

        return result
    }

    // --------------------------------------------------
    // 기존 출발지 / 목적지 설정 불러오기
    // --------------------------------------------------

    private fun loadRules() {
        groupsContainer.removeAllViews()
        groups.clear()

        val savedDistances = loadOriginDistances()

        val saved = preferences.getString("longDistanceRules", "[]") ?: "[]"
        val groupedRules =
            linkedMapOf<String, MutableList<SavedDestination>>()
        val globalBasicRules = mutableListOf<SavedDestination>()

        try {
            val array = JSONArray(saved)

            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val origin = item.optString("origin", "")
                val destination = item.optString("destination", "")
                val price = cleanNumber(item.optString("price", ""))
                val enabled = item.optBoolean("enabled", true)
                val priority = item.optInt("priority", 2).let {
                    if (it == 1 || it == 2) it else 2
                }

                if (destination.isBlank() && price.isBlank()) continue

                val savedRule = SavedDestination(destination, price, enabled, priority)
                if (origin.isBlank() && priority == 1) {
                    globalBasicRules.add(savedRule)
                } else {
                    groupedRules.getOrPut(origin) { mutableListOf() }
                        .add(savedRule)
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("DaeriManager", "조건 설정 읽기 실패", e)
        }

        if (groupedRules.isEmpty() && globalBasicRules.isEmpty()) {
            val oldDestinations =
                preferences.getString("destination", "불당동, 두정동") ?: ""
            val oldPrice =
                cleanNumber(preferences.getString("minPrice", "18000") ?: "18000")

            val priceNumber = oldPrice.toIntOrNull()

            if (priceNumber != null && priceNumber >= 0) {
                val destinations = oldDestinations
                    .split(",", "，")
                    .map { it.trim() }
                    .filter { it.isNotBlank() }

                if (destinations.isNotEmpty()) {
                    groupedRules[""] = destinations.map {
                        SavedDestination(it, oldPrice, true, 2)
                    }.toMutableList()
                }
            }
        }

        addGroup(
            "",
            globalBasicRules,
            DEFAULT_ACCEPTANCE_DISTANCE,
            isGlobal = true
        )

        if (groupedRules.isEmpty()) {
            addGroup(
                "",
                emptyList(),
                savedDistances[""] ?: DEFAULT_ACCEPTANCE_DISTANCE
            )
        } else {
            groupedRules.forEach { (origin, destinations) ->
                val distance = savedDistances[normalizeOrigin(origin)]
                    ?: DEFAULT_ACCEPTANCE_DISTANCE

                addGroup(origin, destinations, distance)
            }
        }
    }

    // --------------------------------------------------
    // 출발지 그룹 생성
    // --------------------------------------------------

    private fun addGroup(
        savedOrigin: String,
        savedDestinations: List<SavedDestination>,
        savedDistanceKm: String = DEFAULT_ACCEPTANCE_DISTANCE,
        isGlobal: Boolean = false
    ) {
        val groupContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(14)
            }
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundResource(android.R.drawable.dialog_holo_light_frame)
        }

        // 출발지 제목과 자동 수락 거리를 같은 줄에 배치
        val originHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val originLabel = TextView(this).apply {
            text = "출발지 ("
            textSize = 14f
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(android.graphics.Color.BLACK)
        }

        val distanceInput = EditText(this).apply {
            hint = "3.0"
            setHintTextColor(android.graphics.Color.GRAY)
            setTextColor(android.graphics.Color.BLACK)
            setSingleLine(true)
            textSize = 14f
            gravity = Gravity.CENTER
            inputType =
                android.text.InputType.TYPE_CLASS_NUMBER or
                        android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            minHeight = dp(42)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            setBackgroundResource(android.R.drawable.edit_text)
            setText(savedDistanceKm.ifBlank { DEFAULT_ACCEPTANCE_DISTANCE })
        }

        val kmLabel = TextView(this).apply {
            text = "km )"
            textSize = 14f
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(android.graphics.Color.BLACK)
        }

        originHeaderRow.addView(
            originLabel,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(42)
            )
        )

        originHeaderRow.addView(
            distanceInput,
            LinearLayout.LayoutParams(dp(62), dp(42)).apply {
                marginStart = dp(3)
                marginEnd = dp(3)
            }
        )

        originHeaderRow.addView(
            kmLabel,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(42)
            )
        )

        val originInput = createInput("출발지 (전체는 비우기)", savedOrigin)

        val destinationsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val destinationsToggle = Button(this).apply {
            text = "목적지 접기"
            textSize = 12f
            minHeight = dp(40)
        }

        val presetButton = Button(this).apply {
            text = "목적지 그룹 불러오기"
            textSize = 13f
            minHeight = dp(42)
        }

        val groupButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val addDestinationButton = Button(this).apply {
            text = "+ 목적지 추가"
            textSize = 12f
            minHeight = dp(40)
        }

        val removeGroupButton = Button(this).apply {
            text = "출발지 삭제"
            textSize = 12f
            minHeight = dp(40)
            styleDeleteButton(this)
        }

        groupButtons.addView(
            addDestinationButton,
            LinearLayout.LayoutParams(
                if (isGlobal) ViewGroup.LayoutParams.MATCH_PARENT else 0,
                dp(44),
                if (isGlobal) 0f else 1f
            ).apply {
                if (!isGlobal) marginEnd = dp(4)
            }
        )
        if (!isGlobal) {
            groupButtons.addView(
                removeGroupButton,
                LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                    marginStart = dp(4)
                }
            )
        }

        if (isGlobal) {
            groupContainer.addView(TextView(this).apply {
                text = "전역 기본그룹 · 모든 출발지 공통"
                textSize = 16f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.parseColor("#245EA8"))
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2), dp(4), dp(2), dp(8))
            })
        } else {
            groupContainer.addView(originHeaderRow)
            groupContainer.addView(
                originInput,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(48)
                )
            )
        }
        groupContainer.addView(destinationsToggle)
        groupContainer.addView(destinationsContainer)
        groupContainer.addView(
            presetButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
            ).apply {
                topMargin = dp(5)
            }
        )
        groupContainer.addView(groupButtons)
        groupsContainer.addView(groupContainer)

        val group = GroupViews(
            groupContainer,
            originInput,
            distanceInput,
            destinationsContainer,
            destinationsToggle,
            mutableListOf(),
            isGlobal
        )

        groups.add(group)

        if (savedDestinations.isEmpty()) {
            addDestination(group, "", "", true, if (isGlobal) 1 else 2)
        } else {
            savedDestinations.forEach { saved ->
                addDestination(
                    group,
                    saved.destination,
                    saved.price,
                    saved.enabled,
                    saved.priority
                )
            }
        }

        destinationsToggle.setOnClickListener {
            val willCollapse =
                destinationsContainer.visibility == ViewGroup.VISIBLE

            destinationsContainer.visibility =
                if (willCollapse) ViewGroup.GONE else ViewGroup.VISIBLE

            destinationsToggle.text = if (willCollapse) {
                "목적지 펼치기 (${group.destinations.size}개)"
            } else {
                "목적지 접기"
            }
        }

        addDestinationButton.setOnClickListener {
            if (destinationsContainer.visibility != ViewGroup.VISIBLE) {
                destinationsContainer.visibility = ViewGroup.VISIBLE
                destinationsToggle.text = "목적지 접기"
            }

            addDestination(group, "", "", true)
            saveTextSettings()
        }

        removeGroupButton.setOnClickListener {
            val originName = originInput.text.toString().trim()
                .ifBlank { "전체" }

            AlertDialog.Builder(this)
                .setTitle("출발지 삭제")
                .setMessage(
                    "'$originName' 출발지와 그 안의 목적지 " +
                            "${group.destinations.size}개를 모두 삭제할까요?\n" +
                            "삭제하면 되돌릴 수 없습니다."
                )
                .setPositiveButton("삭제") { _, _ ->
                    groupsContainer.removeView(groupContainer)
                    groups.remove(group)
                    saveTextSettings()
                }
                .setNegativeButton("취소", null)
                .show()
        }

        presetButton.setOnClickListener { showPresetPicker(group) }

        originInput.addTextChangedListener(createWatcher())
        distanceInput.addTextChangedListener(createWatcher())
    }

    // --------------------------------------------------
    // 목적지 한 줄 추가
    // --------------------------------------------------

    private fun addDestination(
        group: GroupViews,
        savedDestination: String,
        savedPrice: String,
        savedEnabled: Boolean = true,
        savedPriority: Int = 2
    ) {
        // 목적지 한 건을 컴팩트한 카드로 구성한다.
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(9))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#F7F8FA"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#E3E7ED"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(7)
            }
        }

        val controlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(36)
            )
        }

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
            ).apply {
                topMargin = dp(7)
            }
        }

        val enabledSwitch = androidx.appcompat.widget.SwitchCompat(this).apply {
            isChecked = savedEnabled
            textOn = "ON"
            textOff = "OFF"
            showText = true
            textSize = 11f
            setTextColor(Color.WHITE)
            switchMinWidth = dp(87)
            setPadding(0, 0, dp(4), 0)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList(
                arrayOf(
                    intArrayOf(android.R.attr.state_checked),
                    intArrayOf()
                ),
                intArrayOf(
                    Color.parseColor("#20A36B"),
                    Color.parseColor("#A6ADB7")
                )
            )
            contentDescription = "목적지 활성화 ON/OFF"
        }

        val priorityButton = Button(this).apply {
            textSize = 12f
            minWidth = dp(104)
            minHeight = dp(34)
            setPadding(dp(8), 0, dp(8), 0)
            isAllCaps = false
            contentDescription = "규칙 그룹 전환: 기본 그룹 또는 개별 그룹"
        }

        fun updatePriorityStyle() {
            val isDefault = priorityButton.text.toString() == "기본 그룹"
            priorityButton.text = if (isDefault) "기본 그룹" else "개별 그룹"
            priorityButton.setTextColor(
                if (isDefault) Color.parseColor("#245EA8")
                else Color.parseColor("#6941A5")
            )
            priorityButton.background = android.graphics.drawable.GradientDrawable().apply {
                setColor(
                    if (isDefault) Color.parseColor("#E8F1FC")
                    else Color.parseColor("#F0EAFE")
                )
                cornerRadius = dp(9).toFloat()
                setStroke(
                    dp(1),
                    if (isDefault) Color.parseColor("#C9DCF5")
                    else Color.parseColor("#DDD0F7")
                )
            }
            priorityButton.contentDescription =
                if (isDefault) "기본 그룹 규칙" else "개별 그룹 규칙"
        }
        priorityButton.text = if (group.isGlobal || savedPriority == 1) "기본 그룹" else "개별 그룹"
        updatePriorityStyle()
        if (group.isGlobal) priorityButton.visibility = ViewGroup.GONE

        val destinationInput = createInput("도착지", savedDestination).apply {
            textSize = 14f
            minHeight = dp(44)
            setPadding(dp(9), dp(4), dp(7), dp(4))
        }

        val priceInput = createInput("금액", formatNumber(savedPrice)).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            textSize = 14f
            minHeight = dp(44)
            gravity = Gravity.CENTER
            setPadding(dp(5), dp(4), dp(5), dp(4))
        }
        addCommaFormatter(priceInput)

        fun smallControlButton(label: String, description: String): Button =
            Button(this).apply {
                text = label
                textSize = 18f
                minWidth = dp(34)
                minHeight = dp(40)
                setPadding(0, 0, 0, 0)
                isAllCaps = false
                contentDescription = description
                backgroundTintList = ColorStateList.valueOf(Color.parseColor("#E9EDF2"))
                setTextColor(Color.parseColor("#344054"))
            }

        val priceMinusButton = smallControlButton("−", "최소 금액 1,000원 낮추기")
        val pricePlusButton = smallControlButton("+", "최소 금액 1,000원 높이기")

        fun adjustDestinationPrice(amount: Long) {
            val current = cleanNumber(priceInput.text.toString())
                .toLongOrNull() ?: 0L
            val updated = (current + amount).coerceIn(0L, Int.MAX_VALUE.toLong())
            priceInput.setText(formatNumber(updated.toString()))
            priceInput.setSelection(priceInput.text.length)
        }

        priceMinusButton.setOnClickListener { adjustDestinationPrice(-1_000L) }
        pricePlusButton.setOnClickListener { adjustDestinationPrice(1_000L) }

        val removeButton = Button(this).apply {
            text = "삭제"
            textSize = 12f
            minWidth = dp(54)
            minHeight = dp(34)
            setPadding(dp(5), 0, dp(5), 0)
            isAllCaps = false
            backgroundTintList = ColorStateList.valueOf(Color.parseColor("#FDECEC"))
            setTextColor(Color.parseColor("#C62828"))
            contentDescription = "이 목적지 규칙 삭제"
        }

        controlRow.addView(
            enabledSwitch,
            LinearLayout.LayoutParams(0, dp(36), 1f)
        )
        controlRow.addView(
            priorityButton,
            LinearLayout.LayoutParams(dp(104), dp(34)).apply {
                marginEnd = dp(6)
            }
        )
        controlRow.addView(
            removeButton,
            LinearLayout.LayoutParams(dp(54), dp(34))
        )

        inputRow.addView(
            destinationInput,
            LinearLayout.LayoutParams(0, dp(44), 1.12f).apply {
                marginEnd = dp(6)
            }
        )
        inputRow.addView(
            priceInput,
            LinearLayout.LayoutParams(0, dp(44), 0.72f).apply {
                marginEnd = dp(5)
            }
        )
        inputRow.addView(
            priceMinusButton,
            LinearLayout.LayoutParams(dp(34), dp(40)).apply {
                marginEnd = dp(3)
            }
        )
        inputRow.addView(
            pricePlusButton,
            LinearLayout.LayoutParams(dp(34), dp(40))
        )

        row.addView(controlRow)
        row.addView(inputRow)
        group.destinationsContainer.addView(row)

        val destinationViews = DestinationViews(
            row, enabledSwitch, priorityButton, destinationInput, priceInput
        )
        group.destinations.add(destinationViews)

        destinationInput.addTextChangedListener(createWatcher())
        priceInput.addTextChangedListener(createWatcher())

        enabledSwitch.setOnCheckedChangeListener { _, _ ->
            saveTextSettings()
        }

        priorityButton.setOnClickListener {
            priorityButton.text =
                if (priorityButton.text.toString() == "기본 그룹") "개별 그룹" else "기본 그룹"
            updatePriorityStyle()
            saveTextSettings()
        }

        removeButton.setOnClickListener {
            group.destinationsContainer.removeView(row)
            group.destinations.remove(destinationViews)

            if (group.destinationsContainer.visibility == ViewGroup.GONE) {
                group.destinationsToggle.text =
                    "목적지 펼치기 (${group.destinations.size}개)"
            }
            saveTextSettings()
        }
    }

    // --------------------------------------------------
    // 목적지 그룹 저장 / 불러오기 / 수정 / 삭제
    // --------------------------------------------------

    private fun loadPresets(): MutableList<DestinationPreset> {
        val result = mutableListOf<DestinationPreset>()
        val saved = preferences.getString("destinationPresets", "[]") ?: "[]"

        try {
            val array = JSONArray(saved)

            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val name = item.optString("name", "").trim()
                val destinations = mutableListOf<String>()
                val destinationArray = item.optJSONArray("destinations")

                if (destinationArray != null) {
                    for (j in 0 until destinationArray.length()) {
                        val destination =
                            destinationArray.optString(j, "").trim()

                        if (destination.isNotBlank()) {
                            destinations.add(destination)
                        }
                    }
                }

                if (name.isNotBlank() && destinations.isNotEmpty()) {
                    result.add(
                        DestinationPreset(
                            name,
                            destinations,
                            item.optBoolean("separateLines", false)
                        )
                    )
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("DaeriManager", "목적지 그룹 읽기 실패", e)
        }

        return result
    }

    private fun savePresets(presets: List<DestinationPreset>) {
        val array = JSONArray()

        presets.forEach { preset ->
            val destinations = JSONArray()
            preset.destinations.forEach { destinations.put(it) }

            array.put(JSONObject().apply {
                put("name", preset.name)
                put("destinations", destinations)
                put("separateLines", preset.separateLines)
            })
        }

        preferences.edit()
            .putString("destinationPresets", array.toString())
            .apply()
    }

    private fun showPresetPicker(group: GroupViews) {
        val presets = loadPresets()
        val builder = AlertDialog.Builder(this)
            .setTitle("불러올 목적지 그룹 선택")

        if (presets.isEmpty()) {
            builder.setMessage(
                "저장된 목적지 그룹이 없습니다.\n먼저 목적지 그룹을 만들어주세요."
            )
        } else {
            builder.setItems(presets.map { it.name }.toTypedArray()) { _, which ->
                val selected = presets[which]
                val destinations = selected.destinations
                    .map { it.trim() }
                    .filter { it.isNotBlank() }

                if (selected.separateLines) {
                    var addedCount = 0
                    destinations.forEach { destination ->
                        val normalized = destination.replace(" ", "")
                        val alreadyAdded = group.destinations.any {
                            it.destination.text.toString()
                                .replace(" ", "").trim() == normalized
                        }
                        if (!alreadyAdded) {
                            addDestination(group, destination, "")
                            addedCount++
                        }
                    }

                    if (addedCount > 0) {
                        saveTextSettings()
                        Toast.makeText(
                            this,
                            "${selected.name}: ${addedCount}개를 각각 추가했습니다. 금액을 각각 입력하세요.",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(
                            this,
                            "그룹의 목적지가 모두 이미 등록되어 있습니다.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } else {
                    val joined = destinations.joinToString(", ")
                    val normalizedJoined = joined.replace(" ", "")
                    val alreadyAdded = group.destinations.any {
                        it.destination.text.toString()
                            .replace(" ", "").trim() == normalizedJoined
                    }

                    if (joined.isBlank() || alreadyAdded) {
                        Toast.makeText(
                            this,
                            "이미 등록된 목적지입니다.",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        addDestination(group, joined, "")
                        saveTextSettings()
                        Toast.makeText(
                            this,
                            "${selected.name}: 한 줄로 추가 완료. 금액을 입력하세요.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }

        builder.setPositiveButton("닫기", null)
        builder.setNeutralButton("그룹 관리") { _, _ ->
            showPresetManager()
        }
        builder.show()
    }

    private fun showPresetManager() {
        val presets = loadPresets()
        val builder = AlertDialog.Builder(this)
            .setTitle("목적지 그룹 관리")

        if (presets.isNotEmpty()) {
            builder.setItems(
                presets.map { "${it.name}  (${it.destinations.size}개)" }.toTypedArray()
            ) { _, which ->
                showPresetEditor(which)
            }
        } else {
            builder.setMessage(
                "아직 저장된 목적지 그룹이 없습니다.\n새 그룹을 만들어보세요."
            )
        }

        builder.setPositiveButton("새 그룹 만들기") { _, _ ->
            showPresetEditor(null)
        }

        builder.setNegativeButton("닫기", null)
        builder.show()
    }

    private fun showPresetEditor(index: Int?) {
        val presets = loadPresets()
        val editing = index != null && index in presets.indices
        val existing = if (editing) presets[index!!] else null

        val nameInput = createInput(
            "그룹 이름 (예: 서북구 천안)", existing?.name ?: ""
        )

        val separateLinesCheck = android.widget.CheckBox(this).apply {
            text = "목적지를 각각 별도 항목으로 추가 (금액도 각각 입력)"
            textSize = 13f
            setTextColor(Color.parseColor("#263238"))
            isChecked = existing?.separateLines ?: false
        }

        val destinationsInput = EditText(this).apply {
            hint = "목적지를 입력하세요.\n쉼표 또는 줄바꿈으로 구분하면 됩니다."
            setHintTextColor(android.graphics.Color.GRAY)
            setTextColor(android.graphics.Color.BLACK)
            textSize = 15f
            gravity = Gravity.TOP
            inputType =
                android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 5
            maxLines = 8
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundResource(android.R.drawable.edit_text)
            setText(existing?.destinations?.joinToString("\n") ?: "")
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))

            addView(TextView(this@MainActivity).apply {
                text = "그룹 이름"
                textSize = 14f
            })

            addView(
                nameInput,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(50)
                )
            )

            addView(
                TextView(this@MainActivity).apply {
                    text = "목적지 목록"
                    textSize = 14f
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(12)
                }
            )

            addView(
                destinationsInput,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(150)
                )
            )

            addView(separateLinesCheck, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            })
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(if (editing) "목적지 그룹 수정" else "새 목적지 그룹")
            .setView(container)
            .setPositiveButton("저장", null)
            .setNegativeButton("취소", null)

        if (editing) builder.setNeutralButton("삭제", null)

        val dialog = builder.create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = nameInput.text.toString().trim()

                val destinations = destinationsInput.text.toString()
                    .split(Regex("[,，\\n]+"))
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .distinctBy { it.replace(" ", "") }

                if (name.isBlank()) {
                    nameInput.error = "그룹 이름을 입력해주세요."
                    return@setOnClickListener
                }

                if (destinations.isEmpty()) {
                    destinationsInput.error = "목적지를 하나 이상 입력해주세요."
                    return@setOnClickListener
                }

                val duplicate = presets.indices.any {
                    it != index && presets[it].name == name
                }

                if (duplicate) {
                    nameInput.error = "이미 사용 중인 그룹 이름입니다."
                    return@setOnClickListener
                }

                val newPreset = DestinationPreset(
                    name,
                    destinations.toMutableList(),
                    separateLinesCheck.isChecked
                )

                if (editing) {
                    presets[index!!] = newPreset
                } else {
                    presets.add(newPreset)
                }

                savePresets(presets)

                Toast.makeText(
                    this, "목적지 그룹이 저장되었습니다.", Toast.LENGTH_SHORT
                ).show()

                dialog.dismiss()
                showPresetManager()
            }

            if (editing) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    AlertDialog.Builder(this)
                        .setTitle("그룹 삭제")
                        .setMessage("'${existing!!.name}' 그룹을 삭제할까요?")
                        .setPositiveButton("삭제") { _, _ ->
                            val latest = loadPresets()

                            if (index!! in latest.indices) {
                                latest.removeAt(index)
                                savePresets(latest)
                            }

                            dialog.dismiss()

                            Toast.makeText(
                                this, "그룹이 삭제되었습니다.", Toast.LENGTH_SHORT
                            ).show()

                            showPresetManager()
                        }
                        .setNegativeButton("취소", null)
                        .show()
                }
            }
        }

        dialog.show()
    }


    // 천안·아산 행정구역 사전 조회
    private fun showAdministrativeAreaDictionary() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
        }
        val searchInput = EditText(this).apply {
            hint = "읍·면·동·리 이름 검색 (예: 석곡리)"
            textSize = 14f
            setSingleLine(true)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val summary = TextView(this).apply {
            textSize = 12f
            setPadding(0, dp(6), 0, dp(6))
        }
        val scroll = ScrollView(this)
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)
        container.addView(searchInput, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
        ))
        container.addView(summary)
        container.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(440)
        ))

        fun render(query: String) {
            listContainer.removeAllViews()
            val q = query.trim().replace(" ", "")
            val filtered = AdministrativeAreaDictionary.areas.filter { area ->
                area.kind != "시" && area.kind != "구" &&
                    (q.isBlank() || area.displayPath().replace(" ", "").contains(q, ignoreCase = true))
            }
            summary.text = "검색 결과 " + filtered.size + "개 / 전체 " +
                AdministrativeAreaDictionary.areas.count { it.kind != "시" && it.kind != "구" } + "개"

            for (city in listOf("천안시", "아산시")) {
                val cityMatches = filtered.filter { it.city == city }
                if (cityMatches.isEmpty()) continue

                listContainer.addView(TextView(this).apply {
                    text = city
                    textSize = 17f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#2457A6"))
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                })

                val parentGroups = cityMatches.groupBy { area ->
                    listOf(area.district, area.unit).filter { it.isNotBlank() }.joinToString(" ")
                }
                for ((parentName, areasInParent) in parentGroups) {
                    if (parentName.isNotBlank()) {
                        listContainer.addView(TextView(this).apply {
                            text = parentName
                            textSize = 14f
                            setTypeface(null, android.graphics.Typeface.BOLD)
                            setTextColor(Color.parseColor("#243447"))
                            setBackgroundColor(Color.parseColor("#E5EDF8"))
                            setPadding(dp(16), dp(7), dp(10), dp(7))
                        })
                    }
                    for (area in areasInParent) {
                        val entryName = if (area.ri.isNotBlank()) area.ri else area.unit
                        listContainer.addView(TextView(this).apply {
                            text = "• " + entryName + "  [" + area.kind + "]"
                            textSize = 14f
                            setTypeface(null, android.graphics.Typeface.BOLD)
                            setTextColor(Color.parseColor("#202124"))
                            setBackgroundColor(Color.WHITE)
                            setPadding(dp(28), dp(7), dp(10), dp(7))
                        })
                    }
                }
            }
            if (filtered.isEmpty()) {
                listContainer.addView(TextView(this).apply {
                    text = "검색 결과가 없습니다."
                    textSize = 13f
                    setTextColor(Color.DKGRAY)
                    setPadding(0, dp(12), 0, dp(12))
                })
            }
        }

        render("")
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                render(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        AlertDialog.Builder(this)
            .setTitle("천안·아산 행정구역 사전")
            .setView(container)
            .setPositiveButton("닫기", null)
            .show()
    }

    // --------------------------------------------------
    // 입력창 / 자동 저장
    // --------------------------------------------------

    private fun createInput(hintText: String, value: String): EditText {
        return EditText(this).apply {
            hint = hintText
            setHintTextColor(android.graphics.Color.GRAY)
            setTextColor(android.graphics.Color.BLACK)
            setSingleLine(true)
            textSize = 14f
            minHeight = dp(48)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setBackgroundResource(android.R.drawable.edit_text)
            setText(value)
        }
    }

    private fun createWatcher(): TextWatcher {
        return object : TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?, start: Int, count: Int, after: Int
            ) {}

            override fun onTextChanged(
                s: CharSequence?, start: Int, before: Int, count: Int
            ) {
                saveTextSettings()
            }

            override fun afterTextChanged(s: Editable?) {}
        }
    }

    // --------------------------------------------------
    // 설정 저장
    // --------------------------------------------------

    private fun saveTextSettings() {
        // 앱 실행 중 기존 설정을 복원하는 동안에는 저장하지 않음
        if (isLoadingSettings) return

        if (!::intervalInput.isInitialized ||
            !::waypointMinPriceInput.isInitialized
        ) return
        val rulesArray = JSONArray()
        val distancesArray = JSONArray()

        groups.forEach { group ->
            val origin = group.origin.text.toString().trim()
            val distanceText =
                group.acceptanceDistance.text.toString().trim()

            // 전역 기본그룹에는 출발지별 거리 설정이 없다.
            if (!group.isGlobal) {
                distancesArray.put(JSONObject().apply {
                    put("origin", origin)
                    put(
                        "distance",
                        distanceText.ifBlank { DEFAULT_ACCEPTANCE_DISTANCE }
                    )
                })
            }

            group.destinations.forEach destinationLoop@{ destination ->
                val destinationText =
                    destination.destination.text.toString().trim()
                val priceText = cleanNumber(destination.price.text.toString())

                if (destinationText.isBlank() && priceText.isBlank()) {
                    return@destinationLoop
                }

                rulesArray.put(JSONObject().apply {
                    put("origin", origin)
                    put("destination", destinationText)
                    put("price", priceText)
                    put("enabled", destination.enabled.isChecked)
                    put(
                        "priority",
                        if (group.isGlobal || destination.priority.text.toString() == "기본 그룹") 1 else 2
                    )
                })
            }
        }

        preferences.edit()
            .putString("destination", "")
            .putString("minPrice", "0")
            .putString("intervalSeconds", intervalInput.text.toString())
            .putString(
                "waypointMinPrice",
                cleanNumber(waypointMinPriceInput.text.toString())
            )
            .putString("longDistanceRules", rulesArray.toString())
            .putString(PREF_ORIGIN_DISTANCES, distancesArray.toString())
            .apply()
    }

    // --------------------------------------------------
    // 접근성 설정
    // --------------------------------------------------

    private fun isAccessibilityEnabled(): Boolean {
        val expectedComponent = ComponentName(
            this, CallAccessibilityService::class.java
        ).flattenToString()

        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        return enabledServices.split(":").any {
            it.equals(expectedComponent, ignoreCase = true)
        }
    }

    private fun showAccessibilityDialog() {
        if (accessibilityDialogShowing || isFinishing) return
        accessibilityDialogShowing = true

        AlertDialog.Builder(this)
            .setTitle("접근성 서비스가 꺼져 있습니다")
            .setMessage(
                "콜을 읽으려면 DaeriManager 접근성 서비스를 켜야 합니다.\n\n" +
                        "아래 버튼을 누른 다음 설치된 앱에서 DaeriManager를 찾아 켜주세요."
            )
            .setPositiveButton("접근성 설정 열기") { _, _ ->
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNegativeButton("나중에") { dialog, _ ->
                dialog.dismiss()
            }
            .setOnDismissListener {
                accessibilityDialogShowing = false
            }
            .show()
    }

    override fun onResume() {
        super.onResume()

        if (!::preferences.isInitialized) return
        if (!preferences.getBoolean("accessGranted", false)) return

        val statusText = findViewById<TextView>(R.id.statusText) ?: return

        statusText.text = if (isAccessibilityEnabled()) {
            "접근성 서비스: 연결됨"
        } else {
            "접근성 서비스: 꺼져 있음"
        }


        if (!isAccessibilityEnabled() && !accessibilityDialogShowing) {
            showAccessibilityDialog()
        }
    }
}
