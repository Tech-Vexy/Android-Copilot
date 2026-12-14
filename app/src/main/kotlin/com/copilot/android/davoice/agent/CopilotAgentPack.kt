package com.copilot.android.davoice.agent

import android.content.Context
import com.copilot.android.davoice.util.Json
import com.copilot.android.davoice.util.Obj

/**
 * Copilot's agent pack (`assets/agent/copilot/agent.json`): the persona, prompt
 * templates, fixed replies and remote section the native agent core interprets.
 * Based on the DaVoice generic assistant pack used with the Personal Agent model.
 */
object CopilotAgentPack {
    private const val ASSET = "agent/copilot/agent.json"

    @Volatile private var cached: Obj? = null

    fun load(context: Context): Obj = cached ?: synchronized(this) {
        cached ?: Json.obj(
            context.assets.open(ASSET).bufferedReader().use { it.readText() },
        ).also { cached = it }
    }
}
