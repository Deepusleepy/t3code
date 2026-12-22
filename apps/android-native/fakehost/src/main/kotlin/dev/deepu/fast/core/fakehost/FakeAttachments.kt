package dev.deepu.fast.core.fakehost

import dev.deepu.fast.core.net.OkHttpTransport
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

/**
 * The host's attachments as upstream serves them: `attachments.createUploadUrl` mints a pending id and a signed upload
 * URL, a POST of exactly the minted size stores the bytes, a message that names a pending id claims it under a new id,
 * `assets.createUrl` signs a URL for a claimed one, and a GET of that URL returns its bytes. The signed URLs carry their
 * own authority; requests need no other header.
 */
class FakeAttachments internal constructor(private val lock: Any, private val nowMs: () -> Long) {
  private class Pending(val id: String, val name: String, val mimeType: String, val sizeBytes: Long, val expiresAtMs: Long) {
    var bytes: ByteArray? = null
  }

  class Stored(val id: String, val name: String, val mimeType: String, val bytes: ByteArray)

  private val slots = HashMap<String, Pending>()
  private val pending = HashMap<String, Pending>()
  private val claimed = LinkedHashMap<String, Stored>()
  private val assets = HashMap<String, String>()
  private val served = HashMap<String, Stored>()
  private var minted = 0

  /** Signs URLs for files on the host's disk. */
  internal var hostFile: ((JsonObject) -> Reply)? = null

  /** Whether the host advertises uploads and answers the attachment methods. */
  @Volatile var enabled = true

  /** Every POST to an upload URL, in order: the token and the status it got. */
  val posts = ArrayList<Pair<String, Int>>()

  /** What messages claimed, by the id the host gave each. */
  val stored: Map<String, Stored>
    get() = synchronized(lock) { LinkedHashMap(claimed) }

  /** A client whose requests to the upload and asset routes this host answers in the caller's thread, with no network. */
  val transport: OkHttpTransport by lazy {
    OkHttpTransport(OkHttpClient.Builder().dispatcher(Dispatcher(Inline)).addInterceptor(Interceptor { chain -> answer(chain) }).build())
  }

  internal fun register(host: FakeHost) {
    host.onCall(MINT) { request -> if (enabled) mint(request.payload) else Reply.Die("unknown method $MINT") }
    host.onCall(ASSET) { request -> if (enabled) asset(request.payload) else Reply.Die("unknown method $ASSET") }
  }

  /** The message's attachments as the host stores them: each pending id becomes a new one under [owner], and the bytes move with it. */
  internal fun claim(owner: String, attachments: JsonElement?): JsonArray {
    val list = attachments as? JsonArray ?: return JsonArray(emptyList())
    return synchronized(lock) {
      JsonArray(
        list.map { element ->
          val attachment = element as? JsonObject ?: return@map element
          val id = attachment.string("id") ?: return@map element
          val upload = pending.remove(id)
          val bytes = upload?.bytes ?: return@map element
          val final = "$owner-${++minted}"
          claimed[final] = Stored(final, upload.name, upload.mimeType, bytes)
          JsonObject(LinkedHashMap(attachment).apply { put("id", JsonPrimitive(final)) })
        }
      )
    }
  }

  private fun mint(input: JsonObject): Reply =
    synchronized(lock) {
      val n = ++minted
      val upload = Pending("pending-$n", input.string("name")!!, input.string("mimeType")!!, (input["sizeBytes"] as JsonPrimitive).longOrNull!!, nowMs() + SLOT_MS)
      val token = "slot-$n"
      slots[token] = upload
      pending[upload.id] = upload
      Reply.Success(JsonObject(linkedMapOf("attachmentId" to JsonPrimitive(upload.id), "relativeUrl" to JsonPrimitive("$UPLOAD_ROUTE/$token"), "expiresAt" to JsonPrimitive(upload.expiresAtMs))))
    }

  /** A signed URL that answers [bytes] once asked. */
  internal fun serve(name: String, mimeType: String, bytes: ByteArray): String =
    synchronized(lock) {
      val token = "file-${++minted}"
      served[token] = Stored(token, name, mimeType, bytes)
      "$ASSET_ROUTE/$token/$name"
    }

  private fun asset(input: JsonObject): Reply =
    synchronized(lock) {
      val resource = input["resource"] as? JsonObject
      if (resource != null && resource.string("_tag") != "attachment") hostFile?.let { return@synchronized it(resource) }
      val id = (input["resource"] as? JsonObject)?.string("attachmentId")
      val stored = id?.let(claimed::get) ?: return@synchronized Reply.Fail(JsonObject(mapOf("_tag" to JsonPrimitive("AssetNotFoundError"), "message" to JsonPrimitive("No attachment $id."))))
      val token = "asset-${++minted}"
      assets[token] = stored.id
      Reply.Success(JsonObject(linkedMapOf("relativeUrl" to JsonPrimitive("$ASSET_ROUTE/$token/${stored.name}"), "expiresAt" to JsonPrimitive(nowMs() + SLOT_MS))))
    }

  private fun answer(chain: Interceptor.Chain): Response {
    val request = chain.request()
    val path = request.url.encodedPath
    val (status, body, type) =
      synchronized(lock) {
        when {
          request.method == "POST" && path.startsWith("$UPLOAD_ROUTE/") -> {
            val token = path.removePrefix("$UPLOAD_ROUTE/")
            val bytes = request.body?.let { body -> Buffer().also(body::writeTo).readByteArray() }
            val status = upload(token, bytes, request.body?.contentLength())
            posts += token to status
            Triple(status, ByteArray(0), null)
          }
          request.method == "GET" && path.startsWith("$ASSET_ROUTE/") -> {
            val token = path.removePrefix("$ASSET_ROUTE/").substringBefore('/')
            val stored = served[token] ?: assets[token]?.let(claimed::get)
            if (stored == null) Triple(404, ByteArray(0), null) else Triple(200, stored.bytes, stored.mimeType)
          }
          else -> Triple(404, ByteArray(0), null)
        }
      }
    return Response.Builder()
      .request(request)
      .protocol(Protocol.HTTP_1_1)
      .code(status)
      .message("")
      .body(body.toResponseBody(type?.toMediaType()))
      .build()
  }

  private fun upload(token: String, bytes: ByteArray?, declared: Long?): Int {
    val slot = slots[token] ?: return 404
    if (slot.expiresAtMs <= nowMs()) return 404
    if (declared != slot.sizeBytes || bytes == null || bytes.size.toLong() != slot.sizeBytes) return 400
    if (slot.id !in pending) return 404
    slot.bytes = bytes
    return 204
  }

  private object Inline : AbstractExecutorService() {
    override fun execute(command: Runnable) = command.run()

    override fun shutdown() = Unit

    override fun shutdownNow(): MutableList<Runnable> = mutableListOf()

    override fun isShutdown(): Boolean = false

    override fun isTerminated(): Boolean = false

    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
  }

  companion object {
    const val MINT = "attachments.createUploadUrl"
    const val ASSET = "assets.createUrl"
    const val UPLOAD_ROUTE = "/api/attachments/upload"
    const val ASSET_ROUTE = "/api/assets"
    private const val SLOT_MS = 15L * 60 * 1000
  }
}
