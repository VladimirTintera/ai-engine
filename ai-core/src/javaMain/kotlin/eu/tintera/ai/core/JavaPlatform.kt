package eu.tintera.ai.core

import eu.tintera.ai.engine.LITERT_ENGINE_FACTORY
import eu.tintera.ai.engine.LlmEngineFactory
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.io.files.Path

internal actual fun usableSpace(dir: Path): Long = File(dir.toString()).usableSpace

internal actual fun Path.lastModified(): Long = File(toString()).lastModified()

internal actual fun sha256Digest(): Sha256 = object : Sha256 {
    private val digest = MessageDigest.getInstance("SHA-256")

    override fun update(bytes: ByteArray, count: Int) = digest.update(bytes, 0, count)

    override fun hex(): String = digest.digest().joinToString("") { "%02x".format(it) }
}

internal actual fun isLinkageError(error: Throwable): Boolean = error is LinkageError

/**
 * Implementace runtime podle jména ([LITERT_ENGINE_FACTORY], `LLAMACPP_ENGINE_FACTORY`). Reflexe,
 * protože :ai-core na runtime při překladu nevidí: na Androidu může ležet v součásti z Google Play,
 * na desktopu by modul nad `shared` jinak tvořil kruh závislostí. Veřejná pro implementace
 * [ModelRuntimeLoader] mimo :ai-core (`PlayModelRuntime` v :ai-play-delivery).
 */
fun loadEngineFactory(classLoader: ClassLoader, className: String = LITERT_ENGINE_FACTORY): LlmEngineFactory =
    Class.forName(className, true, classLoader).getDeclaredConstructor().newInstance() as LlmEngineFactory

internal actual fun httpDownload(url: String, offset: Long, timeoutMs: Int): HttpDownload =
    UrlConnectionDownload(url, offset, timeoutMs)

/** `HttpURLConnection` přesměrování v rámci HTTPS následuje sám a hlavičku `Range` přenese. */
private class UrlConnectionDownload(url: String, offset: Long, timeoutMs: Int) : HttpDownload {

    private val connection = (URL(url).openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = true
        connectTimeout = timeoutMs
        readTimeout = timeoutMs
        if (offset > 0) setRequestProperty("Range", "bytes=$offset-")
    }

    private var input: InputStream? = null

    override suspend fun connect(): Int = connection.responseCode

    override val contentLength: Long get() = connection.contentLengthLong

    override val contentRange: String? get() = connection.getHeaderField("Content-Range")

    override suspend fun read(buffer: ByteArray): Int =
        (input ?: connection.inputStream.also { input = it }).read(buffer)

    override fun close() {
        runCatching { input?.close() }
        connection.disconnect()
    }
}

/** Android a desktop stahují soubor společně (`HttpURLConnection` do `.part`). */
internal actual fun modelFileDownloader(platform: LiteRtPlatform): ModelFileDownloader? = null
