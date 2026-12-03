// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package app.yacana.domain.sequence

import app.yacana.domain.imaging.FrameType
import app.yacana.domain.imaging.HistoryFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * The exposures of a mosaic's panel whose good frames count towards a goal over every night: the
 * panel, as its frames' target is named, and the lights' filter (any, without one), exposure and binning.
 */
@Serializable
data class GoalKey(val panel: String, val filter: String?, val exposureSeconds: Double, val binning: Int) {
    /** Whether [frame] is one of these lights. */
    fun matches(frame: HistoryFrame): Boolean = frame.type == FrameType.Light &&
        frame.target == panel &&
        (filter == null || frame.filter.equals(filter, ignoreCase = true)) &&
        frame.exposureSeconds == exposureSeconds &&
        frame.binning == binning
}

/** The key of these lights' good frames on [panel]. */
fun Exposures.goalKey(panel: String) = GoalKey(panel, filter, exposureSeconds, binning)

/**
 * The good frames of the panels of the mosaics that alternate, over every night, kept in [file]:
 * the saved frames the session's history does not discard, as clouds or otherwise. The history
 * judges a frame a little after it is saved, and again as more frames come, so a frame counts, or
 * stops counting, as the history says each time it changes; the frames of earlier nights stay as
 * they were counted.
 */
class MosaicProgress(private val file: Path? = null) {
    private val kept = MutableStateFlow(read())
    private val mutableGood = MutableStateFlow(kept.value.mapValues { it.value.size })

    /** How many good frames each panel's exposures have, of those followed. */
    val good: StateFlow<Map<GoalKey, Int>> = mutableGood.asStateFlow()

    /** The good frames of [key], 0 for exposures not followed yet. */
    fun good(key: GoalKey): Int = good.value[key] ?: 0

    /** Follows [keys] from now on, so their frames count; those followed already go on as they were. */
    fun follow(keys: Collection<GoalKey>) = change { kept -> kept + keys.filter { it !in kept }.associateWith { emptySet() } }

    /** Counts the history's [frames] of the exposures followed: a good one adds, a discarded one comes off. */
    fun update(frames: List<HistoryFrame>) = change { kept ->
        kept.mapValues { (key, counted) ->
            frames.filter { it.savedAs.isNotEmpty() && key.matches(it) }.fold(counted) { set, frame ->
                if (frame.discarded == null) set + frame.savedAs else set - frame.savedAs
            }
        }
    }

    /** Counts every change of the history's frames, while collecting [frames]. */
    suspend fun countFrom(frames: Flow<List<HistoryFrame>>) = frames.collect { update(it) }

    /** Forgets the good frames of [panels] on every night, to count from zero. */
    fun reset(panels: Collection<String>) = change { kept ->
        kept.mapValues { (key, counted) ->
            if (key.panel in
                panels
            ) {
                emptySet()
            } else {
                counted
            }
        }
    }

    private fun change(transform: (Map<GoalKey, Set<String>>) -> Map<GoalKey, Set<String>>) {
        val before = kept.value
        kept.update(transform)
        if (kept.value == before) return
        mutableGood.value = kept.value.mapValues { it.value.size }
        write()
    }

    private fun write() {
        val entries = kept.value.map { (key, frames) -> Entry(key, frames.sorted()) }
        file?.let { path -> SystemFileSystem.sink(path).buffered().use { it.writeString(JSON.encodeToString(SERIALIZER, entries)) } }
    }

    private fun read(): Map<GoalKey, Set<String>> {
        val text =
            file?.takeIf { SystemFileSystem.exists(it) }?.let { path ->
                runCatching { SystemFileSystem.source(path).buffered().use { it.readString() } }.getOrNull()
            }
        val entries = text?.let { runCatching { JSON.decodeFromString(SERIALIZER, it) }.getOrNull() }.orEmpty()
        return entries.associate { it.key to it.frames.toSet() }
    }

    @Serializable
    private data class Entry(val key: GoalKey, val frames: List<String>)

    private companion object {
        val SERIALIZER = ListSerializer(Entry.serializer())
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
