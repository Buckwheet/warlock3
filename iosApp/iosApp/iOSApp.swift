import SwiftUI
import Compose

@main
struct iOSApp: App {
    init() {
        // Before anything else, so a crash during startup still gets reported -- but Kotlin only
        // starts the reporter if the user has already agreed to it. On a first launch nothing is
        // sent until they have answered the notice the app shows.
        IosAppContainerProvider.shared.startCrashReporting(reporter: CocoaCrashReporter())
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
        }
    }
}

/// Crash reporting on iOS. Disabled for now: the old upstream Sentry DSN was removed so iOS builds
/// never send crash reports to the previous developer, and PostHog iOS crash reporting is future
/// work. `start` and `stop` are safe no-ops so Kotlin's CrashReporting wiring keeps working.
class CocoaCrashReporter: NSObject, CrashReporter {
    func start(onReport: @escaping (String, String) -> Void) {
        // PostHog iOS crash reporting is future work; nothing is sent.
    }

    func stop() {}
}
