package com.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** T002 guard: production sources and manifest carry no diagnostic entry points or cleartext allowance. */
class ReleaseHygieneTest {
    private val main = File("src/main")

    @Test
    fun mainManifest_hasNoCleartextOrCustomNetworkConfig() {
        val manifest = File(main, "AndroidManifest.xml").readText()
        assertFalse("cleartext must not be enabled in main", manifest.contains("usesCleartextTraffic=\"true\""))
        assertFalse("network config belongs to src/debug only", manifest.contains("networkSecurityConfig"))
    }

    @Test
    fun cleartextConfig_existsOnlyInDebugSourceSet() {
        assertTrue(File("src/debug/res/xml/network_security_config.xml").exists())
        assertFalse(File(main, "res/xml/network_security_config.xml").exists())
    }

    @Test
    fun mainSources_haveNoDiagnosticOrDuplicateTestEntryPoints() {
        val banned = listOf(
            "diagnosticSignAndSend", "diagnosticVariant", "signAndSendTransactions",
            "prepareDuplicatePayment", "duplicateTest", "\"diag\"",
            "noMemoRef", "noTransfer", "WALLET_DIAG", "POC_DEVNET_DUPLICATE_TEST",
        )
        val hits = main.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "xml") }
            .flatMap { f ->
                val text = f.readText()
                banned.filter { text.contains(it) }.map { "${f.name}: $it" }
            }.toList()
        assertTrue("diagnostic code in main: $hits", hits.isEmpty())
    }

    @Test
    fun historyIsExcludedFromBackups() {
        val manifest = File(main, "AndroidManifest.xml").readText()
        assertTrue("allowBackup must be false", manifest.contains("android:allowBackup=\"false\""))
        for (name in listOf("backup_rules.xml", "data_extraction_rules.xml")) {
            val xml = File(main, "res/xml/$name").readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
            assertFalse("$name must not include anything", xml.contains("<include"))
            for (domain in listOf("file", "database", "sharedpref")) {
                assertTrue("$name must exclude $domain", xml.contains("<exclude domain=\"$domain\""))
            }
        }
    }

    @Test
    fun noProviderKeyInjectionInBuildScript() {
        val gradle = File("build.gradle.kts").readText()
        assertFalse(gradle.contains("poc-rpc"))
        assertFalse(gradle.contains("MAINNET_RPC_URL"))
        assertFalse(gradle.contains("DEVNET_RPC_URL"))
    }
}
