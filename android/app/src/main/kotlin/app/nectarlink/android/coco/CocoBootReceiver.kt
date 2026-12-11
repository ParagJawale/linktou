// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.coco

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Brings the Coco call bridge back after the phone restarts or Linktou is
 * updated, so Coco can ring without Pollar opening the app first. A no-op
 * until a voice-server host is set up. Android restricts some foreground
 * service types from boot receivers; the idle bridge runs as
 * connectedDevice for that reason (see CocoCallService). If Android still
 * refuses the start, it is logged and the next app open retries.
 */
class CocoBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Log.i(TAG, "starting Coco call bridge after ${intent.action}")
                CocoCallService.startBridge(context)
            }
            else -> return
        }
    }

    private companion object {
        const val TAG = "CocoBootReceiver"
    }
}
