package com.x8bit.bitwarden.data.vault.datasource.webdav

import com.bitwarden.core.data.util.asFailure
import com.bitwarden.core.data.util.asSuccess
import com.bitwarden.core.data.util.flatMap
import com.x8bit.bitwarden.data.auth.datasource.disk.AuthDiskSource
import com.x8bit.bitwarden.data.platform.datasource.disk.WebDavDiskSource
import com.x8bit.bitwarden.data.platform.datasource.disk.model.WebDavConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads and writes the single [WebDavVaultDocument] stored on the user's WebDAV server.
 *
 * All operations are serialized through a mutex so that concurrent read-modify-write cycles do not
 * overwrite each other, and the credentials used for the request always come from the currently
 * active account.
 */
@Singleton
class WebDavVaultStore @Inject constructor(
    private val json: Json,
    private val authDiskSource: AuthDiskSource,
    private val webDavDiskSource: WebDavDiskSource,
) {

    private val mutex = Mutex()

    private val httpClient: OkHttpClient = OkHttpClient
        .Builder()
        .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    /**
     * Reads the current document from the WebDAV server, returning an empty document when the file
     * does not exist yet.
     */
    suspend fun read(): Result<WebDavVaultDocument> = mutex.withLock {
        activeConfig()?.let { config -> readInternal(config = config) } ?: NO_CONFIG_ERROR.asFailure()
    }

    /**
     * Reads the current document using an explicit [config]. This is required during login, before
     * an active account exists that [read] could resolve.
     */
    suspend fun read(config: WebDavConfig): Result<WebDavVaultDocument> = mutex.withLock {
        readInternal(config = config)
    }

    /**
     * Reads the current document, applies [transform] to it and writes the result back to the
     * WebDAV server.
     */
    suspend fun modify(
        transform: (WebDavVaultDocument) -> WebDavVaultDocument,
    ): Result<WebDavVaultDocument> = mutex.withLock {
        val config = activeConfig() ?: return@withLock NO_CONFIG_ERROR.asFailure()
        modifyInternal(config = config, transform = transform)
    }

    /**
     * Reads, applies [transform] and writes the document using an explicit [config].
     */
    suspend fun modify(
        config: WebDavConfig,
        transform: (WebDavVaultDocument) -> WebDavVaultDocument,
    ): Result<WebDavVaultDocument> = mutex.withLock {
        modifyInternal(config = config, transform = transform)
    }

    private suspend fun modifyInternal(
        config: WebDavConfig,
        transform: (WebDavVaultDocument) -> WebDavVaultDocument,
    ): Result<WebDavVaultDocument> = readInternal(config = config).flatMap { document ->
        val updatedDocument = transform(document)
        writeInternal(config = config, document = updatedDocument)
            .flatMap { updatedDocument.asSuccess() }
    }

    private suspend fun readInternal(config: WebDavConfig): Result<WebDavVaultDocument> =
        withContext(Dispatchers.IO) {
            runCatching {
                val request = config
                    .toRequestBuilder()
                    .get()
                    .build()
                httpClient
                    .newCall(request)
                    .execute()
                    .use { response ->
                        when {
                            response.code == HTTP_CODE_NOT_FOUND -> WebDavVaultDocument()

                            response.isSuccessful -> response
                                .body
                                .string()
                                .takeIf { it.isNotBlank() }
                                ?.let { body -> decodeDocument(body = body) }
                                ?: WebDavVaultDocument()

                            else -> throw IOException(
                                "The WebDAV server returned code ${response.code}.",
                            )
                        }
                    }
            }
        }

    private suspend fun writeInternal(
        config: WebDavConfig,
        document: WebDavVaultDocument,
    ): Result<Unit> {
        val body = json.encodeToString(WebDavVaultDocument.serializer(), document)
        return withContext(Dispatchers.IO) {
            runCatching {
                val request = config
                    .toRequestBuilder()
                    .put(body.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                httpClient
                    .newCall(request)
                    .execute()
                    .use { response ->
                        if (!response.isSuccessful) {
                            throw IOException(
                                "The WebDAV server returned code ${response.code}.",
                            )
                        }
                    }
            }
        }
    }

    /**
     * Decodes a document that may have been written by another Bitwarden client.
     *
     * Sibling clients omit JSON keys whose value is null, while these models declare those keys as
     * nullable without default values, so every missing nullable key is filled in before decoding.
     */
    private fun decodeDocument(body: String): WebDavVaultDocument {
        val serializer = WebDavVaultDocument.serializer()
        return json.decodeFromJsonElement(
            deserializer = serializer,
            element = fillMissingNullableFields(
                descriptor = serializer.descriptor,
                element = normalizeDocumentAttachments(json.parseToJsonElement(body)),
            ),
        )
    }

    /**
     * Normalises the `attachments` field of every cipher in a document read from the WebDAV server.
     *
     * The Bitwarden web/CLI clients serialise attachments as a `{id: encryptedFileName}` object
     * dictionary (the CipherRequest wire shape), while [SyncResponseJson.Cipher] declares it as a
     * `List<Attachment>`. The list serializer rejects the object shape, which made the whole
     * document fail to decode and broke sync for vaults containing imported ciphers. Accept both
     * shapes here, at the storage boundary, so a document written by any sibling client can be
     * read. Rewriting the document later (writeInternal -> encodeToString) permanently heals it.
     */
    private fun normalizeDocumentAttachments(element: JsonElement): JsonElement {
        val root = element as? JsonObject ?: return element
        val ciphers = root["ciphers"] as? JsonArray ?: return root
        val normalized = ciphers.map { cipherElement ->
            val cipher = cipherElement as? JsonObject ?: return@map cipherElement
            val attachments = cipher["attachments"] ?: return@map cipherElement
            // Arrays and null are already the expected shape; leave them untouched.
            if (attachments !is JsonObject) return@map cipherElement
            val array = JsonArray(attachments.entries.map { (id, fileName) ->
                buildJsonObject {
                    put("id", JsonPrimitive(id))
                    put(
                        "fileName",
                        fileName.takeIf { it !is JsonObject && it !is JsonArray } ?: JsonNull,
                    )
                    put("url", JsonNull)
                    put("key", JsonNull)
                    put("size", JsonPrimitive(0))
                    put("sizeName", JsonNull)
                }
            })
            JsonObject(cipher.toMutableMap().apply { put("attachments", array) })
        }
        return JsonObject(root.toMutableMap().apply { put("ciphers", JsonArray(normalized)) })
    }

    private fun fillMissingNullableFields(
        descriptor: SerialDescriptor,
        element: JsonElement,
    ): JsonElement {
        if (descriptor.kind == StructureKind.LIST) {
            val items = element as? JsonArray ?: return element
            val itemDescriptor = descriptor.getElementDescriptor(index = 0)
            return JsonArray(
                items.map { item -> fillMissingNullableFields(itemDescriptor, item) },
            )
        }

        if (descriptor.kind != StructureKind.CLASS && descriptor.kind != StructureKind.OBJECT) {
            return element
        }

        val source = element as? JsonObject ?: return element
        val filled = source.toMutableMap()
        for (index in 0 until descriptor.elementsCount) {
            val name = descriptor.getElementName(index = index)
            val childDescriptor = descriptor.getElementDescriptor(index = index)
            val child = filled[name]
            when {
                child == null -> if (childDescriptor.isNullable) filled[name] = JsonNull
                else -> filled[name] = fillMissingNullableFields(childDescriptor, child)
            }
        }
        return JsonObject(filled)
    }

    private fun activeConfig(): WebDavConfig? = authDiskSource
        .userState
        ?.activeUserId
        ?.let { userId -> webDavDiskSource.getConfig(userId = userId) }

    private fun WebDavConfig.toRequestBuilder(): Request.Builder = Request
        .Builder()
        .url(url = "${serverUrl}/$WEB_DAV_VAULT_FILE_NAME")
        .header(name = "Authorization", value = Credentials.basic(username, password))
}

private const val TIMEOUT_SECONDS = 30L

private const val HTTP_CODE_NOT_FOUND = 404

private const val WEB_DAV_VAULT_FILE_NAME = "bitwarden-vault.json"

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

private val NO_CONFIG_ERROR = IOException("No WebDAV account is configured for the active user.")
