// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

package app.yacana.domain.equipment

import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/**
 * Runs [block] for [timeout] at most; past it, it fails with [late]. Not `withTimeout`, whose
 * exception is a cancellation: whoever waits for the device would end as if stopped by hand, with
 * no failure to show, and a sequence would stay as running for the rest of the night.
 */
internal suspend fun within(timeout: Duration, late: String, block: suspend () -> Unit) {
    withTimeoutOrNull(timeout) { block() } ?: error(late)
}
