package com.nitrous.tessellate

import com.nitrous.tessellate.karmi.Moshi
import com.nitrous.tessellate.karmi.kotlin.reflect.KotlinJsonAdapterFactory
import com.nitrous.tessellate.karmi.simd.KarmiByteScannerDispatch
import com.nitrous.tessellate.modding.ModManifestParser
import com.nitrous.tessellate.registry.BlockDefinitionJson
import com.nitrous.tessellate.registry.CborRegistryCache
import com.nitrous.tessellate.registry.RegistryCacheSnapshot
import com.nitrous.tessellate.settings.GameSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * TDD-035.8 — The Great Dependency War verification suite (§7 Gemini gotchas).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tdd0358SuiteTest {

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(6) {
            if (File(dir, "settings.gradle.kts").exists() && File(dir, "deps").isDirectory) return dir
            dir = dir.parentFile ?: return dir
        }
        return dir
    }

    @Test
    fun zeroForbiddenUpstreamImportsInDeps() {
        val root = repoRoot()
        val forbidden = listOf("com.squareup.", "import okio.", "co.nstant.in.")
        val violations = mutableListOf<String>()
        for (sub in listOf("karmi", "karmi-codegen", "cborealis")) {
            val srcDir = File(root, "deps/$sub/src/main")
            assertTrue("Missing $srcDir", srcDir.isDirectory)
            srcDir.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.forEach { f ->
                val text = f.readText()
                for (bad in forbidden) {
                    if (text.contains(bad)) violations.add("${f.relativeTo(root)} contains '$bad'")
                }
            }
        }
        assertTrue("Forbidden upstream refs in deps/: $violations", violations.isEmpty())
    }

    @Test
    fun zeroOrgJsonImportsInGameCoreAndApp() {
        val root = repoRoot()
        val violations = mutableListOf<String>()
        for (sub in listOf("game/core/src/main", "game/app/src/main")) {
            val srcDir = File(root, sub)
            assertTrue("Missing $srcDir", srcDir.isDirectory)
            srcDir.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.forEach { f ->
                f.readLines().forEachIndexed { idx, line ->
                    val trimmed = line.trim()
                    if (!trimmed.startsWith("//") && !trimmed.startsWith("*") && trimmed.contains("org.json.")) {
                        violations.add("${f.relativeTo(root)}:${idx + 1}: $trimmed")
                    }
                }
            }
        }
        assertTrue("Unexpected org.json references: $violations", violations.isEmpty())
    }

    @Test
    fun dependencyPruneAndGoogleTreatyEnforcedInCatalog() {
        val root = repoRoot()
        val toml = File(root, "gradle/libs.versions.toml").readText()
        val removed = listOf(
            "firebase-",
            "androidx-room-",
            "androidx-camera-",
            "retrofit",
            "logging-interceptor",
            "accompanist",
            "androidx-espresso",
            "androidx-test-runner",
            "luaj-jse",
            "com.squareup.moshi",
            "com.squareup.okio",
            "co.nstant.in",
            "androidx-lifecycle-runtime-ktx",
            "androidx-datastore-preferences"
        )
        for (entry in removed) {
            assertFalse("Removed dependency still present in libs.versions.toml: $entry", toml.contains(entry))
        }
        // Google Treaty: Identity stack retained
        assertTrue(toml.contains("androidx.credentials"))
        assertTrue(toml.contains("googleid"))
        assertTrue(toml.contains("play-services-location"))
    }

    @Test
    fun forkLicensesNoticesAndReadmesExist() {
        val root = repoRoot()
        assertTrue("Root LICENSE missing", File(root, "LICENSE").isFile)
        for (fork in listOf("karmi", "karmi-codegen", "cborealis")) {
            val dir = File(root, "deps/$fork")
            assertTrue("Missing LICENSE in $fork", File(dir, "LICENSE").isFile)
            assertTrue("Missing NOTICE in $fork", File(dir, "NOTICE").isFile)
            val readme = File(dir, "README.md")
            assertTrue("Missing README.md in $fork", readme.isFile)
            val text = readme.readText()
            assertTrue("README missing AGPL fork notice in $fork", text.contains("AGPL-3.0-only"))
            assertTrue("README missing Apache-2.0 note in $fork", text.contains("Apache-2.0"))
        }
        assertTrue("Missing README.md in deps/luakt", File(root, "deps/luakt/README.md").isFile)
    }

    @Test
    fun generatedAdaptersMatchReflectionFallbackOnGameSettingsAndBlockDef() {
        // KSP-generated adapter path (default Moshi)
        val genMoshi = Moshi.Builder().build()
        val genSettingsAdapter = genMoshi.adapter(GameSettings::class.java)
        val genBlockAdapter = genMoshi.adapter(BlockDefinitionJson::class.java)

        // Force reflection adapter directly for parity check
        val reflFactory = KotlinJsonAdapterFactory()
        @Suppress("UNCHECKED_CAST")
        val reflSettingsAdapter = reflFactory.create(GameSettings::class.java, emptySet(), genMoshi)!! as com.nitrous.tessellate.karmi.JsonAdapter<GameSettings>
        @Suppress("UNCHECKED_CAST")
        val reflBlockAdapter = reflFactory.create(BlockDefinitionJson::class.java, emptySet(), genMoshi)!! as com.nitrous.tessellate.karmi.JsonAdapter<BlockDefinitionJson>

        val original = GameSettings(renderDistance = 12, enableSimd = true, smoothLightingEnabled = false)
        val json = genSettingsAdapter.toJson(original)
        val fromGen = genSettingsAdapter.fromJson(json)
        val fromRefl = reflSettingsAdapter.fromJson(json)
        assertEquals(original, fromGen)
        assertEquals(fromGen, fromRefl)

        // Unknown fields + missing defaults + nulls
        val sparseJson = """{"renderDistance":6,"unknownFutureFlag":999}"""
        assertEquals(genSettingsAdapter.fromJson(sparseJson), reflSettingsAdapter.fromJson(sparseJson))

        val blockJson = """{"id":"tessellate:stone","display_name":"Stone","hardness":1.5,"extra_ignored":true}"""
        assertEquals(genBlockAdapter.fromJson(blockJson), reflBlockAdapter.fromJson(blockJson))
        // Verify KSP-generated adapter class actually exists on classpath
        val genCls = Class.forName("com.nitrous.tessellate.settings.GameSettingsJsonAdapter")
        assertNotNull(genCls)
    }

    @Test
    fun modManifestParserLivesInCoreAndParsesValidManifest() {
        val root = repoRoot()
        assertTrue(File(root, "game/core/src/main/java/com/nitrous/tessellate/modding/ModManifestParser.kt").isFile)
        val parsed = ModManifestParser.parse(
            """
            id: test_mod
            name: Test Mod
            version: 1.0.0
            author: Tessellate
            """.trimIndent()
        )
        assertEquals("test_mod", parsed.id)
        assertEquals("Test Mod", parsed.name)
    }

    @Test
    fun cborRegistryCacheRoundTripsWithCborealis() {
        val tmp = File.createTempFile("tess_cbor_test", ".cbor")
        try {
            val snapshot = RegistryCacheSnapshot(
                sourceHash = "abc123",
                attributes = emptyList(),
                materials = emptyList(),
                blocks = emptyList(),
                items = emptyList(),
                recipes = emptyList(),
                commands = emptyList(),
                worldGenPasses = emptyList(),
                structoids = emptyList()
            )
            assertTrue(CborRegistryCache.writeCacheAtomic(tmp, snapshot))
            val decoded = CborRegistryCache.readCache(tmp)
            assertNotNull(decoded)
            assertEquals("abc123", decoded!!.sourceHash)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun karmiSimdScannerFallsBackSafelyWhenNativeUnavailable() {
        KarmiByteScannerDispatch.resetStats()
        KarmiByteScannerDispatch.nativeEnabled = false
        val idx = KarmiByteScannerDispatch.skipWhitespace("    abc".toByteArray(), 0, 7)
        assertEquals(4, idx)
        assertEquals(0L, KarmiByteScannerDispatch.nativeDispatchCount)
    }
}
