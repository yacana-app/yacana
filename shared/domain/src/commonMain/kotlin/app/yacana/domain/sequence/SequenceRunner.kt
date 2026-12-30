// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package app.yacana.domain.sequence

import app.yacana.domain.equipment.AltAz
import app.yacana.domain.equipment.Connection
import app.yacana.domain.equipment.EquipmentController
import app.yacana.domain.equipment.HorizonLimit
import app.yacana.domain.equipment.LINK_HICCUP
import app.yacana.domain.equipment.linkTrouble
import app.yacana.domain.equipment.moved
import app.yacana.domain.equipment.separationArcsec
import app.yacana.domain.focus.Autofocus
import app.yacana.domain.focus.AutofocusState
import app.yacana.domain.focus.AutofocusTrigger
import app.yacana.domain.focus.LightFrame
import app.yacana.domain.focus.TriggerContext
import app.yacana.domain.imaging.CaptureController
import app.yacana.domain.imaging.CaptureSettings
import app.yacana.domain.imaging.CapturedFrame
import app.yacana.domain.imaging.FrameType
import app.yacana.domain.imaging.MosaicPanel
import app.yacana.domain.profile.DitherOptions
import app.yacana.domain.profile.Pace
import app.yacana.domain.session.Journal
import app.yacana.domain.session.log
import app.yacana.domain.sky.Ephemerides
import app.yacana.domain.solver.Centring
import app.yacana.domain.solver.CentringState
import app.yacana.ports.SkyPosition
import app.yacana.ports.Solution
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlinx.io.files.Path
import kotlin.math.abs
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** How a run of a sequence ended, or that it goes on, or waits in a safe pause. */
enum class RunStatus { Running, Paused, Finished, Stopped, Failed }

/**
 * A run of [sequence]: its [status], the item running as its indices from the root down, the
 * frames taken of each [Exposures] by its indices, why it failed, paused or stopped, and the
 * [rounds] each repeating block has finished, by its indices.
 */
data class SequenceRun(
    val sequence: Sequence,
    val status: RunStatus = RunStatus.Running,
    val current: List<Int> = emptyList(),
    val done: Map<List<Int>, Int> = emptyMap(),
    val error: String? = null,
    val rounds: Map<List<Int>, Int> = emptyMap(),
    /** How long tonight's steps took, once measured: the night's end follows it. */
    val pace: Pace? = null,
    /** The good frames over every night of the mosaics that alternate, as last counted. */
    val goals: Map<GoalKey, Int> = emptyMap(),
    /** When the mosaics that alternate stop for the night: the next astronomical dawn. */
    val dawn: Instant? = null,
    /** When it started: its summary is of that night, read after noon too. */
    val started: Instant? = null,
)

/**
 * Runs a sequence with the connected equipment, item by item, each
 * one written in the session's journal, in the same order as N.I.N.A.: a block with conditions runs
 * round after round while they all hold, asking them before it starts and after each item, and a
 * parallel block runs its items at once. Before each light frame it asks the autofocus triggers of
 * the blocks around it, and runs autofocus when one fires; if that autofocus fails, as under
 * clouds, the triggers wait for the next exposures, so it is not tried again before every frame.
 * A recentre trigger solves the last light and centres again when it drifted too far. A centring or
 * an autofocus that fails is written down and the sequence goes on, as N.I.N.A.'s do by default, and
 * a frame that fails is taken again a couple of times; any other failure stops it, with the reason,
 * unless the link with the equipment is lost: then it waits in a safe pause, and [resume] goes on
 * from the item it was in, the frame in progress lost. The run going on is kept in [progressFile],
 * so that after the app closes or the phone restarts [restore] brings it back. Tonight's hours are
 * those of [zone].
 */
@Suppress("TooManyFunctions") // Starting, pausing, resuming and stopping a run, and one function per kind of step.
class SequenceRunner(
    private val equipment: EquipmentController,
    private val capture: CaptureController,
    private val centring: Centring,
    private val autofocus: Autofocus,
    private val scope: CoroutineScope,
    private val journal: Journal = Journal.None,
    private val clock: Clock = Clock.System,
    random: Random = Random.Default,
    progressFile: Path? = null,
    /** The good frames of the mosaics that alternate, over every night. */
    private val mosaicProgress: MosaicProgress = MosaicProgress(),
    private val zone: () -> TimeZone = { TimeZone.currentSystemDefault() },
) {
    private val steps = SequenceSteps(equipment, journal, random)
    private val progress = RunProgress(progressFile)
    private val mutableState = MutableStateFlow<SequenceRun?>(null)
    private var job: Job? = null

    /** The sensor's temperature at the last darks of each light setting this run, for the darks trigger. */
    private val darkTemperatures = mutableMapOf<List<Any?>, Double>()

    /** The last light a recentre trigger solved, not to solve it again. */
    private var solved: CapturedFrame? = null

    /** Tonight's pace as measured, kept in the profile at the end for the next nights' plans. */
    private var meter: PaceMeter? = null

    /** Whether an autofocus, a centring or darks came before the light being taken, so its time is not a frame's. */
    private var interrupted = false

    /** Where the last centring left the frames pointing, for the live mosaic to place the panel. */
    private var centred: Solution? = null

    /** The last target whose frames were taken, whose folder the darks and bias of the end go to. */
    private var framed: SkyTarget? = null

    /** What a turn of a mosaic does after each of its frames: count the good ones again. */
    private var afterFrame: (() -> Unit)? = null

    /** The run in progress, or the last one; null before any. */
    val state: StateFlow<SequenceRun?> = mutableState.asStateFlow()

    /** Runs [sequence] from its start, unless one is running. */
    fun start(sequence: Sequence) {
        if (job?.isActive == true) return
        framed = null
        change { SequenceRun(sequence, started = clock.now()) }
        job = scope.launch { run(sequence) }
    }

    /** Stops the run now, running or paused; the frame in progress is thrown away. [reason] says why, if not by hand. */
    fun stop(reason: String? = null) {
        val status = state.value?.status
        if (status != RunStatus.Running && status != RunStatus.Paused) return
        job?.cancel()
        capture.abort()
        change { it?.copy(status = RunStatus.Stopped, error = reason) }
        journal.log("sequence_stopped", "reason" to reason)
    }

    /**
     * Puts the run in a safe pause, by hand or, with a [reason], as when the link is lost: the frame
     * in progress is thrown away.
     */
    fun pause(reason: String? = null) {
        if (state.value?.status != RunStatus.Running) return
        job?.cancel()
        capture.abort()
        change { it?.copy(status = RunStatus.Paused, error = reason) }
        journal.log("sequence_paused", "reason" to reason)
    }

    /** Goes on with a paused run from the item it was in, as each [Exposures] counts the frames it took. */
    fun resume() {
        val paused = state.value?.takeIf { it.status == RunStatus.Paused } ?: return
        change { paused.copy(status = RunStatus.Running, error = null) }
        journal.log("sequence_resumed", "at" to paused.current)
        job = scope.launch { run(paused.sequence, from = paused.current) }
    }

    /**
     * The sequence changed while it runs or waits, as the advanced editor changes what is still to
     * come: the run goes on with [sequence] from where it is.
     */
    fun update(sequence: Sequence) {
        val status = state.value?.status
        if (status != RunStatus.Running && status != RunStatus.Paused) return
        change { it?.copy(sequence = sequence) }
    }

    /**
     * After the app closed or the phone restarted: the run that was going on, back as a
     * safe pause that [resume] goes on with once the equipment is connected; false if there was none.
     */
    fun restore(): Boolean {
        val run = progress.read(clock.now())?.takeIf { state.value == null } ?: return false
        mutableState.value = run
        journal.log("sequence_restored", "name" to run.sequence.name, "at" to run.current)
        return true
    }

    /** Changes the run, and keeps it on disk while it goes on. */
    private fun change(update: (SequenceRun?) -> SequenceRun?) {
        mutableState.updateAndGet(update)?.let { progress.keep(it, clock.now()) }
    }

    private suspend fun run(sequence: Sequence, from: List<Int>? = null) {
        if (from == null) journal.log("sequence_started", "name" to sequence.name)
        meter = PaceMeter(runCatching { steps.connected().profile.options.pace }.getOrDefault(Pace()))
        try {
            runToEnd(from)
        } finally {
            keepPace()
        }
    }

    @Suppress("TooGenericExceptionCaught") // Whatever failed is shown.
    private suspend fun runToEnd(from: List<Int>?) {
        val error =
            try {
                block(emptyList(), Scope(), from)
                capture.sequenceEnded()
                null
            } catch (e: Exception) {
                // Only the run's own cancellation, as it pauses or stops, ends it here: any other is a failure, or
                // the run would stay as running with nothing going on.
                currentCoroutineContext().ensureActive()
                e.message ?: e::class.simpleName.orEmpty()
            }
        // A failure while the equipment does not answer well is the link's, not the sequence's: it waits.
        val status =
            when {
                error == null -> RunStatus.Finished
                linkTroubleSoon() -> RunStatus.Paused
                else -> RunStatus.Failed
            }
        change { it?.copy(status = status, error = error) }
        when (status) {
            RunStatus.Finished -> journal.log("sequence_finished")
            RunStatus.Paused -> journal.log("sequence_paused", "reason" to error)
            else -> journal.log("sequence_failed", "reason" to error)
        }
    }

    /**
     * Whether the link is not answering well, now or by the time the polls notice: a request that
     * fails as the WiFi goes can come a second before the next poll does.
     */
    private suspend fun linkTroubleSoon(): Boolean = withTimeoutOrNull(LINK_HICCUP + POLL) {
        while (!linkTrouble()) delay(POLL)
        true
    } == true

    private fun linkTrouble(): Boolean {
        val connected = (equipment.state.value.connection as? Connection.Connected)?.equipment ?: return true
        return connected.linkTrouble(clock.now())
    }

    /** The block at [path] in the sequence as it is now, which the advanced editor may have changed. */
    private fun blockAt(path: List<Int>): Block? =
        path.fold(state.value?.sequence?.root) { block, index -> block?.items?.getOrNull(index) as? Block }

    /**
     * The block at [path], with the triggers of the blocks around it and its target, or theirs,
     * round after round while its conditions hold; resuming [from] an item, those before it were
     * done, in the round it was in. A parallel block resumed runs again: its items ran at once.
     */
    private suspend fun block(path: List<Int>, outer: Scope, from: List<Int>?) {
        val first = blockAt(path) ?: return
        journal.log("sequence_block", "name" to first.name)
        val scope = scope(first, outer)
        val resuming = from.takeUnless { first.parallel }
        val round = resuming?.let { state.value?.rounds?.get(path) } ?: 0
        if (resuming == null && !holds(first, round, scope.target)) {
            journal.log("sequence_block_skipped", "name" to first.name)
        } else {
            rounds(path, scope, round, resuming)
            change { run -> run?.copy(rounds = run.rounds.filterKeys { it != path }) }
        }
    }

    /** What the items of [block] run with: the triggers around it and its own, started now, and its target or the one around it. */
    private fun scope(block: Block, outer: Scope): Scope {
        val context = triggerContext()
        return Scope(
            outer.autofocus + block.triggers.mapNotNull { it.autofocus()?.also { trigger -> trigger.start(context) } },
            outer.recentre + block.triggers.filterIsInstance<Trigger.RecentreAfterDrift>(),
            block.target ?: outer.target,
            outer.darks + block.triggers.filterIsInstance<Trigger.DarksAfterTemperature>(),
            mosaicOf(block, outer.mosaic),
        )
    }

    /** The block at [path] round after round from [first], while it finishes them and its conditions hold. */
    private suspend fun rounds(path: List<Int>, scope: Scope, first: Int, from: List<Int>?) {
        var round = first
        var resuming = from
        var again = true
        while (again) {
            if (resuming == null) forget(path)
            val now = blockAt(path)
            val finished =
                when {
                    now?.parallel == true -> together(path, scope)

                    // Turns follow the good frames over every night, so a resumed one just goes on with them.
                    now != null && now.turn > 0 && now.panels().size > 1 -> turns(path, round, scope)

                    else -> inOrder(path, round, scope, resuming)
                }
            resuming = null
            val block = blockAt(path)
            again = finished && block != null && block.conditions.isNotEmpty()
            if (block != null && again) {
                round++
                change { it?.copy(rounds = it.rounds + (path to round)) }
                again = holds(block, round, scope.target)
                if (again) journal.log("sequence_round", "name" to block.name, "round" to round + 1)
            }
        }
    }

    /** A new round of the block at [path]: the frames and rounds inside it count from nothing again. */
    private fun forget(path: List<Int>) = change { run ->
        fun List<Int>.inside() = size > path.size && take(path.size) == path
        run?.copy(done = run.done.filterKeys { !it.inside() }, rounds = run.rounds.filterKeys { !it.inside() })
    }

    /**
     * The block's items one after another, from [from] when resuming, as they are when each starts;
     * false when one of its conditions ended it after an item.
     */
    private suspend fun inOrder(path: List<Int>, round: Int, scope: Scope, from: List<Int>?): Boolean {
        var index = 0
        var ended = false
        while (!ended) {
            val item = blockAt(path)?.items?.getOrNull(index) ?: break
            val at = path + index++
            if (from == null || !before(at, from)) {
                step(item, at, scope, from?.takeIf { it.take(at.size) == at })
                ended = endedAfterItem(path, round, scope)
            }
        }
        return !ended
    }

    /**
     * A mosaic's block taking its panels in turns of [Block.turn] light frames: each time the panel
     * furthest behind its goals of good frames over every night, among those above the horizon, until
     * all of them reach their goals or no frame fits before dawn; false when one of the block's
     * conditions ended it.
     */
    private suspend fun turns(path: List<Int>, round: Int, scope: Scope): Boolean {
        blockAt(path)?.let { mosaicProgress.follow(it.goalKeys()) }
        val dawn = nextDawn()
        var ended = false
        while (!ended && nextTurn(path, scope, dawn)) ended = endedAfterItem(path, round, scope)
        return !ended
    }

    /**
     * The next turn of the mosaic's block at [path], or a wait while its panels behind are all below
     * the horizon; false when there is none to take: every panel has its good frames, or no frame
     * fits before [dawn] and the rest waits for another night.
     */
    private suspend fun nextTurn(path: List<Int>, scope: Scope, dawn: Instant?): Boolean {
        // The last frames judged first, so a panel's turn takes what it really lacks.
        capture.sequenceSaved()
        mosaicProgress.update(capture.history.frames.value)
        change { it?.copy(goals = mosaicProgress.good.value, dawn = dawn) }
        val block = blockAt(path)
        val behind = block?.panels()?.filter { it.value.share() < 1.0 }.orEmpty()
        val fits = behind.filter { fitting(it.value.shortLights().firstOrNull(), dawn) > 0 }
        if (block == null || fits.isEmpty()) {
            if (behind.isNotEmpty()) journal.log("sequence_turns_dawn", "name" to block?.name)
            return false
        }
        val visible = fits.filter { it.value.target?.let(::aboveHorizon) == true }
        if (visible.isEmpty()) {
            journal.log("sequence_turns_waiting", "name" to block.name)
            delay(ALTITUDE_POLL)
        } else {
            val next = visible.minWith(compareBy<IndexedValue<Block>>({ it.value.share() }, { it.index }))
            visit(path + next.index, scope, block.turn, dawn)
        }
        return true
    }

    /**
     * A turn on the panel at [path]: going to it and centring it, as its block does, then up to
     * [turn] of its lights still short of their goals, in order, as many as fit before [dawn].
     */
    private suspend fun visit(path: List<Int>, outer: Scope, turn: Int, dawn: Instant?) {
        val panel = blockAt(path) ?: return
        val name = panel.target?.name ?: return
        journal.log("sequence_turn", "panel" to panel.name, "frames" to turn)
        val scope = scope(panel, outer)
        // Each turn counts its own frames; the goals count the good ones of every night.
        change { run -> run?.copy(done = run.done.filterKeys { it.size <= path.size || it.take(path.size) != path }) }
        afterFrame = {
            mosaicProgress.update(capture.history.frames.value)
            change { it?.copy(goals = mosaicProgress.good.value) }
        }
        try {
            takeTurn(panel, path, scope, turn, name, dawn)
        } finally {
            afterFrame = null
        }
    }

    /** The items of the [panel] at [path] for a turn of up to [turn] lights still short of their goals. */
    private suspend fun takeTurn(panel: Block, path: List<Int>, scope: Scope, turn: Int, name: String, dawn: Instant?) {
        var left = turn
        panel.items.forEachIndexed { index, item ->
            val at = path + index
            when {
                item !is Exposures -> {
                    change { it?.copy(current = at) }
                    instruction(item, at, scope)
                }

                item.type == FrameType.Light && left > 0 -> {
                    val frames = minOf(left, item.count - mosaicProgress.good(item.goalKey(name)), fitting(item, dawn))
                    if (frames > 0) {
                        change { it?.copy(current = at) }
                        exposures(item.copy(count = frames), at, scope)
                        left -= frames
                    }
                }
            }
        }
    }

    /** The panels of a mosaic's block, by their index in it. */
    private fun Block.panels(): List<IndexedValue<Block>> =
        items.withIndex().mapNotNull { (index, item) -> (item as? Block)?.takeIf { it.target != null }?.let { IndexedValue(index, it) } }

    /** The goals of the lights of every panel of this block. */
    private fun Block.goalKeys(): List<GoalKey> = panels().flatMap { (_, panel) ->
        panel.lights().map { it.goalKey(panel.target?.name.orEmpty()) }
    }

    private fun Block.lights(): List<Exposures> = items.filterIsInstance<Exposures>().filter { it.type == FrameType.Light }

    /** This panel's lights still short of their goals. */
    private fun Block.shortLights(): List<Exposures> = lights().filter {
        it.count > mosaicProgress.good(it.goalKey(target?.name.orEmpty()))
    }

    /** How far this panel is towards its goals, from 0 to 1: its good frames over all its lights' counts. */
    private fun Block.share(): Double {
        val goal = lights().sumOf { it.count }
        if (goal <= 0) return 1.0
        val good = lights().sumOf { minOf(it.count, mosaicProgress.good(it.goalKey(target?.name.orEmpty()))) }
        return good.toDouble() / goal
    }

    /** How many of [step]'s frames fit before [dawn], with tonight's pace; all of them without a dawn, none without a step. */
    private fun fitting(step: Exposures?, dawn: Instant?): Int = when {
        step == null -> 0

        dawn == null -> Int.MAX_VALUE

        else -> {
            val each = step.exposureSeconds + (state.value?.pace ?: Pace()).frameSeconds
            ((dawn - clock.now()).inWholeMilliseconds / MILLIS_PER_SECOND / each).toInt().coerceAtLeast(0)
        }
    }

    /** The next astronomical dawn at the profile's site, tonight's or, by day, the coming night's; null where none comes. */
    private fun nextDawn(): Instant? {
        val now = clock.now()
        val site = steps.site()
        val evening = (now - HALF_DAY).toLocalDateTime(zone()).date
        return listOf(evening, evening.plus(1, DateTimeUnit.DAY)).firstNotNullOfOrNull { day ->
            Ephemerides.night(day, site).astronomicalDawn?.takeIf { it > now }
        }
    }

    /** Whether [target] is above the profile's altitude limit and its horizon now. */
    private fun aboveHorizon(target: SkyTarget): Boolean {
        val options = steps.connected().profile.options
        val place = Ephemerides.place(target.position, clock.now(), steps.site())
        return HorizonLimit(options.minAltitudeDeg, options.horizon).allows(AltAz(place.altitudeDeg, place.azimuthDeg))
    }

    /** Whether the block at [path] ends after an item, as one of its conditions no longer holds. */
    private fun endedAfterItem(path: List<Int>, round: Int, scope: Scope): Boolean {
        val block = blockAt(path) ?: return false
        val ended = block.conditions.isNotEmpty() && !holds(block, round, scope.target)
        if (ended) journal.log("sequence_block_ended", "name" to block.name)
        return ended
    }

    /** The block's items all at once; it ends when the last of them does. */
    private suspend fun together(path: List<Int>, scope: Scope): Boolean {
        val items = blockAt(path)?.items.orEmpty()
        coroutineScope { items.forEachIndexed { index, item -> launch { step(item, path + index, scope, null) } } }
        return true
    }

    private suspend fun step(item: SequenceItem, at: List<Int>, scope: Scope, from: List<Int>?) {
        if (item is Block) return block(at, scope, from)
        change { it?.copy(current = at) }
        journal.log("sequence_item", "item" to item.toString(), "target" to scope.target?.name)
        instruction(item, at, scope)
        journal.log("sequence_item_done", "item" to item.toString())
    }

    /** Whether all of [block]'s conditions hold after [round] rounds, for its [target]. */
    private fun holds(block: Block, round: Int, target: SkyTarget?): Boolean = block.conditions.all { condition ->
        when (condition) {
            is Condition.Loop -> round < condition.times
            is Condition.UntilTime -> clock.now() < tonightAt(condition.minute, clock.now(), zone())
            is Condition.WhileAbove -> altitude(target ?: error(ALTITUDE_NEEDS_TARGET)) >= condition.altitudeDeg
        }
    }

    /** [target]'s altitude now, from the profile's site. */
    private fun altitude(target: SkyTarget): Double = Ephemerides.altitude(target.position, clock.now(), steps.site())

    private suspend fun instruction(item: SequenceItem, at: List<Int>, scope: Scope) {
        when (item) {
            is GoToTarget -> goTo(item, scope.target ?: error("Go to the target needs a block with a target"))
            RunAutofocus -> focus()
            is Exposures -> exposures(item, at, scope)
            is WaitUntilTime -> waitUntil(item.minute)
            is WaitFor -> delay(item.minutes.minutes)
            is WaitUntilAbove -> waitUntilAbove(item.altitudeDeg, scope.target ?: error(ALTITUDE_NEEDS_TARGET))
            is Note -> journal.log("sequence_note", "text" to item.text)
            else -> steps.device(item)
        }
    }

    /** Waits until [minute] of tonight's clock; on at once if it has passed. */
    private suspend fun waitUntil(minute: Int) {
        val wait = tonightAt(minute, clock.now(), zone()) - clock.now()
        if (wait.isPositive()) delay(wait)
    }

    /** Waits until [target] is [altitudeDeg] above the horizon, looking again every so often. */
    private suspend fun waitUntilAbove(altitudeDeg: Double, target: SkyTarget) {
        while (altitude(target) < altitudeDeg) delay(ALTITUDE_POLL)
    }

    private suspend fun goTo(step: GoToTarget, target: SkyTarget) {
        // The dithers of this target go around where it is framed.
        steps.dithers.reset()
        centred = null
        if (!step.centre) {
            val mount = steps.mount()
            mount.goToAndWait(mount.toMount(target.position, clock.now()))
            return
        }
        val started = clock.now()
        val end = centring.centreNow(target.position)
        measured { centring(since(started)) }
        interrupted = true
        centred = (end as? CentringState.Centred)?.solution
        if (end !is CentringState.Centred) {
            journal.log("sequence_centring_failed", "target" to target.name, "end" to end.toString())
            // Not centred, as under clouds, its frames are worth taking; not while the mount still moves.
            steps.connected().mount?.awaitStill()
        }
    }

    /** Runs autofocus; false, and written down, if it failed. */
    private suspend fun focus(): Boolean {
        val started = clock.now()
        val end = autofocus.runNow()
        measured { autofocus(since(started)) }
        interrupted = true
        if (end !is AutofocusState.Done) journal.log("sequence_autofocus_failed", "end" to end.toString())
        return end is AutofocusState.Done
    }

    /**
     * The target whose folder [step]'s frames go to: its own for lights; for darks and bias outside a
     * target, as at the start or the end, the one they calibrate, the last one taken or before any
     * the first of the sequence.
     */
    private fun folder(step: Exposures, target: SkyTarget?): SkyTarget? {
        if (target != null) framed = target
        return if (step.type == FrameType.Light) target else target ?: framed ?: state.value?.sequence?.root?.firstTarget()
    }

    /** The step's frames, asking the triggers before each light and dithering after every so many. */
    private suspend fun exposures(step: Exposures, at: List<Int>, scope: Scope) {
        val target = scope.target
        val connected = steps.connected()
        val camera = connected.camera ?: error("The profile has no camera connected")
        // The filter just selected: the wheel's polled position catches up a moment later.
        val filter = connected.filterWheel?.let { steps.filter(it, step) }
        val settings =
            CaptureSettings(
                // Bias are as short as the camera can take.
                exposureSeconds = if (step.type == FrameType.Bias) camera.info.exposureMin else step.exposureSeconds,
                // Without its own, Imaging's, as centring and the autofocus take, not whatever the camera was left at.
                gain = step.gain ?: capture.state.value.settings.gain,
                offset = step.offset,
                binning = step.binning,
                type = step.type,
                target = folder(step, target)?.name.orEmpty(),
                // A panel's lights, placed by the solution that centred it, for the live mosaic.
                mosaic = scope.mosaic?.takeIf { step.type == FrameType.Light && it.index >= 0 }?.copy(solution = centred),
            )
        val dither = connected.profile.options.dither
        var asking = step.type == FrameType.Light
        // Resumed after a safe pause, it goes on from the frames it took.
        val taken = state.value?.done?.get(at) ?: 0
        repeat(step.count - taken) { index ->
            val started = clock.now()
            interrupted = false
            if (asking) asking = askTriggers(scope.autofocus, filter)
            if (step.type == FrameType.Light) {
                recentre(scope)
                darksIfTemperature(scope, step, settings)
            }
            take(settings)
            if (step.type == FrameType.Light && !interrupted) measured { frame(since(started) - settings.exposureSeconds) }
            val done = taken + index + 1
            change { it?.copy(done = it.done + (at to done)) }
            afterFrame?.invoke()
            ditherIfDue(step, done, dither, scope)
        }
        if (step.type == FrameType.Dark) sensorTemperature()?.let { darkTemperatures[settings.darkKey()] = it }
    }

    /**
     * Takes a frame of [settings], again when it fails, as when the camera does not hand it over in
     * time, up to [FRAME_TRIES] times; a failure while the link stumbles is the link's, and the run waits.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever failed, the next try may not.
    private suspend fun take(settings: CaptureSettings) {
        var tries = 1
        while (true) {
            try {
                return capture.takeInSequence(settings)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (tries == FRAME_TRIES || linkTroubleSoon()) throw e
                journal.log("sequence_frame_again", "reason" to e.message, "try" to ++tries)
                // Its time is not a frame's.
                interrupted = true
            }
        }
    }

    /**
     * Before a light frame, with a darks trigger around it: darks with the light's settings, behind
     * the dark filter, when none were taken for them with the sensor within the trigger's degrees of
     * now; then back to the light's filter.
     */
    private suspend fun darksIfTemperature(scope: Scope, step: Exposures, settings: CaptureSettings) {
        val trigger = scope.darks.minByOrNull { it.amount } ?: return
        // Without a dark filter no light can be kept out, and without the sensor's temperature there is nothing to follow.
        val wheel = steps.connected().filterWheel?.takeIf { capture.darkFilter() != null }
        val temperature = sensorTemperature()
        val key = settings.darkKey()
        val near = temperature != null && darkTemperatures[key]?.let { abs(it - temperature) < trigger.amount } == true
        if (wheel == null || temperature == null || near) return
        journal.log("sequence_darks", "temperature" to temperature, "count" to trigger.count, "seconds" to settings.exposureSeconds)
        interrupted = true
        val darks = step.darks(trigger.count)
        steps.filter(wheel, darks)
        repeat(trigger.count) { take(settings.copy(type = FrameType.Dark)) }
        darkTemperatures[key] = temperature
        steps.filter(wheel, step)
    }

    private fun sensorTemperature(): Double? = steps.connected().camera?.state?.value?.value?.ccdTemperature

    /** Seconds since [start], by the runner's clock. */
    private fun since(start: Instant): Double = (clock.now() - start).inWholeMilliseconds / MILLIS_PER_SECOND

    /** Records a measure of tonight's pace, which the night's end follows from now on. */
    private fun measured(record: PaceMeter.() -> Unit) {
        val meter = meter ?: return
        meter.record()
        change { it?.copy(pace = meter.pace) }
    }

    /** What tonight measured, kept in the active profile for the next nights' plans. */
    private fun keepPace() {
        val pace = meter?.takeIf { it.measured }?.pace
        meter = null
        val profile = equipment.state.value.active ?: return
        if (pace != null && pace != profile.options.pace) equipment.save(profile.copy(options = profile.options.copy(pace = pace)))
    }

    /** What darks are for: a light's exposure, gain, offset and binning. */
    private fun CaptureSettings.darkKey() = listOf(exposureSeconds, gain, offset, binning)

    /**
     * Before a light frame, with a recentre trigger around it: the last light's solve, and centring
     * again when it drifted further than the trigger allows, as N.I.N.A.'s Center After Drift; for a
     * mount that dithers by GoTo, from the target plus the grid point it was sent to.
     */
    private suspend fun recentre(scope: Scope) {
        val target = scope.target
        val limit = scope.recentre.minOfOrNull { it.limitArcmin(steps.pixelScale) }
        if (target == null || limit == null) return
        // The last light is on screen once it is saved.
        capture.sequenceSaved()
        val last = capture.state.value.last?.takeIf { it !== solved && it.capture.type == FrameType.Light } ?: return
        solved = last
        val meant = if (steps.mount().dithersByPulses) target.position else target.position.moved(steps.dithers.offset, steps.pixelScale)
        val off = centring.driftArcmin(last, meant)
        if (off != null && off > limit) {
            journal.log("sequence_recentre", "target" to target.name, "off" to off, "limit" to limit)
            goTo(GoToTarget(centre = true), target)
        }
    }

    /** After every so many of [step]'s frames, [done] of them, but the last: a dither, and how long it took. */
    private suspend fun ditherIfDue(step: Exposures, done: Int, options: DitherOptions, scope: Scope) {
        if (step.ditherEvery <= 0 || done % step.ditherEvery != 0 || done >= step.count) return
        val started = clock.now()
        dither(options, scope)
        measured { dither(since(started)) }
    }

    private suspend fun dither(options: DitherOptions, scope: Scope) {
        val aim = aim(scope)
        val at = steps.dither(options, aim?.first)
        journal.log(
            "sequence_dither",
            "east" to at.eastPixels,
            "north" to at.northPixels,
            "goTos" to at.goTos,
            "aimed" to (aim != null),
            "driftArcsec" to aim?.second,
            "pixels" to options.pixels,
            "settle" to options.settleSeconds,
        )
    }

    /**
     * For a mount that dithers by GoTo, as a smart telescope, inside a target: the last light's
     * plate solve, the mount synced on it, and the target in the mount's coordinates, for the dither
     * to go to the target plus its grid point and so undo the drift since the last one, as the
     * Seestar's own app does; with how far the light was from where the last dither meant it, in
     * arcseconds. Null to dither blind: a mount that pulses, outside a target, or a light that does
     * not solve.
     */
    private suspend fun aim(scope: Scope): Pair<SkyPosition, Double>? {
        val target = scope.target
        val mount = steps.mount()
        if (target == null || mount.dithersByPulses) return null
        capture.sequenceSaved()
        val last = capture.state.value.last?.takeIf { it.capture.type == FrameType.Light }
        // The dither undoes its drift: recentring does not judge it again.
        if (last != null) solved = last
        return last?.let { centring.solution(it) }?.let { solution ->
            val drift = separationArcsec(solution.centre, target.position.moved(steps.dithers.offset, steps.pixelScale))
            centring.sync(solution)
            mount.toMount(target.position, clock.now()) to drift
        }
    }

    /**
     * Asks every trigger, as each keeps what it saw, and runs autofocus if any fires; false when
     * that autofocus failed, so they are not asked again until the next exposures.
     */
    private suspend fun askTriggers(triggers: List<AutofocusTrigger>, filter: String?): Boolean {
        val context = triggerContext(filter)
        val fired = triggers.filter { it.shouldTrigger(context) }
        if (fired.isEmpty()) return true
        journal.log("sequence_autofocus_trigger", "triggers" to fired.joinToString { it::class.simpleName.orEmpty() })
        return focus()
    }

    /** What the triggers look at; the [filter] just selected, or the wheel's as polled. */
    private fun triggerContext(filter: String? = null): TriggerContext {
        val connected = runCatching { steps.connected() }.getOrNull()
        val wheel = connected?.filterWheel
        return TriggerContext(
            now = clock.now(),
            temperature = connected?.focuser?.state?.value?.value?.temperature,
            filter = filter ?: wheel?.position?.value?.value?.let { wheel.names.getOrNull(it) },
            lastAutofocus = autofocus.last.value,
            lights = capture.history.frames.value.filter { it.type == FrameType.Light }.map { LightFrame(it.at, it.filter, it.hfr) },
        )
    }
}

/**
 * What a block's items run with: the triggers of the blocks around them, the target they go to,
 * and, in a mosaic, its panels and which one this is (-1 for the mosaic's own block).
 */
private class Scope(
    val autofocus: List<AutofocusTrigger> = emptyList(),
    val recentre: List<Trigger.RecentreAfterDrift> = emptyList(),
    val target: SkyTarget? = null,
    val darks: List<Trigger.DarksAfterTemperature> = emptyList(),
    val mosaic: MosaicPanel? = null,
)

/** How often the equipment's state is read. */
private val POLL = 1.seconds

/** Half a day back from now is in the day of tonight's evening, from noon to noon. */
private val HALF_DAY = 12.hours

/** How often a wait for a target's altitude looks again. */
private val ALTITUDE_POLL = 1.minutes

private const val MILLIS_PER_SECOND = 1000.0

/** How many times a frame is tried before the run fails: one late frame is not worth the night. */
private const val FRAME_TRIES = 3

private const val ALTITUDE_NEEDS_TARGET = "Waiting for the altitude needs a block with a target"

/** Whether the item at [at] comes before [from] in the tree, and is not one that holds it. */
internal fun before(at: List<Int>, from: List<Int>): Boolean {
    val differs = at.indices.firstOrNull { it >= from.size || at[it] != from[it] } ?: return false
    return differs < from.size && at[differs] < from[differs]
}

/** The first target of this block or of the blocks in it, in the order they run. */
private fun Block.firstTarget(): SkyTarget? = target ?: items.filterIsInstance<Block>().firstNotNullOfOrNull { it.firstTarget() }

/**
 * The mosaic [block] is in: its own, with its panels, when it holds blocks of their own targets, as
 * a framing's mosaic; which panel, when it is one of [outer]'s; else [outer]'s, as for blocks inside
 * a panel's.
 */
internal fun mosaicOf(block: Block, outer: MosaicPanel?): MosaicPanel? {
    val target = block.target
    val panels = block.items.filterIsInstance<Block>().mapNotNull { it.target }
    return when {
        target != null && panels.size > 1 -> MosaicPanel(target.name, target.position, panels.map { it.position }, -1)
        target != null && outer != null && outer.index < 0 -> outer.copy(index = outer.panels.indexOf(target.position))
        target != null -> null
        else -> outer
    }
}
