package clubapp.server

import clubapp.domain.port.ContentTranslator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

class LibreTranslate(baseUrl: String) : ContentTranslator {
    private val endpoint = URI.create("${baseUrl.trimEnd('/')}/translate")
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    private val log = LoggerFactory.getLogger(LibreTranslate::class.java)

    override suspend fun translate(texts: List<String>, source: String, target: String): List<String>? {
        val payload = buildJsonObject {
            put("q", buildJsonArray { texts.forEach { add(it) } })
            put("source", if (source == "zh") "zh-Hans" else source)
            put("target", if (target == "zh") "zh-Hans" else target)
            put("format", "text")
        }
        val request = HttpRequest.newBuilder(endpoint)
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
            .build()

        return try {
            val response = runInterruptible(Dispatchers.IO) {
                client.send(request, HttpResponse.BodyHandlers.ofString())
            }
            if (response.statusCode() != 200) {
                log.warn("LibreTranslate returned HTTP {}", response.statusCode())
                return null
            }
            val result = (Json.parseToJsonElement(response.body()) as? JsonObject)?.get("translatedText") as? JsonArray
            result?.takeIf { it.size == texts.size }?.map {
                (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content ?: return null
            }
        } catch (e: IOException) {
            log.warn("LibreTranslate request failed ({})", e.javaClass.simpleName)
            null
        } catch (_: IllegalArgumentException) {
            log.warn("LibreTranslate returned invalid JSON")
            null
        }
    }
}
