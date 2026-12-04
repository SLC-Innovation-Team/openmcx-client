//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app

import android.content.Context

/** An explicit user choice, independent of registration and of whether a server is reachable. */
enum class OperatingMode(val value: String, val label: String) {
    ON_NETWORK("on-network", "Connected"),
    OFF_NETWORK("off-network", "Off-network"),
}

/** Separate from MCX provisioning: changing mode never imports, deletes or rewrites an MCX profile. */
class OperatingModeStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("operating-mode", Context.MODE_PRIVATE)

    // Existing installations keep their connected behaviour until the user explicitly changes mode.
    fun read(): OperatingMode = OperatingMode.entries.firstOrNull {
        it.value == preferences.getString("selected", null)
    } ?: OperatingMode.ON_NETWORK

    /** Persist before restarting the engine, including a subsequent process or device restart. Call off the UI thread. */
    fun write(mode: OperatingMode) {
        check(preferences.edit().putString("selected", mode.value).commit()) { "Could not save the operating mode" }
    }
}
