// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package app.yacana.domain.sequence

import app.yacana.domain.imaging.FrameType
import app.yacana.domain.profile.DitherOptions
import app.yacana.domain.profile.Pace
import kotlin.math.floor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A run at a glance, as "Night · sequence running" shows it: the target it is on, by
 * [name], and the field it points at; the [panel] of [panels] in a mosaic; the [exposures] and the
 * [frame] in progress; how far along it is by time, when it should [end], the [next] target and
 * when it starts, and when it [park]s. Times are estimates, as the night plan's.
 */
data class RunOverview(
    val name: String?,
    val target: SkyTarget?,
    val panel: Int?,
    val panels: Int,
    val exposures: Exposures?,
    val frame: Int,
    val progress: Double,
    val end: Instant,
    val next: Pair<String, Instant>?,
    val park: Instant?,
    /** In a mosaic that alternates, its turn and its panels' good frames; null otherwise. */
    val turn: TurnOverview? = null,
)

/**
 * A mosaic's turn at a glance: the [frame] of the [frames] of the turn in progress; the panel's
 * [good] frames of these exposures over every night, of their [goal]; each panel's good frames of
 * all its goals; and the panel it will most likely go on to, [nextPanel], in [nextIn].
 */
data class TurnOverview(
    val frame: Int,
    val frames: Int,
    val good: Int,
    val goal: Int,
    val panels: List<PanelGoal>,
    val nextPanel: Int?,
    val nextIn: Duration,
)

/** A panel's good frames over every night, of its goal, by its [number] in the mosaic. */
data class PanelGoal(val number: Int, val good: Int, val goal: Int)

/**
 * This run at a glance [now], with the profile's [dither]: each step as long as tonight measured
 * it, once it has ([SequenceRun.pace]), or else as the profile's [pace] says.
 */
fun SequenceRun.overview(now: Instant, dither: DitherOptions, pace: Pace = Pace()): RunOverview {
    // The blocks down to the item in progress, the root first.
    val chain = mutableListOf<Block>()
    var item: SequenceItem? = sequence.root
    for (index in current) {
        val block = item as? Block ?: break
        chain += block
        item = block.items.getOrNull(index)
    }
    val depth = chain.indexOfLast { it.target != null }
    val field = chain.getOrNull(depth)
    // A panel's block sits in its mosaic's, which keeps the mosaic's own centre.
    val mosaic = chain.getOrNull(depth - 1)?.takeIf { depth >= 1 && it.target != null }
    val exposures = item as? Exposures
    val time = Times(this, dither, measuredOr(pace), now)
    val span = time.visit(sequence.root, emptyList(), Duration.ZERO, inTarget = false, triggers = emptyList())
    return RunOverview(
        name = (mosaic ?: field)?.name,
        target = field?.target,
        panel = mosaic?.let { it.items.take(current[depth - 1]).count { inner -> inner is Block } + 1 },
        panels = mosaic?.items?.count { it is Block } ?: 1,
        exposures = exposures,
        frame = exposures?.let { ((done[current] ?: 0) + 1).coerceAtMost(it.count) } ?: 0,
        turn = turnOverview(mosaic, field, exposures, depth, dither, measuredOr(pace)),
        progress = if (span.total > Duration.ZERO) 1 - span.left / span.total else 0.0,
        end = now + span.left,
        next = time.next?.let { (name, after) -> name to now + after },
        park = time.park?.let { now + it },
    )
}

/** The turn of the [mosaic] on its panel [field], taking [exposures], whose block is at depth [depth]; null unless it alternates. */
private fun SequenceRun.turnOverview(
    mosaic: Block?,
    field: Block?,
    exposures: Exposures?,
    depth: Int,
    dither: DitherOptions,
    pace: Pace,
): TurnOverview? {
    if (mosaic == null || mosaic.turn <= 0) return null
    // The panel's block is at depth [depth] of the chain from the root, so its path is the first [depth] indices.
    val panelPath = current.take(depth)
    val taken = done.filterKeys { it.size > panelPath.size && it.take(panelPath.size) == panelPath }.values.sum()
    val panels = mosaic.items.filterIsInstance<Block>().mapIndexed { index, panel ->
        val lights = panel.items.filterIsInstance<Exposures>().filter { it.type == FrameType.Light }
        val name = panel.target?.name.orEmpty()
        PanelGoal(index + 1, lights.sumOf { minOf(it.count, goals[it.goalKey(name)] ?: 0) }, lights.sumOf { it.count })
    }
    val number = mosaic.items.take(current[depth - 1]).count { it is Block } + 1
    val next = panels.filter {
        it.number != number && it.good < it.goal
    }.minWithOrNull(compareBy({ it.good.toDouble() / it.goal }, { it.number }))
    val good = exposures?.let { goals[it.goalKey(field?.target?.name.orEmpty())] ?: 0 } ?: 0
    val left = (mosaic.turn - taken).coerceAtLeast(0)
    return TurnOverview(
        frame = (taken + 1).coerceAtMost(mosaic.turn),
        frames = mosaic.turn,
        good = good,
        goal = exposures?.count ?: 0,
        panels = panels,
        nextPanel = next?.number,
        nextIn = exposures?.copy(count = left, ditherEvery = 0)?.duration(dither, pace) ?: Duration.ZERO,
    )
}

/** Tonight's pace once measured, or else [pace]. */
private fun SequenceRun.measuredOr(pace: Pace): Pace = this.pace ?: pace

/** How long something takes in all, and what is left of it. */
private data class Span(val total: Duration, val left: Duration) {
    /** This, then [other]. */
    fun then(other: Span) = Span(total + other.total, left + other.left)

    /** This and [other] at once. */
    fun alongside(other: Span) = Span(maxOf(total, other.total), maxOf(left, other.left))
}

/**
 * The run's time and what is left of it, and how long until the next target and the park. A
 * block repeated N times takes N rounds; one repeated until a time or while its target is high,
 * one round, as how long is not known. A parallel block takes as long as its longest item. The
 * autofocus runs the triggers around the lights foresee are counted: by time, and at a filter change.
 */
private class Times(private val run: SequenceRun, private val dither: DitherOptions, private val pace: Pace, private val now: Instant) {
    var next: Pair<String, Duration>? = null
    var park: Duration? = null

    /** [item] at [at], with [ahead] left before it starts, and the [triggers] of the blocks around it. */
    fun visit(item: SequenceItem, at: List<Int>, ahead: Duration, inTarget: Boolean, triggers: List<Trigger>): Span =
        if (item is Block) block(item, at, ahead, inTarget, triggers) else instruction(item, at, ahead)

    private fun block(block: Block, at: List<Int>, ahead: Duration, inTarget: Boolean, triggers: List<Trigger>): Span {
        if (block.turn > 0 && block.items.count { it is Block } > 1) return turns(block, at, ahead, inTarget)
        val holdsCurrent = run.current.size > at.size && run.current.take(at.size) == at
        // A target after the one in progress, not a panel of a mosaic.
        val later = run.current.isNotEmpty() && !holdsCurrent && !before(at, run.current)
        val field = block.target != null && !inTarget
        if (next == null && field && later) next = block.name to ahead
        var round = Span(Duration.ZERO, Duration.ZERO)
        val around = triggers + block.triggers
        val changes = filterChanges(block)
        block.items.forEachIndexed { index, inner ->
            val span =
                visit(inner, at + index, if (block.parallel) ahead else ahead + round.left, inTarget || block.target != null, around)
                    .then(focus(inner, at + index, around, changed = index in changes))
            round = if (block.parallel) round.alongside(span) else round.then(span)
        }
        val times = block.conditions.filterIsInstance<Condition.Loop>().minOfOrNull { it.times } ?: 1
        return Span(round.total * times, round.left + round.total * roundsAfter(at, times, holdsCurrent))
    }

    /**
     * A mosaic taking its panels in turns: its whole goals, and what is short of them, as tonight's
     * good frames count, with a centring for each turn left; never past dawn, where it stops.
     */
    private fun turns(block: Block, at: List<Int>, ahead: Duration, inTarget: Boolean): Span {
        val field = block.target != null && !inTarget
        if (next == null && field && later(at)) next = block.name to ahead
        val goals = goals(block)
        val left = goals.left + pace.centringSeconds.seconds * ((goals.short + block.turn - 1) / block.turn)
        val night = run.dawn?.let { (it - now - ahead).coerceAtLeast(Duration.ZERO) } ?: left
        return Span(goals.total, if (before(at, run.current)) Duration.ZERO else minOf(left, night))
    }

    /** Whether the block at [at] comes after the item in progress, outside it. */
    private fun later(at: List<Int>): Boolean {
        val holds = run.current.size > at.size && run.current.take(at.size) == at
        return run.current.isNotEmpty() && !holds && !before(at, run.current)
    }

    /** How long a mosaic's goals take in all, how long what they lack of the good frames counted, and how many frames that is. */
    private fun goals(block: Block): Goals {
        var goals = Goals(Duration.ZERO, Duration.ZERO, 0)
        block.items.filterIsInstance<Block>().forEach { panel ->
            val name = panel.target?.name.orEmpty()
            panel.items.filterIsInstance<Exposures>().filter { it.type == FrameType.Light }.forEach { step ->
                val missing = (step.count - (run.goals[step.goalKey(name)] ?: 0)).coerceAtLeast(0)
                goals =
                    Goals(
                        goals.total + step.duration(dither, pace),
                        goals.left + step.copy(count = missing).duration(dither, pace),
                        goals.short + missing,
                    )
            }
        }
        return goals
    }

    private data class Goals(val total: Duration, val left: Duration, val short: Int)

    /** How many whole rounds of the block at [at] are still to come after the one it is in, of [times]. */
    private fun roundsAfter(at: List<Int>, times: Int, holdsCurrent: Boolean): Int = when {
        holdsCurrent -> (times - 1 - (run.rounds[at] ?: 0)).coerceAtLeast(0)
        before(at, run.current) -> 0
        else -> times - 1
    }

    private fun instruction(item: SequenceItem, at: List<Int>, ahead: Duration): Span {
        val whole = estimate(item)
        val done = before(at, run.current)
        if (item == Park && park == null && !done) park = ahead
        val left =
            when {
                done -> Duration.ZERO

                at == run.current && item is Exposures -> item.copy(
                    count = (item.count - (run.done[at] ?: 0)).coerceAtLeast(0),
                ).duration(dither, pace)

                else -> whole
            }
        return Span(whole, left)
    }

    /** Which of [block]'s items are lights through another filter than the lights before them. */
    private fun filterChanges(block: Block): Set<Int> {
        val lights = block.items.withIndex().filter { (_, item) -> item is Exposures && item.type == FrameType.Light }
        return lights.zipWithNext().filter { (a, b) ->
            (a.value as Exposures).filter != (b.value as Exposures).filter
        }.map { it.second.index }.toSet()
    }

    /**
     * The autofocus runs [triggers] foresee in [item] at [at], lights: one every so many minutes of
     * them, and one before them when their filter [changed] from the lights before.
     */
    private fun focus(item: SequenceItem, at: List<Int>, triggers: List<Trigger>, changed: Boolean): Span {
        if (item !is Exposures || item.type != FrameType.Light) return Span(Duration.ZERO, Duration.ZERO)
        val each = pace.autofocusSeconds.seconds
        val done = before(at, run.current)
        val taken = if (at == run.current) run.done[at] ?: 0 else 0
        val minutes = triggers.filterIsInstance<Trigger.AutofocusAfterTime>().minOfOrNull { it.minutes }?.takeIf { it > 0 }
        fun byTime(count: Int) = minutes?.let { floor(item.copy(count = count).duration(dither, pace) / it.minutes) } ?: 0.0
        val filter = changed && Trigger.AutofocusAfterFilter in triggers
        val whole = byTime(item.count) + if (filter) 1 else 0
        val left = if (done) 0.0 else byTime((item.count - taken).coerceAtLeast(0)) + if (filter && taken == 0) 1 else 0
        return Span(each * whole, each * left)
    }

    private fun estimate(item: SequenceItem): Duration = when (item) {
        is Exposures -> item.duration(dither, pace)
        is GoToTarget -> pace.centringSeconds.seconds
        is WaitFor -> item.minutes.minutes
        else -> Duration.ZERO
    }
}
