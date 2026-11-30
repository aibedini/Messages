import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// EveChat push (FCM) is opt-in per build: drop the Firebase project's google-services.json into
// app/ (or app/src/<buildType>/) to enable it. Without it the app builds unchanged and EveChat
// keeps its WebSocket + periodic sync delivery.
val googleServicesConfigured = listOf("google-services.json", "src/debug/google-services.json", "src/release/google-services.json")
    .any { file(it).exists() }
if (googleServicesConfigured) {
    apply(plugin = "com.google.gms.google-services")
}

android {
    namespace = "com.autonomousone.messages"
    compileSdk = 36

    signingConfigs {
        create("release") {
            // Prefer environment variables (CI); fall back to a gitignored
            // keystore.properties file for local release builds.
            val props = Properties()
            val propsFile = rootProject.file("keystore.properties")
            if (propsFile.exists()) {
                propsFile.inputStream().use { props.load(it) }
            }
            val keystoreFile = System.getenv("KEYSTORE_FILE") ?: props.getProperty("storeFile")
            if (!keystoreFile.isNullOrBlank()) {
                storeFile = file(keystoreFile)
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: props.getProperty("storePassword")
                keyAlias = System.getenv("KEY_ALIAS") ?: props.getProperty("keyAlias")
                keyPassword = System.getenv("KEY_PASSWORD") ?: props.getProperty("keyPassword")
            }
        }
    }

    defaultConfig {
        applicationId = "com.autonomousone.messages"
        minSdk = 26
        targetSdk = 36

        // v3.11.19: remember the active Home tab/category across navigation — patch release
        // (177 / 3.11.19 follows 176 / 3.11.18).
        versionCode = 184
        versionName = "3.11.26"


        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // GMweb server address.
        //
        // v3.4.6 (SSOT): there is deliberately NO production default. The server origin is USER
        // CONFIGURATION, stored in preferences (gmweb_server_origin), and every GMweb route —
        // control plane and pull bridge alike — is derived from it. A domain or IP compiled
        // into the APK is what let the pull bridge and the control plane point at two different
        // servers with nothing in the UI saying so.
        //
        // The build property remains only as a DEV/TEST convenience (e.g. a local server in a
        // debug build). It must be empty in a release build; an empty value means the app ships
        // with no server configured, which is the honest default.
        //
        // DEPRECATED: server address is user configuration — see GmwebServerProfile.
        val backendUrl = project.findProperty("GATEWAY_BACKEND_URL")?.toString().orEmpty()
        buildConfigField("String", "GATEWAY_BACKEND_URL", "\"$backendUrl\"")
        // Single source of truth for the app version.
        buildConfigField("String", "APP_VERSION", "\"$versionName\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val props = Properties()
            val propsFile = rootProject.file("keystore.properties")
            if (propsFile.exists()) {
                propsFile.inputStream().use { props.load(it) }
            }
            val keystoreAvailable = System.getenv("KEYSTORE_FILE") != null ||
                    props.getProperty("storeFile")?.isNotBlank() == true
            if (keystoreAvailable) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            // The CI "debug-apk" artifact is debug-signed, and a release APK can never be installed
            // over it (Android reports the unhelpful "App not installed"). The suffix makes the two
            // distinguishable in Settings → Apps without a PC or adb.
            versionNameSuffix = "-debug"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets {
        getByName("test").resources.srcDir(rootProject.file("protocol"))
        getByName("androidTest").assets.srcDir(rootProject.file("protocol"))
        getByName("androidTest").assets.srcDir(project.file("schemas"))
    }

    testOptions {
        // Let JVM unit tests call android.util.Log etc. as harmless no-ops.
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

// Export Room schemas to app/schemas/ so future versions can ship real
// Migrations instead of destructive wipes (see docs/room-migration-strategy.md).
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation("com.google.crypto.tink:tink-android:1.18.0")
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    testImplementation(libs.junit)
    // Real org.json for JVM unit tests: android.jar ships a stub whose methods
    // return defaults under returnDefaultValues, which breaks JSON round-trips
    // (GatewayEventFactoryTest). Runtime still uses the platform's own class.
    testImplementation("org.json:json:20240303")
    // Real in-memory SQLite for the send_segments ledger tests: the ledger
    // contract (immutable submittedAt, targeted callback UPDATE, convergent
    // race handling) is SQL behaviour and must be tested as SQL, not mocked.
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
    // kotlinx-coroutines-test for JVM unit tests. It was androidTest-only, which
    // meant any unit test using runTest/advanceTimeBy could not compile at all
    // (the test source set is the one that actually runs in CI here).
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    // STAGE-4 JVM tests: a real TLS WebSocket server, generated in-process. It exercises the
    // upgrade, ping/pong, pinning and fallback paths without any Android device or GMweb server.
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    androidTestImplementation("androidx.room:room-testing:2.8.4")
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.9.3")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.biometric:biometric:1.1.0")
    // ADR-007: QR scanning for linked-device pairing (ML Kit barcode, on-device).
    implementation("com.google.mlkit:barcode-scanning:17.2.0")
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
    // MMS stack (Fossify fork of klinker android-smsmms): PushReceiver +
    // TransactionService download/parse incoming MMS into Telephony.Mms.
    // VENDORED: JitPack (its only remote publication) has repeated outages
    // that fail CI resolution, so the .aar is committed under app/libs.
    // The three runtime deps below are exactly what the published POM
    // (org.fossify:mmslib:1.0.0) declared — file deps carry no metadata.
    implementation(files("libs/mmslib-1.0.0.aar"))
    implementation(libs.klinker.logger)
    implementation(libs.okhttp.legacy)
    implementation(libs.okhttp.urlconnection)
    // Stage 4: pin the okhttp3 4.x that Coil already brings in, because the gateway
    // WebSocket (SocketWakeSource) now uses it directly. Scoped to that one transport;
    // no HttpURLConnection call site moves here (STAGE-3 Part B §3).
    implementation(libs.okhttp3)
    // Room: local read-SSOT for the UI (phase 2 architecture).
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.room.paging)
    ksp(libs.androidx.room.compiler)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)
}
