package tk.mallumo.localai.buildsystem

import org.junit.Assert.*
import org.junit.Test

class BuildSystemDetectorTest {

    @Test
    fun testParseGradleVersionDirect() {
        val buildKts = """
            plugins {
                kotlin("jvm") version "2.0.0"
            }
            version = "1.4.2"
            group = "tk.mallumo"
        """.trimIndent()
        val ver = BuildSystemDetector.parseGradleVersion(buildKts)
        assertEquals("1.4.2", ver)
    }

    @Test
    fun testParseGradleVersionGroovy() {
        val buildGroovy = """
            group 'org.example'
            version '2.5.0-SNAPSHOT'
        """.trimIndent()
        val ver = BuildSystemDetector.parseGradleVersion(buildGroovy)
        assertEquals("2.5.0-SNAPSHOT", ver)
    }

    @Test
    fun testParseMavenVersion() {
        val pom = """
            <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.example</groupId>
                <artifactId>my-app</artifactId>
                <version>3.1.0</version>
            </project>
        """.trimIndent()
        val ver = BuildSystemDetector.parseMavenVersion(pom)
        assertEquals("3.1.0", ver)
    }

    @Test
    fun testParseNpmVersion() {
        val pkgJson = """
            {
              "name": "my-frontend",
              "version": "0.9.5",
              "scripts": {}
            }
        """.trimIndent()
        val ver = BuildSystemDetector.parseNpmVersion(pkgJson)
        assertEquals("0.9.5", ver)
    }

    @Test
    fun testEnrichModulesWithCatalogVersions() {
        val modules = listOf(
            DetectedModule(
                name = "core",
                relativePath = "core",
                buildSystem = BuildSystemType.GRADLE,
                descriptorFile = "core/build.gradle.kts",
                version = null
            ),
            DetectedModule(
                name = "api",
                relativePath = "api",
                buildSystem = BuildSystemType.GRADLE,
                descriptorFile = "api/build.gradle.kts",
                version = "1.0.0" // already set
            )
        )

        val candidateFiles = mapOf(
            "gradle.properties" to "version=2.1.0\norg.gradle.jvmargs=-Xmx2048m"
        )

        val enriched = BuildSystemDetector.enrichModulesWithCatalogVersions(modules, candidateFiles)
        assertEquals(2, enriched.size)
        assertEquals("2.1.0", enriched[0].version)
        assertEquals("gradle.properties", enriched[0].versionReference)
        assertEquals("1.0.0", enriched[1].version)
    }

    @Test
    fun testEnrichModulesWithTomlCatalog() {
        val modules = listOf(
            DetectedModule(
                name = "shared",
                relativePath = "shared",
                buildSystem = BuildSystemType.GRADLE,
                descriptorFile = "shared/build.gradle.kts",
                version = null
            )
        )

        val candidateFiles = mapOf(
            "gradle/libs.versions.toml" to """
                [versions]
                appVersion = "3.4.1"
                kotlin = "2.0.0"
            """.trimIndent()
        )

        val enriched = BuildSystemDetector.enrichModulesWithCatalogVersions(modules, candidateFiles)
        assertEquals("3.4.1", enriched[0].version)
        assertEquals("gradle/libs.versions.toml", enriched[0].versionReference)
    }

    @Test
    fun testIsModuleChanged() {
        val changedFiles = setOf(
            "app/src/main/kotlin/Main.kt",
            "README.md"
        )

        assertTrue(BuildSystemDetector.isModuleChanged("app", changedFiles))
        assertFalse(BuildSystemDetector.isModuleChanged("core", changedFiles))
        assertTrue(BuildSystemDetector.isModuleChanged("", changedFiles)) // root module contains README.md
    }

    @Test
    fun testParseSettingsProjectNames() {
        val settings = """
            rootProject.name = "my-app"
            // include("commented-out")
            include("server-ads")
            include(
                "www-ads",
                "www-portal"
            )
            fun includeSubmodules(vararg module: String) {
                include(module.map { ":${'$'}it" })
            }
            includeSubmodules("common-tools", "shared-msg")
        """.trimIndent()

        val projects = BuildSystemDetector.parseSettingsProjectNames(settings)
        assertTrue(projects.contains("server-ads"))
        assertTrue(projects.contains("www-ads"))
        assertTrue(projects.contains("www-portal"))
        assertTrue(projects.contains("common-tools"))
        assertTrue(projects.contains("shared-msg"))
        assertFalse(projects.contains("commented-out"))
        assertFalse(projects.contains("\$it"))
    }

    @Test
    fun testParseTomlVersions() {
        val toml = """
            [versions]
            server_ads = "14"
            www_ads_portal = "24"
            [libraries]
            lib = "org:1.0"
        """.trimIndent()

        val map = BuildSystemDetector.parseTomlVersions(toml)
        assertEquals("14", map["serverads"]?.second)
        assertEquals("server_ads", map["serverads"]?.first)
        assertEquals("24", map["wwwadsportal"]?.second)
    }

    @Test
    fun testParseGradleVersionCatalogAccessor() {
        val buildScript = """
            plugins {
                alias(catalog.plugins.kotlin.jvm)
            }
            version = catalog.versions.server.ads.get()
        """.trimIndent()

        val catalogs = mapOf(
            "serverads" to Pair("server_ads", "14")
        )

        val (ver, ref) = BuildSystemDetector.parseGradleVersion(buildScript, catalogs)
        assertEquals("14", ver)
        assertEquals("catalog: server_ads", ref)
    }

    @Test
    fun testBuildReleaseHeaderBlock_OnlyChangedOrNewModules() {
        val modules = listOf(
            DetectedModule(
                name = "moduleA",
                relativePath = "moduleA",
                buildSystem = BuildSystemType.GRADLE,
                descriptorFile = "moduleA/build.gradle.kts",
                version = "1.0.0"
            ),
            DetectedModule(
                name = "moduleB",
                relativePath = "moduleB",
                buildSystem = BuildSystemType.GRADLE,
                descriptorFile = "moduleB/build.gradle.kts",
                version = "2.0.0"
            ),
            DetectedModule(
                name = "moduleC",
                relativePath = "moduleC",
                buildSystem = BuildSystemType.AMPER,
                descriptorFile = "moduleC/module.yaml",
                version = "1.5.0"
            ),
            DetectedModule(
                name = "moduleD",
                relativePath = "moduleD",
                buildSystem = BuildSystemType.GRADLE,
                descriptorFile = "moduleD/build.gradle.kts",
                version = "unspecified"
            )
        )

        val previousVersions = mapOf(
            "modulea" to "0.9.0", // changed from 0.9.0 -> 1.0.0
            "moduleb" to "2.0.0"  // unchanged (2.0.0 == 2.0.0)
            // moduleC not present in previous history
        )

        val header = BuildSystemDetector.buildReleaseHeaderBlock(modules, previousVersions)
        val expected = """
            # RELEASE

            moduleA: v1.0.0
            moduleC: v1.5.0
        """.trimIndent()

        assertEquals(expected, header)
    }

    @Test
    fun testBuildReleaseHeaderBlock_AllUnchangedReturnsEmpty() {
        val modules = listOf(
            DetectedModule(
                name = "moduleA",
                relativePath = "moduleA",
                buildSystem = BuildSystemType.GRADLE,
                descriptorFile = "moduleA/build.gradle.kts",
                version = "v1.0.0"
            )
        )

        val previousVersions = mapOf(
            "modulea" to "1.0.0"
        )

        val header = BuildSystemDetector.buildReleaseHeaderBlock(modules, previousVersions)
        assertEquals("", header)
    }

    @Test
    fun testParseGradleVersionCodeFromCatalogWithToInt() {
        val buildKts = """
            android {
                compileSdk {
                    version = release(catalog.versions.android.sdk.compile.get().toInt())
                }
                defaultConfig {
                    versionCode = catalog.versions.device.runtime.get().toInt()
                    versionName = "${'$'}{versionCode}.0"
                }
            }
            compose.desktop {
                application {
                    nativeDistributions {
                        packageVersion = "1.${'$'}{catalog.versions.device.runtime.get()}"
                    }
                }
            }
        """.trimIndent()

        val catalogs = BuildSystemDetector.parseTomlVersions(
            """
            [versions]
            android_sdk_compile = "36"
            device_runtime = "18"
        """.trimIndent()
        )

        val (ver, ref) = BuildSystemDetector.parseGradleVersion(buildKts, catalogs)
        assertEquals("18", ver)
        assertEquals("catalog: device_runtime", ref)
    }

    @Test
    fun testParseGradleVersionCodeIntLiteral() {
        val buildKts = """
            android {
                defaultConfig {
                    versionCode = 42
                    versionName = "1.0"
                }
            }
        """.trimIndent()
        val (ver, ref) = BuildSystemDetector.parseGradleVersion(buildKts, emptyMap())
        assertEquals("42", ver)
        assertNull(ref)
    }
}
