package warlockfe.warlock3.compose.util

/**
 * Whether the app runs on an Apple platform (macOS or iOS), where the standard shortcut modifier is
 * Command. Injected as a parameter where it shapes defaults, so tests can drive both branches.
 */
internal expect fun isApplePlatform(): Boolean
