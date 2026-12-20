// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
  alias(libs.plugins.android.application) apply false
  alias(libs.plugins.kotlin.jvm) apply false
  alias(libs.plugins.google.devtools.ksp) apply false
  alias(libs.plugins.detekt) apply false
}

// Apply Detekt consistently to every module; the workflow selects Kotlin-bearing modules.
subprojects {
  apply(plugin = "dev.detekt")
}
