// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.controlled

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Asks the person holding this phone to share its screen: Android's own "Start now" prompt.
 * Android requires this once per sharing session; nothing can tap it for them. The answer goes
 * to whoever asked through [ScreenShareConsent].
 */
class ProjectionActivity : ComponentActivity() {
    private val prompt = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        ScreenShareConsent.deliver(result.resultCode, result.data)
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return // the prompt is already up
        val manager = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // The whole screen only: sharing a single app would leave the controller blind elsewhere.
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        prompt.launch(intent)
    }
}

/** Hands the answer to the "Start now" prompt from [ProjectionActivity] to the receiver. */
object ScreenShareConsent {
    private var pending: ((Int, Intent?) -> Unit)? = null

    /** Shows the prompt; [onAnswer] gets the result code and the permission data (null if refused). */
    fun request(context: Context, onAnswer: (Int, Intent?) -> Unit) {
        synchronized(this) { pending = onAnswer }
        context.startActivity(Intent(context, ProjectionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun deliver(resultCode: Int, data: Intent?) {
        val callback = synchronized(this) { pending.also { pending = null } }
        callback?.invoke(resultCode, data)
    }

    fun cancel() {
        synchronized(this) { pending = null }
    }
}
