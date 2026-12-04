package com.lyricsadapter.app.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File

/** Whether a cloud could be reached the last time it was asked. */
enum class SourceState { Connected, Unreachable }

/** Where one cloud stands, for the app to hide an unreachable one and to expire its cache. */
data class SourceHealth(val state: SourceState, val lastConnectedAt: Long, val unreachableSince: Long?)

/** How long an unreachable cloud keeps its cache before the app drops it (desktop's three days). */
const val UNREACHABLE_RETENTION_MS = 3L * 24 * 60 * 60 * 1000

/**
 * The two clouds' health, kept across starts in `cloud-health.json`: nothing
 * sensitive, just what was reached and since when it was not. A cloud that has
 * been unreachable for [UNREACHABLE_RETENTION_MS] has its cache dropped; the
 * credentials and the remote files are never touched.
 */
class CloudHealth(private val file: File) {
    private val state = MutableStateFlow(load())
    val sources: StateFlow<Map<CloudSource, SourceHealth>> = state.asStateFlow()

    fun markConnected(source: CloudSource, now: Long = System.currentTimeMillis()) {
        update(source, SourceHealth(SourceState.Connected, now, null))
    }

    /** Marks a cloud unreachable the first time it fails; a later success clears it, and the read and the write are one step. */
    @Synchronized
    fun markUnreachable(source: CloudSource, now: Long = System.currentTimeMillis()) {
        val current = state.value[source]
        if (current?.state == SourceState.Unreachable) return
        update(source, SourceHealth(SourceState.Unreachable, current?.lastConnectedAt ?: 0, now))
    }

    /** The clouds whose cache has outlived their unreachability, and which the app now forgets entirely. */
    fun expired(now: Long = System.currentTimeMillis()): Set<CloudSource> =
        state.value.filterValues { health ->
            health.state == SourceState.Unreachable && health.unreachableSince != null &&
                now - health.unreachableSince >= UNREACHABLE_RETENTION_MS
        }.keys

    fun forget(source: CloudSource) {
        update(source, null)
    }

    /** Both clouds report on their own threads: read, change and write happen one at a time. */
    @Synchronized
    private fun update(source: CloudSource, health: SourceHealth?) {
        state.value = state.value.toMutableMap().apply { if (health == null) remove(source) else put(source, health) }
        write()
    }

    private fun load(): Map<CloudSource, SourceHealth> = try {
        val root = JSONObject(file.readText())
        CloudSource.entries.mapNotNull { source ->
            root.optJSONObject(source.name)?.let { json ->
                val state = SourceState.entries.firstOrNull { it.name == json.optString("state") } ?: SourceState.Connected
                source to SourceHealth(state, json.optLong("lastConnectedAt"), json.optLong("unreachableSince").takeIf { json.has("unreachableSince") && !json.isNull("unreachableSince") })
            }
        }.toMap()
    } catch (_: java.io.IOException) {
        emptyMap()
    } catch (_: org.json.JSONException) {
        emptyMap()
    }

    private fun write() {
        val root = JSONObject()
        state.value.forEach { (source, health) ->
            root.put(
                source.name,
                JSONObject().put("state", health.state.name).put("lastConnectedAt", health.lastConnectedAt)
                    .put("unreachableSince", health.unreachableSince ?: JSONObject.NULL),
            )
        }
        file.parentFile?.mkdirs()
        val partial = File(file.path + ".part")
        partial.writeText(root.toString())
        partial.renameTo(file)
    }
}
