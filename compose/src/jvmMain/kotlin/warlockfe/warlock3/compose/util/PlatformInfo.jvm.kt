package warlockfe.warlock3.compose.util

actual fun isApplePlatform(): Boolean = System.getProperty("os.name").orEmpty().contains("mac", ignoreCase = true)

actual fun directoryPickerReturnsFilesystemPath(): Boolean = true
