import com.android.build.api.variant.HasUnitTest
import com.android.build.api.variant.ResValue
import net.ltgt.gradle.errorprone.ErrorProneOptions
import java.util.Locale
import java.util.Properties

plugins {
  id("quran.android.application")
  alias(libs.plugins.kotlin.parcelize)
  alias(libs.plugins.ksp)
  alias(libs.plugins.errorprone)
  alias(libs.plugins.metro)
  alias(libs.plugins.kover)
  alias(libs.plugins.sqldelight)
}

// whether or not to use Firebase - Firebase is enabled by default, and is only disabled for
// providing apks for open source distribution stores.
//val useFirebase = !project.hasProperty("disableFirebase") &&
//    !project.hasProperty("disableCrashlytics")
val useFirebase = true
val oauthProperties = Properties().apply {
  // Optional local sync config. Android OAuth uses PKCE, so client secrets are intentionally unsupported.
  val oauthPropertiesFile = isolated.rootProject.projectDirectory.file("oauth.properties").asFile
  if (oauthPropertiesFile.exists()) {
    oauthPropertiesFile.inputStream().use(::load)
  }
}

// Release signing, same scheme as the other appcoholic apps. Sources, first hit wins:
// keystore.properties in the project root (gitignored, see keystore.properties.example),
// the legacy STORE_FILE/STORE_PASSWORD/KEY_ALIAS/KEY_PASSWORD keys in local.properties,
// then -PRELEASE_STORE_FILE etc. (app/gradle.properties holds placeholder values under the
// plain names, so those are never read as Gradle properties).
fun loadProperties(name: String) = Properties().apply {
  val propertiesFile = isolated.rootProject.projectDirectory.file(name).asFile
  if (propertiesFile.exists()) {
    propertiesFile.inputStream().use(::load)
  }
}
val keystoreProperties = loadProperties("keystore.properties")
val localProperties = loadProperties("local.properties")

// Rattil: the rewarded ad unit ID comes from admob.properties (gitignored, see
// feature/gpt/build.gradle.kts). A release without a real Rattil ID would ship Google's test ad or
// a placeholder, so the first task of every release build (pre…ReleaseBuild) fails instead, before
// anything is packaged or signed. Debug builds and unit tests don't need the file.
val rewardedAdUnitIdProblem: String? =
  loadProperties("admob.properties").getProperty("rewardedAdUnitId")?.trim().let { id ->
    when {
      id.isNullOrEmpty() -> "admob.properties with rewardedAdUnitId is missing (see admob.properties.example)"
      !Regex("""ca-app-pub-\d{16}/\d{10}""").matches(id) -> "rewardedAdUnitId in admob.properties is not an ad unit ID"
      id.startsWith("ca-app-pub-3940256099942544/") -> "rewardedAdUnitId in admob.properties is Google's test ad unit"
      else -> null
    }
  }
tasks.matching { it.name.startsWith("pre") && it.name.endsWith("ReleaseBuild") }.configureEach {
  val problem = rewardedAdUnitIdProblem
  doFirst {
    if (problem != null) throw GradleException(problem)
  }
}

fun signingValue(key: String, legacyKey: String): String? =
  keystoreProperties.getProperty(key)?.takeIf { it.isNotBlank() }
    ?: localProperties.getProperty(legacyKey)?.takeIf { it.isNotBlank() }
    ?: (findProperty("RELEASE_$legacyKey") as String?)?.takeIf { it.isNotBlank() }

val releaseStoreFile =
  keystoreProperties.getProperty("storeFile")?.takeIf { it.isNotBlank() }?.let { isolated.rootProject.projectDirectory.file(it).asFile }
    // legacy local.properties paths were resolved relative to app/, keep that
    ?: localProperties.getProperty("STORE_FILE")?.takeIf { it.isNotBlank() }?.let { file(it) }
    ?: (findProperty("RELEASE_STORE_FILE") as String?)?.takeIf { it.isNotBlank() }?.let { isolated.rootProject.projectDirectory.file(it).asFile }

// passwordCommand prints the password (e.g. from the system keyring); it only runs when a
// release task was requested, and at most once per build.
val releaseRequested = gradle.startParameter.taskNames.any { it.lowercase().contains("release") }
val commandPassword: String? by lazy {
  val command = keystoreProperties.getProperty("passwordCommand")?.trim()
  if (command.isNullOrEmpty() || !releaseRequested) {
    null
  } else {
    providers.exec { commandLine(command.split(Regex("\\s+"))) }
      .standardOutput.asText.get().trim()
  }
}

fun releasePassword(key: String, legacyKey: String): String? =
  signingValue(key, legacyKey) ?: commandPassword

// only want to apply the Firebase plugin if we're building a release build. moving this to the
// release build type won't work, since debug builds would also implicitly get the plugin.
if (true || (getGradle().startParameter.taskRequests.toString().contains("Release") && useFirebase)) {
  apply(plugin = "com.google.gms.google-services")
  apply(plugin = "com.google.firebase.crashlytics")
}

android {
  namespace = "com.quran.labs.androidquran"

  defaultConfig {
    versionCode = 261208
    versionName = "2.13.0"
    testInstrumentationRunner = "com.quran.labs.androidquran.core.QuranTestRunner"
  }

  buildFeatures.resValues = true

  androidResources {
    // Indonesian is still in instead of id due to https://issuetracker.google.com/issues/36911507
    @Suppress("UnstableApiUsage")
    localeFilters += listOf(
      "ar", "az", "bg", "bn", "bs", "cs", "da", "de", "el", "es", "et", "fa",
      "fi", "fr", "hi", "hr", "hu", "in", "it", "ja", "kk", "ko", "ku", "lt",
      "lv", "ms", "nl", "pl", "ps", "pt", "ro", "ru", "sk", "sl", "sq", "sr",
      "sv", "th", "tr", "ug", "uk", "ur", "uz", "vi", "zh"
    )
  }

  dependenciesInfo {
    // only keep dependency info block for builds with Firebase
    includeInApk = useFirebase
    includeInBundle = useFirebase
  }

  buildFeatures.buildConfig = true

  signingConfigs {
    // no store file on this machine -> no release config; debug builds keep working
    if (releaseStoreFile != null) {
      create("release") {
        storeFile = releaseStoreFile
        storePassword = releasePassword("storePassword", "STORE_PASSWORD")
        keyAlias = signingValue("keyAlias", "KEY_ALIAS")
        keyPassword = releasePassword("keyPassword", "KEY_PASSWORD")
      }
    }
  }

  flavorDimensions += listOf("pageType")
  productFlavors {
    create("madani") {
      applicationId = "com.appcoholic.quran"
    }
  }

  buildTypes {
    create("beta") {
//      isMinifyEnabled = true
//      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard.cfg")
//      signingConfig = signingConfigs.getByName("release")
      versionNameSuffix = "-beta"
      matchingFallbacks += listOf("debug")
      signingConfig = signingConfigs.getByName("debug")
      matchingFallbacks += listOf("debug", "release")
    }

    getByName("debug") {
//      applicationIdSuffix = ".debug"
//      isMinifyEnabled = false
      versionNameSuffix = "-debug"
      matchingFallbacks += "release"
    }

    getByName("release") {
//      isMinifyEnabled = true
//      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard.cfg")
      if (releaseStoreFile != null) {
        signingConfig = signingConfigs.getByName("release")
      }
    }
  }

  testOptions {
    unitTests {
      isIncludeAndroidResources = true
      all {
        it.testLogging {
          events("passed", "skipped", "failed", "standardOut", "standardError")
          showStandardStreams = true
        }
      }
    }
  }

  packaging {
    resources {
      excludes += setOf(
        "META-INF/io.netty.versions.properties",
        "META-INF/INDEX.LIST",
        "META-INF/*.kotlin_module",
        "META-INF/DEPENDENCIES"
      )    }
  }
}

androidComponents {
  onVariants { variant ->
    val applicationId = variant.applicationId.get()
    val unitTestManifestPlaceholders = (variant as? HasUnitTest)?.unitTest?.manifestPlaceholders
    val oauthRedirectScheme = syncProperty(
      name = "QURAN_OAUTH_REDIRECT_SCHEME",
      applicationId = applicationId,
      variantName = variant.name,
      flavorName = variant.flavorName
    ).ifBlank { applicationId }
    val oauthRedirectHost = "callback"

    variant.resValues.put(variant.makeResValueKey("string", "authority"),
      ResValue("$applicationId.data.QuranDataProvider")
    )
    variant.resValues.put(variant.makeResValueKey("string", "file_authority"),
      ResValue("$applicationId.fileprovider")
    )
    variant.resValues.put(variant.makeResValueKey("string", "quran_sync_oauth_redirect_scheme"),
      ResValue(oauthRedirectScheme)
    )
    variant.resValues.put(variant.makeResValueKey("string", "quran_sync_oauth_client_id"),
      ResValue(syncProperty("QURAN_OAUTH_CLIENT_ID", applicationId, variant.name, variant.flavorName))
    )
    variant.resValues.put(variant.makeResValueKey("string", "quran_sync_oauth_issuer_url"),
      ResValue(syncProperty("QURAN_OAUTH_ISSUER_URL", applicationId, variant.name, variant.flavorName))
    )
    variant.resValues.put(variant.makeResValueKey("string", "quran_sync_environment"),
      ResValue(syncProperty("QURAN_SYNC_ENVIRONMENT", applicationId, variant.name, variant.flavorName))
    )
    // Keep these placeholders aligned with QuranSyncConfig.redirectUri.
    mapOf(
      "oidcRedirectScheme" to oauthRedirectScheme,
      "oidcRedirectHost" to oauthRedirectHost,
      "oidcPostLogoutRedirectScheme" to oauthRedirectScheme,
      "oidcPostLogoutRedirectHost" to oauthRedirectHost
    ).forEach { (name, value) ->
      variant.manifestPlaceholders.put(name, value)
      unitTestManifestPlaceholders?.put(name, value)
    }

    if (applicationId.endsWith("debug")) {
      val name = variant.flavorName ?: variant.name
      variant.manifestPlaceholders.put("app_debug_label",
        "Quran ${name.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }}")
      unitTestManifestPlaceholders?.put(
        "app_debug_label",
        "Quran ${name.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }}"
      )
    }
  }
}

fun syncProperty(
  name: String,
  applicationId: String,
  variantName: String,
  flavorName: String?
): String {
  val suffixes = buildList {
    add(applicationId.toPropertySuffix())
    add(variantName.toPropertySuffix())
    flavorName?.let { add(it.toPropertySuffix()) }
  }

  return suffixes
    .asSequence()
    .mapNotNull { suffix -> oauthProperties.getProperty("${name}_$suffix")?.trim() }
    .firstOrNull()
    ?: oauthProperties.getProperty(name)?.trim()
    ?: ""
}

fun String.toPropertySuffix(): String {
  return replace(Regex("[^A-Za-z0-9]"), "_").uppercase(Locale.US)
}

// required so that Errorprone doesn't look at generated files
afterEvaluate {
  tasks.withType<JavaCompile>().configureEach {
    (options as ExtensionAware).extensions.configure<ErrorProneOptions> {
      excludedPaths.set(".*/build/generated/.*")
      disableWarningsInGeneratedCode = true
    }
  }
}

if (File(rootDir, "extras/extras.gradle").exists()) {
  apply(from = File(rootDir, "extras/extras.gradle"))
} else {
  apply(from = "pluggable.gradle")
}

repositories {
  google()
  mavenCentral()
  // Add this if it's not already present
  maven(url = "https://www.jitpack.io")  // Use parentheses and 'url =' for Kotlin DSL
  maven(url = "https://repo.grails.org/grails/core/")
  // Rattil: a project-level repositories block replaces the ones in settings.gradle.kts, so
  // mobile-sync's own repo has to be listed here too (newer releases are not on Maven Central)
  maven("https://quran.github.io/mobile-sync/maven") {
    content { includeGroup("com.quran") }
  }
}

dependencies {
  implementation(project(":common:analytics"))
  implementation(project(":common:audio"))
  implementation(project(":common:bookmark"))
  implementation(project(":common:data"))
  implementation(project(":common:di"))
  implementation(project(":common:download"))
  implementation(project(":common:networking"))
  implementation(project(":common:pages"))
  implementation(project(":common:preference"))
  implementation(project(":common:reading"))
  implementation(project(":common:recitation"))
  implementation(project(":common:search"))
  implementation(project(":common:toolbar"))
  implementation(project(":common:translation"))
  implementation(project(":common:upgrade"))
  implementation(project(":common:ui:core"))

  implementation(project(":feature:audio"))
  implementation(project(":feature:audiobar"))
  implementation(project(":feature:ayahbookmark"))
  implementation(project(":feature:pagetheme"))
  implementation(project(":feature:downloadmanager"))
  implementation(project(":feature:qarilist"))
  implementation(project(":feature:gpt"))
  implementation(project(":feature:sync"))

  // android auto support
  implementation(project(":feature:autoquran"))

  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.kotlinx.coroutines.android)

  implementation(libs.retrofit)
  implementation(libs.converter.moshi)

  implementation(libs.androidx.appcompat)
  implementation(libs.androidx.media)
  implementation(libs.androidx.media3.exoplayer)
  implementation(libs.androidx.media3.session)
  implementation(libs.androidx.localbroadcastmanager)
  implementation(libs.androidx.preference.ktx)
  implementation(libs.androidx.recyclerview)
  implementation(libs.material)
  implementation(libs.androidx.swiperefreshlayout)
  implementation(libs.androidx.window)

  // compose
  implementation(libs.compose.foundation)
  implementation(libs.compose.material3)
  implementation(libs.compose.ui)
  implementation(libs.compose.ui.tooling.preview)
  implementation(libs.compose.ui.tooling)

  // okio
  implementation(libs.okio)

  // rx
  implementation(libs.rxjava)
  implementation(libs.rxandroid)

  // analytics
  debugImplementation(project(":feature:analytics-noop"))
  add("betaImplementation", project(":feature:analytics-noop"))
  if (useFirebase) {
    releaseImplementation(project(":feature:firebase-analytics"))
  } else {
    releaseImplementation(project(":feature:analytics-noop"))
  }

  // workmanager
  implementation(libs.androidx.work.runtime.ktx)

  implementation(libs.okhttp)

  implementation(libs.moshi)
  ksp(libs.moshi.codegen)

  implementation(libs.insetter)
  implementation(libs.timber)
  debugImplementation(libs.leakcanary.android)

  testImplementation(project(":common:test-utils"))
  testImplementation(libs.junit)
  testImplementation(libs.truth)
  testImplementation(libs.okhttp.mockserver)
  testImplementation(libs.junit.ktx)
  testImplementation(libs.robolectric)
  testImplementation(libs.androidx.work.testing)
  testImplementation(libs.espresso.core)
  testImplementation(libs.espresso.intents)
  testImplementation(libs.turbine)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.sqldelight.sqlite.driver)
  testImplementation(libs.sqldelight.primitive.adapters)
  testImplementation(libs.quran.mobile.sync)
  testImplementation(libs.quran.mobile.sync.v2)

  errorprone(libs.errorprone.core)

  // Number Picker
  implementation(libs.number.picker)

  implementation("com.getkeepsafe.taptargetview:taptargetview:1.15.0")
  implementation("com.google.android.play:review:2.0.2")
  implementation("com.android.billingclient:billing:9.1.0")
  implementation("com.google.android.gms:play-services-ads:25.5.0")

  implementation("com.unity3d.ads:unity-ads:4.21.0")
  implementation("com.google.ads.mediation:unity:4.21.0.0")
  implementation("com.google.ads.mediation:facebook:6.22.1.0")
  implementation("com.google.ads.mediation:inmobi:11.5.1.0")

  implementation("com.google.android.ump:user-messaging-platform:4.0.0")

  implementation(platform(libs.firebase.bom))
  implementation("com.google.firebase:firebase-config")
  // already in the APK through :feature:gpt; the fork's ad and billing events log directly
  implementation("com.google.firebase:firebase-analytics")

}

// Kover coverage configuration
kover {
  reports {
    filters {
      excludes {
        // Exclude generated code (patterns target DI-generated classes only)
        classes(
          "*_Factory",
          "*_Factory\$*",
          "*_MembersInjector",
          "*_Module",
          "*_Module\$*",
          "*Module_*",
          "*Binding*",
          "*_Impl",
          "*_Impl\$*",
          "*.BuildConfig",
          "*.databinding.*",
          "*.R",
          "*.R\$*",
          "*Hilt*",
          "*_HiltModules*",
          "*_ComponentTreeDeps*",
          "*_Provide*Factory*"
        )
        packages(
          "*.di.*",
          "*.generated.*",
          "dagger.hilt.*",
          "hilt_aggregated_deps.*"
        )
        annotatedBy(
          "dagger.*",
          "javax.inject.*",
          "androidx.compose.ui.tooling.preview.Preview"
        )
      }
    }
  }
}
