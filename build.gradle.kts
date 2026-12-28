import dev.detekt.gradle.Detekt
import dev.detekt.gradle.extensions.DetektExtension
import org.jlleitschuh.gradle.ktlint.KtlintExtension

plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.android.lint) apply false
    alias(libs.plugins.compose) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.compose.hot.reload) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.room.schema) apply false
    alias(libs.plugins.antlr.kotlin) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.detekt) apply false
}

subprojects {
    group = "warlockfe.warlock3"

    apply(plugin = "org.jlleitschuh.gradle.ktlint")
    apply(plugin = "dev.detekt")

    extensions.configure<KtlintExtension> {
        version = "1.8.0"
        filter {
            exclude { entry ->
                entry.file.invariantSeparatorsPath.contains("/build/")
            }
        }
    }

    // Static analysis is a narrow, low-noise baseline: only the rules in config/detekt/detekt.yml
    // are active, aimed at real bug patterns (swallowed exceptions, swallowed cancellation,
    // unclosed Closeable/AutoCloseable resources) rather than formatting, which ktlint owns.
    extensions.configure<DetektExtension> {
        config.setFrom(rootProject.layout.projectDirectory.file("config/detekt/detekt.yml"))
        baseline.set(rootProject.layout.projectDirectory.file("config/detekt/baseline.xml"))
        basePath.set(rootProject.layout.projectDirectory)
        buildUponDefaultConfig.set(false)
        allRules.set(false)
        parallel.set(true)
    }

    // Never analyze generated code (KSP/Room, ANTLR outputs) or test fixtures: these rules target
    // production bug patterns, and tests intentionally keep fakes, sockets and long-lived
    // resources open. The exclusions live in config/detekt/detekt.yml so every task shares them.

    // In a Kotlin Multiplatform project the plain `detekt` task has no sources of its own; Detekt
    // registers a task per JVM/Android compilation with that compilation's classpath, which the
    // Analysis API rules need. Make `detekt` aggregate those instead of reporting NO-SOURCE, for
    // both targets: an Android-only violation lives in androidMain and is invisible to the JVM
    // analysis. `:desktopApp` is a plain Kotlin/JVM project whose type-resolved analysis task is
    // `detektMain`, and `:androidApp`'s Android production analysis is also `detektMain`, so
    // aggregate those too: `./gradlew detekt` must enforce the same rules CI does.
    plugins.withId("org.jetbrains.kotlin.multiplatform") {
        tasks.named("detekt") {
            dependsOn(
                tasks.withType<Detekt>().matching { task ->
                    task.name == "detektMainJvm" ||
                        task.name == "detektTestJvm" ||
                        task.name == "detektMainAndroid"
                },
            )
        }
    }

    plugins.withId("org.jetbrains.kotlin.jvm") {
        tasks.named("detekt") {
            dependsOn(
                tasks.withType<Detekt>().matching { task ->
                    task.name == "detektMain"
                },
            )
        }
    }

    // `:androidApp`'s type-resolved production analyses run per variant (detektDebug/Release);
    // its detektMain is the lifecycle task that collects them, so depend on it by name.
    plugins.withId("com.android.application") {
        tasks.named("detekt") {
            dependsOn(
                tasks.matching { task ->
                    task.name == "detektMain"
                },
            )
        }
    }

    tasks.withType<Detekt>().configureEach {
        multiPlatformEnabled.set(true)
    }

    dependencies {
        add("ktlintRuleset", rootProject.libs.ktlint.compose.rules)

        // Jewel's IntelliJ icons artifacts pull in JetBrains' fork of coroutines instead of
        // the stock library. The fork can be out of sync with upstream, and since it has a
        // different Maven group, Gradle would ship both. Use the stock artifact.
        // https://youtrack.jetbrains.com/issue/JEWEL-1384
        modules {
            module("org.jetbrains.intellij.deps.kotlinx:kotlinx-coroutines-core-jvm") {
                replacedBy(
                    "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm",
                    "Duplicate coroutines on the classpath; keep the stock artifact",
                )
            }
        }
    }
}

val Project.libs: org.gradle.accessors.dm.LibrariesForLibs
    get() = extensions.getByType()

// -PlintSkip=true drops Android Lint from the `check` graph — its model generation + analyze
// tasks cost ~50s — for builds that do not need it, like the release bundle. CI keeps lint in
// `check`: it is the only check that knows which Java APIs Android lacks. Path.of shipped in
// v3.1.0 and crashed every device before Android 14 while ktlint, the compiler and every
// test stayed green.
if ((findProperty("lintSkip") as? String)?.toBoolean() == true) {
    allprojects {
        afterEvaluate {
            tasks
                .matching { it.name.startsWith("lint") || it.name.contains("Lint") }
                .configureEach { enabled = false }
        }
    }
}

// Android `check` runs both Debug and Release unit-test variants; they execute the same
// JVM tests twice. Drop the Release variant — release unit-test coverage is exercised
// at release time by the dedicated release workflow.
allprojects {
    afterEvaluate {
        tasks
            .matching {
                it.name == "testReleaseUnitTest" ||
                    it.name == "compileReleaseUnitTestKotlinAndroid" ||
                    it.name == "processReleaseUnitTestJavaRes"
            }.configureEach { enabled = false }
    }
}
