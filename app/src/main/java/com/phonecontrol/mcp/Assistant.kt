package com.phonecontrol.mcp

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService

/**
 * Lets Phone Control be chosen as the phone's "Digital assistant app".
 * Holding the power button (or the assistant gesture) then opens the Claude app,
 * where you talk to Claude and it uses Phone Control to act on the phone.
 */
class PhoneAssistService : VoiceInteractionService()

class PhoneAssistSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = PhoneAssistSession(this)
}

class PhoneAssistSession(ctx: Context) : VoiceInteractionSession(ctx) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val pm = context.packageManager
        val claude = pm.getLaunchIntentForPackage(CLAUDE_PACKAGE)
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$CLAUDE_PACKAGE"))
        claude.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { startAssistantActivity(claude) } catch (_: Exception) {
            try { context.startActivity(claude) } catch (_: Exception) {}
        }
        Prefs.addLog("Power button → opened Claude")
        hide()
    }

    companion object { const val CLAUDE_PACKAGE = "com.anthropic.claude" }
}

/** Android requires an assistant to name a speech service; speech itself is handled inside the Claude app. */
class PhoneAssistRecognitionService : RecognitionService() {
    override fun onStartListening(intent: Intent?, listener: Callback?) {
        try { listener?.error(android.speech.SpeechRecognizer.ERROR_CLIENT) } catch (_: Exception) {}
    }
    override fun onCancel(listener: Callback?) {}
    override fun onStopListening(listener: Callback?) {}
}
