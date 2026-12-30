// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package app.yacana.domain.sequence

import app.yacana.domain.imaging.FrameType
import app.yacana.domain.profile.AutofocusOptions
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** What left a night stopped, or as running with nothing going on: a device that does not end in time, and a frame lost. */
class NightsThatStoppedTest : RunnerFixture() {
    private val lights = Exposures(count = 3, exposureSeconds = 20.0, filter = "LP", gain = 80)

    private fun night(vararg start: SequenceItem) =
        Sequence("Tonight", Block("Tonight", listOf(*start, Block("M 31", listOf(GoToTarget(centre = true), lights), target = m31), Park)))

    /** How the night of [sequence] ends within three hours; null if it still runs then. */
    private suspend fun SequenceRunner.ended(sequence: Sequence): SequenceRun? {
        start(sequence)
        return withTimeoutOrNull(3.hours) { state.first { it != null && it.status != RunStatus.Running } }
    }

    /** The camera does not hand over the exposures that [late] says, counted from 1 with the centring's. */
    private fun late(late: (Int) -> Boolean) {
        val before = seestar.onPut
        var exposures = 0
        seestar.onPut = { member, form ->
            before(member, form)
            if (member == "camera/0/startexposure" && late(++exposures)) seestar.values["camera/0/imageready"] = "false"
        }
    }

    @Test
    fun aMountThatNeverStopsFailsTheRunInsteadOfLeavingItAsRunning() = runTest {
        val runner = runner(clock = movingClock())
        seestar.values["telescope/0/slewing"] = "true"

        val run = runner.ended(night())

        assertEquals(RunStatus.Failed, run?.status)
        assertEquals("The mount did not finish its GoTo in time", run?.error)
        assertTrue(saved(FrameType.Light).isEmpty(), "no light is taken while the mount moves")
    }

    @Test
    fun anAutofocusOutOfTimeGoesOnWithTheLights() = runTest {
        val runner = runner(clock = movingClock(), focusing = AutofocusOptions(settleSeconds = 5.0, timeoutSeconds = 12))

        val run = runner.ended(night(RunAutofocus))

        assertEquals(RunStatus.Finished, run?.status)
        assertEquals(3, saved(FrameType.Light).size)
        assertTrue("autofocus_failed" in events.map { it.first })
        assertEquals("1300", seestar.puts.last { it.first == "focuser/0/move" }.second["Position"], "back to where it was")
    }

    @Test
    fun aLateFrameIsTakenAgain() = runTest {
        val runner = runner(clock = movingClock())
        late { it == 3 }

        val run = runner.ended(night())

        assertEquals(RunStatus.Finished, run?.status)
        assertEquals(3, saved(FrameType.Light).size)
        assertEquals(1, events.count { it.first == "sequence_frame_again" })
    }

    @Test
    fun aCameraThatHandsOverNothingFailsTheRunAfterThreeTries() = runTest {
        val runner = runner(clock = movingClock())
        late { it >= 3 }

        val run = runner.ended(night())

        assertEquals(RunStatus.Failed, run?.status)
        assertEquals("The camera did not hand over its frame in time", run?.error)
        assertEquals(2, events.count { it.first == "sequence_frame_again" })
    }

    @Test
    fun aFrameAbortedFromAnotherScreenIsTakenAgain() = runTest {
        val runner = runner(clock = movingClock())
        late { it == 3 }
        runner.start(night())
        runner.state.first { it?.done?.values?.sum() == 1 }
        delay(2.seconds)

        // As closing the autofocus assistant does.
        capture.abort()

        val run = withTimeoutOrNull(1.hours) { runner.state.first { it?.status != RunStatus.Running } }
        assertEquals(RunStatus.Finished, run?.status)
        assertEquals(3, saved(FrameType.Light).size)
    }
}
