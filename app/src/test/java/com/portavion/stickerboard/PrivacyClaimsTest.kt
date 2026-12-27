package com.portavion.stickerboard

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

private const val ANDROID = "http://schemas.android.com/apk/res/android"

class PrivacyClaimsTest {
    private val manifest = DocumentBuilderFactory.newNSInstance().newDocumentBuilder()
        .parse(File(checkNotNull(System.getProperty("privacy.manifest")))).documentElement
    private val elements = with(manifest.childNodes) {
        List(length) { item(it) }.filterIsInstance<Element>()
    }

    @Test
    fun mergedManifestRequestsOnlyTheAppsSignatureReceiverPermission() {
        val receiver = "${manifest.getAttribute("package")}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        val requested = elements.filter { it.tagName.startsWith("uses-permission") }
        assertEquals(listOf(receiver), requested.map { it.getAttributeNS(ANDROID, "name") })
        val declaration = elements.single {
            it.tagName == "permission" && it.getAttributeNS(ANDROID, "name") == receiver
        }
        assertEquals("signature", declaration.getAttributeNS(ANDROID, "protectionLevel"))
    }

    @Test
    fun mergedManifestDisablesBackup() {
        val app = elements.single { it.tagName == "application" }
        assertEquals("false", app.getAttributeNS(ANDROID, "allowBackup"))
    }

    @Test
    fun unitTestClasspathContainsNoneOfTheListedOptionalSdkMarkers() {
        val detected = Sdk.entries.filter { it.isPresent(javaClass.classLoader!!) }
        assertEquals(emptyList<Sdk>(), detected)
    }
}
