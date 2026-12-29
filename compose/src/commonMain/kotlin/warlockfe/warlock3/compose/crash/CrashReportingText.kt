package warlockfe.warlock3.compose.crash

import warlockfe.warlock3.compose.ui.settings.SettingsPage

/**
 * What the user is told about crash reporting, shared by the desktop and mobile UIs so the promise
 * reads the same everywhere. If what the SDK collects changes (see SentryCrashReporter.kt and iOSApp.swift),
 * this has to change with it.
 */
object CrashReportingText {
    const val NOTICE_TITLE = "Send crash reports?"

    val NOTICE_BODY: String
        get() =
            "If Warlock crashes, it can send a crash report to help fix the problem.\n\n" +
                "\u2022 Nothing intentionally identifies you: no account, character, password, or computer name.\n" +
                "\u2022 Your information will never be sold.\n" +
                "\u2022 Reports are sent to PostHog anonymously and used only to find and fix crashes.\n" +
                "\u2022 Each kind of crash is sent once per launch, so a crashing app does not flood us.\n" +
                "\u2022 You can change this, and read a copy of each report, under Settings > ${SettingsPage.CrashReports.title}."

    const val ACCEPT = "Send crash reports"
    const val DECLINE = "Don't send"

    const val SETTING_LABEL = "Send anonymous crash reports"

    const val SETTINGS_DESCRIPTION =
        "When Warlock crashes, it can send an anonymous report of the error so the problem can be " +
            "diagnosed and fixed. Each kind of crash is sent once per launch and at most a few times " +
            "a day; the rest are kept here, and the next report that goes out says how many were held " +
            "back. Reports are used for nothing else. A copy of each report is saved here, " +
            "exactly as it was prepared for sending."

    const val NO_REPORTS = "No crash reports have been saved."

    const val DELETE_ALL = "Delete these copies"

    const val DELETE_NOTE = "Deleting the copies here does not delete reports PostHog has already received."
}
