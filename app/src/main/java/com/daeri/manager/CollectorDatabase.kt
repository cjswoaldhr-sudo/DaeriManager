
package com.daeri.manager

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CallRecord(
    val id: Long,
    val callTime: Long,
    val origin: String,
    val destination: String,
    val fare: Int,
    val distance: String,
    val isAffiliate: Boolean,
    val hasWaypoint: Boolean,
    val detailDestination: String = "",
    val detailStatus: Int = 0
)

class CollectorDatabase(context: Context) :
    SQLiteOpenHelper(context, "collector.db", null, 4) {

    override fun onCreate(db: SQLiteDatabase) {
        createCallsTable(db, "calls")
        addDetailColumns(db)
        createLogsTable(db)
    }

    private fun addDetailColumns(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE calls ADD COLUMN detail_destination TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE calls ADD COLUMN detail_status INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE calls ADD COLUMN detail_error TEXT NOT NULL DEFAULT ''")
    }

    private fun createLogsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS collector_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                log_time INTEGER NOT NULL,
                level TEXT NOT NULL,
                stage TEXT NOT NULL,
                message TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun createCallsTable(db: SQLiteDatabase, tableName: String) {
        db.execSQL(
            """
            CREATE TABLE $tableName (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                call_key TEXT NOT NULL UNIQUE,
                call_time INTEGER NOT NULL,
                origin TEXT,
                destination TEXT,
                fare INTEGER,
                distance TEXT,
                affiliate INTEGER,
                waypoint INTEGER
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(
        db: SQLiteDatabase,
        oldVersion: Int,
        newVersion: Int
    ) {
        // 버전 1 -> 2
        if (oldVersion < 2) {
            migrateToVersion2(db)
        }

        // 버전 2 -> 3
        // 거리 항목을 중복 판정 키에서 제외
        if (oldVersion < 3) {
            migrateToVersion3(db)
        }

        if (oldVersion < 4) {
            addDetailColumns(db)
            createLogsTable(db)
        }
    }

    private fun normalize(value: String): String {
        return value.replace(Regex("\\s+"), "").trim()
    }

    // 거리(distance)는 중복 판정에 사용하지 않는다.
    private fun makeCallKey(
        origin: String,
        destination: String,
        affiliate: Boolean,
        waypoint: Boolean
    ): String {
        return listOf(
            normalize(origin),
            normalize(destination),
            affiliate.toString(),
            waypoint.toString()
        ).joinToString("|")
    }

    // 기존 버전 1 데이터 마이그레이션
    private fun migrateToVersion2(db: SQLiteDatabase) {
        db.beginTransaction()

        try {
            createCallsTable(db, "calls_new")

            db.rawQuery(
                """
                SELECT call_time, origin, destination, fare,
                       distance, affiliate, waypoint
                FROM calls
                ORDER BY call_time ASC
                """.trimIndent(),
                null
            ).use { cursor ->

                while (cursor.moveToNext()) {
                    val callTime = cursor.getLong(0)
                    val origin = cursor.getString(1) ?: ""
                    val destination = cursor.getString(2) ?: ""
                    val fare = cursor.getInt(3)
                    val distance = cursor.getString(4) ?: ""
                    val affiliate = cursor.getInt(5) == 1
                    val waypoint = cursor.getInt(6) == 1

                    val key = makeCallKey(
                        origin,
                        destination,
                        affiliate,
                        waypoint
                    )

                    val existingFare = db.rawQuery(
                        "SELECT id, fare FROM calls_new WHERE call_key = ?",
                        arrayOf(key)
                    ).use { existing ->

                        if (existing.moveToFirst()) {
                            val id = existing.getLong(0)
                            val oldFare = existing.getInt(1)

                            if (fare > oldFare) {
                                val update = ContentValues().apply {
                                    put("fare", fare)
                                }

                                db.update(
                                    "calls_new",
                                    update,
                                    "id = ?",
                                    arrayOf(id.toString())
                                )
                            }

                            true
                        } else {
                            false
                        }
                    }

                    if (!existingFare) {
                        val values = ContentValues().apply {
                            put("call_key", key)
                            put("call_time", callTime)
                            put("origin", origin)
                            put("destination", destination)
                            put("fare", fare)
                            put("distance", distance)
                            put("affiliate", if (affiliate) 1 else 0)
                            put("waypoint", if (waypoint) 1 else 0)
                        }

                        db.insert("calls_new", null, values)
                    }
                }
            }

            db.execSQL("DROP TABLE calls")
            db.execSQL("ALTER TABLE calls_new RENAME TO calls")

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // 버전 2 -> 3
    // 기존 데이터도 거리와 관계없이 중복 통합
    private fun migrateToVersion3(db: SQLiteDatabase) {
        db.beginTransaction()

        try {
            createCallsTable(db, "calls_new")

            db.rawQuery(
                """
                SELECT call_time, origin, destination, fare,
                       distance, affiliate, waypoint
                FROM calls
                ORDER BY call_time ASC
                """.trimIndent(),
                null
            ).use { cursor ->

                while (cursor.moveToNext()) {
                    val callTime = cursor.getLong(0)
                    val origin = cursor.getString(1) ?: ""
                    val destination = cursor.getString(2) ?: ""
                    val fare = cursor.getInt(3)
                    val distance = cursor.getString(4) ?: ""
                    val affiliate = cursor.getInt(5) == 1
                    val waypoint = cursor.getInt(6) == 1

                    val key = makeCallKey(
                        origin,
                        destination,
                        affiliate,
                        waypoint
                    )

                    val existing = db.rawQuery(
                        "SELECT id, fare FROM calls_new WHERE call_key = ?",
                        arrayOf(key)
                    ).use { result ->

                        if (result.moveToFirst()) {
                            Pair(
                                result.getLong(0),
                                result.getInt(1)
                            )
                        } else {
                            null
                        }
                    }

                    if (existing != null) {
                        val (id, oldFare) = existing

                        // 가장 높은 금액 유지
                        if (fare > oldFare) {
                            val update = ContentValues().apply {
                                put("fare", fare)
                                put("distance", distance)
                            }

                            db.update(
                                "calls_new",
                                update,
                                "id = ?",
                                arrayOf(id.toString())
                            )
                        }
                    } else {
                        val values = ContentValues().apply {
                            put("call_key", key)
                            put("call_time", callTime)
                            put("origin", origin)
                            put("destination", destination)
                            put("fare", fare)
                            put("distance", distance)
                            put("affiliate", if (affiliate) 1 else 0)
                            put("waypoint", if (waypoint) 1 else 0)
                        }

                        db.insert("calls_new", null, values)
                    }
                }
            }

            db.execSQL("DROP TABLE calls")
            db.execSQL("ALTER TABLE calls_new RENAME TO calls")

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /*
     * 신규 콜이면 저장하고,
     * 기존 콜이면 더 높은 단가일 때만 금액과 거리를 갱신한다.
     *
     * true  = 신규 저장 또는 최고 단가 갱신
     * false = 중복이며 단가 변화 없음
     */
    fun insertCall(
        origin: String,
        destination: String,
        fare: Int,
        distance: String,
        affiliate: Boolean,
        waypoint: Boolean
    ): Boolean {

        val db = writableDatabase

        val key = makeCallKey(
            origin,
            destination,
            affiliate,
            waypoint
        )

        val existing = db.rawQuery(
            "SELECT id, fare FROM calls WHERE call_key = ?",
            arrayOf(key)
        ).use { cursor ->

            if (cursor.moveToFirst()) {
                Pair(
                    cursor.getLong(0),
                    cursor.getInt(1)
                )
            } else {
                null
            }
        }

        if (existing != null) {
            val (id, oldFare) = existing

            if (fare > oldFare) {
                val values = ContentValues().apply {
                    put("fare", fare)
                    put("distance", distance)
                }

                db.update(
                    "calls",
                    values,
                    "id = ?",
                    arrayOf(id.toString())
                )

                return true
            }

            return false
        }

        val now = System.currentTimeMillis()

        val values = ContentValues().apply {
            put("call_key", key)
            put("call_time", now)
            put("origin", origin)
            put("destination", destination)
            put("fare", fare)
            put("distance", distance)
            put("affiliate", if (affiliate) 1 else 0)
            put("waypoint", if (waypoint) 1 else 0)
        }

        return db.insert("calls", null, values) != -1L
    }

    // 대리운전 업무일은 당일 19:00부터 다음 날 05:00 직전까지다.
    // 저장된 call_time 원본은 변경하지 않고 조회 기준만 업무일로 묶는다.
    private fun getWorkDayBounds(date: String): Pair<Long, Long>? {
        val parsed = SimpleDateFormat(
            "yyyy-MM-dd",
            Locale.KOREA
        ).parse(date) ?: return null

        val calendar = java.util.Calendar.getInstance().apply {
            time = parsed
            set(java.util.Calendar.HOUR_OF_DAY, 19)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val start = calendar.timeInMillis

        calendar.add(java.util.Calendar.DAY_OF_MONTH, 1)
        calendar.set(java.util.Calendar.HOUR_OF_DAY, 5)
        val end = calendar.timeInMillis

        return start to end
    }

    // 현재 시각이 새벽 05:00 이전이면 전날 시작한 업무일로 표시한다.
    fun getCurrentWorkDate(): String {
        val calendar = java.util.Calendar.getInstance()
        if (calendar.get(java.util.Calendar.HOUR_OF_DAY) < 5) {
            calendar.add(java.util.Calendar.DAY_OF_MONTH, -1)
        }
        return SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).format(calendar.time)
    }

    fun getCallsForDate(date: String): List<CallRecord> {

        val bounds = getWorkDayBounds(date) ?: return emptyList()
        val start = bounds.first
        val end = bounds.second
        val result = mutableListOf<CallRecord>()

        readableDatabase.query(
            "calls",
            null,
            "call_time >= ? AND call_time < ?",
            arrayOf(start.toString(), end.toString()),
            null,
            null,
            "call_time DESC"
        ).use { cursor ->

            while (cursor.moveToNext()) {
                result.add(
                    CallRecord(
                        id = cursor.getLong(
                            cursor.getColumnIndexOrThrow("id")
                        ),
                        callTime = cursor.getLong(
                            cursor.getColumnIndexOrThrow("call_time")
                        ),
                        origin = cursor.getString(
                            cursor.getColumnIndexOrThrow("origin")
                        ) ?: "",
                        destination = cursor.getString(
                            cursor.getColumnIndexOrThrow("destination")
                        ) ?: "",
                        fare = cursor.getInt(
                            cursor.getColumnIndexOrThrow("fare")
                        ),
                        distance = cursor.getString(
                            cursor.getColumnIndexOrThrow("distance")
                        ) ?: "",
                        isAffiliate = cursor.getInt(
                            cursor.getColumnIndexOrThrow("affiliate")
                        ) == 1,
                        hasWaypoint = cursor.getInt(
                            cursor.getColumnIndexOrThrow("waypoint")
                        ) == 1,
                        detailDestination = cursor.getString(
                            cursor.getColumnIndexOrThrow("detail_destination")
                        ) ?: "",
                        detailStatus = cursor.getInt(
                            cursor.getColumnIndexOrThrow("detail_status")
                        )
                    )
                )
            }
        }

        return result
    }

    // 19:00~다음 날 05:00 사이의 콜만 업무일별로 묶어 최신순 반환한다.
    // 05:00~18:59 기록은 야간 업무 목록에 포함하지 않는다.
    fun getAvailableDates(): List<String> {

        val dates = linkedSetOf<String>()
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)
        val calendar = java.util.Calendar.getInstance()

        readableDatabase.rawQuery(
            "SELECT call_time FROM calls ORDER BY call_time DESC",
            null
        ).use { cursor ->

            while (cursor.moveToNext()) {
                val callTime = cursor.getLong(0)
                calendar.timeInMillis = callTime
                val hour = calendar.get(java.util.Calendar.HOUR_OF_DAY)

                if (hour >= 19) {
                    dates.add(format.format(calendar.time))
                } else if (hour < 5) {
                    calendar.add(java.util.Calendar.DAY_OF_MONTH, -1)
                    dates.add(format.format(calendar.time))
                }
            }
        }

        return dates.toList()
    }


    data class CollectorLog(
        val id: Long,
        val logTime: Long,
        val level: String,
        val stage: String,
        val message: String
    )

    fun addCollectorLog(level: String, stage: String, message: String) {
        val values = ContentValues().apply {
            put("log_time", System.currentTimeMillis())
            put("level", level)
            put("stage", stage)
            // 팝업 접근성 트리 원문을 보존하기 위해 긴 진단 메시지도 저장한다.
            put("message", message.take(50000))
        }
        writableDatabase.insert("collector_logs", null, values)
        writableDatabase.execSQL(
            "DELETE FROM collector_logs WHERE id NOT IN " +
                    "(SELECT id FROM collector_logs ORDER BY id DESC LIMIT 2000)"
        )
    }

    fun getRecentPopupLogs(limit: Int = 100): List<CollectorLog> {
        val result = mutableListOf<CollectorLog>()
        readableDatabase.rawQuery(
            "SELECT id, log_time, level, stage, message " +
                    "FROM collector_logs WHERE stage IN ('팝업진단', '팝업파싱') " +
                    "ORDER BY id DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 2000).toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    CollectorLog(
                        id = cursor.getLong(0),
                        logTime = cursor.getLong(1),
                        level = cursor.getString(2) ?: "INFO",
                        stage = cursor.getString(3) ?: "",
                        message = cursor.getString(4) ?: ""
                    )
                )
            }
        }
        return result
    }

    fun getPopupLogsBetween(startTime: Long, endTime: Long): List<CollectorLog> {
        val result = mutableListOf<CollectorLog>()
        readableDatabase.rawQuery(
            "SELECT id, log_time, level, stage, message FROM collector_logs " +
                    "WHERE stage IN ('팝업진단', '팝업파싱') AND log_time >= ? AND log_time < ? " +
                    "ORDER BY log_time ASC",
            arrayOf(startTime.toString(), endTime.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(CollectorLog(
                    id = cursor.getLong(0),
                    logTime = cursor.getLong(1),
                    level = cursor.getString(2) ?: "INFO",
                    stage = cursor.getString(3) ?: "",
                    message = cursor.getString(4) ?: ""
                ))
            }
        }
        return result
    }

    fun clearPopupLogs() {
        writableDatabase.delete(
            "collector_logs",
            "stage IN (?, ?)",
            arrayOf("팝업진단", "팝업파싱")
        )
    }

    fun getRecentCollectorLogs(limit: Int = 100): List<CollectorLog> {
        val result = mutableListOf<CollectorLog>()
        readableDatabase.rawQuery(
            "SELECT id, log_time, level, stage, message " +
                    "FROM collector_logs ORDER BY id DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 500).toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    CollectorLog(
                        id = cursor.getLong(0),
                        logTime = cursor.getLong(1),
                        level = cursor.getString(2) ?: "INFO",
                        stage = cursor.getString(3) ?: "",
                        message = cursor.getString(4) ?: ""
                    )
                )
            }
        }
        return result
    }

    fun clearCollectorLogs() {
        writableDatabase.delete("collector_logs", null, null)
    }

    fun getDetailStatus(
        origin: String,
        destination: String,
        affiliate: Boolean,
        waypoint: Boolean
    ): Int {
        val key = makeCallKey(origin, destination, affiliate, waypoint)
        return readableDatabase.rawQuery(
            "SELECT detail_status FROM calls WHERE call_key = ?",
            arrayOf(key)
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    fun updateDetailResult(
        origin: String,
        destination: String,
        affiliate: Boolean,
        waypoint: Boolean,
        detailDestination: String,
        status: Int,
        error: String = ""
    ) {
        val key = makeCallKey(origin, destination, affiliate, waypoint)
        val values = ContentValues().apply {
            put("detail_destination", detailDestination)
            put("detail_status", status)
            put("detail_error", error)
        }
        writableDatabase.update("calls", values, "call_key = ?", arrayOf(key))
    }

    fun getDetailError(
        origin: String,
        destination: String,
        affiliate: Boolean,
        waypoint: Boolean
    ): String {
        val key = makeCallKey(origin, destination, affiliate, waypoint)
        return readableDatabase.rawQuery(
            "SELECT detail_error FROM calls WHERE call_key = ?",
            arrayOf(key)
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) ?: "" else ""
        }
    }

    fun deleteAll() {
        writableDatabase.delete("calls", null, null)
    }

    fun deleteCall(id: Long) {
        writableDatabase.delete(
            "calls",
            "id = ?",
            arrayOf(id.toString())
        )
    }
}
