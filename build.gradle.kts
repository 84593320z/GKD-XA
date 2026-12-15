import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import com.android.build.api.dsl.LibraryExtension
import com.android.build.gradle.AppPlugin
import com.android.build.gradle.LibraryPlugin
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile
import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsEnvSpec
import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsPlugin

plugins {
    alias(libs.plugins.google.ksp) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.kotlin.multiplatform.library) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.androidx.room) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.parcelize) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.remap) apply false
    alias(libs.plugins.codeorigin) apply false
    alias(libs.plugins.littlerobots.version)
}

private val releaseDependencyVersionExceptions = setOf(
    "top.yukonga.miuix.kmp:miuix-ui-android:0.9.5-rc02",
    "top.yukonga.miuix.kmp:miuix-preference-android:0.9.5-rc02",
    "top.yukonga.miuix.kmp:miuix-icons-android:0.9.5-rc02",
    "top.yukonga.miuix.kmp:miuix-blur-android:0.9.5-rc02",
    "top.yukonga.miuix.kmp:miuix-nav-android:0.9.5-rc02",
    "top.yukonga.miuix.kmp:miuix-core-android:0.9.5-rc02",
    "top.yukonga.miuix.kmp:miuix-material-android:0.9.5-rc02",
    "top.yukonga.miuix.kmp:miuix-core:0.9.5-rc02",
    "top.yukonga.miuix.kmp:miuix-material:0.9.5-rc02",
    "top.yukonga.miuix.kmp:miuix-squircle:0.9.5-rc02",
    "top.yukonga.miuix.kmp:miuix-squircle-android:0.9.5-rc02",
    "top.yukonga.miuix.kmp:miuix-ui:0.9.5-rc02",
)
private val prereleaseVersionPattern = Regex("(?i)(?:^|[.+_-])(?:alpha|beta|rc|preview|milestone|snapshot|dev|pre|eap|m)(?:[.+_-]?\\d+)?(?:$|[.+_-])")
private fun isPrereleaseVersion(version: String) = prereleaseVersionPattern.containsMatchIn(version)

private fun isReleaseArtifactTask(taskName: String): Boolean {
    val taskNameOnly = taskName.substringAfterLast(':')
    return (
        taskNameOnly.startsWith("assemble", ignoreCase = true) ||
            taskNameOnly.startsWith("bundle", ignoreCase = true) ||
            taskNameOnly.startsWith("package", ignoreCase = true)
        ) && taskNameOnly.contains("release", ignoreCase = true)
}

private val releaseDependencyClasspathPattern = Regex("^(gkd|play)Release(Compile|Runtime)Classpath$")
private fun isReleaseDependencyClasspath(configurationName: String) =
    releaseDependencyClasspathPattern.matches(configurationName)

val testReleaseDependencyVersionGuard = tasks.register("testReleaseDependencyVersionGuard") {
    notCompatibleWithConfigurationCache("Runs a release dependency policy regression")
    group = "verification"
    doLast {
        val releaseDependencyClasspaths = mapOf(
            "gkdReleaseCompileClasspath" to true,
            "gkdReleaseRuntimeClasspath" to true,
            "playReleaseCompileClasspath" to true,
            "playReleaseRuntimeClasspath" to true,
            "gkdReleaseUnitTestCompileClasspath" to false,
            "gkdReleaseUnitTestRuntimeClasspath" to false,
            "gkdReleaseAndroidTestCompileClasspath" to false,
            "gkdReleaseAndroidTestRuntimeClasspath" to false,
            "gkdDebugCompileClasspath" to false,
            "otherReleaseCompileClasspath" to false,
        )
        releaseDependencyClasspaths.forEach { (configurationName, expected) ->
            check(isReleaseDependencyClasspath(configurationName) == expected) {
                "Unexpected release dependency classpath classification for $configurationName"
            }
        }
        val versions = mapOf(
            "1.2.3-alpha01" to true,
            "1.2.3-beta02" to true,
            "0.9.5-rc02" to true,
            "1.2.3-preview1" to true,
            "1.2.3-SNAPSHOT" to true,
            "1.2.3-dev.20261205" to true,
            "1.2.3-pre1" to true,
            "1.2.3-eap-3" to true,
            "1.2.3-M1" to true,
            "1.2.3-matrix" to false,
            "1.2.3-prebuilt" to false,
            "1.2.3" to false,
        )
        versions.forEach { (version, expected) ->
            check(isPrereleaseVersion(version) == expected) { "Unexpected prerelease classification for $version" }
        }
        check(releaseDependencyVersionExceptions == setOf(
            "top.yukonga.miuix.kmp:miuix-blur-android:0.9.5-rc02",
            "top.yukonga.miuix.kmp:miuix-core:0.9.5-rc02",
            "top.yukonga.miuix.kmp:miuix-core-android:0.9.5-rc02",
            "top.yukonga.miuix.kmp:miuix-icons-android:0.9.5-rc02",
            "top.yukonga.miuix.kmp:miuix-material:0.9.5-rc02",
            "top.yukonga.miuix.kmp:miuix-material-android:0.9.5-rc02",
            "top.yukonga.miuix.kmp:miuix-nav-android:0.9.5-rc02",
            "top.yukonga.miuix.kmp:miuix-preference-android:0.9.5-rc02",
            "top.yukonga.miuix.kmp:miuix-squircle:0.9.5-rc02",
            "top.yukonga.miuix.kmp:miuix-squircle-android:0.9.5-rc02",
            "top.yukonga.miuix.kmp:miuix-ui:0.9.5-rc02",
            "top.yukonga.miuix.kmp:miuix-ui-android:0.9.5-rc02",
        ))
        check("top.yukonga.miuix.kmp:miuix-core-android:0.9.5-rc02" in releaseDependencyVersionExceptions)
        check("top.yukonga.miuix.kmp:miuix-material-android:0.9.5-rc02" in releaseDependencyVersionExceptions)
        check("example:library:1.2.3-rc01" !in releaseDependencyVersionExceptions)
        check("top.yukonga.miuix.kmp:miuix-icons-android:0.9.5-rc03" !in releaseDependencyVersionExceptions)
        check("top.yukonga.miuix.kmp:miuix-ui:0.9.6-rc01" !in releaseDependencyVersionExceptions)
        val releaseArtifactTasks = mapOf(
            "assembleRelease" to true,
            "assembleGkdRelease" to true,
            "bundleRelease" to true,
            "bundleGkdRelease" to true,
            "bundlePlayRelease" to true,
            ":gkd-app:packageGkdRelease" to true,
            "packageGkdDebug" to false,
            "assembleDebug" to false,
            "bundleDebug" to false,
            "testReleaseDependencyVersionGuard" to false,
        )
        releaseArtifactTasks.forEach { (taskName, expected) ->
            check(isReleaseArtifactTask(taskName) == expected) { "Unexpected release artifact task classification for $taskName" }
        }
    }
}

val verifyReleaseDependencyVersions = tasks.register("verifyReleaseDependencyVersions") {
    notCompatibleWithConfigurationCache("Resolves release dependency graphs for version policy")
    group = "verification"
    dependsOn(testReleaseDependencyVersionGuard)
    doLast {
        val app = project(":gkd-app")
        val releaseClasspaths = app.configurations.filter {
            it.isCanBeResolved && isReleaseDependencyClasspath(it.name)
        }
        check(releaseClasspaths.isNotEmpty()) { "No resolvable gkd-app release classpaths were found" }
        val rejected = releaseClasspaths.flatMap { configuration ->
            configuration.incoming.resolutionResult.allComponents.mapNotNull { component ->
                val module = component.moduleVersion ?: return@mapNotNull null
                val coordinate = "${module.group}:${module.name}:${module.version}"
                coordinate.takeIf { isPrereleaseVersion(module.version) && it !in releaseDependencyVersionExceptions }
            }
        }.distinct().sorted()
        check(rejected.isEmpty()) { "Unapproved pre-release dependencies in gkd-app release classpaths:\n${rejected.joinToString("\n")}" }
    }
}

subprojects {
    tasks.configureEach {
        if (isReleaseArtifactTask(name)) {
            dependsOn(verifyReleaseDependencyVersions)
        }
    }
}

object Cfg {
    val compileSdk get() = 37
    val compileSdkMinor get() = 2
    val buildToolsVersion get() = "37.0.0"
    val minSdk get() = 26
    val targetSdk get() = compileSdk
    // miuix 0.9.4 的 inline 函数（entry DSL 等）是 JVM 21 字节码；target 11 会报
    // "Cannot inline bytecode built with JVM target 21"，所以整体抬到 21。CI 用 JDK 21。
    val sourceVersion = JavaVersion.VERSION_21
    val targetVersion get() = sourceVersion
    val kotlinTargetVersion get() = JvmTarget.fromTarget(targetVersion.majorVersion)
    // 统一应用于所有子项目；未依赖对应库的模块允许出现 unresolved opt-in marker 警告。
    val kotlinCompilerArgs = listOf(
        "-opt-in=kotlin.RequiresOptIn",
        "-opt-in=kotlin.contracts.ExperimentalContracts",
        "-opt-in=kotlinx.coroutines.FlowPreview",
        "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
        "-opt-in=kotlinx.serialization.ExperimentalSerializationApi",
        "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
        "-opt-in=androidx.compose.ui.ExperimentalComposeUiApi",
        "-opt-in=androidx.compose.foundation.layout.ExperimentalLayoutApi",
        "-XXLanguage:+MultiDollarInterpolation",
        "-XXLanguage:+ExplicitBackingFields",
    )
}

val androidKmpLibraryPluginId = libs.plugins.android.kotlin.multiplatform.library.get().pluginId

allprojects {
    plugins.withType<NodeJsPlugin> {
        extensions.configure<NodeJsEnvSpec> {
            download.set(false)
        }
    }
}

subprojects {
    tasks.withType<KotlinCompilationTask<*>>().configureEach {
        compilerOptions {
            freeCompilerArgs.addAll(Cfg.kotlinCompilerArgs)
        }
    }
    tasks.withType<KotlinJvmCompile>().configureEach {
        compilerOptions {
            jvmTarget.set(Cfg.kotlinTargetVersion)
        }
    }
    plugins.withType<AppPlugin> {
        extensions.getByType(ApplicationExtension::class.java).apply {
            compileSdk = Cfg.compileSdk
            compileSdkMinor = Cfg.compileSdkMinor
            buildToolsVersion = Cfg.buildToolsVersion
            defaultConfig {
                minSdk = Cfg.minSdk
                targetSdk = Cfg.targetSdk
            }
            compileOptions {
                sourceCompatibility = Cfg.sourceVersion
                targetCompatibility = Cfg.targetVersion
            }
        }
    }
    plugins.withType<LibraryPlugin> {
        extensions.getByType(LibraryExtension::class.java).apply {
            compileSdk = Cfg.compileSdk
            compileSdkMinor = Cfg.compileSdkMinor
            buildToolsVersion = Cfg.buildToolsVersion
            defaultConfig {
                minSdk = Cfg.minSdk
            }
            compileOptions {
                sourceCompatibility = Cfg.sourceVersion
                targetCompatibility = Cfg.targetVersion
            }
        }
    }
    plugins.withId(androidKmpLibraryPluginId) {
        extensions.getByType(KotlinMultiplatformExtension::class.java).targets.withType(
            KotlinMultiplatformAndroidLibraryTarget::class.java
        ).configureEach {
            compileSdk = Cfg.compileSdk
            minSdk = Cfg.minSdk
            compilerOptions {
                jvmTarget.set(Cfg.kotlinTargetVersion)
            }
        }
    }
}
