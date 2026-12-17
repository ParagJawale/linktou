// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.banking

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * How long to wait before the next look at the app in front, or `null` to wait only for
 * the screen to come back. A screen-off wait needs a registered receiver that can end it.
 * While paused, the screen-off wait stays at [idleMs] so the pause still ends some time
 * after the screen goes off; with nothing paused there is nothing to do until it's back.
 *
 * Battery (2026-12-16): the fast [pollMs] look only runs while a PC is online
 * (or a pause is on, so it can still end promptly). Screen-on with no PC
 * online drops to [idleMs]: a banking app opened then is still caught, just
 * up to [idleMs] late, and the "Open with banking pause" shortcut is instant
 * either way. Polling usage events every 800 ms all day for a PC that is
 * not there was the waste.
 */
internal fun bankingPollWaitMs(
    screenInteractive: Boolean,
    wakeAvailable: Boolean,
    paused: Boolean,
    pcOnline: Boolean,
    pollMs: Long,
    idleMs: Long,
): Long? = when {
    !screenInteractive && wakeAvailable -> if (paused) idleMs else null
    paused || pcOnline -> pollMs
    // No wake receiver and screen off: keep the old fast poll, there is
    // no screen-return signal to end a longer wait with.
    !screenInteractive -> pollMs
    else -> idleMs
}

/**
 * Screen-on permission waits fall back to a long timeout (e.g. for `adb shell pm grant`),
 * while screen-off waits stay pure event-driven when screen-wake broadcasts are available.
 */
internal fun bankingReadyTimeoutMs(screenInteractive: Boolean, wakeAvailable: Boolean, fallbackMs: Long): Long? =
    if (screenInteractive || !wakeAvailable) fallbackMs else null

/** Returns true when a screen return ended the wait. A `null` [waitMs] waits for it alone. */
internal suspend fun awaitScreenWake(waitMs: Long?, wake: Channel<Unit>): Boolean =
    if (waitMs == null) {
        wake.receive()
        true
    } else {
        withTimeoutOrNull(waitMs) { wake.receive(); true } ?: false
    }

/**
 * Suspends until any wake source fires (or [timeoutMs] elapses when non-null),
 * after checking [ready] with watchers already registered so a change right
 * before registration is never missed. Always invokes [unregister] in `finally`.
 */
internal suspend fun awaitWakeEvent(
    ready: () -> Boolean,
    register: (wake: () -> Unit) -> Unit,
    unregister: () -> Unit,
    screenWake: Channel<Unit>,
    elevatedChanges: Flow<Unit>,
    elevatedState: Flow<*>? = null,
    timeoutMs: Long? = null,
) {
    val wake = Channel<Unit>(Channel.CONFLATED)
    try {
        register { wake.trySend(Unit) }
        coroutineScope {
            val elevatedJob = launch(start = CoroutineStart.UNDISPATCHED) {
                elevatedChanges.collect { wake.trySend(Unit) }
            }
            val elevatedStateJob = elevatedState?.let { state ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    state.drop(1).collect { wake.trySend(Unit) }
                }
            }
            val screenJob = launch(start = CoroutineStart.UNDISPATCHED) {
                screenWake.receive()
                wake.trySend(Unit)
            }
            try {
                if (!ready()) {
                    if (timeoutMs != null) {
                        withTimeoutOrNull(timeoutMs) { wake.receive() }
                    } else {
                        wake.receive()
                    }
                }
            } finally {
                elevatedJob.cancel()
                elevatedStateJob?.cancel()
                screenJob.cancel()
            }
        }
    } finally {
        unregister()
    }
}
