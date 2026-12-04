package com.jimgrok.petllama.ui.mcp

import android.content.Context
import com.jimgrok.petllama.data.Db
import com.jimgrok.petllama.data.McpServerEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * What to do the first time the app looks at the MCP table.
 * [markSeeded] is true after that look, so a server the user later deletes
 * is not inserted again. A table that already has rows is left untouched.
 */
data class McpSeedPlan(
    val insert: List<McpServerEntity>,
    val markSeeded: Boolean
)

object DefaultMcpServers {
    const val PREFS_NAME = "petllama_mcp_seed"
    const val KEY_SEEDED = "seeded"

    fun plan(existingCount: Int, alreadySeeded: Boolean): McpSeedPlan {
        if (alreadySeeded) return McpSeedPlan(emptyList(), markSeeded = false)
        if (existingCount > 0) return McpSeedPlan(emptyList(), markSeeded = true)
        return McpSeedPlan(catalog(), markSeeded = true)
    }

    fun catalog(): List<McpServerEntity> {
        // Missing presets or a null serverFor() are skipped rather than
        // crashing: this runs during Application.onCreate(), so a renamed
        // preset ID should degrade gracefully instead of taking the app down.
        fun presetServer(id: String): McpServerEntity? {
            val preset = McpPresets.all.firstOrNull { it.id == id } ?: return null
            return preset.serverFor(preset.defaultUrl)?.copy(enabled = true)
        }
        return listOfNotNull(
            McpServerEntity(
                name = "github",
                url = "https://api.githubcopilot.com/mcp",
                bearerToken = "",
                headersJson = "[]",
                enabled = true
            ),
            McpServerEntity(
                name = "searxng",
                url = "http://${McpPresets.LAN_HOST}:8088/mcp",
                bearerToken = "",
                headersJson = "[]",
                enabled = true
            ),
            presetServer("fetch"),
            presetServer("time")
        )
    }
}

/** True when this preset is already saved, by its name or its default URL. */
fun McpPreset.isAlreadySaved(servers: List<McpServerEntity>): Boolean {
    val url = defaultUrl.trim().trimEnd('/')
    return servers.any { server ->
        server.name.equals(name, ignoreCase = true) ||
            server.url.trim().trimEnd('/').equals(url, ignoreCase = true)
    }
}

/**
 * First launch only. Existing rows are kept, and a later empty table stays empty.
 *
 * Runs entirely off the main thread: the DB read, inserts, and pref write all
 * happen in a background coroutine so app startup is never blocked. A
 * process-scoped [SupervisorJob] keeps the work alive even if the user leaves
 * immediately. Nothing else depends on the seed finishing first — the MCP UI
 * reads the table itself, and a re-run on the next launch is a no-op because
 * the "seeded" flag is written before the inserts land only if they complete.
 */
fun seedDefaultMcpServers(context: Context) {
    val appContext = context.applicationContext
    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
        val prefs = appContext.getSharedPreferences(DefaultMcpServers.PREFS_NAME, Context.MODE_PRIVATE)
        val alreadySeeded = prefs.getBoolean(DefaultMcpServers.KEY_SEEDED, false)
        val count = Db.mcp.count()
        val plan = DefaultMcpServers.plan(count, alreadySeeded)
        if (plan.insert.isNotEmpty()) {
            plan.insert.forEach { Db.mcp.upsert(it) }
        }
        if (plan.markSeeded) {
            prefs.edit().putBoolean(DefaultMcpServers.KEY_SEEDED, true).apply()
        }
    }
}