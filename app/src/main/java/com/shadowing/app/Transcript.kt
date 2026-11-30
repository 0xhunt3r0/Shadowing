package com.shadowing.app

import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** YouTube "player" API with the ANDROID client, then the English caption track. */
object Transcript {
    private const val UA = "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip"
    private const val MAX_MIN = 20

    class TErr(val reason: String, message: String) : Exception(message)

    private fun http(url: String, method: String, body: String?, headers: Map<String, String>): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15000
        c.readTimeout = 15000
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        return Pair(code, text)
    }

    private fun errJson(reason: String, message: String) =
        JSONObject().put("error", reason).put("message", message).toString()

    fun fetchJson(videoId: String): String {
        return try {
            fetch(videoId).toString()
        } catch (e: TErr) {
            errJson(e.reason, e.message ?: "")
        } catch (e: java.io.IOException) {
            errJson("net", "No internet connection")
        } catch (e: Exception) {
            errJson("generic", e.message ?: "Something went wrong")
        }
    }

    private fun fetch(videoId: String): JSONObject {
        if (!Regex("^[\\w-]{11}$").matches(videoId)) throw TErr("generic", "Invalid video id")
        val client = JSONObject().put("clientName", "ANDROID").put("clientVersion", "20.10.38")
            .put("androidSdkVersion", 30).put("hl", "en").put("gl", "US")
        val payload = JSONObject().put("context", JSONObject().put("client", client))
            .put("videoId", videoId).put("contentCheckOk", true).put("racyCheckOk", true)
        val (code, text) = http(
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false", "POST", payload.toString(),
            mapOf("Content-Type" to "application/json", "User-Agent" to UA, "X-Goog-Api-Format-Version" to "2")
        )
        if (code != 200) throw TErr("generic", "YouTube player API returned $code")
        if (text.trimStart().startsWith("<")) throw TErr("generic", "YouTube returned an unexpected response")
        val data = JSONObject(text)
        val status = data.optJSONObject("playabilityStatus")
        if (status != null && status.optString("status", "OK") != "OK") {
            throw TErr("unavailable", "Video unavailable: " + status.optString("reason", status.optString("status")))
        }
        val vd = data.optJSONObject("videoDetails") ?: JSONObject()
        val duration = vd.optString("lengthSeconds", "0").toIntOrNull() ?: 0
        if (duration > MAX_MIN * 60) {
            throw TErr("long", "This video is too long (${Math.round(duration / 60.0)} minutes). Please use videos up to $MAX_MIN minutes.")
        }
        val tracks = data.optJSONObject("captions")
            ?.optJSONObject("playerCaptionsTracklistRenderer")
            ?.optJSONArray("captionTracks") ?: JSONArray()
        if (tracks.length() == 0) throw TErr("nocc", "This video has no captions.")

        val english = ArrayList<JSONObject>()
        for (i in 0 until tracks.length()) {
            val t = tracks.getJSONObject(i)
            if (t.optString("languageCode").lowercase().startsWith("en")) english.add(t)
        }
        if (english.isEmpty()) {
            val first = tracks.getJSONObject(0)
            val nm = first.optJSONObject("name")?.optString("simpleText").orEmpty().ifEmpty { first.optString("languageCode") }
            throw TErr("noten", "No English captions. The people in it speak $nm. Try a video where people speak English.")
        }
        english.sortBy { if (it.optString("kind") == "asr") 1 else 0 } // prefer human captions
        val track = english[0]

        val base = track.getString("baseUrl")
        val host = URL(base).host
        if (!(host == "youtube.com" || host.endsWith(".youtube.com"))) throw TErr("generic", "Invalid caption URL received from YouTube")
        // The signed URL already has fmt=srv3. Appending another fmt is ignored, so YouTube
        // returns XML and JSONObject throws "Value <?xml ... cannot be converted to JSONObject".
        val (cc, ct) = http(captionJson3Url(base), "GET", null, mapOf("User-Agent" to UA))
        if (cc != 200) throw TErr("generic", "Caption fetch returned $cc")
        if (ct.isBlank()) throw TErr("nocc", "Caption fetch returned an empty body.")

        return JSONObject()
            .put("videoId", videoId)
            .put("title", vd.optString("title", "Unknown Title"))
            .put("author", vd.optString("author", ""))
            .put("duration", duration)
            .put("kind", track.optString("kind", "manual"))
            .put("json3", captionsToJson(ct))
    }

    /** Replace an existing fmt (usually srv3). A second fmt parameter does not override the first. */
    private fun captionJson3Url(base: String): String {
        val q = base.indexOf('?')
        if (q < 0) return "$base?fmt=json3"
        val kept = base.substring(q + 1).split('&').filter { it.isNotEmpty() && !it.startsWith("fmt=") }
        return base.substring(0, q) + "?" + (kept + "fmt=json3").joinToString("&")
    }

    /** json3 when YouTube honors fmt, otherwise the srv3 XML it returns by default. */
    private fun captionsToJson(body: String): JSONObject {
        val trimmed = body.trimStart()
        if (trimmed.startsWith("{")) return JSONObject(trimmed)
        if (trimmed.startsWith("<")) return srv3ToJson3(trimmed)
        throw TErr("generic", "Unexpected caption format from YouTube")
    }

    private fun srv3ToJson3(xml: String): JSONObject {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(xml))
        val events = JSONArray()
        var type = parser.eventType
        while (type != XmlPullParser.END_DOCUMENT) {
            if (type == XmlPullParser.START_TAG && parser.name == "p") {
                val event = readParagraph(parser)
                if (event.getJSONArray("segs").length() > 0) events.put(event)
            }
            type = parser.next()
        }
        if (events.length() == 0) throw TErr("nocc", "Captions were empty.")
        return JSONObject().put("events", events)
    }

    private fun readParagraph(parser: XmlPullParser): JSONObject {
        val start = parser.getAttributeValue(null, "t")?.toLongOrNull() ?: 0L
        val dur = parser.getAttributeValue(null, "d")?.toLongOrNull() ?: 0L
        val segs = JSONArray()
        val loose = StringBuilder()
        while (true) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "s") {
                        val off = parser.getAttributeValue(null, "t")?.toLongOrNull()
                        val text = readElementText(parser).replace('\n', ' ').trim()
                        if (text.isNotEmpty()) {
                            val seg = JSONObject().put("utf8", text)
                            if (off != null) seg.put("tOffsetMs", off)
                            segs.put(seg)
                        }
                    } else {
                        skipElement(parser)
                    }
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> loose.append(parser.text)
                XmlPullParser.END_TAG -> if (parser.name == "p") break
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        if (segs.length() == 0) {
            val text = loose.toString().replace('\n', ' ').trim()
            if (text.isNotEmpty()) segs.put(JSONObject().put("utf8", text))
        }
        return JSONObject().put("tStartMs", start).put("dDurationMs", dur).put("segs", segs)
    }

    private fun readElementText(parser: XmlPullParser): String {
        val name = parser.name
        val sb = StringBuilder()
        var depth = 1
        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> if (depth == 1) sb.append(parser.text)
                XmlPullParser.END_DOCUMENT -> return sb.toString()
            }
        }
        if (parser.name != name) throw TErr("generic", "Malformed caption XML")
        return sb.toString()
    }

    private fun skipElement(parser: XmlPullParser) {
        var depth = 1
        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> return
            }
        }
    }

    fun translateJson(tl: String, linesJson: String): String {
        val out = JSONArray()
        try {
            val lines = JSONArray(linesJson)
            for (i in 0 until minOf(lines.length(), 40)) {
                try {
                    val q = URLEncoder.encode(lines.getString(i), "UTF-8")
                    val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&dt=t&tl=" +
                        URLEncoder.encode(tl, "UTF-8") + "&q=" + q
                    val (code, body) = http(url, "GET", null, emptyMap())
                    if (code != 200) { out.put(""); continue }
                    val parts = JSONArray(body).getJSONArray(0)
                    val sb = StringBuilder()
                    for (k in 0 until parts.length()) sb.append(parts.getJSONArray(k).optString(0))
                    out.put(sb.toString())
                } catch (e: Exception) {
                    out.put("")
                }
            }
        } catch (e: Exception) { /* fall through with what we have */ }
        return JSONObject().put("translations", out).toString()
    }
}
