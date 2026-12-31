import java.io.FileOutputStream
import java.util.Properties
import java.util.zip.GZIPOutputStream

plugins {
    alias(libs.plugins.android.application)
    id("com.chaquo.python")
}

fun localProperty(name: String): String = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}.getProperty(name).orEmpty().trim()
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")
    .replace("\n", "")
    .replace("\r", "")

val watchmodeKey = localProperty("watchmode.apiKey")
val opensubtitlesKey = localProperty("opensubtitles.apiKey")
val mailgunKey = localProperty("mailgun.apiKey")
val mailgunDomain = localProperty("mailgun.domain")
val mailgunFrom = localProperty("mailgun.fromEmail")
val tmdbKey = localProperty("tmdb.apiKey")
val omdbKey = localProperty("omdb.apiKey")
val portalCloudUrl = localProperty("portal.cloudUrl").ifBlank {
    "https://stream-me-service-api.getjohnathan.com"
}
val portalApiKey = localProperty("portal.apiKey")

val googleDriveClientId = localProperty("googleDrive.clientId")
val oneDriveClientId = localProperty("oneDrive.clientId")

fun signingValue(key: String): String {
    val file = File(System.getProperty("user.home"), "olympus-iptv-signing.txt")
    if (!file.exists()) return ""
    return file.readLines()
        .firstOrNull { it.substringBefore("=").trim() == key }
        ?.substringAfter("=", "")
        ?.trim()
        .orEmpty()
}

android {
    namespace = "com.olympus.iptv"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "com.olympus.iptv"
        minSdk = 24
        targetSdk = 35
        versionCode = 404
        versionName = "0.3.77"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "WATCHMODE_API_KEY", "\"$watchmodeKey\"")
        buildConfigField("String", "OPENSUBTITLES_API_KEY", "\"$opensubtitlesKey\"")
        buildConfigField("String", "MAILGUN_API_KEY", "\"$mailgunKey\"")
        buildConfigField("String", "MAILGUN_DOMAIN", "\"$mailgunDomain\"")
        buildConfigField("String", "MAILGUN_FROM_EMAIL", "\"$mailgunFrom\"")
        buildConfigField("String", "TMDB_API_KEY", "\"$tmdbKey\"")
        buildConfigField("String", "OMDB_API_KEY", "\"$omdbKey\"")
        buildConfigField("String", "PORTAL_CLOUD_URL", "\"$portalCloudUrl\"")
        buildConfigField("String", "PORTAL_API_KEY", "\"$portalApiKey\"")
        buildConfigField("String", "GOOGLE_DRIVE_CLIENT_ID", "\"$googleDriveClientId\"")
        buildConfigField("String", "ONEDRIVE_CLIENT_ID", "\"$oneDriveClientId\"")
    }

    flavorDimensions += "formFactor"
    productFlavors {
        create("tv") {
            dimension = "formFactor"
            buildConfigField("String", "FORM_FACTOR", "\"tv\"")
            buildConfigField("boolean", "IS_TV_BUILD", "true")
            buildConfigField("boolean", "IS_MOBILE_BUILD", "false")
            ndk {
                abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64")
            }
        }
        create("mobile") {
            dimension = "formFactor"
            buildConfigField("String", "FORM_FACTOR", "\"mobile\"")
            buildConfigField("boolean", "IS_TV_BUILD", "false")
            buildConfigField("boolean", "IS_MOBILE_BUILD", "true")
            ndk {
                abiFilters += "arm64-v8a"
            }
        }
    }

    signingConfigs {
        if (signingValue("keystore").isNotBlank()) {
            create("release") {
                storeFile = file(signingValue("keystore"))
                storePassword = signingValue("storePassword")
                keyAlias = signingValue("alias")
                keyPassword = signingValue("keyPassword")
                // AGP still drops v1 when minSdk >= 24. Shield/Fire TV installers
                // often reject that v2-only APK as "App not installed".
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            signingConfigs.findByName("release")?.let { signingConfig = it }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        create("fastRelease") {
            initWith(getByName("release"))
            isMinifyEnabled = false
            isShrinkResources = false
            matchingFallbacks += listOf("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    lint {
        checkReleaseBuilds = false
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf(
                "**/portal/data/**",
                "**/store.json",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.version",
                "META-INF/maven/**",
                "META-INF/proguard/**",
                "META-INF/com.android.tools/**",
                "org/bouncycastle/x509/CertPathReviewerMessages*.properties"
            )
        }
    }

    androidResources {
        localeFilters += listOf("en")
        ignoreAssetsPattern = "!.svn:!.git:.*:!CVS:!thumbs.db:!picasa.ini:!*.scc:*~:!store.json"
    }

    sourceSets.getByName("main").assets.directories.add(
        project.layout.buildDirectory.get().asFile.resolve("generated/dashboardAssets").path
    )
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

chaquopy {
    defaultConfig {
        version = "3.11"
        buildPython(
            localProperty("chaquopy.buildPython").ifBlank {
                "C:/Users/chalu/AppData/Local/Programs/Python/Python311/python.exe"
            }
        )
        pip {
            install("streamlink==8.7.0")
        }
    }
}

tasks.register("assertNoPortalDataInAssets") {
    dependsOn("syncPortalToAssets")
    group = "verification"
    description = "Fails if portal/data or store.json appears under app assets."
    val assetsDir = layout.projectDirectory.dir("src/main/assets")
    inputs.dir(assetsDir)
    doLast {
        val assets = assetsDir.asFile
        if (!assets.exists()) return@doLast
        val hits = assets.walkTopDown()
            .filter { it.isFile }
            .filter {
                it.name.equals("store.json", ignoreCase = true) ||
                    it.invariantSeparatorsPath.contains("/portal/data/")
            }
            .map { it.path }
            .toList()
        if (hits.isNotEmpty()) {
            error("Do not package portal data into assets: ${hits.joinToString()}")
        }
    }
}

val syncPortalToAssets = tasks.register("syncPortalToAssets") {
    group = "build"
    description = "Sync portal/public/index.html into app assets so standalone and embedded dashboards never diverge."
    val srcHtml = rootProject.layout.projectDirectory.file("portal/public/index.html")
    val dstHtml = layout.projectDirectory.file("src/main/assets/dashboard/index.html")
    inputs.file(srcHtml)
    outputs.file(dstHtml)
    onlyIf { srcHtml.asFile.exists() }
    doLast {
        dstHtml.asFile.parentFile.mkdirs()
        srcHtml.asFile.copyTo(dstHtml.asFile, overwrite = true)
    }
}

val gzipDashboardHtml = tasks.register("gzipDashboardHtml") {
    dependsOn(syncPortalToAssets)
    group = "build"
    description = "Pre-compress the web portal so the TV does not gzip it on each request."
    val html = layout.projectDirectory.file("src/main/assets/dashboard/index.html")
    val outDir = layout.buildDirectory.dir("generated/dashboardAssets/dashboard")
    inputs.file(html)
    outputs.dir(outDir)
    doLast {
        val destDir = outDir.get().asFile
        destDir.mkdirs()
        GZIPOutputStream(FileOutputStream(destDir.resolve("portal-page.pack"))).use { gzip ->
            html.asFile.inputStream().use { it.copyTo(gzip) }
        }
    }
}

fun sdkBuildToolsDir(): File? {
    val sdkDir = localProperty("sdk.dir").ifBlank {
        System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT").orEmpty()
    }
    if (sdkDir.isBlank()) return null
    val buildTools = File(sdkDir, "build-tools")
    return buildTools.listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }
}

fun runApksigner(apksigner: File, args: List<String>, extraEnv: Map<String, String> = emptyMap()) {
    val process = ProcessBuilder(listOf(apksigner.absolutePath) + args)
        .redirectErrorStream(true)
        .apply { extraEnv.forEach { (key, value) -> environment()[key] = value } }
        .start()
    val output = process.inputStream.bufferedReader().readText()
    val code = process.waitFor()
    if (code != 0) error("apksigner failed ($code): $output")
}

fun resignReleaseApkWithV1(apk: File) {
    if (!apk.exists()) return
    val keystore = signingValue("keystore")
    if (keystore.isBlank()) return
    val buildTools = sdkBuildToolsDir() ?: error("Android build-tools not found; cannot add v1 signing")
    val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    val apksigner = File(buildTools, if (windows) "apksigner.bat" else "apksigner")
    if (!apksigner.exists()) error("apksigner not found at ${apksigner.absolutePath}")
    // minSdk 24 makes AGP omit JAR/v1 signatures. Force v1+v2+v3 so Shield can install.
    runApksigner(
        apksigner,
        listOf(
            "sign",
            "--ks", keystore,
            "--ks-pass", "env:OLYMPUS_KS_PASS",
            "--ks-key-alias", signingValue("alias"),
            "--key-pass", "env:OLYMPUS_KEY_PASS",
            "--min-sdk-version", "21",
            "--v1-signing-enabled", "true",
            "--v2-signing-enabled", "true",
            "--v3-signing-enabled", "true",
            apk.absolutePath
        ),
        mapOf(
            "OLYMPUS_KS_PASS" to signingValue("storePassword"),
            "OLYMPUS_KEY_PASS" to signingValue("keyPassword")
        )
    )
    runApksigner(
        apksigner,
        listOf("verify", "--min-sdk-version", "21", apk.absolutePath)
    )
}

listOf("tv", "mobile").forEach { flavor ->
    val cap = flavor.replaceFirstChar { it.uppercase() }
    val resignRelease = tasks.register("resign${cap}ReleaseV1") {
        val releaseName = android.defaultConfig.versionName
        val apkProvider = layout.buildDirectory.file("outputs/apk/$flavor/release/app-$flavor-release.apk")
        val downloadsDir = File(System.getProperty("user.home"), "Downloads")
        notCompatibleWithConfigurationCache("Re-signs the release APK with the local keystore")
        outputs.upToDateWhen { false }
        doLast {
            val apk = apkProvider.get().asFile
            if (!apk.exists() || releaseName.isNullOrBlank()) return@doLast
            resignReleaseApkWithV1(apk)
            val dest = File(downloadsDir, "olympus-iptv-$flavor-$releaseName.apk")
            apk.copyTo(dest, overwrite = true)
            println("${cap} Release APK: ${dest.absolutePath}")
        }
    }
    val resignFast = tasks.register("resign${cap}FastReleaseV1") {
        val releaseName = android.defaultConfig.versionName
        val apkProvider = layout.buildDirectory.file("outputs/apk/$flavor/fastRelease/app-$flavor-fastRelease.apk")
        val downloadsDir = File(System.getProperty("user.home"), "Downloads")
        notCompatibleWithConfigurationCache("Re-signs the fast release APK with the local keystore")
        outputs.upToDateWhen { false }
        doLast {
            val apk = apkProvider.get().asFile
            if (!apk.exists() || releaseName.isNullOrBlank()) return@doLast
            resignReleaseApkWithV1(apk)
            val dest = File(downloadsDir, "olympus-iptv-$flavor-$releaseName-fast.apk")
            apk.copyTo(dest, overwrite = true)
            println("${cap} Fast Release APK: ${dest.absolutePath}")
        }
    }
    tasks.matching { it.name == "assemble${cap}Release" }.configureEach {
        finalizedBy(resignRelease)
    }
    tasks.matching { it.name == "assemble${cap}FastRelease" }.configureEach {
        finalizedBy(resignFast)
    }
    resignRelease.configure { dependsOn("package${cap}Release") }
    resignFast.configure { dependsOn("package${cap}FastRelease") }
}

tasks.named("preBuild").configure {
    dependsOn("assertNoPortalDataInAssets")
    dependsOn(gzipDashboardHtml)
}

tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("Assets")) {
        dependsOn(syncPortalToAssets)
        dependsOn(gzipDashboardHtml)
    }
    if (name.startsWith("lint") || name.startsWith("generate") && name.endsWith("Assets")) {
        mustRunAfter(syncPortalToAssets)
    }
}

val startPortal = tasks.register<Exec>("startPortal") {
    group = "application"
    description = "Start the home dashboard when port 8443 is not already open."
    workingDir = rootProject.layout.projectDirectory.dir("portal").asFile
    commandLine("cmd", "/c", "start-portal.cmd")
    isIgnoreExitValue = true
}

tasks.configureEach {
    if (name == "installDebug") {
        dependsOn(startPortal)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.material)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.exoplayer.dash)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.play.services.cast.framework)
    implementation(libs.androidx.mediarouter)
    implementation(libs.okhttp)
    implementation(libs.gson)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.coil)
    implementation(libs.coil.network.okhttp)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.libvlc)
    implementation(libs.nextlib.media3ext) {
        exclude(group = "androidx.media3")
    }
    implementation(libs.smbj)
    implementation(libs.bouncycastle)
    // Mobile release uses the same runtime set. These stay on the mobile flavor
    // so the phone APK keeps playback, Cast, Streamlink, VLC, and FFmpeg.
    add("mobileImplementation", libs.androidx.core.ktx)
    add("mobileImplementation", libs.androidx.appcompat)
    add("mobileImplementation", libs.androidx.constraintlayout)
    add("mobileImplementation", libs.androidx.recyclerview)
    add("mobileImplementation", libs.androidx.swiperefreshlayout)
    add("mobileImplementation", libs.androidx.lifecycle.runtime.ktx)
    add("mobileImplementation", libs.androidx.lifecycle.viewmodel.ktx)
    add("mobileImplementation", libs.androidx.datastore.preferences)
    add("mobileImplementation", libs.material)
    add("mobileImplementation", libs.media3.exoplayer)
    add("mobileImplementation", libs.media3.ui)
    add("mobileImplementation", libs.media3.exoplayer.hls)
    add("mobileImplementation", libs.media3.exoplayer.dash)
    add("mobileImplementation", libs.media3.datasource.okhttp)
    add("mobileImplementation", libs.play.services.cast.framework)
    add("mobileImplementation", libs.androidx.mediarouter)
    add("mobileImplementation", libs.okhttp)
    add("mobileImplementation", libs.gson)
    add("mobileImplementation", libs.kotlinx.coroutines.android)
    add("mobileImplementation", libs.coil)
    add("mobileImplementation", libs.coil.network.okhttp)
    add("mobileImplementation", libs.androidx.profileinstaller)
    add("mobileImplementation", libs.libvlc)
    add("mobileImplementation", libs.nextlib.media3ext)
    add("mobileImplementation", libs.smbj)
    add("mobileImplementation", libs.bouncycastle)
    testImplementation(libs.junit)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
