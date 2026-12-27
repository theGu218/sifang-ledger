package io.github.thegu218.sifang_ledger

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * 隐私备份边界校验（A04）：
 * 核对 AndroidManifest 与两套备份规则 XML 显式关闭系统自动云备份及换机提取，
 * 防止本地账本数据库、偏好与缓存离开设备。
 */
class PrivacyBackupConfigTest {

    private fun locateMainSrcDir(): File {
        val candidates = listOf(
            File("src/main"),
            File("app/src/main"),
            File("android/app/src/main"),
        )
        return checkNotNull(candidates.firstOrNull { File(it, "AndroidManifest.xml").exists() }) {
            "未找到 android/app/src/main/AndroidManifest.xml，当前目录：${File(".").absolutePath}"
        }
    }

    private fun parseXml(file: File): Element {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        return factory.newDocumentBuilder().parse(file).documentElement
    }

    private fun excludedDomains(parent: Element): Set<String> {
        val nodes = parent.getElementsByTagName("exclude")
        val domains = mutableSetOf<String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            if (el.getAttribute("path") == ".") {
                domains.add(el.getAttribute("domain"))
            }
        }
        return domains
    }

    @Test
    fun manifestExplicitlyDisablesAutoBackupAndReferencesBothRuleFiles() {
        val mainDir = locateMainSrcDir()
        val manifest = parseXml(File(mainDir, "AndroidManifest.xml"))
        val app = manifest.getElementsByTagName("application").item(0) as Element
        val androidNs = "http://schemas.android.com/apk/res/android"

        assertEquals(
            "AndroidManifest.xml 必须显式设置 android:allowBackup=\"false\"",
            "false",
            app.getAttributeNS(androidNs, "allowBackup"),
        )
        assertEquals(
            "必须配置 Android 11 及以下 fullBackupContent 规则",
            "@xml/backup_rules",
            app.getAttributeNS(androidNs, "fullBackupContent"),
        )
        assertEquals(
            "必须配置 Android 12+ dataExtractionRules 规则",
            "@xml/data_extraction_rules",
            app.getAttributeNS(androidNs, "dataExtractionRules"),
        )
    }

    @Test
    fun backupRulesExcludeAllLocalSensitiveDomains() {
        val mainDir = locateMainSrcDir()
        val required = setOf("database", "sharedpref", "file", "external", "root")

        val legacyFile = File(mainDir, "res/xml/backup_rules.xml")
        assertTrue("缺少 res/xml/backup_rules.xml", legacyFile.exists())
        val legacyRoot = parseXml(legacyFile)
        assertEquals("full-backup-content", legacyRoot.tagName)
        assertTrue(
            "backup_rules.xml 必须排除全部 5 个数据域",
            excludedDomains(legacyRoot).containsAll(required),
        )

        val modernFile = File(mainDir, "res/xml/data_extraction_rules.xml")
        assertTrue("缺少 res/xml/data_extraction_rules.xml", modernFile.exists())
        val modernRoot = parseXml(modernFile)
        assertEquals("data-extraction-rules", modernRoot.tagName)

        val cloudBackup = modernRoot.getElementsByTagName("cloud-backup").item(0) as Element
        val deviceTransfer = modernRoot.getElementsByTagName("device-transfer").item(0) as Element
        assertTrue(
            "cloud-backup 必须排除全部 5 个数据域",
            excludedDomains(cloudBackup).containsAll(required),
        )
        assertTrue(
            "device-transfer 必须排除全部 5 个数据域",
            excludedDomains(deviceTransfer).containsAll(required),
        )
    }
}
