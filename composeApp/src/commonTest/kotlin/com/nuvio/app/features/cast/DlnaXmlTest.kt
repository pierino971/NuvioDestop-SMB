package com.nuvio.app.features.cast

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DlnaXmlTest {
    @Test
    fun parsesMediaRendererDeviceDescriptionWithRelativeUrls() {
        val xml = """
            <?xml version="1.0"?>
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <device>
                <friendlyName>Living Room TV &amp; Bar</friendlyName>
                <modelName>Bravia XR</modelName>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                    <controlURL>/upnp/control/RenderingControl1</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                    <controlURL>upnp/control/AVTransport1</controlURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent()

        val parsed = DlnaXml.parseDeviceDescription(xml, "http://192.168.1.42:49152/dev/desc.xml")
        assertNotNull(parsed)
        assertEquals("Living Room TV & Bar", parsed.friendlyName)
        assertEquals("Bravia XR", parsed.modelName)
        assertEquals("http://192.168.1.42:49152/dev/upnp/control/AVTransport1", parsed.avTransportControlUrl)
        assertEquals("http://192.168.1.42:49152/upnp/control/RenderingControl1", parsed.renderingControlUrl)
    }

    @Test
    fun formatsAndParsesRelTimeAndEscapesDidlSoap() {
        assertEquals("01:02:05", DlnaXml.formatRelTime(3_725_000L))
        assertEquals(3_725_000L, DlnaXml.parseRelTimeMs("01:02:05.500"))
        assertEquals(0L, DlnaXml.parseRelTimeMs("NOT_IMPLEMENTED"))

        val envelope = DlnaXml.buildSetAvTransportUriEnvelope(
            mediaUrl = "http://192.168.1.2:8080/video?a=1&b=2",
            title = "Tom & Jerry <HD>",
            contentType = "video/mp4",
            posterUrl = "http://192.168.1.2/p.jpg",
            subtitleUrl = "http://192.168.1.2/sub.vtt",
        )
        assertTrue(envelope.contains("SetAVTransportURI"))
        assertTrue(envelope.contains("http://192.168.1.2:8080/video?a=1&amp;b=2"))
        assertTrue(envelope.contains("sec:CaptionInfoEx"))
    }
}
