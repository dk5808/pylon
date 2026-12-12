package com.dk.pylon

/**
 * How much ANR evidence Pylon is allowed to collect.
 *
 * The main-thread watchdog runs in every mode. Higher levels add techniques
 * that are increasingly intrusive on the host process:
 *
 * - [STANDARD]: watchdog, native self dump and attribution only.
 * - [ENHANCED]: adds in-process confirmation and next-launch reconciliation.
 * - [MAXIMUM]: highest capability. SIGQUIT takeover, ART trace hook and the
 *   guard process are all allowed here.
 *
 * Pylon is a development tool, so [MAXIMUM] is the default. It only becomes
 * active in a debuggable build unless the host sets
 * `PylonConfig.anrAllowInRelease`.
 */
internal enum class PylonAnrMode(val wire: String) {
    STANDARD("standard"),
    ENHANCED("enhanced"),
    MAXIMUM("maximum");

    companion object {
        fun fromWire(raw: String?): PylonAnrMode? {
            val value = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.wire == value || it.name.equals(value, true) }
        }
    }
}
