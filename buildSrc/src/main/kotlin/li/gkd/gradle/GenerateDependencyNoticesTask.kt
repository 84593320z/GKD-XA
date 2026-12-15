package li.gkd.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

internal data class DependencyLicenseDocument(
    val path: String,
    val contents: ByteArray,
    val isLicenseText: Boolean,
)

internal enum class DependencyNoticeScanStatus(val description: String) {
    COMPLETE("complete"),
    ARTIFACT_SIZE_LIMIT("artifact size limit exceeded"),
    ENTRY_SIZE_LIMIT("archive entry size limit exceeded"),
    ENTRY_COUNT_LIMIT("archive entry count limit exceeded"),
    EXPANDED_SIZE_LIMIT("aggregate expanded-byte limit exceeded"),
    NESTED_DEPTH_LIMIT("nested archive depth limit exceeded"),
    UNREADABLE_DOCUMENT("non-text or unsupported license/notice encoding"),
    MALFORMED_ARCHIVE("archive structure was malformed"),
    READ_ERROR("archive could not be read"),
}

internal data class DependencyNoticeScanResult(
    val documents: List<DependencyLicenseDocument>,
    val status: DependencyNoticeScanStatus,
) {
    val isComplete: Boolean
        get() = status == DependencyNoticeScanStatus.COMPLETE
}

internal data class DependencyNoticeArchiveLimits(
    val maxArtifactBytes: Long = 64L * 1024 * 1024,
    val maxEntryBytes: Long = 16L * 1024 * 1024,
    val maxArchiveEntries: Int = 20_000,
    val maxExpandedBytes: Long = 128L * 1024 * 1024,
) {
    init {
        require(maxArtifactBytes >= 0L)
        require(maxEntryBytes >= 0L)
        require(maxArchiveEntries >= 0)
        require(maxExpandedBytes >= 0L)
    }
}

internal data class DependencyPomLicense(
    val name: String,
    val url: String,
    val distribution: String,
    val comments: String,
)

internal data class DependencyPomMetadata(
    val licenses: List<DependencyPomLicense>,
    val note: String? = null,
)

/** Builds a deterministic per-artifact record from license and notice files shipped in archives. */
internal object DependencyNoticeCatalog {
    private val attributionPrefixes = listOf("license", "licence", "notice", "copying", "copyright")
    private val licenseTextPrefixes = listOf("license", "licence", "copying")
    private const val MAX_NESTED_ARCHIVE_DEPTH = 4

    private class ArchiveLimitExceeded(val status: DependencyNoticeScanStatus) : RuntimeException()

    private class ArchiveBudget(val limits: DependencyNoticeArchiveLimits) {
        var entryCount = 0
            private set
        var expandedBytes = 0L
            private set
        val remainingExpandedBytes: Long
            get() = limits.maxExpandedBytes - expandedBytes

        fun recordEntry() {
            if (entryCount >= limits.maxArchiveEntries) throw ArchiveLimitExceeded(DependencyNoticeScanStatus.ENTRY_COUNT_LIMIT)
            entryCount += 1
        }

        fun recordExpandedBytes(count: Long) {
            if (count > remainingExpandedBytes) throw ArchiveLimitExceeded(DependencyNoticeScanStatus.EXPANDED_SIZE_LIMIT)
            expandedBytes += count
        }
    }

    private fun readBounded(
        input: java.io.InputStream,
        limit: Long,
        exceededStatus: DependencyNoticeScanStatus,
    ): ByteArray {
        val output = ByteArrayOutputStream(minOf(limit, 8 * 1024L).toInt())
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val remaining = limit - output.size().toLong()
            val requested = if (remaining >= buffer.size) buffer.size else (remaining + 1).toInt()
            val count = input.read(buffer, 0, requested)
            if (count < 0) break
            if (count.toLong() > remaining) throw ArchiveLimitExceeded(exceededStatus)
            if (count == 0) continue
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    fun needsPomMetadata(scan: DependencyNoticeScanResult): Boolean =
        !scan.isComplete || scan.documents.none { it.isLicenseText }

    fun render(
        artifacts: List<Pair<String, File>>,
        pomMetadata: Map<String, DependencyPomMetadata?>,
        scanResults: Map<String, DependencyNoticeScanResult> = artifacts.associate { (_, artifact) ->
            artifact.absolutePath to extractDocuments(artifact)
        },
    ): ByteArray {
        val output = ByteArrayOutputStream()
        fun line(value: String = "") {
            output.write(value.toByteArray(Charsets.UTF_8))
            output.write('\n'.code)
        }

        line("Third-party runtime dependency license and notice documents")
        line()
        line("Each section identifies a resolved Maven artifact. Original archive paths are retained.")
        line("Where an artifact ships no license or notice text, its POM declaration is shown when available and the missing text is flagged.")
        line()

        artifacts.sortedBy { it.first }.forEach { (coordinate, artifact) ->
            line("===== " + coordinate + " =====")
            val scan = scanResults[artifact.absolutePath] ?: extractDocuments(artifact)
            val documents = scan.documents
            val hasLicenseText = documents.any { it.isLicenseText }
            documents.sortedBy { it.path.lowercase(Locale.ROOT) }.forEach { document ->
                line("--- " + document.path + " ---")
                output.write(document.contents)
                if (document.contents.lastOrNull() != '\n'.code.toByte()) output.write('\n'.code)
            }
            if (!scan.isComplete) {
                line("WARNING: Archive scan is incomplete (" + scan.status.description + "); listed documents may not be exhaustive.")
            }
            if (!hasLicenseText) {
                if (scan.isComplete && documents.isEmpty()) {
                    line("No LICENSE or LICENCE text was found inside this artifact.")
                } else if (scan.isComplete) {
                    line("No LICENSE or LICENCE text was found inside this artifact; NOTICE/COPYRIGHT documents do not substitute for license text.")
                } else {
                    line("No LICENSE or LICENCE text was found among the entries scanned before extraction stopped.")
                }
            }
            if (!hasLicenseText || !scan.isComplete) {
                val metadata = pomMetadata[coordinate]
                if (metadata == null) {
                    line("UNKNOWN: No readable published POM license metadata was available; verify the upstream license and required attribution before redistribution.")
                } else if (metadata.licenses.isEmpty()) {
                    line("UNKNOWN: The published POM contains no license declarations; verify the upstream license and required attribution before redistribution.")
                } else {
                    line("Published POM license metadata (declarations only):")
                    metadata.licenses.forEach { license ->
                        line("- Name: " + license.name.ifBlank { "(not declared)" })
                        if (license.url.isNotBlank()) line("  URL: " + license.url)
                        if (license.distribution.isNotBlank()) line("  Distribution: " + license.distribution)
                        if (license.comments.isNotBlank()) line("  Comments: " + license.comments)
                    }
                }
                if (!hasLicenseText) {
                    if (scan.isComplete) {
                        line("UNKNOWN: No distributable license text was found in the archive; verify the text and any required copyright notices upstream.")
                    } else {
                        line("UNKNOWN: The incomplete archive scan prevents confirming whether distributable license text is present.")
                    }
                }
                metadata?.note?.let { line(it) }
            }
            line()
        }
        return output.toByteArray()
    }

    fun extractDocuments(
        artifact: File,
        limits: DependencyNoticeArchiveLimits = DependencyNoticeArchiveLimits(),
    ): DependencyNoticeScanResult {
        if (artifact.extension.lowercase(Locale.ROOT) !in setOf("aar", "jar", "zip")) {
            return DependencyNoticeScanResult(emptyList(), DependencyNoticeScanStatus.COMPLETE)
        }
        if (artifact.length() > limits.maxArtifactBytes) {
            return DependencyNoticeScanResult(emptyList(), DependencyNoticeScanStatus.ARTIFACT_SIZE_LIMIT)
        }
        val bytes = try {
            artifact.inputStream().use { input ->
                readBounded(input, limits.maxArtifactBytes, DependencyNoticeScanStatus.ARTIFACT_SIZE_LIMIT)
            }
        } catch (failure: ArchiveLimitExceeded) {
            return DependencyNoticeScanResult(emptyList(), failure.status)
        } catch (_: IOException) {
            return DependencyNoticeScanResult(emptyList(), DependencyNoticeScanStatus.READ_ERROR)
        }
        val documents = mutableListOf<DependencyLicenseDocument>()
        val status = try {
            readArchive(artifact.name, bytes, depth = 0, budget = ArchiveBudget(limits), documents = documents)
                ?: DependencyNoticeScanStatus.COMPLETE
        } catch (failure: ArchiveLimitExceeded) {
            failure.status
        }
        return DependencyNoticeScanResult(documents, status)
    }

    fun parsePomMetadata(file: File): DependencyPomMetadata? {
        return try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isXIncludeAware = false
                isExpandEntityReferences = false
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            }
            val project = factory.newDocumentBuilder().parse(file).documentElement
            if ((project.localName ?: project.tagName.substringAfter(':')) != "project") {
                null
            } else {
                val licenses = project.directChildren("licenses")
                    .flatMap { it.directChildren("license") }
                    .map { license ->
                        fun childText(name: String): String = license.directChildren(name)
                            .firstOrNull()?.textContent?.trim().orEmpty()
                        DependencyPomLicense(
                            name = childText("name"),
                            url = childText("url"),
                            distribution = childText("distribution"),
                            comments = childText("comments"),
                        )
                    }
                DependencyPomMetadata(licenses)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun Element.directChildren(name: String): List<Element> {
        val children = childNodes
        return (0 until children.length).mapNotNull { children.item(it) as? Element }.filter { child ->
            (child.localName ?: child.tagName.substringAfter(':')) == name
        }
    }

    private fun readArchive(
        archivePath: String,
        bytes: ByteArray,
        depth: Int,
        budget: ArchiveBudget,
        documents: MutableList<DependencyLicenseDocument>,
    ): DependencyNoticeScanStatus? {
        if (depth > MAX_NESTED_ARCHIVE_DEPTH) return DependencyNoticeScanStatus.NESTED_DEPTH_LIMIT
        var incompleteStatus: DependencyNoticeScanStatus? = null
        var scannedEntryCount = 0
        val observedEntries = mutableMapOf<Triple<String, Long, Long>, Int>()
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    budget.recordEntry()
                    scannedEntryCount += 1
                    val remainingExpandedBytes = budget.remainingExpandedBytes
                    val entryLimit = minOf(budget.limits.maxEntryBytes, remainingExpandedBytes)
                    val exceededStatus = if (remainingExpandedBytes < budget.limits.maxEntryBytes) {
                        DependencyNoticeScanStatus.EXPANDED_SIZE_LIMIT
                    } else {
                        DependencyNoticeScanStatus.ENTRY_SIZE_LIMIT
                    }
                    val entryBytes = readBounded(zip, entryLimit, exceededStatus)
                    budget.recordExpandedBytes(entryBytes.size.toLong())
                    val crc = CRC32().apply { update(entryBytes) }.value
                    val fingerprint = Triple(entry.name, crc, entryBytes.size.toLong())
                    observedEntries[fingerprint] = (observedEntries[fingerprint] ?: 0) + 1
                    if (!entry.isDirectory) {
                        val path = archivePath + "!/" + entry.name
                        if (entry.name.endsWith(".jar", ignoreCase = true)) {
                            if (depth < MAX_NESTED_ARCHIVE_DEPTH) {
                                val nestedStatus = readArchive(path, entryBytes, depth + 1, budget, documents)
                                if (incompleteStatus == null) incompleteStatus = nestedStatus
                            } else if (incompleteStatus == null) {
                                incompleteStatus = DependencyNoticeScanStatus.NESTED_DEPTH_LIMIT
                            }
                        } else if (isAttributionDocument(entry.name) && entryBytes.isNotEmpty()) {
                            if (isReadableText(entryBytes)) {
                                documents.add(DependencyLicenseDocument(path, entryBytes, isLicenseText(entry.name)))
                            } else if (incompleteStatus == null) {
                                // Keep looking for readable siblings and require the POM fallback.
                                incompleteStatus = DependencyNoticeScanStatus.UNREADABLE_DOCUMENT
                            }
                        }
                    }
                    zip.closeEntry()
                }
            }
        } catch (_: ZipException) {
            return DependencyNoticeScanStatus.MALFORMED_ARCHIVE
        } catch (_: IOException) {
            return DependencyNoticeScanStatus.READ_ERROR
        }

        val validationFile = try {
            File.createTempFile("gkd-dependency-notice-", ".zip")
        } catch (_: IOException) {
            return DependencyNoticeScanStatus.READ_ERROR
        }
        try {
            validationFile.writeBytes(bytes)
            val centralMetadataMatches = ZipFile(validationFile).use { archive ->
                val centralEntries = mutableMapOf<Triple<String, Long, Long>, Int>()
                val entries = archive.entries()
                var centralEntryCount = 0
                var matches = true
                while (entries.hasMoreElements()) {
                    if (centralEntryCount >= scannedEntryCount) {
                        matches = false
                        break
                    }
                    val entry = entries.nextElement()
                    centralEntryCount += 1
                    val fingerprint = Triple(entry.name, entry.crc, entry.size)
                    centralEntries[fingerprint] = (centralEntries[fingerprint] ?: 0) + 1
                }
                matches && centralEntryCount == scannedEntryCount && centralEntries == observedEntries
            }
            if (!centralMetadataMatches) return DependencyNoticeScanStatus.MALFORMED_ARCHIVE
        } catch (_: ZipException) {
            return DependencyNoticeScanStatus.MALFORMED_ARCHIVE
        } catch (_: IOException) {
            return DependencyNoticeScanStatus.READ_ERROR
        } finally {
            if (!validationFile.delete()) validationFile.deleteOnExit()
        }
        return incompleteStatus
    }

    private fun isReadableText(bytes: ByteArray): Boolean = try {
        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
        text.any { !it.isWhitespace() && it != '\uFEFF' } &&
            text.none { it.isISOControl() && it !in "\t\n\r\u000C" }
    } catch (_: CharacterCodingException) {
        false
    }

    private fun normalizedDocumentName(path: String): String {
        var name = path.substringAfterLast('/').substringAfterLast('\\').lowercase(Locale.ROOT)
        val thirdPartyPrefixes = listOf("third-party-", "third_party_", "third party ")
        thirdPartyPrefixes.firstOrNull { prefix -> name.startsWith(prefix) }?.let { prefix -> name = name.removePrefix(prefix) }
        return name
    }

    private fun isAttributionDocument(path: String): Boolean =
        attributionPrefixes.any { prefix -> matchesDocumentPrefix(normalizedDocumentName(path), prefix) }

    private fun isLicenseText(path: String): Boolean =
        licenseTextPrefixes.any { prefix -> matchesDocumentPrefix(normalizedDocumentName(path), prefix) }

    private fun matchesDocumentPrefix(name: String, prefix: String): Boolean {
        val candidates = if (prefix in setOf("license", "licence", "notice", "copyright")) {
            listOf(prefix, prefix + "s")
        } else {
            listOf(prefix)
        }
        return candidates.any { candidate ->
            name == candidate || name.startsWith(candidate + ".") || name.startsWith(candidate + "-") ||
                name.startsWith(candidate + "_") || name.startsWith(candidate + " ") ||
                (candidate == "copying" && name.startsWith(candidate) && name.getOrNull(candidate.length)?.isDigit() == true)
        }
    }
}

@DisableCachingByDefault(because = "Resolves POM metadata only for runtime artifacts without bundled license documents")
abstract class GenerateDependencyNoticesTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val artifacts: ConfigurableFileCollection

    /** Maps resolved artifact file paths to their external Maven coordinates. */
    @get:Input
    abstract val dependencyCoordinates: MapProperty<String, String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    init {
        notCompatibleWithConfigurationCache("Resolves POM metadata only for runtime artifacts without bundled license documents")
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun generate() {
        val output = outputDirectory.get().asFile
        if (output.exists()) check(output.deleteRecursively()) { "Could not clear generated notice directory: " + output }
        check(output.mkdirs() || output.isDirectory) { "Could not create generated notice directory: " + output }

        val coordinates = dependencyCoordinates.get()
        val resolvedArtifacts = artifacts.files.mapNotNull { artifact ->
            coordinates[artifact.absolutePath]?.let { coordinate -> coordinate to artifact }
        }
        val scanResults = resolvedArtifacts.associate { (_, artifact) ->
            artifact.absolutePath to DependencyNoticeCatalog.extractDocuments(artifact)
        }
        val pomMetadata = resolvedArtifacts.asSequence()
            .filter { (_, artifact) ->
                DependencyNoticeCatalog.needsPomMetadata(scanResults.getValue(artifact.absolutePath))
            }
            .map { it.first }
            .distinct()
            .associateWith(::resolvePomMetadata)
        File(output, NOTICE_FILE_NAME).writeBytes(
            DependencyNoticeCatalog.render(resolvedArtifacts, pomMetadata, scanResults),
        )
    }

    private fun resolvePomMetadata(coordinate: String): DependencyPomMetadata? = try {
        val dependency = project.dependencies.create(coordinate + "@pom")
        val pomFiles = project.configurations.detachedConfiguration(dependency).apply {
            isTransitive = false
        }.resolve()
        pomFiles.singleOrNull()?.let(DependencyNoticeCatalog::parsePomMetadata)
    } catch (_: Exception) {
        null
    }

    companion object {
        const val NOTICE_FILE_NAME = "third-party-NOTICES.txt"
    }
}
