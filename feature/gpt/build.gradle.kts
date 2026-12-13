import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_1_8)
    }
}

// Rattil: ad unit IDs that stay out of this public repo (admob.properties in the project root,
// gitignored, see admob.properties.example). The old rewarded ID from strings.xml was used by a
// foreign client. Debug builds always get Google's test ad; assembling or bundling a release
// without the file fails, so no release ships test ads.
val admobProperties = Properties().apply {
    val file = isolated.rootProject.projectDirectory.file("admob.properties").asFile
    if (file.exists()) file.inputStream().use(::load)
}
val rewardedAdUnitId: String? = admobProperties.getProperty("rewardedAdUnitId")?.trim()?.takeIf { it.isNotEmpty() }
val shipsRelease = gradle.startParameter.taskNames.any {
    val task = it.lowercase()
    task.contains("release") && (task.contains("assemble") || task.contains("bundle"))
}
if (rewardedAdUnitId == null && shipsRelease) {
    throw GradleException("admob.properties with rewardedAdUnitId is missing (see admob.properties.example)")
}
// Google's sample rewarded unit: always serves test ads
val testRewardedAdUnitId = "ca-app-pub-3940256099942544/5224354917"

android {
    namespace = "com.appcoholic.gpt"
    compileSdk = 37

    buildFeatures {
        buildConfig = true
        resValues = true
    }
    defaultConfig {
        minSdk = 26
        // debug builds always show test ads, so test devices never count as real traffic
        resValue("string", "admob_rewarded_id", testRewardedAdUnitId)

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            resValue("string", "admob_rewarded_id", rewardedAdUnitId ?: testRewardedAdUnitId)
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    packaging {
        resources {
            excludes += "META-INF/io.netty.versions.properties"
            excludes += "META-INF/INDEX.LIST"
        }
    }
}

repositories {
  google()
  mavenCentral()
  // Add this if it's not already present
  maven(url = "https://www.jitpack.io")  // Use parentheses and 'url =' for Kotlin DSL
  maven(url = "https://repo.grails.org/grails/core/")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
//    implementation(project(":app"))
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.espresso.core)


    implementation("com.github.stfalcon-studio:Chatkit:0.4.1")

    implementation("io.noties.markwon:core:4.6.2")

    implementation("com.android.billingclient:billing:9.1.0")

    implementation("com.google.android.gms:play-services-ads:25.5.0")

    implementation("com.unity3d.ads:unity-ads:4.21.0")
    implementation("com.google.ads.mediation:unity:4.21.0.0")
    implementation("com.google.ads.mediation:facebook:6.22.1.0")

    implementation(platform(libs.firebase.bom))
    implementation("com.google.firebase:firebase-analytics")
    implementation("com.google.firebase:firebase-firestore")
    implementation("com.google.firebase:firebase-crashlytics")
    implementation("com.google.firebase:firebase-config")
    // QuranGPT backend (Cloud Function with the OpenAI key), see QuranGptBackend
    implementation("com.google.firebase:firebase-functions")
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-appcheck-playintegrity")
    debugImplementation("com.google.firebase:firebase-appcheck-debug")

    implementation("com.google.android.play:review:2.0.2")

    // UMP for consent management
    implementation("com.google.android.ump:user-messaging-platform:4.0.0")
}
