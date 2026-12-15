package li.gkd.gradle

import org.gradle.api.tasks.TaskProvider
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object BuildSnapshotRegression {
    @JvmStatic
    fun main(args: Array<String>) {
        val repo = Files.createTempDirectory("gkd-buildsrc-regression-").toFile()
        try {
            git(repo, "init", "-q")
            git(repo, "config", "core.autocrlf", "false")
            File(repo, ".gitignore").writeText("/build/\n/.gradle/\n")
            val tracked = File(repo, "Tracked.kt").apply { writeText("clean!\n") }
            git(repo, "add", ".gitignore", tracked.name)
            git(repo, "-c", "user.name=Build Test", "-c", "user.email=test@example.invalid",
                "-c", "commit.gpgsign=false", "-c", "core.hooksPath=.git/no-hooks", "commit", "-qm", "Fixture")
            val commit = git(repo, "rev-parse", "HEAD")
            check(readRepositoryStateId(repo.absolutePath, commit) == commit)

            tracked.writeText("before\n")
            dirtyKeyReadsBytesBeyondSizeAndMtime(repo, tracked, commit)
            regenerationRemovesStaleOutputs(repo, tracked, commit)
            dependencyNoticeArchiveDocumentsAreBundled(repo)
            println("Build snapshot regression checks passed")
        } finally {
            repo.deleteRecursively()
        }
    }

    private fun dirtyKeyReadsBytesBeyondSizeAndMtime(repo: File, tracked: File, commit: String) {
        val path = tracked.toPath()
        // Use a fixed, old timestamp so Git's first status sees the tracked file as dirty.
        Files.setLastModifiedTime(path, FileTime.fromMillis(1_700_000_000_000))
        val size = tracked.length()
        val mtime = Files.getLastModifiedTime(path)
        val status = readGitStatus(repo.absolutePath)
        check(status.isNotEmpty()) { "Fixture must start dirty" }
        val key = readRepositoryStateId(repo.absolutePath, commit)
        tracked.writeText("after!\n")
        Files.setLastModifiedTime(path, mtime)
        check(tracked.length() == size && Files.getLastModifiedTime(path) == mtime)
        check(readGitStatus(repo.absolutePath).contentEquals(status))
        val newKey = readRepositoryStateId(repo.absolutePath, commit)
        check(newKey != key) { "Same-size dirty bytes with an unchanged mtime must change the key" }
        check(readRepositoryStateId(repo.absolutePath, commit) == newKey)
    }

    private fun regenerationRemovesStaleOutputs(repo: File, tracked: File, commit: String) {
        val project = ProjectBuilder.builder().withProjectDir(repo).build()
        val variants = listOf(
            "gkdDebug", "gkdPerf", "gkdRelease",
            "playDebug", "playPerf", "playRelease",
        )
        val attached = mutableListOf<Pair<String, TaskProvider<GenerateSourcePathsTask>>>()
        val adapter = BuildAssetAdapter<List<String>, String>(
            onVariants = { components, action -> components.forEach(action::execute) },
            addGeneratedSourceDirectory = { variant, taskProvider ->
                attached += variant to taskProvider
            },
        )
        project.configureBuildAssets(variants, adapter)
        check(attached.map { it.first } == variants) { "Source-path assets were not attached to every variant" }
        check(attached.map { it.second }.distinct().size == 1) { "Variants must share one source-path task" }
        val task = attached.first().second.get()
        check(task.gitCommitId.get() == commit)
        val assets = task.outputDirectory.get().asFile.apply { mkdirs() }
        val report = File(assets, "working-tree.txt")
        val snapshot = task.snapshotDirectory.get().asFile
        val oldFile = File(repo, "Old.kt").apply { writeText("old\n") }

        task.reportDetail.set("full")
        task.generate()
        check(report.readText().contains(oldFile.name))
        check(File(snapshot, "modified/Tracked.kt").readText() == tracked.readText())
        check(File(snapshot, "untracked/Old.kt").readText() == oldFile.readText())
        check(File(snapshot, "dirty.patch").length() > 0)

        git(repo, "restore", "--", tracked.name)
        check(oldFile.delete())
        val newFile = File(repo, "New.kt").apply { writeText("new\n") }
        // Use a fresh ValueSource, as Gradle would in the next build.
        task.workingTreeEntries.set(project.providers.of(WorkingTreeEntriesValueSource::class.java) {
            parameters.repositoryDirectory.set(project.layout.projectDirectory)
        })
        task.reportDetail.set("off")
        task.generate()
        check(!report.exists()) { "Turning the report off must remove the old report" }
        check(File(assets, "source-paths.txt").readText() == "Tracked.kt\n")
        val snapshotPaths = snapshot.walkTopDown().filter(File::isFile).map { it.relativeTo(snapshot).invariantSeparatorsPath }.toList()
        check(snapshotPaths == listOf("untracked/New.kt")) { "Stale snapshot paths: " + snapshotPaths }
        check(File(snapshot, snapshotPaths.single()).readText() == newFile.readText())
    }

    private fun dependencyNoticeArchiveDocumentsAreBundled(repo: File) {
        val directLicense = "Direct jar license\nCopyright 2026 Example".toByteArray(Charsets.UTF_8)
        val directJar = File(repo, "direct.jar").apply {
            writeBytes(zipBytes(listOf("META-INF/LICENSE.txt" to directLicense)))
        }
        val directScan = DependencyNoticeCatalog.extractDocuments(directJar)
        check(directScan.isComplete)
        check(!DependencyNoticeCatalog.needsPomMetadata(directScan))
        val directDocument = directScan.documents.single()
        check(directDocument.contents.contentEquals(directLicense))
        check(directDocument.isLicenseText)
        val alternateLicenseNames = File(repo, "alternate-license-names.jar").apply {
            writeBytes(zipBytes(listOf("META-INF/LICENCE.txt" to directLicense, "META-INF/COPYING" to directLicense)))
        }
        val alternateLicenseDocuments = DependencyNoticeCatalog.extractDocuments(alternateLicenseNames).documents
        check(alternateLicenseDocuments.size == 2 && alternateLicenseDocuments.all { it.isLicenseText })
        val classBytes = byteArrayOf(0xca.toByte(), 0xfe.toByte(), 0xba.toByte(), 0xbe.toByte(), 0, 1)
        val numbered = File(repo, "numbered.jar").apply {
            writeBytes(zipBytes(listOf(
                "example/Example2.class" to classBytes,
                "example/Version3.txt" to directLicense,
                "META-INF/COPYING3.txt" to directLicense,
            )))
        }
        val numberedScan = DependencyNoticeCatalog.extractDocuments(numbered)
        check(numberedScan.isComplete && numberedScan.documents.single().path.endsWith("/COPYING3.txt"))
        val binary = File(repo, "binary.aar").apply {
            writeBytes(zipBytes(listOf(
                "classes.jar" to zipBytes(listOf(
                    "META-INF/LICENSE.class" to classBytes,
                    "COPYING" to "abc\u0000def".toByteArray(),
                    "LICENSE.txt" to byteArrayOf(0xc0.toByte(), 0xaf.toByte()),
                    "LICENSE.md" to " \n\t".toByteArray(),
                )),
                "NOTICE" to "著作权 © 2026\r\n".toByteArray(),
            )))
        }
        val binaryScan = DependencyNoticeCatalog.extractDocuments(binary)
        check(binaryScan.status == DependencyNoticeScanStatus.UNREADABLE_DOCUMENT)
        check(binaryScan.documents.single().path.endsWith("!/NOTICE"))
        check(DependencyNoticeCatalog.needsPomMetadata(binaryScan))
        val binaryReport = DependencyNoticeCatalog.render(listOf("test:binary:1" to binary), emptyMap()).decodeToString(throwOnInvalidSequence = true)
        check("著作权 © 2026" in binaryReport && '\u0000' !in binaryReport && "UNKNOWN:" in binaryReport)
        val artifactLimitResult = DependencyNoticeCatalog.extractDocuments(
            directJar,
            DependencyNoticeArchiveLimits(maxArtifactBytes = directJar.length() - 1L),
        )
        check(artifactLimitResult.status == DependencyNoticeScanStatus.ARTIFACT_SIZE_LIMIT)
        check(artifactLimitResult.documents.isEmpty())

        val outerNotice = "Outer AAR notice\nCopyright 2026 Outer".toByteArray(Charsets.UTF_8)
        val thirdPartyNotice = "Third-party attribution notice".toByteArray(Charsets.UTF_8)
        val copyrightNotice = "Copyright attribution text".toByteArray(Charsets.UTF_8)
        val nestedLicense = "Nested classes.jar license\nCopyright 2026 Nested".toByteArray(Charsets.UTF_8)
        val traversalNotice = "Traversal-shaped entry stays content, not an output path".toByteArray(Charsets.UTF_8)
        val aar = File(repo, "library.aar").apply {
            writeBytes(zipBytes(listOf(
                "META-INF/NOTICE.txt" to outerNotice,
                "META-INF/THIRD-PARTY-NOTICES.txt" to thirdPartyNotice,
                "META-INF/COPYRIGHT" to copyrightNotice,
                "classes.jar" to zipBytes(listOf("META-INF/LICENSE" to nestedLicense)),
                "../../outside/NOTICE.txt" to traversalNotice,
                "META-INF/MANIFEST.MF" to "not an attribution document".toByteArray(Charsets.UTF_8),
            )))
        }
        val aarScan = DependencyNoticeCatalog.extractDocuments(aar)
        check(aarScan.isComplete)
        val documents = aarScan.documents
        check(documents.size == 5) { "Expected outer, third-party, copyright, nested, and traversal-shaped documents: $documents" }
        check(documents.any { it.path.contains("classes.jar!/META-INF/LICENSE") && it.contents.contentEquals(nestedLicense) && it.isLicenseText })
        check(documents.any { it.path.endsWith("META-INF/THIRD-PARTY-NOTICES.txt") && it.contents.contentEquals(thirdPartyNotice) && !it.isLicenseText })
        check(documents.any { it.path.endsWith("META-INF/COPYRIGHT") && it.contents.contentEquals(copyrightNotice) && !it.isLicenseText })
        check(documents.any { it.path.contains("../../outside/NOTICE.txt") && it.contents.contentEquals(traversalNotice) })
        val report = String(
            DependencyNoticeCatalog.render(listOf("org.example:library:1.0" to aar), emptyMap()),
            Charsets.UTF_8,
        )
        check(report.contains("===== org.example:library:1.0 ====="))
        check(report.contains(String(outerNotice, Charsets.UTF_8)))
        check(report.contains(String(thirdPartyNotice, Charsets.UTF_8)))
        check(report.contains(String(nestedLicense, Charsets.UTF_8)))
        check(report.contains("../../outside/NOTICE.txt"))

        val noDocs = File(repo, "missing.jar").apply {
            writeBytes(zipBytes(listOf("META-INF/services/example.Service" to byteArrayOf(1))))
        }
        check(DependencyNoticeCatalog.extractDocuments(noDocs).isComplete)
        val validEmptyArchive = File(repo, "empty.zip").apply { writeBytes(zipBytes(emptyList())) }
        check(DependencyNoticeCatalog.extractDocuments(validEmptyArchive).isComplete)
        val missingPom = String(
            DependencyNoticeCatalog.render(listOf("org.example:missing:2.0" to noDocs), emptyMap()),
            Charsets.UTF_8,
        )
        check(missingPom.contains("UNKNOWN: No readable published POM license metadata was available"))

        val noticeText = "Notice-only artifact text".toByteArray(Charsets.UTF_8)
        val noticeOnly = File(repo, "notice-only.jar").apply {
            writeBytes(zipBytes(listOf("META-INF/NOTICE.txt" to noticeText)))
        }
        val noticeOnlyScan = DependencyNoticeCatalog.extractDocuments(noticeOnly)
        check(noticeOnlyScan.isComplete && !noticeOnlyScan.documents.single().isLicenseText)
        check(DependencyNoticeCatalog.needsPomMetadata(noticeOnlyScan))
        val noticeWithoutPom = String(
            DependencyNoticeCatalog.render(listOf("org.example:notice-only:2.0" to noticeOnly), emptyMap()),
            Charsets.UTF_8,
        )
        check(noticeWithoutPom.contains("No LICENSE or LICENCE text was found inside this artifact; NOTICE/COPYRIGHT documents do not substitute for license text."))
        check(noticeWithoutPom.contains("UNKNOWN: No readable published POM license metadata was available"))

        val pom = File(repo, "fixture.pom").apply {
            writeText("""<project xmlns="http://maven.apache.org/POM/4.0.0"><profiles><profile><licenses><license><name>Nested profile decoy</name></license></licenses></profile></profiles><licenses><license><extras><name>Nested field decoy</name></extras><name>MIT</name><url>https://opensource.org/license/mit</url><distribution>repo</distribution></license></licenses></project>""")
        }
        val metadata = checkNotNull(DependencyNoticeCatalog.parsePomMetadata(pom))
        check(metadata.licenses.single().name == "MIT")
        check(metadata.licenses.single().url == "https://opensource.org/license/mit")

        val partialCoordinate = "org.example:partial:3.0"
        val partialArchive = File(repo, "partial-license.jar").apply {
            writeBytes(zipBytes(listOf(
                "META-INF/LICENSE.txt" to directLicense,
                "META-INF/NOTICE.txt" to noticeText,
            )))
        }
        val partialScan = DependencyNoticeCatalog.extractDocuments(
            partialArchive,
            DependencyNoticeArchiveLimits(maxArchiveEntries = 1),
        )
        check(partialScan.status == DependencyNoticeScanStatus.ENTRY_COUNT_LIMIT)
        check(partialScan.documents.single().isLicenseText)
        check(DependencyNoticeCatalog.needsPomMetadata(partialScan))
        check(!DependencyNoticeCatalog.needsPomMetadata(directScan))
        val partialReport = String(
            DependencyNoticeCatalog.render(
                listOf(partialCoordinate to partialArchive),
                mapOf(partialCoordinate to metadata),
                mapOf(partialArchive.absolutePath to partialScan),
            ),
            Charsets.UTF_8,
        )
        check(partialReport.contains("WARNING: Archive scan is incomplete (archive entry count limit exceeded)"))
        check(partialReport.contains("Published POM license metadata"))
        check(partialReport.contains(String(directLicense, Charsets.UTF_8)))
        check(!partialReport.contains("No LICENSE or LICENCE text was found inside this artifact."))

        val entrySizePartialArchive = File(repo, "entry-size-partial.jar").apply {
            val tooLargeNotice = ByteArray(directLicense.size + 1) { 'N'.code.toByte() }
            writeBytes(zipBytes(listOf(
                "META-INF/LICENSE.txt" to directLicense,
                "META-INF/NOTICE.txt" to tooLargeNotice,
            )))
        }
        val entrySizePartial = DependencyNoticeCatalog.extractDocuments(
            entrySizePartialArchive,
            DependencyNoticeArchiveLimits(maxEntryBytes = directLicense.size.toLong()),
        )
        check(entrySizePartial.status == DependencyNoticeScanStatus.ENTRY_SIZE_LIMIT)
        check(entrySizePartial.documents.single().isLicenseText)
        check(DependencyNoticeCatalog.needsPomMetadata(entrySizePartial))

        val expandedPartialArchive = File(repo, "expanded-size-partial.jar").apply {
            val laterNotice = ByteArray(3) { 'N'.code.toByte() }
            writeBytes(zipBytes(listOf(
                "META-INF/LICENSE.txt" to directLicense,
                "META-INF/NOTICE.txt" to laterNotice,
            )))
        }
        val expandedPartial = DependencyNoticeCatalog.extractDocuments(
            expandedPartialArchive,
            DependencyNoticeArchiveLimits(
                maxEntryBytes = directLicense.size.toLong() + 3L,
                maxExpandedBytes = directLicense.size.toLong() + 2L,
            ),
        )
        check(expandedPartial.status == DependencyNoticeScanStatus.EXPANDED_SIZE_LIMIT)
        check(expandedPartial.documents.single().isLicenseText)
        check(DependencyNoticeCatalog.needsPomMetadata(expandedPartial))

        val nestedMalformedBytes = corruptZipEndRecord(zipBytes(listOf("META-INF/LICENSE.txt" to directLicense)))
        val nestedMalformedArchive = File(repo, "nested-malformed.jar").apply {
            writeBytes(zipBytes(listOf(
                "classes.jar" to nestedMalformedBytes,
                "META-INF/NOTICE.txt" to noticeText,
            )))
        }
        val nestedMalformed = DependencyNoticeCatalog.extractDocuments(nestedMalformedArchive)
        check(nestedMalformed.status == DependencyNoticeScanStatus.MALFORMED_ARCHIVE)
        check(nestedMalformed.documents.any { it.isLicenseText })
        check(nestedMalformed.documents.any { it.path.endsWith("META-INF/NOTICE.txt") && it.contents.contentEquals(noticeText) })
        check(DependencyNoticeCatalog.needsPomMetadata(nestedMalformed))

        val directoryPayload = ByteArray(64) { 'D'.code.toByte() }
        val directoryPayloadArchive = File(repo, "directory-payload.jar").apply {
            writeBytes(zipBytes(listOf(
                "META-INF/LICENSE.txt" to directLicense,
                "payload-dir/" to directoryPayload,
            )))
        }
        val directoryEntryLimit = DependencyNoticeCatalog.extractDocuments(
            directoryPayloadArchive,
            DependencyNoticeArchiveLimits(
                maxEntryBytes = directLicense.size.toLong() + 1L,
                maxExpandedBytes = directLicense.size.toLong() + directoryPayload.size.toLong() + 1L,
            ),
        )
        check(directoryEntryLimit.status == DependencyNoticeScanStatus.ENTRY_SIZE_LIMIT)
        check(directoryEntryLimit.documents.single().isLicenseText)
        val directoryExpandedLimit = DependencyNoticeCatalog.extractDocuments(
            directoryPayloadArchive,
            DependencyNoticeArchiveLimits(
                maxEntryBytes = directoryPayload.size.toLong(),
                maxExpandedBytes = directLicense.size.toLong() + directoryPayload.size.toLong() - 1L,
            ),
        )
        check(directoryExpandedLimit.status == DependencyNoticeScanStatus.EXPANDED_SIZE_LIMIT)
        check(directoryExpandedLimit.documents.single().isLicenseText)

        val centralCrcArchive = File(repo, "central-crc-corrupted.jar").apply {
            writeBytes(corruptCentralDirectoryCrc(zipBytes(listOf("META-INF/LICENSE.txt" to directLicense))))
        }
        val centralCrcScan = DependencyNoticeCatalog.extractDocuments(centralCrcArchive)
        check(centralCrcScan.status == DependencyNoticeScanStatus.MALFORMED_ARCHIVE)
        check(centralCrcScan.documents.single().isLicenseText)
        check(DependencyNoticeCatalog.needsPomMetadata(centralCrcScan))

        val malformedCoordinate = "org.example:malformed:3.0"
        val malformedArchive = File(repo, "malformed-license.jar").apply {
            writeBytes(corruptZipEndRecord(zipBytes(listOf(
                "META-INF/LICENSE.txt" to directLicense,
                "META-INF/NOTICE.txt" to noticeText,
            ))))
        }
        val malformedScan = DependencyNoticeCatalog.extractDocuments(malformedArchive)
        check(malformedScan.status == DependencyNoticeScanStatus.MALFORMED_ARCHIVE)
        check(malformedScan.documents.any { it.isLicenseText })
        check(DependencyNoticeCatalog.needsPomMetadata(malformedScan))
        val malformedReport = String(
            DependencyNoticeCatalog.render(
                listOf(malformedCoordinate to malformedArchive),
                mapOf(malformedCoordinate to metadata),
                mapOf(malformedArchive.absolutePath to malformedScan),
            ),
            Charsets.UTF_8,
        )
        check(malformedReport.contains("WARNING: Archive scan is incomplete (archive structure was malformed)"))
        check(malformedReport.contains("Published POM license metadata"))

        val withPom = String(
            DependencyNoticeCatalog.render(listOf("org.example:missing:2.0" to noticeOnly), mapOf("org.example:missing:2.0" to metadata)),
            Charsets.UTF_8,
        )
        check(withPom.contains("Published POM license metadata"))
        check(withPom.contains("Name: MIT"))
        check(withPom.contains("https://opensource.org/license/mit"))
        check(withPom.contains("No LICENSE or LICENCE text was found inside this artifact; NOTICE/COPYRIGHT documents do not substitute for license text."))
        check(withPom.contains("UNKNOWN: No distributable license text was found in the archive"))

        val nestedArchiveBytes = zipBytes(listOf("META-INF/LICENSE" to nestedLicense))
        val nestedOnly = File(repo, "nested-only.jar").apply {
            writeBytes(zipBytes(listOf("classes.jar" to nestedArchiveBytes)))
        }
        val nestedEntryLimitResult = DependencyNoticeCatalog.extractDocuments(
            nestedOnly,
            DependencyNoticeArchiveLimits(maxArchiveEntries = 1),
        )
        check(nestedEntryLimitResult.status == DependencyNoticeScanStatus.ENTRY_COUNT_LIMIT)
        check(nestedEntryLimitResult.documents.isEmpty()) { "Nested archive entries must count against the shared entry limit" }
        val entrySizeLimitResult = DependencyNoticeCatalog.extractDocuments(
            directJar,
            DependencyNoticeArchiveLimits(maxEntryBytes = directLicense.size.toLong() - 1L),
        )
        check(entrySizeLimitResult.status == DependencyNoticeScanStatus.ENTRY_SIZE_LIMIT)
        check(entrySizeLimitResult.documents.isEmpty()) { "An oversized entry must not be retained" }

        val expandedLimit = nestedArchiveBytes.size.toLong() + nestedLicense.size.toLong() - 1L
        val expandedLimited = DependencyNoticeCatalog.extractDocuments(
            nestedOnly,
            DependencyNoticeArchiveLimits(
                maxEntryBytes = maxOf(nestedArchiveBytes.size, nestedLicense.size).toLong(),
                maxExpandedBytes = expandedLimit,
            ),
        )
        check(expandedLimited.status == DependencyNoticeScanStatus.EXPANDED_SIZE_LIMIT)
        check(expandedLimited.documents.isEmpty()) { "Expanded bytes across nested archives must share one aggregate limit" }
    }

    private fun corruptZipEndRecord(bytes: ByteArray): ByteArray {
        val signature = byteArrayOf(0x50.toByte(), 0x4b.toByte(), 0x05.toByte(), 0x06.toByte())
        val offset = (bytes.size - signature.size downTo 0).firstOrNull { index ->
            signature.indices.all { bytes[index + it] == signature[it] }
        } ?: error("ZIP end-of-central-directory record was not found")
        return bytes.copyOf().apply { this[offset] = 0 }
    }

    private fun corruptCentralDirectoryCrc(bytes: ByteArray): ByteArray {
        val signature = byteArrayOf(0x50.toByte(), 0x4b.toByte(), 0x01.toByte(), 0x02.toByte())
        val offset = (bytes.size - signature.size downTo 0).firstOrNull { index ->
            signature.indices.all { bytes[index + it] == signature[it] }
        } ?: error("ZIP central-directory entry was not found")
        val crcOffset = offset + 16
        return bytes.copyOf().apply { this[crcOffset] = (this[crcOffset].toInt() xor 1).toByte() }
    }

    private fun zipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            entries.forEach { (name, contents) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(contents)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun git(repo: File, vararg args: String): String =
        runGitCommandBytes(repo.absolutePath, args.toList()).toString(Charsets.UTF_8).trim()
}
