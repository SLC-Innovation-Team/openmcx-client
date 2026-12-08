//
// OpenMCX Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.offnetwork

/**
 * Local configuration for the direct-mode prototype.
 * Identifiers are application-defined demo values, not proof of MCX identity
 * or group membership. No connected provisioning or credentials are used.
 */
data class OffNetworkProfile(
    val identity: Identity,
    val group: Group,
) {
    data class Identity(val id: String, val displayName: String) {
        init {
            validateId(id, "identity.id")
            validateName(displayName, "identity.display_name")
        }
    }

    data class Group(val id: String, val displayName: String) {
        init {
            validateId(id, "group.id")
            validateName(displayName, "group.display_name")
        }
    }

    companion object {
        const val FORMAT = "openmcx-offnetwork/1"

        private fun validateId(value: String, field: String) {
            require(value.isNotBlank() &&
                value.none { it.isWhitespace() || it.isISOControl() }) {
                "$field must be non-empty and contain no whitespace or control characters"
            }
        }

        private fun validateName(value: String, field: String) {
            require(value.isNotBlank() && value.none { it.isISOControl() }) {
                "$field must be non-blank and contain no control characters"
            }
        }
    }
}
