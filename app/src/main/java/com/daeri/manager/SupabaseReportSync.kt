package com.daeri.manager
import android.content.Context
import android.os.Build
import android.util.Log
import org.json.JSONObject
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

object SupabaseReportSync {
    @Volatile var lastError: String = ""
        private set
    private const val BASE = "https://ntpcxiilwsxwbfcnrmcd.supabase.co"
    private const val PREF = "DaeriSettings"

    fun deviceLabel(): String {
        val model = Build.MODEL.orEmpty().trim()
        val normalized = model.uppercase()
        val family = when {
            normalized.startsWith("SM-G98") -> "갤럭시 S20"
            normalized.startsWith("SM-S92") -> "갤럭시 S24"
            normalized.startsWith("SM-G78") -> "갤럭시 S20 FE"
            normalized.startsWith("SM-S721") -> "갤럭시 S24 FE"
            else -> Build.MANUFACTURER.orEmpty().ifBlank { "기타 기기" }
        }
        return if (model.isBlank()) family else "$family ($model)"
    }

    private fun call(context:Context,path:String,method:String,body:Any?,token:String?=null):JSONObject? {
        var c:HttpURLConnection?=null
        lastError = ""
        return try {
            val key=context.getSharedPreferences(PREF,Context.MODE_PRIVATE).getString("supabase_publishable_key","").orEmpty()
            if(key.isBlank()) { lastError = "Publishable key가 비어 있습니다. sb_publishable_로 시작하는 키를 입력해 주세요."; return null }
            c=(URL(BASE+path).openConnection() as HttpURLConnection).apply {
                requestMethod=method; connectTimeout=12000; readTimeout=12000
                setRequestProperty("apikey",key); setRequestProperty("Content-Type","application/json")
                if(body is JSONArray) setRequestProperty("Prefer","return=minimal")
                if(token!=null) setRequestProperty("Authorization","Bearer $token")
                if(body!=null){doOutput=true;outputStream.use{it.write(body.toString().toByteArray(Charsets.UTF_8))}}
            }
            val code=c.responseCode
            val stream=if(code in 200..299)c.inputStream else c.errorStream
            val text=stream?.bufferedReader()?.use{it.readText()}.orEmpty()
            if(code !in 200..299){
                Log.e("SupabaseReportSync","HTTP $code $text")
                lastError = try {
                    val json = JSONObject(text)
                    json.optString("msg").ifBlank { json.optString("message").ifBlank { json.optString("error_description").ifBlank { text } } }
                } catch(_:Exception) { text.ifBlank { "HTTP $code" } }
                null
            } else if(text.isBlank()) JSONObject() else JSONObject(text)
        } catch(e:Exception){
            Log.e("SupabaseReportSync","request failed",e)
            lastError = e.message ?: e.javaClass.simpleName
            null
        } finally{c?.disconnect()}
    }
    private fun save(context:Context,result:JSONObject,email:String):Boolean {
        val p=context.getSharedPreferences(PREF,Context.MODE_PRIVATE)
        val token=result.optString("access_token")
        val uid=result.optJSONObject("user")?.optString("id")
            ?.takeIf { it.isNotBlank() }
            ?: p.getString("supabase_user_id","").orEmpty()
        if(token.isBlank()||uid.isBlank()) {
            lastError = "Supabase 응답에 로그인 토큰이 없습니다. Confirm email 설정이 저장됐는지 확인해 주세요."
            return false
        }
        val refreshToken=result.optString("refresh_token")
            .takeIf { it.isNotBlank() }
            ?: p.getString("supabase_refresh_token","").orEmpty()
        val expiresIn=result.optLong("expires_in",3600L).coerceAtLeast(60L)
        p.edit()
            .putString("supabase_access_token",token)
            .putString("supabase_refresh_token",refreshToken)
            .putLong("supabase_token_expires_at",System.currentTimeMillis()+expiresIn*1000L)
            .putString("supabase_user_id",uid)
            .putString("supabase_email",email.ifBlank { p.getString("supabase_email","").orEmpty() })
            .apply()
        return true
    }

    /**
     * Supabase access token 만료 전에 refresh token으로 자동 갱신한다.
     * 갱신 시 Supabase가 새 refresh token을 발급하면 함께 저장한다.
     */
    @Synchronized
    fun ensureValidSession(context:Context):Boolean {
        val p=context.getSharedPreferences(PREF,Context.MODE_PRIVATE)
        val access=p.getString("supabase_access_token","").orEmpty()
        if(access.isBlank()) {
            lastError="저장된 로그인 정보가 없습니다. 최초 1회 로그인해 주세요."
            return false
        }
        val expiresAt=p.getLong("supabase_token_expires_at",0L)
        if(expiresAt>System.currentTimeMillis()+120_000L) return true

        val refresh=p.getString("supabase_refresh_token","").orEmpty()
        if(refresh.isBlank()) {
            lastError="기존 로그인 정보에는 자동 갱신용 토큰이 없습니다. 업데이트 후 최초 1회 다시 로그인해 주세요."
            return false
        }
        val email=p.getString("supabase_email","").orEmpty()
        val result=call(
            context,
            "/auth/v1/token?grant_type=refresh_token",
            "POST",
            JSONObject().put("refresh_token",refresh)
        ) ?: return false
        return save(context,result,email)
    }
    fun signIn(context:Context,email:String,password:String):Boolean {
        if(email.isBlank()||password.isBlank())return false
        val r=call(context,"/auth/v1/token?grant_type=password","POST",JSONObject().put("email",email).put("password",password))?:return false
        return save(context,r,email)
    }
    fun signUp(context:Context,email:String,password:String):Boolean {
        if(email.isBlank()){lastError="이메일을 입력해 주세요.";return false}
        if(password.length<6){lastError="비밀번호는 최소 6자 이상이어야 합니다.";return false}
        val r=call(context,"/auth/v1/signup","POST",JSONObject().put("email",email).put("password",password))?:return false
        return save(context,r,email)
    }
    private fun makeRow(report:JSONObject,uid:String)=JSONObject().apply {
        put("user_id",uid);put("event_time",report.optLong("time"));put("stage",report.optString("stage"))
        put("source",report.optString("source"));put("origin",report.optString("origin"));put("destination",report.optString("destination"))
        put("actual_origin",report.optString("actualOrigin"));put("detail_origin",report.optString("detailOrigin"))
        put("detail_destination",report.optString("detailDestination"))
        if(report.isNull("fare"))put("fare",JSONObject.NULL) else put("fare",report.optInt("fare"))
        put("decision",report.optString("decision"))
        val detail = report.optString("detail")
        val device = report.optString("device")
        val detailWithDevice = if (device.isNotBlank() && !Regex("(?:^|[;,])\\s*기기\\s*=").containsMatchIn(detail)) {
            listOf(detail, "기기=$device").filter { it.isNotBlank() }.joinToString(";")
        } else detail
        put("detail",detailWithDevice)
        put("fingerprint",report.optString("fingerprint"));put("strategy",report.optString("strategy"))
    }

    /** 제휴콜 제외 설정 변경을 PC 리포트 화면에 즉시 동기화한다. */
    fun uploadAffiliateSetting(context:Context,excludeAffiliate:Boolean) {
        val report=JSONObject().apply {
            put("time",System.currentTimeMillis())
            put("stage","REPORT_SETTINGS")
            put("source","앱 설정")
            put("decision",excludeAffiliate.toString())
            put("detail","제휴콜 제외 설정=${excludeAffiliate}")
            put("device",deviceLabel())
            put("strategy","")
        }
        upload(context,report)
    }

    fun upload(context:Context,report:JSONObject) {
        if(!ensureValidSession(context)) {
            Log.w("SupabaseReportSync","자동 업로드 보류: $lastError")
            return
        }
        val p=context.getSharedPreferences(PREF,Context.MODE_PRIVATE)
        val token=p.getString("supabase_access_token",null)?:return
        val uid=p.getString("supabase_user_id",null)?:return
        call(context,"/rest/v1/automation_reports","POST",makeRow(report,uid),token)
    }

    /**
     * 로그인 후 아직 클라우드에 올리지 않은 기존 자동화 보고서 전체를 한 번 업로드한다.
     * 배열 INSERT는 PostgREST에서 한 트랜잭션으로 처리하고, 성공한 경우에만 완료 표시한다.
     */
    fun uploadHistorical(context:Context,reports:JSONArray):Int {
        if(!ensureValidSession(context)) return -1
        val p=context.getSharedPreferences(PREF,Context.MODE_PRIVATE)
        val token=p.getString("supabase_access_token",null)?:run {
            lastError="로그인 토큰이 없습니다."; return -1
        }
        val uid=p.getString("supabase_user_id",null)?:run {
            lastError="사용자 정보가 없습니다."; return -1
        }
        val marker="supabase_history_uploaded_$uid"
        if(p.getBoolean(marker,false)) return 0

        val rows=JSONArray()
        for(i in 0 until reports.length()) {
            val report=reports.optJSONObject(i) ?: continue
            rows.put(makeRow(report,uid))
        }
        if(rows.length()==0) {
            p.edit().putBoolean(marker,true).apply()
            return 0
        }
        val result=call(context,"/rest/v1/automation_reports","POST",rows,token)
        if(result==null) return -1
        p.edit().putBoolean(marker,true).apply()
        return rows.length()
    }
}
