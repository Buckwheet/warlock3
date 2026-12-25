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

/// Crash reporting on iOS is disabled for now: the upstream Sentry DSN was removed so no reports
/// reach the previous developer. PostHog iOS crash reporting is future work; both calls are no-ops.
class CocoaCrashReporter: NSObject, CrashReporter {
    func start(onReport: @escaping (String, String) -> Void) {}

    func stop() {}
}
