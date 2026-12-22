package com.daeri.manager
import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object SupabaseReportSync {
    private const val BASE = "https://ntpcxiilwsxwbfcnrmcd.supabase.co"
    private const val PREF = "DaeriSettings"
    private fun call(context:Context,path:String,method:String,body:JSONObject?,token:String?=null):JSONObject? {
        var c:HttpURLConnection?=null
        return try {
            val key=context.getSharedPreferences(PREF,Context.MODE_PRIVATE).getString("supabase_publishable_key","").orEmpty()
            if(key.isBlank()) return null
            c=(URL(BASE+path).openConnection() as HttpURLConnection).apply {
                requestMethod=method; connectTimeout=12000; readTimeout=12000
                setRequestProperty("apikey",key); setRequestProperty("Content-Type","application/json")
                if(token!=null) setRequestProperty("Authorization","Bearer $token")
                if(body!=null){doOutput=true;outputStream.use{it.write(body.toString().toByteArray(Charsets.UTF_8))}}
            }
            val code=c.responseCode
            val stream=if(code in 200..299)c.inputStream else c.errorStream
            val text=stream?.bufferedReader()?.use{it.readText()}.orEmpty()
            if(code !in 200..299){Log.e("SupabaseReportSync","HTTP $code $text");null}
            else if(text.isBlank()) JSONObject() else JSONObject(text)
        } catch(e:Exception){Log.e("SupabaseReportSync","request failed",e);null} finally{c?.disconnect()}
    }
    private fun save(context:Context,result:JSONObject,email:String):Boolean {
        val token=result.optString("access_token");val uid=result.optJSONObject("user")?.optString("id").orEmpty()
        if(token.isBlank()||uid.isBlank()) return false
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
        if(email.isBlank()||password.length<6)return false
        val r=call(context,"/auth/v1/signup","POST",JSONObject().put("email",email).put("password",password))?:return false
        return save(context,r,email)
    }
    fun upload(context:Context,report:JSONObject) {
        val p=context.getSharedPreferences(PREF,Context.MODE_PRIVATE)
        val token=p.getString("supabase_access_token",null)?:return
        val uid=p.getString("supabase_user_id",null)?:return
        val row=JSONObject().apply {
            put("user_id",uid);put("event_time",report.optLong("time"));put("stage",report.optString("stage"))
            put("source",report.optString("source"));put("origin",report.optString("origin"));put("destination",report.optString("destination"))
            put("actual_origin",report.optString("actualOrigin"));put("detail_origin",report.optString("detailOrigin"))
            put("detail_destination",report.optString("detailDestination"))
            if(report.isNull("fare"))put("fare",JSONObject.NULL) else put("fare",report.optInt("fare"))
            put("decision",report.optString("decision"));put("detail",report.optString("detail"))
            put("fingerprint",report.optString("fingerprint"));put("strategy",report.optString("strategy"))
        }
        call(context,"/rest/v1/automation_reports","POST",row,token)
    }
}
