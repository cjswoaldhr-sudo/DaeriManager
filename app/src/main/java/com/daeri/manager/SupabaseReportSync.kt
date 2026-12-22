package com.daeri.manager
import android.content.Context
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
        val token=result.optString("access_token");val uid=result.optJSONObject("user")?.optString("id").orEmpty()
        if(token.isBlank()||uid.isBlank()) {
            lastError = "Supabase 응답에 로그인 토큰이 없습니다. Confirm email 설정이 저장됐는지 확인해 주세요."
            return false
        }
        context.getSharedPreferences(PREF,Context.MODE_PRIVATE).edit().putString("supabase_access_token",token)
            .putString("supabase_user_id",uid).putString("supabase_email",email).apply()
        return true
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
        put("decision",report.optString("decision"));put("detail",report.optString("detail"))
        put("fingerprint",report.optString("fingerprint"));put("strategy",report.optString("strategy"))
    }

    fun upload(context:Context,report:JSONObject) {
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
