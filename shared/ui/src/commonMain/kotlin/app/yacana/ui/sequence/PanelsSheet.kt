// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package app.yacana.ui.sequence

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.yacana.domain.imaging.FrameType
import app.yacana.domain.profile.DitherOptions
import app.yacana.domain.profile.Pace
import app.yacana.domain.sequence.PANEL_TURN
import app.yacana.domain.sequence.PlannedTarget
import app.yacana.domain.sequence.Target
import app.yacana.domain.sequence.duration
import app.yacana.domain.sequence.newTargetExposures
import app.yacana.ui.design.NumberEntry
import app.yacana.ui.equipment.decimalComma
import app.yacana.ui.imaging.formatSeconds
import app.yacana.ui.resources.Res
import app.yacana.ui.resources.number_delete
import app.yacana.ui.resources.panels_alternating
import app.yacana.ui.resources.panels_cost
import app.yacana.ui.resources.panels_every
import app.yacana.ui.resources.panels_frames
import app.yacana.ui.resources.panels_in_order
import app.yacana.ui.resources.panels_line
import app.yacana.ui.resources.panels_order_note
import app.yacana.ui.resources.panels_title
import app.yacana.ui.resources.panels_why
import app.yacana.ui.resources.save
import app.yacana.ui.resources.sequence_goal_left
import app.yacana.ui.resources.sequence_goal_reached
import app.yacana.ui.resources.sequence_goal_tonight
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds

/** Up to this many frames on a panel before going on to the next. */
private const val MAX_TURN = 999

/**
 * The design "Sequence · tonight, sheet «Panels»": in what order a mosaic's panels are taken. One
 * after another saves at once; alternating asks every how many light frames it goes on to the next,
 * on the app's keypad, saying what a turn lasts with the [target]'s lights and what each change of
 * panel costs, with the equipment's [pace] and [dither].
 */
@Composable
internal fun PanelsSheet(target: Target, dither: DitherOptions, pace: Pace, onSave: (Int) -> Unit) {
    var alternating by remember { mutableStateOf(target.turn > 0) }
    val start = target.turn.takeIf { it > 0 } ?: PANEL_TURN
    var typed by remember { mutableStateOf(start) }
    Text(stringResource(Res.string.panels_title), style = MaterialTheme.typography.titleMedium)
    Help(stringResource(Res.string.panels_line))
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        SegmentedButton(selected = !alternating, onClick = {
            alternating = false
            onSave(0)
        }, shape = SegmentedButtonDefaults.itemShape(0, 2)) {
            Text(stringResource(Res.string.panels_in_order))
        }
        SegmentedButton(selected = alternating, onClick = { alternating = true }, shape = SegmentedButtonDefaults.itemShape(1, 2)) {
            Text(stringResource(Res.string.panels_alternating))
        }
    }
    Help(stringResource(Res.string.panels_why))
    if (!alternating) return
    Text(
        stringResource(Res.string.panels_every),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 8.dp),
    )
    val light = target.exposures.firstOrNull { it.type == FrameType.Light } ?: newTargetExposures(emptyList()).single()
    val turn = light.copy(count = typed).duration(dither, pace)
    val change = pace.centringSeconds.seconds
    val share = (change / (turn + change) * PERCENT).roundToInt()
    NumberEntry(
        initial = start.toString(),
        unit = stringResource(Res.string.panels_frames),
        hint = stringResource(
            Res.string.panels_cost,
            typed,
            formatSeconds(light.exposureSeconds, decimalComma()),
            shortDuration(turn),
            shortDuration(change),
            share,
        ),
        saveLabel = stringResource(Res.string.save),
        deleteLabel = stringResource(Res.string.number_delete),
        decimal = null,
        valid = { it >= 1 && it <= MAX_TURN },
        onSave = { onSave(it.toInt()) },
        onChange = { typed = it?.toInt()?.takeIf { frames -> frames in 1..MAX_TURN } ?: start },
    )
    Help(stringResource(Res.string.panels_order_note))
}

/** Under a mosaic that alternates: what its goals count, how many good frames fit tonight and what is left for another night. */
@Composable
internal fun GoalLine(target: Target, planned: PlannedTarget?, complete: Boolean) {
    val panels = target.panels.size.coerceAtLeast(1)
    val text =
        when {
            complete -> stringResource(Res.string.sequence_goal_reached)
            planned == null -> null
            planned.continues -> stringResource(Res.string.sequence_goal_left, planned.tonight, planned.tonight / panels, planned.left)
            else -> stringResource(Res.string.sequence_goal_tonight, planned.tonight, planned.tonight / panels)
        }
    text?.let { Muted(it, Modifier.padding(top = 6.dp)) }
}

@Composable
private fun Help(text: String) = Text(
    text,
    style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.padding(top = 6.dp),
)

private const val PERCENT = 100
