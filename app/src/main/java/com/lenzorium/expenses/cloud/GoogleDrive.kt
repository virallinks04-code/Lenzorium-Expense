package com.lenzorium.expenses.cloud

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.resume

/** The Google account the user signed in with. */
data class GoogleProfile(val email: String, val name: String, val photoUrl: String?)

/** One backup file in the app's private Google Drive folder. */
data class DriveFile(val id: String, val name: String, val size: Long, val createdMillis: Long)

/** Signing in needs the user to pick an account / approve on a Google screen. */
class NeedsUserApproval(val pendingIntent: PendingIntent) : Exception("Google needs you to approve access.")

/**
 * Google sign-in and backups in the app's hidden Google Drive folder ("appDataFolder").
 * Only this app can read that folder; the developer has no server and never receives the data.
 * Scopes: basic profile (name, email, photo) and drive.appdata (the app's own hidden folder only,
 * no access to any of the user's other Drive files).
 */
object GoogleDrive {
    private val scopes = listOf(
        Scope("https://www.googleapis.com/auth/userinfo.email"),
        Scope("https://www.googleapis.com/auth/userinfo.profile"),
        Scope("https://www.googleapis.com/auth/drive.appdata"),
    )
    private const val API = "https://www.googleapis.com"

    private fun request() = AuthorizationRequest.builder().setRequestedScopes(scopes).build()

    /**
     * Gets an access token. When Google needs the user (first sign-in, account choice, consent),
     * fails with [NeedsUserApproval]; launch its pendingIntent and pass the result to [tokenFromResult].
     */
    suspend fun token(context: Context): String = suspendCancellableCoroutine { cont ->
        Identity.getAuthorizationClient(context).authorize(request())
            .addOnSuccessListener { r: AuthorizationResult ->
                val pi = r.pendingIntent
                val t = r.accessToken
                when {
                    r.hasResolution() && pi != null -> cont.resumeWith(Result.failure(NeedsUserApproval(pi)))
                    t != null && !driveGranted(r) -> cont.resumeWith(Result.failure(IOException(DRIVE_NOT_ALLOWED)))
                    t != null -> cont.resume(t)
                    else -> cont.resumeWith(Result.failure(IOException("Google didn't return access.")))
                }
            }
            .addOnFailureListener { e -> cont.resumeWith(Result.failure(friendly(e))) }
    }

    fun tokenFromResult(context: Context, data: Intent?): String {
        val r = try {
            Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data)
        } catch (e: Exception) {
            throw IOException(explain(e))
        }
        val t = r.accessToken ?: throw IOException(explain(null))
        if (!driveGranted(r)) throw IOException(DRIVE_NOT_ALLOWED)
        return t
    }

    private const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.appdata"

    const val DRIVE_NOT_ALLOWED = "Google Drive access wasn't allowed. Tap Back up now again and, on Google's screen, tick the box \"See, create and delete its own configuration data in your Google Drive\". If Google doesn't ask again, use Sign out below and sign in again. This only lets the app use its own hidden backup folder, not your other files."

    /** Google lets people untick single permissions; without drive.appdata every backup call fails with 403. */
    private fun driveGranted(r: AuthorizationResult): Boolean =
        r.grantedScopes.isEmpty() || r.grantedScopes.any { it == DRIVE_SCOPE }

    private fun friendly(e: Exception): Exception = IOException(explain(e))

    /**
     * Turns Google's error into a reason the user can act on. Google reports a wrong or missing
     * Google Cloud setup as code 10, and the person closing its screen as code 16 / 12501.
     */
    fun explain(e: Throwable?): String {
        val code = (e as? com.google.android.gms.common.api.ApiException)?.statusCode
            ?: Regex("^(\\d+):").find(e?.message ?: "")?.groupValues?.get(1)?.toIntOrNull()
        return when (code) {
            10 -> "Google refused this app (code 10: developer error). In Google Cloud › Google Auth Platform › Clients there must be an ANDROID client with package name com.lenzorium.expenses and SHA-1 88:A7:EA:2A:4F:E1:5F:1F:B4:CF:35:6C:DE:FE:F1:B2:D6:0B:EA:30, in the same project where the Google Drive API is enabled. Changes can take 5–30 minutes to work."
            7 -> "No internet connection. Try again when you're online."
            16, 12501, null -> "Google sign-in didn't finish. If Google showed \"Access blocked\" or \"has not completed the Google verification process\", open Google Cloud › Google Auth Platform › Audience and either press Publish app or add your Gmail under Test users. If it closed by itself, check the Android client's package name and SHA-1 (see Profile › setup help)."
            8 -> "Google had a temporary problem (code 8). Try again in a minute."
            else -> "Google sign-in failed (code $code). ${e?.message ?: ""}".trim()
        }
    }

    // ---------------- HTTP helpers ----------------

    private fun open(token: String, url: String, method: String = "GET"): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000; readTimeout = 60_000
            setRequestProperty("Authorization", "Bearer $token")
        }

    private fun HttpURLConnection.check(): HttpURLConnection {
        val code = responseCode
        if (code !in 200..299) {
            val body = runCatching { errorStream?.bufferedReader()?.readText() }.getOrNull().orEmpty()
            disconnect()
            throw IOException(
                when (code) {
                    401 -> "Your Google sign-in has expired. Sign in again."
                    403 -> when {
                        body.contains("storageQuota", true) -> "Your Google Drive is full."
                        body.contains("accessNotConfigured") || body.contains("has not been used") || body.contains("SERVICE_DISABLED") ->
                            "The Google Drive API isn't turned on in the app's Google Cloud project yet. If it was just turned on, wait a few minutes and try again."
                        body.contains("insufficient", true) || body.contains("SCOPE", false) -> DRIVE_NOT_ALLOWED
                        else -> "Google Drive refused access (403). " + googleMessage(body)
                    }.trim()
                    else -> "Google Drive error $code."
                }
            )
        }
        return this
    }

    /** The human-readable "message" Google puts in its error body, if any. */
    private fun googleMessage(body: String): String =
        runCatching { JSONObject(body).getJSONObject("error").optString("message") }.getOrNull().orEmpty().take(300)

    private fun json(c: HttpURLConnection): JSONObject = c.inputStream.bufferedReader().use { JSONObject(it.readText()) }.also { c.disconnect() }

    suspend fun profile(token: String): GoogleProfile = withContext(Dispatchers.IO) {
        val o = json(open(token, "https://www.googleapis.com/oauth2/v3/userinfo").check())
        GoogleProfile(o.optString("email"), o.optString("name").ifBlank { o.optString("email").substringBefore('@') }, o.optString("picture").ifBlank { null })
    }

    suspend fun list(token: String): List<DriveFile> = withContext(Dispatchers.IO) {
        val q = "spaces=appDataFolder&orderBy=createdTime%20desc&pageSize=100&fields=" +
            URLEncoder.encode("files(id,name,size,createdTime)", "UTF-8")
        val arr = json(open(token, "$API/drive/v3/files?$q").check()).optJSONArray("files")
        (0 until (arr?.length() ?: 0)).map { i ->
            val f = arr!!.getJSONObject(i)
            DriveFile(
                f.getString("id"), f.getString("name"), f.optString("size", "0").toLongOrNull() ?: 0L,
                runCatching { java.time.Instant.parse(f.getString("createdTime")).toEpochMilli() }.getOrDefault(0L),
            )
        }
    }

    /** Resumable upload into the app's hidden folder. */
    suspend fun upload(token: String, file: File, name: String): DriveFile = withContext(Dispatchers.IO) {
        val start = open(token, "$API/upload/drive/v3/files?uploadType=resumable&fields=id,name,size,createdTime", "POST").apply {
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("X-Upload-Content-Type", "application/octet-stream")
            setRequestProperty("X-Upload-Content-Length", file.length().toString())
        }
        start.outputStream.use { it.write(JSONObject().put("name", name).put("parents", org.json.JSONArray().put("appDataFolder")).toString().toByteArray()) }
        start.check()
        val location = start.getHeaderField("Location") ?: throw IOException("Google Drive didn't accept the upload.")
        start.disconnect()
        val put = (URL(location).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"; doOutput = true
            connectTimeout = 20_000; readTimeout = 120_000
            setFixedLengthStreamingMode(file.length())
            setRequestProperty("Content-Type", "application/octet-stream")
        }
        file.inputStream().use { input -> put.outputStream.use { input.copyTo(it) } }
        val o = json(put.check())
        DriveFile(o.getString("id"), o.optString("name", name), o.optString("size", "0").toLongOrNull() ?: file.length(), System.currentTimeMillis())
    }

    suspend fun download(token: String, id: String, to: File) = withContext(Dispatchers.IO) {
        val c = open(token, "$API/drive/v3/files/$id?alt=media").check()
        c.inputStream.use { input -> to.outputStream().use { input.copyTo(it) } }
        c.disconnect()
    }

    suspend fun delete(token: String, id: String) = withContext(Dispatchers.IO) {
        val c = open(token, "$API/drive/v3/files/$id", "DELETE")
        val code = c.responseCode
        c.disconnect()
        if (code !in 200..299 && code != 404) throw IOException("Couldn't delete a backup from Google Drive ($code).")
    }

    /** Tells Google to remove this app's access to the account. */
    suspend fun revoke(token: String) = withContext(Dispatchers.IO) {
        runCatching {
            val c = (URL("https://oauth2.googleapis.com/revoke?token=" + URLEncoder.encode(token, "UTF-8")).openConnection() as HttpURLConnection)
            c.requestMethod = "POST"; c.doOutput = true; c.outputStream.close(); c.responseCode; c.disconnect()
        }
    }
}
