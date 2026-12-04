package com.nuvio.app.features.cast

import io.ktor.http.Url

/**
 * Zero-dependency XML helpers and UPnP/DLNA SOAP template builders.
 * Pure Kotlin (no `javax.xml` dependency, keeping Android API 28 & Desktop `jpackage` compatible).
 */
internal object DlnaXml {
    const val AV_TRANSPORT_SERVICE = "urn:schemas-upnp-org:service:AVTransport:1"
    const val RENDERING_CONTROL_SERVICE = "urn:schemas-upnp-org:service:RenderingControl:1"

    data class ParsedDlnaDescription(
        val friendlyName: String,
        val modelName: String?,
        val avTransportControlUrl: String,
        val renderingControlUrl: String?,
        val serviceType: String,
    )

    fun xmlEscape(raw: String): String = buildString(raw.length + 16) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    fun xmlUnescape(raw: String): String = raw
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")

    /** Extracts inner text of the first matching XML tag (ignoring XML namespace prefix). */
    fun extractTagText(xml: String, localTagName: String): String? {
        val pattern = Regex(
            """<(?:[a-zA-Z0-9_-]+:)?${Regex.escape(localTagName)}(?:\s[^>]*)?>(.*?)</(?:[a-zA-Z0-9_-]+:)?${Regex.escape(localTagName)}>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val raw = pattern.find(xml)?.groupValues?.getOrNull(1)?.trim() ?: return null
        return xmlUnescape(raw)
    }

    /** Extracts all XML blocks for a given local element name. */
    fun extractAllElements(xml: String, localTagName: String): List<String> {
        val pattern = Regex(
            """<(?:[a-zA-Z0-9_-]+:)?${Regex.escape(localTagName)}(?:\s[^>]*)?>.*?</(?:[a-zA-Z0-9_-]+:)?${Regex.escape(localTagName)}>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        return pattern.findAll(xml).map { it.value }.toList()
    }

    /** Parses a UPnP MediaRenderer description XML and resolves control URLs against [locationUrl]. */
    fun parseDeviceDescription(xml: String, locationUrl: String): ParsedDlnaDescription? {
        val services = extractAllElements(xml, "service")
        var avControl: String? = null
        var avType: String? = null
        var rcControl: String? = null

        for (serviceBlock in services) {
            val type = extractTagText(serviceBlock, "serviceType")?.trim().orEmpty()
            val control = extractTagText(serviceBlock, "controlURL")?.trim().orEmpty()
            if (control.isBlank()) continue
            if (type.contains("AVTransport", ignoreCase = true) && avControl == null) {
                avControl = resolveRelativeUrl(locationUrl, control)
                avType = type
            } else if (type.contains("RenderingControl", ignoreCase = true) && rcControl == null) {
                rcControl = resolveRelativeUrl(locationUrl, control)
            }
        }
        val resolvedAv = avControl ?: return null
        val friendlyName = extractTagText(xml, "friendlyName")
            ?.takeIf { it.isNotBlank() }
            ?: runCatching { Url(locationUrl).host }.getOrNull()
            ?: "DLNA Renderer"
        val modelName = extractTagText(xml, "modelName")?.takeIf { it.isNotBlank() }
        return ParsedDlnaDescription(
            friendlyName = friendlyName,
            modelName = modelName,
            avTransportControlUrl = resolvedAv,
            renderingControlUrl = rcControl,
            serviceType = avType ?: AV_TRANSPORT_SERVICE,
        )
    }

    fun resolveRelativeUrl(baseUrl: String, relativeOrAbsolute: String): String {
        val trimmed = relativeOrAbsolute.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return trimmed
        }
        val parsed = runCatching { Url(baseUrl) }.getOrNull() ?: return trimmed
        val scheme = parsed.protocol.name
        val hostPort = if ((scheme == "http" && parsed.port == 80) || (scheme == "https" && parsed.port == 443) || parsed.port <= 0) {
            parsed.host
        } else {
            "${parsed.host}:${parsed.port}"
        }
        return if (trimmed.startsWith("/")) {
            "$scheme://$hostPort$trimmed"
        } else {
            val basePath = parsed.encodedPath.substringBeforeLast('/', "")
            "$scheme://$hostPort$basePath/$trimmed"
        }
    }

    fun formatRelTime(positionMs: Long): String {
        val totalSeconds = (positionMs.coerceAtLeast(0L) / 1000L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return "${hours.toString().padStart(2, '0')}:${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}"
    }

    fun parseRelTimeMs(relTime: String?): Long {
        val clean = relTime?.trim().orEmpty()
        if (clean.isBlank() || clean.equals("NOT_IMPLEMENTED", ignoreCase = true)) return 0L
        val parts = clean.substringBefore('.').split(':')
        if (parts.size != 3) return 0L
        val h = parts[0].toLongOrNull() ?: return 0L
        val m = parts[1].toLongOrNull() ?: return 0L
        val s = parts[2].toLongOrNull() ?: return 0L
        return ((h * 3600L) + (m * 60L) + s).coerceAtLeast(0L) * 1000L
    }

    fun buildSetAvTransportUriEnvelope(
        mediaUrl: String,
        title: String,
        contentType: String,
        posterUrl: String?,
        subtitleUrl: String?,
        serviceType: String = AV_TRANSPORT_SERVICE,
    ): String {
        val safeMedia = xmlEscape(mediaUrl)
        val safeTitle = xmlEscape(title)
        val safeMime = xmlEscape(contentType)
        val didl = buildString {
            append("""<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" """)
            append("""xmlns:dc="http://purl.org/dc/elements/1.1/" """)
            append("""xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" """)
            append("""xmlns:sec="http://www.sec.co.kr/">""")
            append("""<item id="0" parentID="-1" restricted="1">""")
            append("""<dc:title>""").append(safeTitle).append("""</dc:title>""")
            append("""<upnp:class>object.item.videoItem.movie</upnp:class>""")
            posterUrl?.takeIf { it.isNotBlank() }?.let { poster ->
                append("""<upnp:albumArtURI>""").append(xmlEscape(poster)).append("""</upnp:albumArtURI>""")
            }
            if (!subtitleUrl.isNullOrBlank()) {
                append("""<sec:CaptionInfoEx sec:type="vtt">""").append(xmlEscape(subtitleUrl)).append("""</sec:CaptionInfoEx>""")
                append("""<res protocolInfo="http-get:*:text/vtt:*">""").append(xmlEscape(subtitleUrl)).append("""</res>""")
            }
            append("""<res protocolInfo="http-get:*:$safeMime:*">""").append(safeMedia).append("""</res>""")
            append("""</item></DIDL-Lite>""")
        }
        return wrapSoapEnvelope(
            serviceType = serviceType,
            action = "SetAVTransportURI",
            bodyXml = """<InstanceID>0</InstanceID><CurrentURI>$safeMedia</CurrentURI><CurrentURIMetaData>${xmlEscape(didl)}</CurrentURIMetaData>""",
        )
    }

    fun buildSimpleAvActionEnvelope(
        action: String,
        extraXml: String = "",
        serviceType: String = AV_TRANSPORT_SERVICE,
    ): String = wrapSoapEnvelope(
        serviceType = serviceType,
        action = action,
        bodyXml = "<InstanceID>0</InstanceID>$extraXml",
    )

    fun buildPlayEnvelope(serviceType: String = AV_TRANSPORT_SERVICE): String =
        buildSimpleAvActionEnvelope("Play", "<Speed>1</Speed>", serviceType)

    fun buildPauseEnvelope(serviceType: String = AV_TRANSPORT_SERVICE): String =
        buildSimpleAvActionEnvelope("Pause", serviceType = serviceType)

    fun buildStopEnvelope(serviceType: String = AV_TRANSPORT_SERVICE): String =
        buildSimpleAvActionEnvelope("Stop", serviceType = serviceType)

    fun buildSeekEnvelope(positionMs: Long, serviceType: String = AV_TRANSPORT_SERVICE): String =
        buildSimpleAvActionEnvelope(
            action = "Seek",
            extraXml = "<Unit>REL_TIME</Unit><Target>${formatRelTime(positionMs)}</Target>",
            serviceType = serviceType,
        )

    fun buildSetVolumeEnvelope(volume0To100: Int): String = wrapSoapEnvelope(
        serviceType = RENDERING_CONTROL_SERVICE,
        action = "SetVolume",
        bodyXml = "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>${volume0To100.coerceIn(0, 100)}</DesiredVolume>",
    )

    fun buildGetVolumeEnvelope(): String = wrapSoapEnvelope(
        serviceType = RENDERING_CONTROL_SERVICE,
        action = "GetVolume",
        bodyXml = "<InstanceID>0</InstanceID><Channel>Master</Channel>",
    )

    fun buildSetMuteEnvelope(muted: Boolean): String = wrapSoapEnvelope(
        serviceType = RENDERING_CONTROL_SERVICE,
        action = "SetMute",
        bodyXml = "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredMute>${if (muted) 1 else 0}</DesiredMute>",
    )

    private fun wrapSoapEnvelope(serviceType: String, action: String, bodyXml: String): String =
        """<?xml version="1.0" encoding="utf-8"?>""" +
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""" +
            """<s:Body><u:$action xmlns:u="${xmlEscape(serviceType)}">$bodyXml</u:$action></s:Body>""" +
            """</s:Envelope>"""
}
