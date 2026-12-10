package com.adcoin.client
import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

data class SavedAccount(val key: String, val email: String, val userId: String?)
class SecureSessionStore(context: Context, private val fixedAccountKey: String? = null) {
 private val prefs = EncryptedSharedPreferences.create(context,"adcoin_session",
  MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
  EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
  EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
 init {
  if (prefs.getString("accounts_v1",null)==null) {
   val old=prefs.getString("access_token",null)
   if (!old.isNullOrBlank()) {
    val key=key("legacy@saved.local")
    val item=JSONObject().put("key",key).put("email","Сохранённый аккаунт")
      .put("userId",prefs.getString("user_id",null) ?: JSONObject.NULL)
    prefs.edit().putString("account_token_$key",old).putString("active_account",key)
      .putString("accounts_v1",JSONArray().put(item).toString()).apply()
   } else prefs.edit().putString("accounts_v1","[]").apply()
  }
 }
 fun accounts():List<SavedAccount> {
  val a=runCatching{JSONArray(prefs.getString("accounts_v1","[]"))}.getOrElse{JSONArray()}
  return (0 until a.length()).mapNotNull { i ->
   val o=a.optJSONObject(i) ?: return@mapNotNull null
   val k=o.optString("key").takeIf{it.isNotBlank()} ?: return@mapNotNull null
   if(prefs.getString("account_token_$k",null).isNullOrBlank()) return@mapNotNull null
   SavedAccount(k,o.optString("email"),o.optString("userId").takeIf{it.isNotBlank()})
  }
 }
 fun activeAccountKey()=fixedAccountKey ?: prefs.getString("active_account",null)
 fun token():String?=if(fixedAccountKey!=null) prefs.getString("account_token_$fixedAccountKey",null) else prefs.getString("active_account",null)?.let{prefs.getString("account_token_$it",null)} ?: prefs.getString("access_token",null)
 fun userId():String?=if(fixedAccountKey!=null) accounts().firstOrNull{it.key==fixedAccountKey}?.userId else prefs.getString("active_account",null)?.let{k->accounts().firstOrNull{it.key==k}?.userId} ?: prefs.getString("user_id",null)
 fun save(token:String,userId:String?){prefs.edit().putString("access_token",token).putString("user_id",userId).apply()}
 fun saveAccount(email:String,token:String){
  // Каждый успешный вход сохраняется отдельной записью, даже если email совпадает.
  val e=email.trim()
  val k=UUID.randomUUID().toString()
  write(accounts()+SavedAccount(k,e,null))
  prefs.edit().putString("account_token_$k",token).putString("active_account",k).remove("access_token").remove("user_id").apply()
 }
 fun activateAccount(k:String):Boolean {if(accounts().none{it.key==k})return false;prefs.edit().putString("active_account",k).apply();return true}
 fun removeAccount(k:String){val wasActive=activeAccountKey()==k;val left=accounts().filterNot{it.key==k};prefs.edit().remove("account_token_$k").apply();write(left);if(wasActive){val edit=prefs.edit().putString("active_account",left.firstOrNull()?.key);if(left.isEmpty())edit.remove("active_account").remove("access_token").remove("user_id");edit.apply()}}
 fun updateUserId(id:String?){if(id.isNullOrBlank())return;val k=activeAccountKey()?:run{if(fixedAccountKey==null)prefs.edit().putString("user_id",id).apply();return};write(accounts().map{if(it.key==k)it.copy(userId=id)else it})}
 private fun write(items:List<SavedAccount>){val a=JSONArray();items.forEach{a.put(JSONObject().put("key",it.key).put("email",it.email).put("userId",it.userId?:JSONObject.NULL))};prefs.edit().putString("accounts_v1",a.toString()).apply()}
 private fun key(v:String)=MessageDigest.getInstance("SHA-256").digest(v.toByteArray(Charsets.UTF_8)).take(16).joinToString(""){"%02x".format(it)}
 fun exportAccountsJson():String {
  val exported=JSONArray()
  accounts().forEach { account ->
   val token=prefs.getString("account_token_${account.key}",null) ?: return@forEach
   exported.put(JSONObject()
    .put("email",account.email)
    .put("userId",account.userId ?: JSONObject.NULL)
    .put("token",token)
    .put("active",account.key==activeAccountKey()))
  }
  return JSONObject()
   .put("format","adreverse-accounts")
   .put("version",1)
   .put("accounts",exported)
   .toString(2)
 }
 fun importAccountsJson(json:String):Int {
  val root=JSONObject(json)
  require(root.optString("format")=="adreverse-accounts" && root.optInt("version")==1) {
   "Неподдерживаемый формат файла аккаунтов"
  }
  val source=root.optJSONArray("accounts") ?: throw IllegalArgumentException("В файле нет списка аккаунтов")
  require(source.length()>0) { "В файле нет аккаунтов" }
  val imported=accounts().toMutableList()
  var activeImportedKey:String?=null
  var count=0
  for(i in 0 until source.length()) {
   val item=source.optJSONObject(i) ?: continue
   val email=item.optString("email").trim()
   val token=item.optString("token")
   if(email.isBlank() || token.isBlank()) continue
   val k=UUID.randomUUID().toString()
   val userId=item.optString("userId").takeIf{it.isNotBlank() && it!="null"}
   imported.add(SavedAccount(k,email,userId))
   prefs.edit().putString("account_token_$k",token).apply()
   if(item.optBoolean("active")) activeImportedKey=k
   count++
  }
  require(count>0) { "В файле не найдено корректных аккаунтов" }
  write(imported)
  if(activeAccountKey().isNullOrBlank() && activeImportedKey!=null) {
   prefs.edit().putString("active_account",activeImportedKey).apply()
  }
  return count
 }
 fun deviceId():String=prefs.getString("device_id",null)?:UUID.randomUUID().toString().also{prefs.edit().putString("device_id",it).apply()}
 fun advertisingId():String=prefs.getString("advertising_id",null)?:UUID.randomUUID().toString().also{prefs.edit().putString("advertising_id",it).apply()}
 fun clear()=prefs.edit().clear().apply()
}