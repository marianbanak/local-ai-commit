package tk.mallumo.localai.buildsystem

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.util.ExecUtil
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.vfs.VirtualFile
import git4idea.repo.GitRepository
import tk.mallumo.localai.git.GitChangesManager
import java.io.File
import java.util.regex.Pattern

enum class BuildSystemType(val displayName: String) {
    AMPER("Amper"),
    GRADLE("Gradle"),
    MAVEN("Maven"),
    NPM("NPM/Node"),
    UNKNOWN("Unknown")
}

data class DetectedModule(
    val name: String,
    val relativePath: String,
    val buildSystem: BuildSystemType,
    val descriptorFile: String,
    val version: String? = null,
    val versionReference: String? = null,
    val isChangedInReleaseRange: Boolean = false
)

data class ProjectBuildStructure(
    val primaryBuildSystem: BuildSystemType,
    val modules: List<DetectedModule>,
    val candidateConfigFiles: Map<String, String>, // relativePath -> fileContent snippet
    val fileTreePaths: List<String>
)

object BuildSystemDetector {
    private val LOG = Logger.getInstance(BuildSystemDetector::class.java)

    fun detect(
        repository: GitRepository,
        gitChangesManager: GitChangesManager,
        changedFilesInRange: Set<String> = emptySet()
    ): ProjectBuildStructure {
        val root = repository.root
        val trackedFiles = gitChangesManager.getTrackedFiles(repository)

        val amperModules = mutableListOf<DetectedModule>()
        val gradleModules = mutableListOf<DetectedModule>()
        val mavenModules = mutableListOf<DetectedModule>()
        val npmModules = mutableListOf<DetectedModule>()
        val candidateConfigFiles = mutableMapOf<String, String>()

        // Pre-parse settings.gradle(.kts) to know which Gradle projects are officially included
        val (includedGradleProjects, settingsContent) = parseSettingsGradle(root, candidateConfigFiles)

        // Find all version catalogs (including those in git submodules or referenced from settings)
        val catalogVersions = findAndParseVersionCatalogs(root, settingsContent, candidateConfigFiles)

        // 1. Scan for Amper (module.yaml, template.yaml)
        for (relPath in trackedFiles) {
            val fileName = relPath.substringAfterLast('/')
            val dirPath = if (relPath.contains('/')) relPath.substringBeforeLast('/') else ""

            if (fileName.equals("module.yaml", ignoreCase = true)) {
                val content = readFileSnippet(root, relPath)
                if (content != null) candidateConfigFiles[relPath] = content
                val (ver, ref) = parseAmperVersion(root, dirPath, content ?: "")
                val moduleName = if (dirPath.isBlank()) root.name else dirPath.substringAfterLast('/')
                val isChanged = isModuleChanged(dirPath, changedFilesInRange)
                amperModules.add(
                    DetectedModule(
                        name = moduleName,
                        relativePath = dirPath,
                        buildSystem = BuildSystemType.AMPER,
                        descriptorFile = relPath,
                        version = ver,
                        versionReference = ref,
                        isChangedInReleaseRange = isChanged
                    )
                )
            } else if (fileName.endsWith(
                    ".yaml",
                    ignoreCase = true
                ) && (fileName.contains("template") || fileName.contains("common"))
            ) {
                val content = readFileSnippet(root, relPath)
                if (content != null) candidateConfigFiles[relPath] = content
            }
        }

        // 2. Scan for Gradle (settings.gradle*, build.gradle*, libs.versions.toml, gradle.properties)
        // Collect all build.gradle candidate files
        val candidateBuildFiles = mutableMapOf<String, String>() // dirPath -> relPath
        for (relPath in trackedFiles) {
            val fileName = relPath.substringAfterLast('/')
            val dirPath = if (relPath.contains('/')) relPath.substringBeforeLast('/') else ""

            if (fileName.startsWith("build.gradle", ignoreCase = true)) {
                // Rule: buildSrc is Gradle internal build-logic, NOT a project module
                if (dirPath == "buildSrc" || dirPath.startsWith("buildSrc/")) {
                    continue
                }
                candidateBuildFiles[dirPath] = relPath
            } else if (fileName.equals("gradle.properties", ignoreCase = true) ||
                fileName.endsWith(".versions.toml", ignoreCase = true) ||
                fileName.startsWith("settings.gradle", ignoreCase = true)
            ) {
                val content = readFileSnippet(root, relPath)
                if (content != null) candidateConfigFiles[relPath] = content
            }
        }

        // Filter and instantiate Gradle modules
        val hasMultiModules = includedGradleProjects.isNotEmpty() || candidateBuildFiles.keys.any { it.isNotBlank() }
        for ((dirPath, relPath) in candidateBuildFiles) {
            // If submodules exist, the root project container is not a standalone module
            if (dirPath.isBlank() && hasMultiModules) {
                continue
            }

            val moduleName = if (dirPath.isBlank()) root.name else dirPath.substringAfterLast('/')

            // If settings.gradle explicitly declared included projects, exclude directories not in settings (e.g. backup/)
            if (includedGradleProjects.isNotEmpty()) {
                val isIncluded = includedGradleProjects.contains(moduleName) ||
                        includedGradleProjects.contains(dirPath) ||
                        includedGradleProjects.contains(dirPath.replace('/', ':')) ||
                        includedGradleProjects.contains(":$moduleName")
                if (!isIncluded) {
                    continue
                }
            }

            val content = readFileSnippet(root, relPath)
            if (content != null) candidateConfigFiles[relPath] = content

            val (ver, ref) = parseGradleVersion(content ?: "", catalogVersions)
            val isChanged = isModuleChanged(dirPath, changedFilesInRange)

            gradleModules.add(
                DetectedModule(
                    name = moduleName,
                    relativePath = dirPath,
                    buildSystem = BuildSystemType.GRADLE,
                    descriptorFile = relPath,
                    version = ver,
                    versionReference = ref,
                    isChangedInReleaseRange = isChanged
                )
            )
        }

        // 3. Scan for Maven (pom.xml)
        for (relPath in trackedFiles) {
            val fileName = relPath.substringAfterLast('/')
            val dirPath = if (relPath.contains('/')) relPath.substringBeforeLast('/') else ""

            if (fileName.equals("pom.xml", ignoreCase = true)) {
                val content = readFileSnippet(root, relPath)
                if (content != null) candidateConfigFiles[relPath] = content
                val ver = parseMavenVersion(content ?: "")
                val moduleName = if (dirPath.isBlank()) root.name else dirPath.substringAfterLast('/')
                val isChanged = isModuleChanged(dirPath, changedFilesInRange)
                mavenModules.add(
                    DetectedModule(
                        name = moduleName,
                        relativePath = dirPath,
                        buildSystem = BuildSystemType.MAVEN,
                        descriptorFile = relPath,
                        version = ver,
                        isChangedInReleaseRange = isChanged
                    )
                )
            }
        }

        // 4. Scan for NPM (package.json)
        for (relPath in trackedFiles) {
            val fileName = relPath.substringAfterLast('/')
            val dirPath = if (relPath.contains('/')) relPath.substringBeforeLast('/') else ""

            if (fileName.equals("package.json", ignoreCase = true) && !relPath.contains("node_modules/")) {
                val content = readFileSnippet(root, relPath)
                if (content != null) candidateConfigFiles[relPath] = content
                val ver = parseNpmVersion(content ?: "")
                val moduleName = if (dirPath.isBlank()) root.name else dirPath.substringAfterLast('/')
                val isChanged = isModuleChanged(dirPath, changedFilesInRange)
                npmModules.add(
                    DetectedModule(
                        name = moduleName,
                        relativePath = dirPath,
                        buildSystem = BuildSystemType.NPM,
                        descriptorFile = relPath,
                        version = ver,
                        isChangedInReleaseRange = isChanged
                    )
                )
            }
        }

        // Determine primary build system and consolidated module list
        val primarySystem = when {
            amperModules.isNotEmpty() -> BuildSystemType.AMPER
            gradleModules.isNotEmpty() -> BuildSystemType.GRADLE
            mavenModules.isNotEmpty() -> BuildSystemType.MAVEN
            npmModules.isNotEmpty() -> BuildSystemType.NPM
            else -> BuildSystemType.UNKNOWN
        }

        val allModules = when (primarySystem) {
            BuildSystemType.AMPER -> amperModules + gradleModules
            BuildSystemType.GRADLE -> gradleModules
            BuildSystemType.MAVEN -> mavenModules
            BuildSystemType.NPM -> npmModules
            BuildSystemType.UNKNOWN -> emptyList()
        }

        // Post-process modules with catalog / properties fallbacks if direct module version was absent
        val enrichedModules = enrichModulesWithCatalogVersions(allModules, candidateConfigFiles)

        return ProjectBuildStructure(
            primaryBuildSystem = primarySystem,
            modules = enrichedModules,
            candidateConfigFiles = candidateConfigFiles,
            fileTreePaths = trackedFiles
        )
    }

    /**
     * Parses settings.gradle or settings.gradle.kts to discover projects declared via include(...)
     * and version catalog references.
     */
    internal fun parseSettingsGradle(
        root: VirtualFile,
        candidateConfigFiles: MutableMap<String, String>
    ): Pair<Set<String>, String?> {
        val settingsVf = root.findChild("settings.gradle.kts") ?: root.findChild("settings.gradle")
        if (settingsVf == null || !settingsVf.exists()) return Pair(emptySet(), null)

        val relPath = settingsVf.name
        val content = readFileSnippet(root, relPath) ?: return Pair(emptySet(), null)
        candidateConfigFiles[relPath] = content

        val included = parseSettingsProjectNames(content)
        return Pair(included, content)
    }

    internal fun parseSettingsProjectNames(content: String): Set<String> {
        val clean = content
            .replace(Regex("""//.*"""), "")
            .replace(Regex("""/\*[\s\S]*?\*/"""), "")

        val included = mutableSetOf<String>()
        // Match include(...) or includeSubmodules(...)
        val callPattern = Pattern.compile("""(?m)(?:include|includeSubmodules)\s*\(([^)]+)\)""")
        val callMatcher = callPattern.matcher(clean)
        while (callMatcher.find()) {
            val args = callMatcher.group(1)
            val strPattern = Pattern.compile("""["']([^"']+)["']""")
            val strMatcher = strPattern.matcher(args)
            while (strMatcher.find()) {
                val raw = strMatcher.group(1).trim().removePrefix(":")
                if (raw.isNotBlank() && !raw.startsWith("$")) {
                    included.add(raw)
                }
            }
        }

        // Match standalone include "name", ':name'
        val standalonePattern = Pattern.compile("""(?m)^\s*include\s+["']([^"']+)["']""")
        val standaloneMatcher = standalonePattern.matcher(clean)
        while (standaloneMatcher.find()) {
            val raw = standaloneMatcher.group(1).trim().removePrefix(":")
            if (raw.isNotBlank() && !raw.startsWith("$")) {
                included.add(raw)
            }
        }

        return included
    }

    /**
     * Scans for version catalogs referenced in settings.gradle(.kts) or located in submodules/directories,
     * parsing [versions] mappings.
     */
    internal fun findAndParseVersionCatalogs(
        root: VirtualFile,
        settingsContent: String?,
        candidateConfigFiles: MutableMap<String, String>
    ): Map<String, Pair<String, String>> {
        val rootDir = File(root.path)
        val catalogFiles = mutableSetOf<File>()

        // 1. Catalogs explicitly mentioned in settings.gradle(.kts) (e.g. "commons-pub/gradle/libs.versions.toml")
        if (!settingsContent.isNullOrBlank()) {
            val p = Pattern.compile("""["']([^"']+\.versions\.toml)["']""")
            val m = p.matcher(settingsContent)
            while (m.find()) {
                val rel = m.group(1).trim()
                val f = File(rootDir, rel)
                if (f.exists()) catalogFiles.add(f)
            }
        }

        // 2. Walk root up to depth 3 to find libs.versions.toml in submodules or gradle/
        try {
            rootDir.walkTopDown()
                .maxDepth(3)
                .onEnter { dir ->
                    val name = dir.name
                    name != ".git" && name != "build" && name != ".gradle" && name != "node_modules" && name != "out"
                }
                .forEach { file ->
                    if (file.isFile && file.name.endsWith(".versions.toml", ignoreCase = true)) {
                        catalogFiles.add(file)
                    }
                }
        } catch (_: Exception) {
        }

        // 3. Parse [versions] from each catalog
        val versionMap = mutableMapOf<String, Pair<String, String>>()
        for (file in catalogFiles) {
            try {
                val rel = file.relativeTo(rootDir).path.replace('\\', '/')
                val text = file.readText(Charsets.UTF_8)
                candidateConfigFiles[rel] = if (text.length > 8000) text.take(8000) + "\n... [truncated]" else text

                val parsed = parseTomlVersions(text)
                for ((normKey, pair) in parsed) {
                    val (origKey, verVal) = pair
                    versionMap[normKey] = Pair(origKey, verVal)
                }
            } catch (_: Exception) {
            }
        }

        return versionMap
    }

    internal fun parseTomlVersions(content: String): Map<String, Pair<String, String>> {
        val result = mutableMapOf<String, Pair<String, String>>()
        var inVersionsBlock = false

        for (line in content.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                inVersionsBlock = trimmed.equals("[versions]", ignoreCase = true)
                continue
            }
            if (inVersionsBlock && trimmed.contains('=') && !trimmed.startsWith("#")) {
                val parts = trimmed.split('=', limit = 2)
                val key = parts[0].trim()
                val value = parts[1].trim().trim('"', '\'')
                if (key.isNotBlank() && value.isNotBlank()) {
                    val normKey = key.filter { it.isLetterOrDigit() }.lowercase()
                    result[normKey] = Pair(key, value)
                    result[key.lowercase()] = Pair(key, value)
                }
            }
        }
        return result
    }

    internal fun isModuleChanged(moduleDirPath: String, changedFiles: Set<String>): Boolean {
        if (changedFiles.isEmpty()) return false
        val cleanDir = moduleDirPath.trim('/', '\\')
        if (cleanDir.isEmpty()) {
            // Root module: changed if root-level files changed
            return changedFiles.any { !it.contains('/') }
        }
        return changedFiles.any { it.startsWith("$cleanDir/") || it == cleanDir }
    }

    private fun readFileSnippet(root: VirtualFile, relPath: String, maxChars: Int = 8000): String? {
        return try {
            val file = root.findFileByRelativePath(relPath) ?: return null
            val text = String(file.contentsToByteArray(), Charsets.UTF_8)
            if (text.length > maxChars) text.take(maxChars) + "\n... [truncated]" else text
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Parses Amper version directly from module.yaml or from referenced templates (via apply:).
     */
    fun parseAmperVersion(root: VirtualFile, moduleDir: String, content: String): Pair<String?, String?> {
        // Direct product version:
        // version: 1.0.0
        val directMatcher = Pattern.compile("""(?m)^\s*version\s*:\s*['"]?([a-zA-Z0-9.\-_+]+)['"]?""").matcher(content)
        if (directMatcher.find()) {
            return Pair(directMatcher.group(1).trim(), null)
        }

        // Check apply template:
        // apply:
        //   - ../template.yaml
        val applyMatcher = Pattern.compile("""(?m)^\s*-\s*([^\s\r\n#]+\.ya?ml)""").matcher(content)
        while (applyMatcher.find()) {
            val templateRef = applyMatcher.group(1).trim().trim('"', '\'')
            val templateFile = resolveRelativeFile(root, moduleDir, templateRef)
            if (templateFile != null && templateFile.exists()) {
                val tContent = templateFile.readText()
                val tMatcher =
                    Pattern.compile("""(?m)^\s*version\s*:\s*['"]?([a-zA-Z0-9.\-_+]+)['"]?""").matcher(tContent)
                if (tMatcher.find()) {
                    return Pair(tMatcher.group(1).trim(), templateRef)
                }
            }
        }

        return Pair(null, null)
    }

    private fun resolveRelativeFile(root: VirtualFile, baseDir: String, relativePath: String): File? {
        val base = if (baseDir.isBlank()) File(root.path) else File(root.path, baseDir)
        val target = File(base, relativePath).canonicalFile
        return if (target.exists()) target else null
    }

    internal fun parseGradleVersion(
        content: String,
        catalogs: Map<String, Pair<String, String>> = emptyMap()
    ): Pair<String?, String?> {
        val keys = listOf("version", "versionCode", "versionName", "packageVersion")
        for (key in keys) {
            // 1. Check version catalog accessor: e.g. version = catalog.versions.server.ads.get()
            //    or versionCode = catalog.versions.device.runtime.get().toInt()
            val pCatalog =
                Pattern.compile("""(?m)^\s*(?:val\s+|var\s+)?$key\s*=\s*(?:[a-zA-Z0-9_]+\.)?versions\.([a-zA-Z0-9_.]+)""")
                    .matcher(content)
            val pCatalogDirect =
                Pattern.compile("""(?m)^\s*(?:val\s+|var\s+)?$key\s*=\s*catalog\.([a-zA-Z0-9_.]+)""").matcher(content)
            val accessor = if (pCatalog.find()) {
                pCatalog.group(1)
            } else if (pCatalogDirect.find()) {
                pCatalogDirect.group(1)
            } else null

            if (accessor != null) {
                val cleanAcc = accessor.substringBefore(".get").trim('.')
                val normAcc = cleanAcc.filter { it.isLetterOrDigit() }.lowercase()
                val catMatch = catalogs[normAcc]
                if (catMatch != null) {
                    return Pair(catMatch.second, "catalog: ${catMatch.first}")
                }
            }

            // 2. Direct string literal: e.g. version = "1.0.0" (skip interpolated strings like "${versionCode}.0")
            val p1 = Pattern.compile("""(?m)^\s*(?:val\s+|var\s+)?$key\s*=\s*["']([^"'\r\n]+)["']""").matcher(content)
            if (p1.find()) {
                val raw = p1.group(1).trim()
                if (!raw.contains('$')) return Pair(raw, null)
            }

            if (key == "version") {
                val p2 = Pattern.compile("""(?m)^\s*version\s+["']([^"'\r\n]+)["']""").matcher(content)
                if (p2.find()) {
                    val raw = p2.group(1).trim()
                    if (!raw.contains('$')) return Pair(raw, null)
                }
            }

            if (key == "versionCode") {
                val pInt = Pattern.compile("""(?m)^\s*(?:val\s+|var\s+)?versionCode\s*=\s*(\d+)\b""").matcher(content)
                if (pInt.find()) return Pair(pInt.group(1).trim(), null)
            }
        }

        return Pair(null, null)
    }

    internal fun parseGradleVersion(content: String): String? = parseGradleVersion(content, emptyMap()).first

    internal fun parseMavenVersion(content: String): String? {
        val matcher = Pattern.compile("""<version>([^<]+)</version>""").matcher(content)
        if (matcher.find()) return matcher.group(1).trim()
        return null
    }

    internal fun parseNpmVersion(content: String): String? {
        val matcher = Pattern.compile(""""version"\s*:\s*"([^"]+)"""").matcher(content)
        if (matcher.find()) return matcher.group(1).trim()
        return null
    }

    /**
     * If modules have no individual version, resolve from gradle.properties or version catalogs.
     */
    internal fun enrichModulesWithCatalogVersions(
        modules: List<DetectedModule>,
        candidateConfigFiles: Map<String, String>
    ): List<DetectedModule> {
        var catalogVersion: String? = null
        var catalogFile: String? = null

        // 1. Check gradle.properties
        for ((path, content) in candidateConfigFiles) {
            if (path.endsWith("gradle.properties", ignoreCase = true)) {
                val m = Pattern.compile("""(?m)^\s*(?:version|appVersion)\s*=\s*['"]?([a-zA-Z0-9.\-_+]+)['"]?""")
                    .matcher(content)
                if (m.find()) {
                    catalogVersion = m.group(1).trim()
                    catalogFile = path
                    break
                }
            }
        }

        // 2. Check libs.versions.toml
        if (catalogVersion == null) {
            for ((path, content) in candidateConfigFiles) {
                if (path.endsWith(".versions.toml", ignoreCase = true)) {
                    val m =
                        Pattern.compile("""(?m)^\s*(?:app|project|appVersion|version|release)\s*=\s*["']([^"'\r\n]+)["']""")
                            .matcher(content)
                    if (m.find()) {
                        catalogVersion = m.group(1).trim()
                        catalogFile = path
                        break
                    }
                }
            }
        }

        if (catalogVersion == null) return modules

        return modules.map { mod ->
            if (mod.version.isNullOrBlank()) {
                mod.copy(version = catalogVersion, versionReference = catalogFile)
            } else {
                mod
            }
        }
    }

    /**
     * Directly queries Gradle runtime via the Gradle wrapper (gradlew) by evaluating the project
     * with an initialization script, returning the exact list of configured projects and runtime versions.
     */
    fun queryGradleViaCli(repository: GitRepository): List<DetectedModule>? {
        val rootFile = File(repository.root.path)
        val isWindows = System.getProperty("os.name")?.lowercase()?.contains("win") == true
        val gradlew = if (isWindows) File(rootFile, "gradlew.bat") else File(rootFile, "gradlew")
        if (!gradlew.exists()) return null

        val tempInit = try {
            File.createTempFile("gradle-mod-query", ".gradle")
        } catch (_: Exception) {
            return null
        }

        try {
            tempInit.writeText(
                """
                allprojects {
                    afterEvaluate { p ->
                        if (p != rootProject) {
                            println "GRADLE_MOD:" + p.name + ":" + (p.version == "unspecified" ? "" : p.version) + ":" + p.projectDir.absolutePath
                        }
                    }
                }
                """.trimIndent()
            )

            val cmd = GeneralCommandLine().apply {
                workDirectory = rootFile
                exePath = gradlew.absolutePath
                addParameters("-q", "-I", tempInit.absolutePath, "help")
            }
            val output = ExecUtil.execAndGetOutput(cmd, 25000)
            if (output.exitCode != 0) {
                LOG.warn("Gradle CLI query failed (code ${output.exitCode}): ${output.stderr}")
                return null
            }

            val result = mutableListOf<DetectedModule>()
            for (line in output.stdoutLines) {
                if (line.startsWith("GRADLE_MOD:")) {
                    val parts = line.removePrefix("GRADLE_MOD:").split(":")
                    if (parts.size >= 3) {
                        val name = parts[0].trim()
                        val ver = parts[1].trim().ifBlank { null }
                        val fullPath = parts.subList(2, parts.size).joinToString(":").trim()
                        val relPath = try {
                            File(fullPath).relativeTo(rootFile).path.replace('\\', '/')
                        } catch (_: Exception) {
                            name
                        }
                        result.add(
                            DetectedModule(
                                name = name,
                                relativePath = relPath,
                                buildSystem = BuildSystemType.GRADLE,
                                descriptorFile = "$relPath/build.gradle.kts",
                                version = ver,
                                versionReference = "gradle runtime"
                            )
                        )
                    }
                }
            }
            return if (result.isNotEmpty()) result else null
        } catch (e: Exception) {
            LOG.warn("Error running gradle CLI query: ${e.message}", e)
            return null
        } finally {
            tempInit.delete()
        }
    }

    /**
     * Builds the formatted # RELEASE header block containing each module whose version
     * is newly introduced or has changed compared to the latest known release commit history.
     */
    fun buildReleaseHeaderBlock(
        modules: List<DetectedModule>,
        previousVersions: Map<String, String>
    ): String {
        val changedOrNew = mutableListOf<Pair<String, String>>()

        for (mod in modules) {
            val currentVer = mod.version?.trim() ?: continue
            if (currentVer.isBlank() || currentVer.equals("unspecified", ignoreCase = true)) {
                continue
            }
            val cleanCurrentVer = currentVer.removePrefix("v").removePrefix("V")

            val normName = mod.name.filter { it.isLetterOrDigit() }.lowercase()
            val normRef = mod.versionReference
                ?.substringAfter(":")
                ?.trim()
                ?.filter { it.isLetterOrDigit() }
                ?.lowercase()

            val prevVer = previousVersions[normName] ?: (normRef?.let { previousVersions[it] })

            if (prevVer == null) {
                // Not found in previous release history -> new module release, include
                changedOrNew.add(Pair(mod.name, cleanCurrentVer))
            } else {
                val cleanPrevVer = prevVer.removePrefix("v").removePrefix("V")
                if (!cleanPrevVer.equals(cleanCurrentVer, ignoreCase = true)) {
                    // Version differs from previous release -> include
                    changedOrNew.add(Pair(mod.name, cleanCurrentVer))
                }
            }
        }

        if (changedOrNew.isEmpty()) return ""

        return buildString {
            appendLine("# RELEASE")
            appendLine()
            for ((name, ver) in changedOrNew) {
                appendLine("$name: v$ver")
            }
        }.trimEnd()
    }
}
