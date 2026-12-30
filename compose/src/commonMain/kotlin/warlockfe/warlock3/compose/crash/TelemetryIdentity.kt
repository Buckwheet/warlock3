package warlockfe.warlock3.compose.crash

/**
 * Who every telemetry message says it comes from: the app's name is this one constant, never read
 * from the settings or the version, so no single event can forget it. Both of our front ends
 * report to one PostHog project; an event without `app` comes from an older version of warlock3.
 */
const val TELEMETRY_APP_NAME = "warlock3"

/** Schema 2. Events of older versions have none. */
const val TELEMETRY_SCHEMA = "2"

/**
 * `release`, `beta`, `test` or `dev`, from the version. A `dev` version sends nothing at all.
 * An unrecognised version reports as `release`, which is what older versions effectively did.
 */
fun telemetryChannel(appRelease: String): String {
    val version = appRelease.trim()
    val prerelease = version.substringAfter('-', "")
    return when {
        version == "dev" || prerelease == "dev" -> "dev"
        version == "test" || prerelease.startsWith("test") -> "test"
        prerelease.startsWith("alpha") || prerelease.startsWith("beta") || prerelease.startsWith("rc") -> "beta"
        else -> "release"
    }
}
