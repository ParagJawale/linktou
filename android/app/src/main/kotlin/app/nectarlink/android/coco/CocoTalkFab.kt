// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.coco

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.nectarlink.android.R

/**
 * The single "Talk to Coco" button on the Home tab (Phase 1).
 * Tap: opens a push-to-talk voice session with the Coco voice server.
 * Hold-to-talk is the same session with the mic streamed while held;
 * the button starts the session, the call screen handles hold/release.
 * When the voice server is not set up yet, it opens the setup form.
 */
@Composable
fun CocoTalkFab(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    FloatingActionButton(
        onClick = {
            if (CocoSettings(context).configured) {
                CocoCallService.startTalk(context)
            } else {
                context.startActivity(CocoCallActivity.setupIntent(context))
            }
        },
        modifier = modifier.padding(16.dp),
    ) {
        Text(stringResource(R.string.coco_talk))
    }
}
