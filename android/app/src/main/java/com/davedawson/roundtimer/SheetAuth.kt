package com.davedawson.roundtimer

import android.app.Activity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import org.json.JSONObject

/**
 * Permission to keep a spreadsheet in the user's own Google Drive. The drive.file scope only covers
 * files this app makes, so it can't see anything else in there. The page does the writing; this just
 * hands it a short-lived key. [reply] gets {"state":"ok|ask|cancelled|setup|error", "token":"…"}
 */
class SheetAuth(private val activity: AppCompatActivity, private val reply: (String) -> Unit) {
    // Must be registered while the activity is being created
    private val ask: ActivityResultLauncher<IntentSenderRequest> =
        activity.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
            try {
                if (r.data == null) send("cancelled")
                else done(Identity.getAuthorizationClient(activity).getAuthorizationResultFromIntent(r.data))
            } catch (e: Exception) { if (r.resultCode == Activity.RESULT_CANCELED && !isSetup(e)) send("cancelled") else failed(e) }
        }

    private fun send(state: String, token: String? = null, why: String? = null) =
        reply(JSONObject().put("state", state).apply { if (token != null) put("token", token); if (why != null) put("why", why) }.toString())

    private fun done(r: AuthorizationResult) { val t = r.accessToken; if (t != null) send("ok", t) else send("error") }

    // 10 = Google doesn't recognise this app yet (no OAuth client for its package name and signing key)
    private fun isSetup(e: Exception) = e is ApiException && e.statusCode == 10
    private fun failed(e: Exception) = send(if (isSetup(e)) "setup" else "error", why = e.message)

    /** [show] false: only if already allowed, so nothing pops up on its own. */
    fun token(show: Boolean) {
        try {
            val request = AuthorizationRequest.builder()
                .setRequestedScopes(listOf(Scope("https://www.googleapis.com/auth/drive.file"))).build()
            Identity.getAuthorizationClient(activity).authorize(request)
                .addOnSuccessListener { r ->
                    val p = r.pendingIntent
                    if (!r.hasResolution() || p == null) done(r)
                    else if (show) ask.launch(IntentSenderRequest.Builder(p.intentSender).build())
                    else send("ask")
                }
                .addOnFailureListener { failed(it) }
        } catch (e: Exception) { failed(e) }
    }
}
