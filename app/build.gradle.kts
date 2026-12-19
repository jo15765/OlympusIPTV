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
        versionCode = 386
        versionName = "0.3.59"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64")
        }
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
        }
        create("mobile") {
            dimension = "formFactor"
            buildConfigField("String", "FORM_FACTOR", "\"mobile\"")
            buildConfigField("boolean", "IS_TV_BUILD", "false")
            buildConfigField("boolean", "IS_MOBILE_BUILD", "true")
        }
    }

    signingConfigs {
        if (signingValue("keystore").isNotBlank()) {
            create("release") {
                storeFile = file(signingValue("keystore"))
                storePassword = signingValue("storePassword")
                keyAlias = signingValue("alias")
                keyPassword = signingValue("keyPassword")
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
            ndk {
                abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64")
            }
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
        buildPython("C:/Users/chalu/AppData/Local/Programs/Python/Python311/python.exe")
        pip {
            install("streamlink==8.6.3")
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

listOf("tv", "mobile").forEach { flavor ->
    val cap = flavor.replaceFirstChar { it.uppercase() }
    tasks.matching { it.name == "assemble${cap}Release" }.configureEach {
        val releaseName = android.defaultConfig.versionName
        val apkProvider = layout.buildDirectory.file("outputs/apk/$flavor/release/app-$flavor-release.apk")
        val downloadsDir = File(System.getProperty("user.home"), "Downloads")
        doLast {
            val apk = apkProvider.get().asFile
            if (!apk.exists() || releaseName.isNullOrBlank()) return@doLast
            val dest = File(downloadsDir, "olympus-iptv-$flavor-$releaseName.apk")
            apk.copyTo(dest, overwrite = true)
            println("${cap} Release APK: ${dest.absolutePath}")
        }
    }
    tasks.matching { it.name == "assemble${cap}FastRelease" }.configureEach {
        val releaseName = android.defaultConfig.versionName
        val apkProvider = layout.buildDirectory.file("outputs/apk/$flavor/fastRelease/app-$flavor-fastRelease.apk")
        val downloadsDir = File(System.getProperty("user.home"), "Downloads")
        doLast {
            val apk = apkProvider.get().asFile
            if (!apk.exists() || releaseName.isNullOrBlank()) return@doLast
            val dest = File(downloadsDir, "olympus-iptv-$flavor-$releaseName-fast.apk")
            apk.copyTo(dest, overwrite = true)
            println("${cap} Fast Release APK: ${dest.absolutePath}")
        }
    }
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
    implementation(libs.nextlib.media3ext)
    implementation(libs.smbj)
    implementation(libs.bouncycastle)
    testImplementation(libs.junit)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
