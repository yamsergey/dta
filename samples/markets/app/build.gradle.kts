plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
}

android {
  namespace = "io.yamsergey.dta.demo.markets"
  compileSdk = 37
  defaultConfig {
    applicationId = "io.yamsergey.dta.demo.markets"
    minSdk = 28
    targetSdk = 36
    versionCode = 1
    versionName = providers.gradleProperty("dtaVersion").get()
  }
  buildTypes {
    release {
      isMinifyEnabled = false
      signingConfig = signingConfigs.getByName("debug")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  buildFeatures { compose = true }
  testOptions { unitTests.isReturnDefaultValues = true }
}


dependencies {
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.foundation)
  implementation(libs.androidx.compose.material3)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.okhttp)

  // DTA, debug builds only: the sidekick (capture) and the sidecar (the on-device UI, "Markets · DTA").
  val dtaVersion = providers.gradleProperty("dtaVersion").get()
  // Composable names and File.kt:line in DTA's Layout come from Compose tooling data (debug only).
  debugImplementation(libs.androidx.compose.ui.tooling)
  debugImplementation("io.github.yamsergey:dta-sidekick:$dtaVersion")
  debugImplementation("io.github.yamsergey:dta-sidecar:$dtaVersion")

  testImplementation(kotlin("test-junit"))
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
}
