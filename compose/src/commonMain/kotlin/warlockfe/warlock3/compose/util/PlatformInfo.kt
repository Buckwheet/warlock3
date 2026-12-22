package warlockfe.warlock3.compose.util

/**
 * Whether the app runs on an Apple platform (macOS or iOS), where the standard shortcut modifier is
 * Command. Injected as a parameter where it shapes defaults, so tests can drive both branches.
 */
internal expect fun isApplePlatform(): Boolean

/**
 * Whether the platform directory picker returns a filesystem path the local Lich log writer can
 * open. Android's SAF directory picker returns a `content://` tree URI instead, which the JVM
 * writer cannot treat as a filesystem path, so the mobile screen does not offer that picker.
 */
internal expect fun directoryPickerReturnsFilesystemPath(): Boolean
