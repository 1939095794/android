package com.x8bit.bitwarden.data.auth.repository.util

import com.bitwarden.network.model.JwtTokenDataJson
import kotlinx.serialization.json.Json
import java.util.Base64
import java.util.UUID

/**
 * The number of seconds that a locally generated WebDAV access token remains valid for. This is
 * deliberately very long, since the token is only used to carry the local user's identity and can
 * never be refreshed against a real Bitwarden server.
 */
internal const val WEB_DAV_TOKEN_EXPIRATION_SECONDS: Int = 315_360_000

/**
 * The authentication method recorded on the locally generated access token. It lets the network
 * layer recognize a WebDAV session, which has no real Bitwarden server to refresh a token against.
 */
internal const val WEB_DAV_AUTHENTICATION_METHOD: String = "webdav"

/**
 * A stand-in email verification token handed back when an account is being created against a
 * WebDAV server. A WebDAV server cannot send a verification email, so the registration flow is
 * allowed to continue straight to choosing a master password.
 */
internal const val WEB_DAV_LOCAL_VERIFICATION_TOKEN: String = "webdav-local-verification-token"

private const val WEB_DAV_JWT_HEADER = """{"alg":"none","typ":"JWT"}"""

/**
 * Creates a stable user ID for the WebDAV account identified by [serverUrl] and [username], so that
 * logging in again with the same credentials resumes the same local vault.
 */
internal fun createWebDavUserId(
    serverUrl: String,
    username: String,
): String = UUID
    .nameUUIDFromBytes("webdav:${serverUrl}:${username}".toByteArray(Charsets.UTF_8))
    .toString()

/**
 * Creates a structurally valid JWT that carries the identity of the local WebDAV user. The token is
 * never sent to a server; it only needs to survive [com.bitwarden.network.util.parseJwtTokenDataOrNull].
 */
internal fun createWebDavAccessToken(
    userId: String,
    email: String,
    expirationAsEpochTime: Int,
): String {
    val payload = Json.encodeToString(
        JwtTokenDataJson.serializer(),
        JwtTokenDataJson(
            userId = userId,
            email = email,
            isEmailVerified = true,
            name = null,
            expirationAsEpochTime = expirationAsEpochTime,
            hasPremium = true,
            authenticationMethodsReference = listOf(WEB_DAV_AUTHENTICATION_METHOD),
        ),
    )
    val encoder = Base64.getUrlEncoder().withoutPadding()
    val header = encoder.encodeToString(WEB_DAV_JWT_HEADER.toByteArray(Charsets.UTF_8))
    val body = encoder.encodeToString(payload.toByteArray(Charsets.UTF_8))
    return "$header.$body."
}
