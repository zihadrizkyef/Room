import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

// Rilis dibuat CI dari tag "v<N>": N = versionCode. Lokal default 1.
val appVersionCode = (findProperty("versionCode") as String?)?.toInt() ?: 1

// versionName semver untuk ditampilkan ke pengguna (mis. 2.13.0). Tag rilis tetap "v<N>" demi HP lama:
// Updater mengurai tag dengan removePrefix("v"), jadi format tag tidak boleh diubah.
val appVersionName = Properties()
    .apply { rootProject.file("version.properties").inputStream().use { load(it) } }
    .getProperty("versionName")

// Alamat + kunci unggah log (Worker Cloudflare R2, lihat server/). Kunci tertanam di APK yang beredar,
// jadi dianggap diketahui orang: Worker hanya bisa menulis, tidak bisa membaca atau menghapus.
// Tanpa env (build lokal) keduanya kosong → tombol unggah berganti jadi "Bagikan" biasa.
fun buildConfigString(name: String): String {
    val value = (System.getenv(name) ?: "").replace("\\", "\\\\").replace("\"", "\\\"")
    return "\"$value\""
}

android {
    namespace = "com.zihad.room"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.zihad.room"
        minSdk = 26
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        buildConfigField("String", "LOG_URL", buildConfigString("ROOM_LOG_URL"))
        buildConfigField("String", "LOG_KEY", buildConfigString("ROOM_LOG_KEY"))
    }
    // Semua HP harus memakai kunci yang sama supaya update bisa menimpa. Kunci rilis dari env (CI);
    // tanpa env, build lokal memakai kunci debug seperti biasa.
    signingConfigs {
        create("release") {
            val path = System.getenv("ROOM_KEYSTORE")
            if (path != null) {
                storeFile = file(path)
                storePassword = System.getenv("ROOM_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ROOM_KEY_ALIAS")
                keyPassword = System.getenv("ROOM_KEYSTORE_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (System.getenv("ROOM_KEYSTORE") != null) signingConfigs.getByName("release")
                else signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
}
