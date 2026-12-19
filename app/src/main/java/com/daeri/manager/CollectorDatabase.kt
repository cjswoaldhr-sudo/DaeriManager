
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
    val hasWaypoint: Boolean
)

class CollectorDatabase(context: Context) :
    SQLiteOpenHelper(context, "collector.db", null, 3) {

    override fun onCreate(db: SQLiteDatabase) {
        createCallsTable(db, "calls")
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

    fun getCallsForDate(date: String): List<CallRecord> {

        val start = SimpleDateFormat(
            "yyyy-MM-dd",
            Locale.KOREA
        ).parse(date)?.time ?: return emptyList()

        val end = start + 24 * 60 * 60 * 1000L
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
                        ) == 1
                    )
                )
            }
        }

        return result
    }

    // 저장된 콜이 있는 날짜를 최신순으로 반환
    fun getAvailableDates(): List<String> {

        val dates = linkedSetOf<String>()

        val format = SimpleDateFormat(
            "yyyy-MM-dd",
            Locale.KOREA
        )

        readableDatabase.rawQuery(
            "SELECT call_time FROM calls ORDER BY call_time DESC",
            null
        ).use { cursor ->

            while (cursor.moveToNext()) {
                val callTime = cursor.getLong(0)
                dates.add(format.format(Date(callTime)))
            }
        }

        return dates.toList()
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
