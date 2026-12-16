import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.android.build.api.variant.ApplicationVariant
import com.android.build.api.variant.impl.VariantOutputImpl
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

import li.gkd.gradle.BuildAssetAdapter
import li.gkd.gradle.GenerateSourcePathsTask
import li.gkd.gradle.GenerateUiStringsTask
import li.gkd.gradle.GenerateDependencyNoticesTask
import li.gkd.gradle.buildProperty
import li.gkd.gradle.configureBuildAssets

import li.gkd.gradle.gitInfo
import li.gkd.gradle.readDebugSuffixResources
import li.gkd.gradle.releaseBuildKey

val gitInfo = project.gitInfo
val debugSuffixResources = project.readDebugSuffixResources()

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.remap)
    alias(libs.plugins.codeorigin)
}

val includePerfCheck = providers.gradleProperty("gkdTestPerf").orNull == "true"

android {
    namespace = "li.gkd.app"
    defaultConfig {
        applicationId = "li.songe.gkdx"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 162
        versionName = "1.6.1"

        vectorDrawables {
            useSupportLibrary = true
        }
        androidResources {
            localeFilters += listOf("zh-rCN", "en")
        }
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }

        manifestPlaceholders["buildKey"] = ""
        manifestPlaceholders["commitId"] = gitInfo.commitId
        manifestPlaceholders["commitTime"] = gitInfo.commitTime
        manifestPlaceholders["tagName"] = gitInfo.tagName.orEmpty()
    }

    buildFeatures {
        compose = true
        aidl = true
        resValues = true
    }

    // UiStrings resolves R.string references from generated Kotlin sources.
    lint {
        checkGeneratedSources = true
    }

    // Compose 的 Recomposer 会调 android.os.Trace，Android 单测默认的 mockable jar 会抛
    // "Method beginSection in android.os.Trace not mocked"；组合级单测需要它返回默认值。
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // UpdateChannelMetadataTest runs the publisher and decodes its actual output.
            it.inputs.files(
                rootProject.file("scripts/release_metadata.py"),
                rootProject.file("scripts/test_release_metadata.py"),
                rootProject.file("version/stable.json"),
                rootProject.file("version/beta.json"),
                rootProject.file("CHANGELOG.md"),
                project.buildFile,
            ).withPathSensitivity(PathSensitivity.RELATIVE)
        }
    }


    val gkdStoreFile = buildProperty("GKD_STORE_FILE").orNull
    val gkdSigningConfig = if (gkdStoreFile != null) {
        signingConfigs.create("gkd") {
            storeFile = file(gkdStoreFile)
            storePassword = buildProperty("GKD_STORE_PASSWORD").orNull
            keyAlias = buildProperty("GKD_KEY_ALIAS").orNull
            keyPassword = buildProperty("GKD_KEY_PASSWORD").orNull
        }
    } else {
        null
    }

    val playStoreFile = buildProperty("PLAY_STORE_FILE").orNull
    val playSigningConfig = if (playStoreFile != null) {
        signingConfigs.create("play") {
            storeFile = file(playStoreFile)
            storePassword = buildProperty("PLAY_STORE_PASSWORD").orNull
            keyAlias = buildProperty("PLAY_KEY_ALIAS").orNull
            keyPassword = buildProperty("PLAY_KEY_PASSWORD").orNull
        }
    } else {
        null
    }

    buildTypes {
        all {
            vcsInfo.include = false
            versionNameSuffix = gitInfo.versionNameSuffix
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        // perf：把 release 的 R8 优化 + debug 的可直接安装签名结合起来，
        // 用于「想测性能但不想签 release 包」的场景。非 debuggable，不能用断点。
        create("perf") {
            initWith(getByName("debug"))
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            signingConfig = gkdSigningConfig ?: signingConfigs.getByName("debug")
            matchingFallbacks += listOf("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            resValue("color", "better_black", "#FF5D92")
        }
        if (includePerfCheck) {
            // Compile the entry point together with the app. A separate test APK cannot call
            // methods inlined by R8, and keeping whole libraries would invalidate this check.
            create("perfCheck") {
                initWith(getByName("perf"))
                applicationIdSuffix = ".perfcheck"
                signingConfig = signingConfigs.getByName("debug")
            }
        }
        debug {
            signingConfig = gkdSigningConfig ?: signingConfigs.getByName("debug")
            applicationIdSuffix = ".debug"
            resValue("color", "better_black", "#FF5D92")
            for ((name, value) in debugSuffixResources) {
                resValue("string", name, value)
            }
        }
    }
    sourceSets.getByName("androidTest").kotlin.srcDir("src/deviceCheck/kotlin")
    if (includePerfCheck) sourceSets.getByName("perfCheck").kotlin.srcDir("src/deviceCheck/kotlin")
    productFlavors {
        flavorDimensions += "channel"
        create("gkd") {
            isDefault = true
            signingConfig = gkdSigningConfig
            resValue("bool", "is_accessibility_tool", "true")
        }
        create("play") {
            signingConfig = playSigningConfig
            resValue("bool", "is_accessibility_tool", "false")
        }
        all {
            dimension = flavorDimensions.first()
            manifestPlaceholders["channel"] = name
        }
    }
    // https://github.com/LSPosed/AndroidHiddenApiBypass
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    // https://priv-kit.pages.dev/zh/guide/getting-started#native-library-packaging
    packaging.jniLibs.useLegacyPackaging = true
    packaging.resources.excludes += setOf(
        "META-INF/**",
        "DebugProbesKt.bin",
    )
}

val generateUiStrings = tasks.register<GenerateUiStringsTask>("generateUiStrings") {
    stringsFile.set(layout.projectDirectory.file("src/main/res/values/strings.xml"))
    outputDirectory.set(layout.buildDirectory.dir("generated/source/uiStrings"))
}
androidComponents.onVariants { variant ->
    variant.sources.java?.addGeneratedSourceDirectory(generateUiStrings, GenerateUiStringsTask::outputDirectory)

    val runtimeClasspath = configurations.named("${variant.name}RuntimeClasspath")
    val resolvedRuntimeArtifacts = runtimeClasspath.map { configuration ->
        configuration.incoming.artifactView {
            componentFilter { componentId ->
                componentId is ModuleComponentIdentifier
            }
        }.artifacts.artifacts
    }
    val variantTaskName = variant.name.replaceFirstChar { it.uppercase() }
    val generateDependencyNotices = tasks.register<GenerateDependencyNoticesTask>(
        "generate${variantTaskName}DependencyNotices",
    ) {
        artifacts.from(resolvedRuntimeArtifacts.map { resolved -> resolved.map { it.file } })
        dependencyCoordinates.set(resolvedRuntimeArtifacts.map { resolved ->
            resolved.associate { artifact ->
                artifact.file.absolutePath to (artifact.id.componentIdentifier as ModuleComponentIdentifier).let {
                    "${it.group}:${it.module}:${it.version}"
                }
            }
        })
        outputDirectory.set(layout.buildDirectory.dir("generated/assets/${variant.name}/dependencyNotices"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(
        generateDependencyNotices,
        GenerateDependencyNoticesTask::outputDirectory,
    )
}

val androidBuildAssetAdapter =
    BuildAssetAdapter<ApplicationAndroidComponentsExtension, ApplicationVariant>(
        onVariants = { components, action ->
            components.onVariants(components.selector().all(), action)
        },
        addGeneratedSourceDirectory = { variant, task ->
            variant.sources.assets?.addGeneratedSourceDirectory(
                task,
                GenerateSourcePathsTask::outputDirectory,
            )
        },
    )

configureBuildAssets(
    androidComponents = androidComponents,
    adapter = androidBuildAssetAdapter,
)

androidComponents.onVariants(
    androidComponents.selector().withBuildType("release"),
) { variant ->
    val flavorName = variant.productFlavors
        .single { it.first == "channel" }
        .second
    val signing = android.signingConfigs.findByName(flavorName)
    val ready = signing?.storeFile?.isFile == true && !signing.storePassword.isNullOrBlank() &&
        !signing.keyAlias.isNullOrBlank() && !signing.keyPassword.isNullOrBlank()
    val unsignedFlag = "${flavorName.uppercase()}_ALLOW_UNSIGNED_RELEASE_BUILD"
    if (!ready && providers.environmentVariable(unsignedFlag).orNull != "true") {
        // Resolve the guard only for actual packaging dependencies. This also covers
        // aggregates, abbreviated task names and --dry-run without blocking IDE sync.
        val suffix = variant.name.replaceFirstChar { it.uppercase() }
        val artifactTasks = setOf("assemble$suffix", "bundle$suffix", "package$suffix", "package${suffix}Bundle", "sign${suffix}Bundle")
        val missingSigning = providers.provider<List<Task>> {
            val channel = if (flavorName == "gkd") "GKD" else "Play"
            throw GradleException("$channel release signing configuration is required")
        }
        tasks.configureEach {
            if (name in artifactTasks) dependsOn(missingSigning)
        }
    }
    variant.manifestPlaceholders.put(
        "buildKey",
        project.releaseBuildKey(flavorName, gitInfo.commitId),
    )
}

if (buildProperty("GKD_RENAME_APK_FLAG").isPresent) {
    androidComponents.onVariants { variant ->
        variant.outputs.onEach { output ->
            output as VariantOutputImpl
            output.outputFileName = "GKD-XA-v${output.versionName.get()}.apk"
        }
    }
}

composeCompiler {
    if (providers.gradleProperty("composeReports").isPresent) {
        reportsDestination = layout.buildDirectory.dir("compose_compiler")
    }
    stabilityConfigurationFiles.addAll(
        rootProject.layout.projectDirectory.file("stability_config.conf"),
    )
}

dependencies {
    implementation(libs.kotlin.stdlib)

    implementation(project(":gkd-aidl"))
    implementation(project(":gkd-db"))
    implementation(project(":gkd-selector"))

    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.service)
    // viewModel<T>() 之前是靠 navigation3 传递进来的，miuix-nav 接管导航后必须显式声明
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.animation)

    constraints {
        implementation(libs.jetbrains.compose.animation)
        implementation(libs.jetbrains.compose.animation.core)
        implementation(libs.jetbrains.compose.animation.android)
        implementation(libs.jetbrains.compose.animation.core.android)
        implementation(libs.jetbrains.compose.foundation)
        implementation(libs.jetbrains.compose.foundation.android)
        implementation(libs.jetbrains.compose.foundation.layout)
        implementation(libs.jetbrains.compose.foundation.layout.android)
        implementation(libs.jetbrains.material3.window.size)
        implementation(libs.jetbrains.material3.window.size.android)
    }
    implementation(libs.compose.preview)
    debugImplementation(libs.compose.tooling)

    implementation(libs.compose.activity)

    // MIUIX：界面组件、主题和导航。
    implementation(libs.miuix.ui)
    implementation(libs.miuix.preference)
    implementation(libs.miuix.icons)
    implementation(libs.miuix.blur)
    implementation(libs.miuix.nav)
    implementation(libs.loc.annotation)

    // miuix-nav 自己接管 SavedState 与 ViewModelStore 的 entry 装饰，
    // 因此 navigation3-runtime 与 lifecycle-viewmodel-navigation3 都不再需要。

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso)
    testImplementation(libs.robolectric)
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.ktor.server.test.host)

    implementation(libs.androidx.concurrent.futures)

    remapApi(project(":gkd-hidden-api"))
    implementation(libs.rikka.shizuku.api)
    implementation(libs.rikka.shizuku.provider)
    implementation(project(":gkd-priv-ui"))
    implementation(libs.lsposed.hiddenapibypass)

    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content.negotiation)

    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    implementation(libs.google.accompanist.drawablepainter)

    implementation(libs.kotlinx.serialization.core)
    implementation(libs.kotlinx.serialization.json)
    // https://github.com/Kotlin/kotlinx-atomicfu/issues/145
    implementation(libs.kotlinx.atomicfu)

    implementation(libs.reorderable)
    implementation(libs.morph.compose)

    implementation(libs.androidx.splashscreen)

    implementation(libs.coil.compose)
    implementation(libs.coil.network)
    implementation(libs.coil.gif)
    implementation(libs.telephoto.zoomable)

    implementation(libs.exp4j)

    implementation(libs.toaster)
    implementation(libs.permissions)
    implementation(libs.device)

    implementation(libs.json5)
    compileOnly(libs.codeorigin)

    // compose-webview declares Material but does not use it.
    implementation(libs.kevinnzouWebview) {
        exclude(group = "com.google.android.material", module = "material")
    }
}
