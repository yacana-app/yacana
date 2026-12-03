// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package app.yacana.domain.sequence

import app.yacana.domain.imaging.DiscardReason
import app.yacana.domain.imaging.FrameType
import app.yacana.domain.imaging.HistoryFrame
import app.yacana.domain.profile.DitherOptions
import app.yacana.domain.profile.Location
import app.yacana.domain.profile.Pace
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

class AlternatingMosaicTest : RunnerFixture() {
    private val barcelona = Location(41.39, 2.17, 12.0)
    private val first = SkyTarget("M 31 Panel 1", 0.70, 41.27)
    private val second = SkyTarget("M 31 Panel 2", 0.74, 41.27)
    private val lights = Exposures(count = 3, exposureSeconds = 1.0)

    /** As the simple editor makes a mosaic of two panels alternating every [turn] frames. */
    private fun night(turn: Int) = Sequence(
        "Tonight",
        Block(
            "Tonight",
            listOf(
                Block("Start", listOf(Unpark)),
                Block(
                    "M 31",
                    listOf(
                        Block(first.name, listOf(GoToTarget(centre = true), lights), target = first),
                        Block(second.name, listOf(GoToTarget(centre = true), lights), target = second),
                    ),
                    target = m31,
                    turn = turn,
                ),
                Block("End", listOf(Park)),
            ),
        ),
    )

    private fun turns() = events.filter { it.first == "sequence_turn" }.map { it.second["panel"].toString() to it.second["frames"] }

    private fun frame(panel: String, file: String, discarded: DiscardReason? = null) = HistoryFrame(
        number = 1,
        at = TEST_NIGHT,
        type = FrameType.Light,
        filter = "IR",
        exposureSeconds = 1.0,
        gain = 80,
        binning = 1,
        hfr = 2.0,
        stars = 300,
        background = 1000.0,
        mad = 20.0,
        savedAs = file,
        discarded = discarded,
        target = panel,
    )

    @Test
    fun thePanelsTakeTurnsUntilEachHasItsGoodFrames() = runTest {
        val progress = MosaicProgress()
        val run = runner(location = barcelona, mosaic = progress).runToTheEnd(night(turn = 2))

        assertEquals(RunStatus.Finished, run.status, run.error)
        // Two frames on each in turn, then the one left on each: always the panel furthest behind.
        assertEquals(listOf(first.name, second.name, first.name, second.name), turns().map { it.first })
        assertEquals(6, saved(FrameType.Light).size)
        assertEquals(3, progress.good(lights.goalKey(first.name)))
        assertEquals(3, progress.good(lights.goalKey(second.name)))
    }

    @Test
    fun anotherNightGoesOnWithThePanelFurthestBehind() = runTest {
        val progress = MosaicProgress()
        progress.follow(listOf(lights.goalKey(first.name), lights.goalKey(second.name)))
        // The first panel finished on an earlier night; the second has one of its three.
        progress.update(List(3) { frame(first.name, "night1/p1-$it.fits") } + frame(second.name, "night1/p2-0.fits"))

        val run = runner(location = barcelona, mosaic = progress).runToTheEnd(night(turn = 2))

        assertEquals(RunStatus.Finished, run.status, run.error)
        assertEquals(listOf(second.name), turns().map { it.first })
        assertEquals(2, saved(FrameType.Light).size)
        assertEquals(3, progress.good(lights.goalKey(second.name)))
    }

    @Test
    fun aMosaicWhosePanelsReachedTheirGoalsTakesNothing() = runTest {
        val progress = MosaicProgress()
        progress.follow(listOf(lights.goalKey(first.name), lights.goalKey(second.name)))
        progress.update(List(3) { frame(first.name, "a$it") } + List(3) { frame(second.name, "b$it") })

        val run = runner(location = barcelona, mosaic = progress).runToTheEnd(night(turn = 2))

        assertEquals(RunStatus.Finished, run.status, run.error)
        assertTrue(turns().isEmpty())
        assertTrue(saved(FrameType.Light).isEmpty())
    }

    @Test
    fun discardedFramesDoNotCountAndAJudgementCanChange() {
        val progress = MosaicProgress()
        val key = lights.goalKey(first.name)
        progress.follow(listOf(key))
        progress.update(listOf(frame(first.name, "a"), frame(first.name, "b", DiscardReason.Clouds), frame(second.name, "c")))
        assertEquals(1, progress.good(key), "a cloudy frame and another panel's do not count")
        assertEquals(0, progress.good(lights.goalKey(second.name)), "a panel not followed is not counted")

        // The history judges again as more frames come: the first turns out cloudy, the second good.
        progress.update(listOf(frame(first.name, "a", DiscardReason.Clouds), frame(first.name, "b")))
        assertEquals(1, progress.good(key))
        progress.update(listOf(frame(first.name, "c2")))
        assertEquals(2, progress.good(key), "earlier frames stay as counted when the history no longer has them")

        progress.reset(listOf(first.name))
        assertEquals(0, progress.good(key))
    }

    @Test
    fun theGoodFramesAreKeptForTheNextNights() {
        val file = Path(directory, "mosaic-progress.json")
        kotlinx.io.files.SystemFileSystem.createDirectories(directory)
        val key = lights.goalKey(first.name)
        MosaicProgress(file).apply {
            follow(listOf(key))
            update(listOf(frame(first.name, "a"), frame(first.name, "b")))
        }

        assertEquals(2, MosaicProgress(file).good(key))
    }

    @Test
    fun theTargetsTurnGoesIntoItsBlockAndComesBack() {
        val target =
            Target(
                "M 31",
                0.712,
                41.27,
                0.0,
                listOf(TargetPanel(1, 0.70, 41.27, 0.0), TargetPanel(2, 0.74, 41.27, 0.0)),
                listOf(lights),
                turn = 20,
            )
        val sequence = tonight(listOf(target), heater = null, focuser = false)

        assertEquals(20, (sequence.root.items[1] as Block).turn)
        assertEquals(listOf(target), sequence.simpleTargets())
        assertEquals(0, tonight(listOf(target.copy(turn = 0)), null, false).simpleTargets()!!.single().turn)
    }

    @Test
    fun theOverviewSaysWhereTheTurnIsAndWhichPanelComesNext() {
        val run = SequenceRun(
            night(turn = 20),
            RunStatus.Running,
            current = listOf(1, 1, 1),
            done = mapOf(listOf(1, 1, 1) to 8),
            goals = mapOf(lights.goalKey(first.name) to 2, lights.goalKey(second.name) to 1),
        )

        val turn = run.overview(TEST_NIGHT, DitherOptions()).turn!!

        assertEquals(9, turn.frame)
        assertEquals(20, turn.frames)
        assertEquals(1, turn.good)
        assertEquals(3, turn.goal)
        assertEquals(listOf(PanelGoal(1, 2, 3), PanelGoal(2, 1, 3)), turn.panels)
        assertEquals(1, turn.nextPanel)
    }

    @Test
    fun theNightPlanStopsAnAlternatingMosaicAtDawnAndSaysWhatIsLeft() {
        val target = Target(
            "M 31",
            0.712,
            41.27,
            0.0,
            listOf(TargetPanel(1, 0.70, 41.27, 0.0), TargetPanel(2, 0.74, 41.27, 0.0)),
            listOf(Exposures(count = 300, exposureSeconds = 60.0)),
            turn = 20,
        )
        val start = TEST_NIGHT
        val dawn = start + 6.hours
        val pace = Pace(frameSeconds = 3.0, centringSeconds = 60.0)
        val good = mapOf(GoalKey("M 31 Panel 1", null, 60.0, 1) to 120, GoalKey("M 31 Panel 2", null, 60.0, 1) to 112)

        val plan = NightPlan.of(listOf(target), start, null, dawn, DitherOptions(), pace) { good[it] ?: 0 }
        val planned = plan.targets.single()

        assertTrue(planned.continues)
        assertEquals(dawn, planned.end)
        // 368 frames of 63 s and 19 centrings take about 6 h 46 min: what fits in 6 h is tonight's.
        assertEquals(368, planned.tonight + planned.left)
        assertTrue(planned.tonight in 320..330, "tonight ${planned.tonight}")
        assertEquals(null, plan.late, "an alternating mosaic stops at dawn, so it is not late")

        val short = NightPlan.of(listOf(target), start, null, start + 12.hours, DitherOptions(), pace) { good[it] ?: 0 }.targets.single()
        assertFalse(short.continues)
        assertEquals(368, short.tonight)
        assertTrue(short.end - start in 6.hours..7.hours)
        assertTrue(short.end - start > 6.hours + 30.minutes)
    }
}
