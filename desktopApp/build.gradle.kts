import dev.nucleusframework.desktop.application.dsl.NativeImageGarbageCollector
import dev.nucleusframework.desktop.application.dsl.ReleaseChannel
import dev.nucleusframework.desktop.application.dsl.ReleaseType
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.reload.gradle.AbstractComposeHotRun
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.hot.reload)
    alias(libs.plugins.nucleus)
}

dependencies {
    implementation(project(":core"))
    implementation(project(":wrayth"))
    implementation(project(":compose"))
    implementation(libs.coil.compose)

    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)

    implementation(libs.nucleus.application)
    implementation(libs.nucleus.window.runtime)

    implementation(libs.jewel.standalone)

    implementation(libs.compose.components.resources)

    // Command line options
    implementation(libs.clikt)

    // Files
    implementation(libs.appdirs)
    implementation(libs.filekit.dialogs)

    implementation(libs.kotlinx.serialization.json)
    // Opens the preferences database (Room.databaseBuilder in Main.kt)
    implementation(libs.room.runtime)

    // Logging is Kermit. :core carries the slf4j provider that routes slf4j-using libraries into
    // it. Crash reporting comes from :compose (see SentryCrashReporter.kt).
    implementation(libs.kermit)

    // In-app updates
    implementation(libs.nucleus.updater)
    implementation(libs.nucleus.core.runtime)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.compose.docking.core) // the group's dock-host ownership regression
}

// Compose compiler reports feed verifyComposeSkippability (#259) for GroupHudWindow.
//
// Reports are enabled by the verifier's own lazy configuration block, which Gradle runs only when
// the verifier is scheduled — directly, by abbreviation, or through another task's dependency — so
// every invocation of the verifier gets a fresh report and normal builds (including release
// packaging) leave reports off. The compiler names reports after the Kotlin module, and the
// default module name contains a colon (`warlockfe.warlock3:desktopApp`), which Windows cannot
// create as a regular file; a verification build switches every compilation to a Windows-safe
// module name and disables incremental compilation, because an incremental compile writes a
// report covering only the recompiled sources and would drop hot composables after an unrelated
// edit.
val verifyingComposeSkippability = objects.property<Boolean>().convention(false)

val desktopComposablesReport =
    layout.buildDirectory.file("compose_compiler/reports/warlock3_desktopApp_compileKotlin-composables.txt")

tasks.withType<KotlinCompile>().configureEach {
    val taskName = name
    val defaultModuleName = compilerOptions.moduleName.get()
    val verifying = verifyingComposeSkippability
    compilerOptions.moduleName.set(
        verifying.map { active ->
            if (active) "warlock3_desktopApp_$taskName" else defaultModuleName
        },
    )
}

tasks.named<KotlinCompile>("compileKotlin") {
    val verifying = verifyingComposeSkippability
    val report = desktopComposablesReport
    val reportOutputs =
        verifying.map { active ->
            if (active) listOf(report.get().asFile) else emptyList()
        }
    outputs.files(reportOutputs)
    outputs.cacheIf { !verifying.get() }
    doFirst(
        Action<Task> {
            if (verifying.get()) {
                // An incremental compile writes a report covering only the recompiled sources,
                // which would drop hot composables after an unrelated edit.
                (this as KotlinCompile).incremental = false
            }
        },
    )
}

val verifyComposeSkippability =
    tasks.register("verifyComposeSkippability") {
        group = "verification"
        description = "Verifies the hot composable GroupHudWindow remains skippable."
        dependsOn("compileKotlin")
        inputs.file(desktopComposablesReport)
        verifyingComposeSkippability.set(true)
        composeCompiler {
            reportsDestination.set(layout.buildDirectory.dir("compose_compiler/reports"))
            metricsDestination.set(layout.buildDirectory.dir("compose_compiler/metrics"))
        }
        doLast {
            val report = inputs.files.singleFile
            if (!report.isFile) {
                throw GradleException("Missing Compose compiler report at ${report.path}; run :desktopApp:compileKotlin.")
            }
            val hotComposables = listOf("warlockfe.warlock3.app.GroupHudWindow")
            val skippable =
                report
                    .readLines()
                    .mapNotNull { line ->
                        val funSeparator = line.indexOf(" fun ")
                        if (funSeparator < 0) return@mapNotNull null
                        val modifiers = line.substring(0, funSeparator).split(Regex("\\s+"))
                        val fqName = line.substring(funSeparator + " fun ".length).substringBefore("(")
                        if ("skippable" in modifiers) fqName else null
                    }.toSet()
            val notSkippable = hotComposables.filterNot { it in skippable }
            if (notSkippable.isNotEmpty()) {
                throw GradleException(
                    "Hot composables must stay skippable, but the Compose compiler did not mark " +
                        "${notSkippable.joinToString()} as skippable. Check their parameters' stability. Report: ${report.path}",
                )
            }
        }
    }

tasks.named("check") {
    dependsOn(verifyComposeSkippability)
}

kotlin {
    jvmToolchain {
        languageVersion =
            JavaLanguageVersion.of(
                libs.versions.jvmToolchainVersion
                    .get()
                    .toInt(),
            )
    }
}

// TODO: verify version fits nucleus tag pattern
val resolvedReleaseVersion: String? =
    System
        .getenv("RELEASE_VERSION")
        ?.removePrefix("v")
        ?.takeIf { it.isNotBlank() }
        ?: project.version.toString().takeIf { it != "unspecified" }

val releaseVersion: String = resolvedReleaseVersion ?: "0.0.0-dev"

// Releases ship a native image, so no JVM reaches users. `:desktopApp:run` is the one thing that
// starts the app on a JVM, and it needs 25 because Jewel ships class file 69, while the rest of the
// build compiles under the project toolchain. Set on the task rather than through nucleus's javaHome,
// which is a plain String and would resolve this toolchain on every build that configures the project.
// In afterEvaluate because nucleus registers run there and points it at the compile toolchain.
val devRuntime = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }

afterEvaluate {
    tasks.named<JavaExec>("run") {
        javaLauncher = devRuntime
    }
}

// Compose Hot Reload defaults to whatever JetBrains Runtime it finds, which lands on JBR 21 here and
// dies with "JewelTheme has been compiled by a more recent version of the Java Runtime (class file 69.0)".
tasks.withType<AbstractComposeHotRun>().configureEach {
    javaLauncher = devRuntime
}

// #210: verify the *resolved* native-image GC and heap settings, not script text, so a later
// buildArgs.set(...) that drops a flag fails verification. Nucleus appends buildArgs after the
// --gc and -R:MaxHeapSize flags it generates, and GraalVM evaluates repeated -R:/--gc= options in
// order with the last one winning, so resolve the effective values in that same order. Otherwise a
// trailing `-R:MaxHeapSize=0` in buildArgs would leave the maxHeapSize property at 256m while
// restoring GraalVM's automatic heap sizing.
val graalvmSettings = nucleus.application.graalvm
val verifyNativeImageGcConfig =
    tasks.register("verifyNativeImageGcConfig") {
        val maxHeapSize = graalvmSettings.maxHeapSize
        val garbageCollector = graalvmSettings.garbageCollector
        val buildArgs = graalvmSettings.buildArgs
        doLast {
            val args = buildArgs.get()
            val gc = garbageCollector.orNull
            // Same order as Nucleus' native-image command line: generated GC/heap flags first,
            // then buildArgs last.
            val generatedArgs =
                listOfNotNull(
                    gc?.let { "--gc=${it.name.lowercase()}" },
                    maxHeapSize.orNull?.let { "-R:MaxHeapSize=$it" },
                )
            val effectiveArgs = generatedArgs + args

            fun problemsFor(candidate: List<String>): List<String> =
                buildList {
                    if (candidate.lastOrNull { it.startsWith("--gc=") } != "--gc=serial") {
                        add("effective GC must be --gc=serial")
                    }
                    if (candidate.lastOrNull { it.startsWith("-R:MaxHeapSize=") } != "-R:MaxHeapSize=256m") {
                        add("effective MaxHeapSize must be 256m")
                    }
                    if (candidate.any { it.startsWith("-R:MaximumHeapSizePercent=") }) {
                        add("MaximumHeapSizePercent must not be set")
                    }
                    if (candidate.lastOrNull { it.startsWith("-R:MinHeapSize=") } != "-R:MinHeapSize=64m") {
                        add("effective MinHeapSize must be 64m")
                    }
                    if (candidate.lastOrNull { it.startsWith("-R:MaxNewSize=") } != "-R:MaxNewSize=64m") {
                        add("effective MaxNewSize must be 64m")
                    }
                    if (candidate.any { it.contains("MaximumYoungGenerationSize") || it.contains("G1") }) {
                        add("unsupported young-gen or G1 flag")
                    }
                }
            val problems = problemsFor(effectiveArgs)
            if (problems.isNotEmpty()) {
                throw GradleException("Native-image GC config (#210) invalid: ${problems.joinToString("; ")}")
            }
            // Negative control: a trailing override must fail the same check instead of slipping
            // past because the maxHeapSize property still reads 256m.
            val overrideProblems = problemsFor(effectiveArgs + "-R:MaxHeapSize=0")
            if (overrideProblems.none { it.contains("MaxHeapSize") }) {
                throw GradleException("Native-image GC config (#210) check fails to reject -R:MaxHeapSize=0")
            }
        }
    }

tasks.named<Test>("test") {
    javaLauncher = devRuntime
    dependsOn(verifyNativeImageGcConfig)
}

// External CI/CD entry point for the performance and telemetry-privacy contracts. Self-contained:
// no host-specific paths or runner config, only the optional WARLOCK_PERF_PREFIX_SUM_MAX_MS override.
tasks.register<Test>("perfTest") {
    description = "Runs PerformanceContractTest (story-scroll prefix-sum benchmark and PostHog privacy wire contract)."
    group = "verification"
    javaLauncher = devRuntime
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter { includeTestsMatching("warlockfe.warlock3.app.PerformanceContractTest") }
    // The prefix-sum budget comes from the environment of the current runner, so a previous
    // result must never be reused: a tightened WARLOCK_PERF_PREFIX_SUM_MAX_MS has to be measured.
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
}

nucleus.application {
    mainClass = "warlockfe.warlock3.app.MainKt"

    // SQLite calls a restricted method
    jvmArgs += "--enable-native-access=ALL-UNNAMED"

    // Local `:desktopApp:run` only (releases ship the native image below). Bound the heap so a long
    // session cannot grow without limit, keep G1 for its pause behaviour on the UI thread, and return
    // freed heap to the OS between peaks instead of holding the high-water mark.
    jvmArgs +=
        listOf(
            "-Xms48m",
            "-Xmx256m",
            "-XX:+UseG1GC",
            "-XX:MinHeapFreeRatio=15",
            "-XX:MaxHeapFreeRatio=30",
            "-XX:+UseStringDeduplication",
        )

    // Opt-in GC + safepoint logging for diagnosing stream-render stalls:
    //   ./gradlew :desktopApp:run -PgcLog
    // Writes per-pid logs (so multiple connections/processes don't collide) under the build dir with
    // wall-clock timestamps, to correlate against StreamWorkQueue "STALL" lines. Diagnostic only.
    if (project.hasProperty("gcLog")) {
        val gcLogPath =
            project.layout.buildDirectory
                .get()
                .asFile
                .resolve("gc-%p.log")
        jvmArgs += "-Xlog:gc*,safepoint:file=$gcLogPath:time,uptime,level,tags:filecount=5,filesize=20M"
    }

    // The release build: a native image of the desktop app (Tao windows, no AWT), packaged by the
    // packageGraalvm* tasks. The tracing agent's metadata (`runWithNativeAgent`) is merged into
    // src/main/resources/META-INF/native-image.
    graalvm {
        isEnabled = true
        javaLanguageVersion = 25
        imageName = "warlock"
        // Bound the heap and young generation to keep GC stop-the-world pauses short under
        // multi-tab load (#210: 837 ms SafepointSlowpath.freezeAtSafepoint stalls). Keep the Serial
        // GC, the default on GraalVM CE (Windows/Linux); G1 is Oracle-GraalVM only. Absolute sizes
        // apply on any distribution, and MaxHeapSize matches the JVM target above. Cap the young
        // generation at 64m, below CE's heap/3 default (~85m at this heap), so it does not take
        // old-generation headroom and trigger full GCs earlier. MaxNewSize is GraalVM 25's
        // young-generation option; MaximumYoungGenerationSize is rejected by CE.
        maxHeapSize = "256m"
        garbageCollector = NativeImageGarbageCollector.SERIAL
        buildArgs.addAll(
            listOf(
                "-R:MinHeapSize=64m",
                "-R:MaxNewSize=64m",
            ),
        )
        // The game protocol is decoded as windows-1252, which native-image leaves out by default.
        allCharsets = true
        nativeImageConfigBaseDir.set(layout.projectDirectory.dir("src/main/resources/META-INF/native-image/warlock"))
    }

    nativeDistributions {
        // Nucleus takes one format list and builds the current OS's share of it. Zip and Tar are
        // current-OS archive formats, so each is added only on the OS that ships it: Zip alongside Dmg
        // so the macOS auto-updater has a non-installer artifact to pull, Tar for Linux.
        val os = System.getProperty("os.name").lowercase()
        targetFormats(
            *buildList {
                add(TargetFormat.Nsis)
                add(TargetFormat.Deb)
                add(TargetFormat.AppImage)
                add(TargetFormat.Dmg)
                if (os.contains("mac")) add(TargetFormat.Zip)
                if (os.contains("linux")) add(TargetFormat.Tar)
            }.toTypedArray(),
        )

        appName = "Warlock"
        packageName = "warlock"
        packageVersion = releaseVersion
        description = "Warlock Front-end"
        vendor = "Warlock Project"
        copyright = "Copyright 2026 Sean Proctor"
        homepage = "https://github.com/Buckwheet/warlock3"
        licenseFile.set(project.file("../LICENSE"))

        modules(
            "jdk.accessibility",
            "java.instrument",
            "java.management",
            // com.sun.management.OperatingSystemMXBean: the telemetry process-CPU collector needs it; a packaged runtime without it dies at startup.
            "jdk.management",
            "jdk.dynalink",
            "jdk.security.auth",
            "jdk.unsupported",
        )

        cleanupNativeLibs = true
        artifactName = "\${name}-\${version}-\${os}-\${arch}.\${ext}"

        publish {
            github {
                enabled = true
                // This fork publishes, and its builds update from, its own releases.
                owner = "Buckwheet"
                repo = "warlock3"
                channel =
                    when {
                        releaseVersion.contains("beta") -> ReleaseChannel.Beta
                        releaseVersion.contains("alpha") -> ReleaseChannel.Alpha
                        else -> ReleaseChannel.Latest
                    }
                releaseType =
                    when (channel) {
                        ReleaseChannel.Latest -> ReleaseType.Release
                        else -> ReleaseType.Prerelease
                    }
            }
        }

        windows {
            iconFile.set(project.file("../icons/icon.ico"))
            menu = true
            // see https://wixtoolset.org/documentation/manual/v3/howtos/general/generate_guids.html
            upgradeUuid = "939087B2-4E18-49D1-A55C-1F0BFB116664"

            // Azure Trusted Signing — Auth comes from the standard Azure
            // service-principal env vars (AZURE_CLIENT_ID /
            // AZURE_CLIENT_SECRET) consumed by electron-builder's signing tool,
            // or from an interactive `az login` session.
            // Signing is gated on the az CLI being able to obtain a token for
            // the code-signing resource, so local builds without Azure access
            // still produce unsigned binaries.
            signing {
                // Only where the service-principal secret exists. Without it the signing tool falls back to an
                // interactive browser login and a CI build waits on it until the job times out (forks, local builds).
                enabled = !System.getenv("AZURE_CLIENT_ID").isNullOrBlank()
                azureTenantId = "dfe2ba9a-411b-4907-b6b0-59fe59aefc2d"
                azureEndpoint = "https://eus.codesigning.azure.net"
                azureCodeSigningAccountName = "scrapgolem"
                azureCertificateProfileName = "signing"
                timestampServer = "http://timestamp.digicert.com"
            }
        }
        macOS {
            iconFile.set(project.file("../icons/icon.icns"))
            bundleID = "warlockfe.warlock3"
            // Sign + notarize each per-arch build at package time (no universal/lipo step anymore).
            // In CI the Developer ID Application cert is imported into a temporary keychain whose path
            // arrives via MAC_KEYCHAIN_PATH; locally the identity resolves from the login keychain.
            // Only the macOS packaging tasks consume this, so it is inert on Linux/Windows runners.
            signing {
                sign.set(true)
                identity.set("Developer ID Application: Sean Proctor (DBNJ4AR55X)")
                System.getenv("MAC_KEYCHAIN_PATH")?.takeIf { it.isNotBlank() }?.let { keychain.set(it) }
            }
            notarization {
                appleID.set("sproctor@gmail.com")
                // App-specific password for notarytool; absent locally means notarization is skipped.
                password.set(providers.environmentVariable("NOTARY_PWD"))
                teamID.set("DBNJ4AR55X")
            }
        }
        linux {
            iconFile.set(project.file("../icons/icon-512.png"))
            debMaintainer = "Buckwheet <https://github.com/Buckwheet/warlock3>"
        }
    }

    // Nucleus enables ProGuard on the release build type by default; disable it
    // explicitly so no *Release* packaging task can minify. (ProGuard here only shrank ~13%, with
    // obfuscation and optimization already off, so it wasn't worth the keep-rule
    // maintenance and the JDK-version lag it introduced.)
    buildTypes.release.proguard {
        isEnabled.set(false)
    }
}
