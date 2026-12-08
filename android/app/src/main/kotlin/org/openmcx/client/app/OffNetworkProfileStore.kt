//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app

import android.content.Context
import org.json.JSONObject
import org.openmcx.client.offnetwork.OffNetworkProfile

/** Local demo profile, stored independently of connected MCX provisioning. */
class OffNetworkProfileStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "off-network-profile",
        Context.MODE_PRIVATE,
    )

    /**
     * Returns null when no local profile has been saved.
     * Invalid or unsupported saved data raises an error and is left unchanged.
     */
    fun read(): OffNetworkProfile? {
        val saved = preferences.getString("profile", null) ?: return null
        val json = JSONObject(saved)

        require(json.getString("format") == OffNetworkProfile.FORMAT) {
            "Unsupported off-network profile format"
        }

        val identity = json.getJSONObject("identity")
        val group = json.getJSONObject("group")

        return OffNetworkProfile(
            identity = OffNetworkProfile.Identity(
                id = identity.getString("id"),
                displayName = identity.getString("display_name"),
            ),
            group = OffNetworkProfile.Group(
                id = group.getString("id"),
                displayName = group.getString("display_name"),
            ),
        )
    }

    /** Saves the complete profile synchronously. Call off the UI thread. */
    fun write(profile: OffNetworkProfile) {
        val json = JSONObject()
            .put("format", OffNetworkProfile.FORMAT)
            .put(
                "identity",
                JSONObject()
                    .put("id", profile.identity.id)
                    .put("display_name", profile.identity.displayName),
            )
            .put(
                "group",
                JSONObject()
                    .put("id", profile.group.id)
                    .put("display_name", profile.group.displayName),
            )

        check(
            preferences.edit()
                .putString("profile", json.toString())
                .commit()
        ) {
            "Could not save the off-network profile"
        }
    }
}