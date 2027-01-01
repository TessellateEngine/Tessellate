import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipInputStream

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.detekt)
  alias(libs.plugins.google.devtools.ksp)
}

val sdkRootDir = sequenceOf(
  System.getenv("ANDROID_SDK_ROOT"),
  System.getenv("ANDROID_HOME")
).filterNotNull().firstOrNull { it.isNotBlank() }?.let(::File)

val detectedNdkVersion: String? = sdkRootDir
  ?.resolve("ndk")
  ?.takeIf { it.isDirectory }
  ?.listFiles()
  ?.filter { it.isDirectory && File(it, "source.properties").isFile }
  ?.map { it.name }
  ?.sortedWith { a, b ->
    val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
    val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
    var cmp = 0
    for (i in 0 until maxOf(pa.size, pb.size)) {
      cmp = (pa.getOrElse(i) { 0 }).compareTo(pb.getOrElse(i) { 0 })
      if (cmp != 0) break
    }
    cmp
  }
  ?.lastOrNull()

val detectedCmakeVersion: String? = sdkRootDir
  ?.resolve("cmake")
  ?.takeIf { it.isDirectory }
  ?.listFiles()
  ?.filter { it.isDirectory && File(it, "bin/cmake").isFile }
  ?.map { it.name }
  ?.firstOrNull { it == "3.22.1" }
  ?: sdkRootDir
    ?.resolve("cmake")
    ?.takeIf { it.isDirectory }
    ?.listFiles()
    ?.filter { it.isDirectory && File(it, "bin/cmake").isFile }
    ?.map { it.name }
    ?.sorted()
    ?.lastOrNull()

val hasNativeOboeToolchain = detectedNdkVersion != null && detectedCmakeVersion != null
if (!hasNativeOboeToolchain) {
  logger.warn(
    "NDK/CMake not found under ANDROID_SDK_ROOT; skipping native Oboe C++ build " +
      "(runtime will honestly fall back to Kotlin AudioTrack)."
  )
}

android {
  namespace = "com.nitrous.tessellate"
  compileSdk { version = release(36) { minorApiLevel = 1 } }
  if (detectedNdkVersion != null) {
    ndkVersion = detectedNdkVersion
  }

  val versionPropsFile = rootProject.file("version.properties")
  val versionProps = Properties().apply {
    if (!versionPropsFile.isFile) {
      throw GradleException("Missing version.properties at ${versionPropsFile.absolutePath}")
    }
    versionPropsFile.inputStream().use { load(it) }
  }
  val vMajor = versionProps.getProperty("major")?.trim()?.toLongOrNull()
    ?: throw GradleException("Invalid or missing 'major' in version.properties")
  val vMinor = versionProps.getProperty("minor")?.trim()?.toLongOrNull()
    ?: throw GradleException("Invalid or missing 'minor' in version.properties")
  val vPatch = versionProps.getProperty("patch")?.trim()?.toLongOrNull()
    ?: throw GradleException("Invalid or missing 'patch' in version.properties")
  val vSuffix = versionProps.getProperty("suffix")?.trim().orEmpty()
  fun fnv1a32(input: String): Long {
    var hash = 0x811c9dc5L
    for (b in input.toByteArray(Charsets.UTF_8)) {
      hash = hash xor (b.toLong() and 0xFFL)
      hash = (hash * 0x01000193L) and 0xFFFFFFFFL
    }
    return hash
  }
  val computedVersionCode = (
    vMajor * 100_000_000L +
      vMinor * 1_000_000L +
      vPatch * 1_000L +
      (fnv1a32(vSuffix) % 3383L) +
      1_000L
    ).toInt()
  val computedVersionName = if (vSuffix.isEmpty()) {
    "$vMajor.$vMinor.$vPatch"
  } else {
    "$vMajor.$vMinor.$vPatch-$vSuffix"
  }

  defaultConfig {
    applicationId = "com.nitrous.tessellate"
    minSdk = 24
    targetSdk = 36
    versionCode = computedVersionCode
    versionName = computedVersionName
    buildConfigField("boolean", "HAS_NATIVE_OBOE", hasNativeOboeToolchain.toString())
    buildConfigField("boolean", "HAS_NATIVE_SIMD", hasNativeOboeToolchain.toString())
    if (hasNativeOboeToolchain) {
      externalNativeBuild {
        cmake {
          arguments("-DANDROID_STL=c++_shared")
        }
      }
    }
  }

  // Do not remove or modify these signingConfigs. They are necessary for building,
  // installing, and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "release"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(
        getDefaultProguardFile("proguard-android-optimize.txt"),
        "proguard-rules.pro"
      )
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    create("unoptimizedRelease") {
      initWith(getByName("release"))
      isMinifyEnabled = false
      isShrinkResources = false
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    buildConfig = true
    prefab = true
  }
  if (hasNativeOboeToolchain) {
    externalNativeBuild {
      cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = detectedCmakeVersion
      }
    }
  }
  testOptions {
    unitTests {
      isIncludeAndroidResources = true
      val isCi = providers.environmentVariable("CI").orNull.equals("true", ignoreCase = true)
      val localRobolectricDir =
        file("/home/appuser/.m2/repository/org/robolectric/android-all-instrumented/16-robolectric-13921718-i7")
      val useLocalOfflineRobolectric = !isCi && localRobolectricDir.isDirectory
      val localRobolectricPath = localRobolectricDir.absolutePath
      all {
        it.maxHeapSize = "2048m"
        it.maxParallelForks = 2
        if (useLocalOfflineRobolectric) {
          it.systemProperty("robolectric.offline", "true")
          it.systemProperty("robolectric.dependency.dir", localRobolectricPath)
        }
      }
    }
  }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

dependencies {
  implementation(project(":core"))
  implementation(project(":luakt"))
  implementation(project(":karmi"))
  implementation(project(":cborealis"))
  implementation(libs.androidx.activity)
  implementation(libs.androidx.core.ktx)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.lz4.java)
  implementation(libs.oboe)

  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)

  "ksp"(project(":karmi-codegen"))
}

abstract class GenerateAstcAssetsTask : DefaultTask() {
  @get:InputDirectory
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val sourceTexturesDir: DirectoryProperty

  /** Format: "<filename>|<blockSize>|<quality>" */
  @get:Input
  abstract val assetSpecs: ListProperty<String>

  @get:Input
  abstract val offlineMode: Property<Boolean>

  @get:Input
  @get:Optional
  abstract val astcencEnvPath: Property<String>

  @get:Internal
  abstract val toolCacheDir: DirectoryProperty

  @get:OutputDirectory
  abstract val outputAssetsDir: DirectoryProperty

  @TaskAction
  fun generate() {
    val srcDir = sourceTexturesDir.get().asFile
    val outTexturesDir = File(outputAssetsDir.get().asFile, "textures")
    outTexturesDir.mkdirs()

    val specs = assetSpecs.get()
    for (spec in specs) {
      val fileName = spec.substringBefore('|')
      val srcFile = File(srcDir, fileName)
      if (!srcFile.exists() || !srcFile.isFile) {
        throw GradleException("Missing required PNG source for ASTC generation: ${srcFile.absolutePath}")
      }
    }

    val astcencBin = resolveOrProvisionAstcenc()
    if (astcencBin == null) {
      logger.warn("astcenc binary unavailable while offline/uncached; skipping .astc generation (PNG fallback remains active).")
      return
    }

    for (spec in specs) {
      val parts = spec.split('|')
      val fileName = parts[0]
      val blockSize = parts[1]
      val quality = parts[2]
      val srcFile = File(srcDir, fileName)
      val outName = fileName.removeSuffix(".png") + ".astc"
      val dstFile = File(outTexturesDir, outName)

      if (dstFile.exists() && dstFile.lastModified() >= srcFile.lastModified() && dstFile.length() > 16) {
        continue
      }

      val process = ProcessBuilder(
        astcencBin.absolutePath,
        "-cl",
        srcFile.absolutePath,
        dstFile.absolutePath,
        blockSize,
        quality,
        "-silent"
      ).redirectErrorStream(true).start()
      val output = process.inputStream.bufferedReader().readText()
      val exit = process.waitFor()
      if (exit != 0 || !dstFile.exists() || dstFile.length() <= 16) {
        dstFile.delete()
        throw GradleException("astcenc failed ($exit) for ${srcFile.name}: $output")
      }
    }
  }

  private fun resolveOrProvisionAstcenc(): File? {
    val envBin = astcencEnvPath.orNull?.takeIf { it.isNotBlank() }?.let(::File)
    if (envBin != null && envBin.exists() && envBin.canExecute()) {
      return envBin
    }

    val osName = System.getProperty("os.name")?.lowercase().orEmpty()
    val archName = System.getProperty("os.arch")?.lowercase().orEmpty()
    if (!osName.contains("linux") || (!archName.contains("amd64") && !archName.contains("x86_64"))) {
      return null
    }

    val cacheRoot = toolCacheDir.get().asFile
    val cachedBin = File(cacheRoot, "bin/astcenc-sse4.1")
    if (cachedBin.exists() && cachedBin.canExecute()) {
      return cachedBin
    }

    if (offlineMode.get()) {
      return null
    }

    return try {
      cacheRoot.mkdirs()
      val zipFile = File(cacheRoot, "astcenc-5.1.0-linux-x64.zip")
      val url = "https://github.com/ARM-software/astc-encoder/releases/download/5.1.0/astcenc-5.1.0-linux-x64.zip"
      URI(url).toURL().openStream().use { input ->
        zipFile.outputStream().use { out -> input.copyTo(out) }
      }
      val digest = MessageDigest.getInstance("SHA-256").digest(zipFile.readBytes())
        .joinToString("") { "%02x".format(it) }
      val expectedSha256 = "a9f61f954f8c6f75675b9b8187454a3b1328c172cb62747715a30937bb8fe7bb"
      if (digest != expectedSha256) {
        zipFile.delete()
        throw GradleException("astcenc checksum mismatch: expected $expectedSha256, got $digest")
      }
      ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
        var entry = zis.nextEntry
        while (entry != null) {
          val target = File(cacheRoot, entry.name)
          if (!target.canonicalPath.startsWith(cacheRoot.canonicalPath + File.separator)) {
            throw GradleException("Unsafe zip entry in astcenc archive: ${entry.name}")
          }
          if (entry.isDirectory) {
            target.mkdirs()
          } else {
            target.parentFile?.mkdirs()
            target.outputStream().use { out -> zis.copyTo(out) }
            target.setExecutable(true)
          }
          zis.closeEntry()
          entry = zis.nextEntry
        }
      }
      zipFile.delete()
      cachedBin.takeIf { it.exists() && it.canExecute() }
    } catch (e: GradleException) {
      throw e
    } catch (t: Throwable) {
      logger.warn("Unable to download astcenc-5.1.0: ${t.message}")
      null
    }
  }
}

val generateAstcAssets = tasks.register<GenerateAstcAssetsTask>("generateAstcAssets") {
  sourceTexturesDir.set(layout.projectDirectory.dir("src/main/assets/textures"))
  assetSpecs.set(
    listOf(
      "UI_gui_widgets.png|4x4|-medium",
      "UI_gui_inventory.png|4x4|-medium",
      "UI_font_ascii.png|4x4|-medium"
    )
  )
  offlineMode.set(gradle.startParameter.isOffline)
  astcencEnvPath.set(providers.environmentVariable("ASTCENC_BIN"))
  toolCacheDir.set(rootProject.layout.projectDirectory.dir(".gradle/astcenc/5.1.0"))
  outputAssetsDir.set(layout.buildDirectory.dir("generated/astcAssets"))
}

androidComponents {
  onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(
      generateAstcAssets,
      GenerateAstcAssetsTask::outputAssetsDir
    )
  }
}

detekt {
  buildUponDefaultConfig = true
  config.setFrom(files("$rootDir/config/detekt/detekt.yml"))
  baseline.set(file("$projectDir/detekt-baseline.xml"))
}


