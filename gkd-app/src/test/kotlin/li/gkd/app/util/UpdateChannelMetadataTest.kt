package li.gkd.app.util

import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 两个在线通道各自停留在已发布版本。候选版本由发布脚本生成，核验通过后才写回对应通道。
 */
class UpdateChannelMetadataTest {
    // CHANGELOG.md 顶部小节标题允许带预发布后缀（## v1.4.5-beta-1（2026-…）），
    // 但不能把紧跟的中文括号日期吞进去。
    private val CHANGELOG_SECTION = Regex("^## (v\\d+\\.\\d+\\.\\d+[^\\s（]*)", RegexOption.MULTILINE)

    @get:Rule
    val temp = TemporaryFolder()

    private val repoRoot: File by lazy {
        generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "version/stable.json").isFile && File(it, "CHANGELOG.md").isFile }
            ?: error("找不到同时包含 version/stable.json 与 CHANGELOG.md 的仓库根目录")
    }

    private fun readChannel(file: File): Pair<NewVersion, String> {
        val text = file.readText()
        val element = json.parseToJsonElement(text)
        val version = json.decodeFromString<NewVersion>(text)
        val changelog = element.jsonObject["changelog"]?.jsonPrimitive?.contentOrNull ?: ""
        return version to changelog
    }

    @Test
    fun everyChannelFieldIsSelfConsistent() {
        listOf("stable", "beta").forEach { name ->
            val (version, changelog) = readChannel(File(repoRoot, "version/$name.json"))
            val tag = "v${version.versionName}"
            if (name == "stable") {
                assertTrue("稳定通道只能使用正式版本号", tag.matches(Regex("""v(0|[1-9][0-9]*)([.](0|[1-9][0-9]*)){2}""")))
            }

            // 0 explicitly means not built yet; the tag pipeline fills the exact artifact values.
            assertTrue("$name.json fileSize 无效: ${version.fileSize}",
                version.fileSize == 0L || version.fileSize > 1_000_000L)
            version.sha256?.let { digest ->
                assertTrue("$name.json sha256 格式无效", digest.matches(Regex("[a-f0-9]{64}")))
                assertTrue("$name.json 有哈希时必须有真实文件大小", version.fileSize > 1_000_000L)
            }

            assertEquals("$name.json downloadUrl 与版本不一致",
                "https://github.com/84593320z/GKD-XA/releases/download/$tag/GKD-XA-$tag.apk",
                version.downloadUrl)

            val head = version.versionLogs.firstOrNull()
            assertTrue("$name.json versionLogs 为空", head != null)
            assertEquals("$name.json 更新日志首条不是当前版本", version.versionName, head!!.name)
            assertEquals("$name.json 更新日志首条 code 不是当前 versionCode",
                version.versionCode, head.code)
            assertEquals("$name.json 的 changelog 首行没写当前版本", tag, changelog.lineSequence().first())

            val codes = version.versionLogs.map { it.code }
            assertEquals("$name.json versionLogs 必须按 versionCode 倒序",
                codes.sortedDescending(), codes)
            assertEquals("$name.json versionLogs 有重复版本", codes.distinct().size, codes.size)
        }
    }

    @Test
    fun changelogTopSectionMatchesTaggedSourceVersion() {
        val gradle = File(repoRoot, "gkd-app/build.gradle.kts").readText()
        val versionName = requireNotNull(Regex("""versionName\s*=\s*"([^"]+)"""").find(gradle))
            .groupValues[1]
        val header = CHANGELOG_SECTION.find(File(repoRoot, "CHANGELOG.md").readText())
            ?.groupValues?.get(1)
        assertEquals("CHANGELOG.md 顶部版本小节与源码版本不一致", "v$versionName", header)
    }

    @Test
    fun clientDecodesPackagedAndPromotedChannelMetadata() {
        // Run CI's package/backfill functions with offline SDK, Git and published API fixtures.
        val python = System.getenv("GKD_TEST_PYTHON")
            ?: if (File.separatorChar == '\\') "python" else "python3"
        val log = temp.newFile("generator.log")
        val process = ProcessBuilder(
            python, "-B", "scripts/test_release_metadata.py", "--client-fixtures", temp.root.absolutePath,
        ).directory(repoRoot).redirectErrorStream(true).redirectOutput(log).start()
        if (!process.waitFor(45, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("发布元数据生成超时")
        }
        assertEquals(log.readText(), 0, process.exitValue())

        for ((channel, name, desc) in listOf(
            Triple("stable", "1.5.2", "Release"),
            Triple("beta", "1.5.2-beta.1", "Beta release"),
        )) {
            val (version, changelog) = readChannel(File(temp.root, "$channel.json"))
            assertEquals(153, version.versionCode)
            assertEquals(name, version.versionName)
            assertEquals("v$name\n$desc", changelog)
            assertEquals(VersionLog(name, 153, desc), version.versionLogs.first())
            assertEquals(listOf(153, 152), version.versionLogs.map { it.code })
            assertEquals("https://github.com/84593320z/GKD-XA/releases/download/v$name/GKD-XA-v$name.apk",
                version.downloadUrl)
            assertTrue(version.fileSize > 1_000_000L)
            assertTrue(requireNotNull(version.sha256).matches(Regex("[a-f0-9]{64}")))
        }
    }
}
