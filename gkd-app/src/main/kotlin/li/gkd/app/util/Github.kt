package li.gkd.app.util

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.onUpload
import io.ktor.client.request.forms.ChannelProvider
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMessageBuilder
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import io.ktor.util.cio.readChannel
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

import li.gkd.app.text.UiStrings
import li.gkd.app.data.GithubPoliciesAsset
import li.songe.json5.Json5
import java.io.File
import java.io.IOException
import java.util.logging.Logger

private fun HttpMessageBuilder.setCommonHeaders(cookie: String) {
    header("Cookie", cookie)
    header("Referer", "https://github.com/gkd-kit/inspect/issues/46")
    header("Origin", "https://github.com")
    header(
        "User-Agent",
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36 Edg/125.0.0.0"
    )
}

private fun String.json5ToJsonString(): String {
    return json.encodeToString(Json5.parseToJsonElement(this))
}

@Suppress("PropertyName")
@Serializable
private data class UploadPoliciesAssetsResponse(
    val upload_url: String,
    val asset_upload_url: String,
    val asset_upload_authenticity_token: String,
    val asset: GithubPoliciesAsset,
    val form: Map<String, String>,
)

data class GithubCookieException(override val message: String) : Exception(message)

// Suppressed typed metadata preserves the original CancellationException instance.
private class GithubUploadConfirmedAsset(val asset: GithubPoliciesAsset) : Exception()

internal fun CancellationException.attachGithubUploadConfirmedAsset(asset: GithubPoliciesAsset) {
    addSuppressed(GithubUploadConfirmedAsset(asset))
}

internal fun CancellationException.githubUploadConfirmedAssetOrNull(): GithubPoliciesAsset? =
    suppressed.filterIsInstance<GithubUploadConfirmedAsset>().lastOrNull()?.asset

class GithubUploadHttpException(val statusCode: Int, message: String) : IOException(message)

// Every upload step must succeed; a rejected storage upload or asset confirmation would otherwise still yield a link.
private fun HttpResponse.requireUploadSuccess() {
    if (!status.isSuccess()) {
        throw GithubUploadHttpException(
            status.value,
            UiStrings.upload_http_status_failed(call.request.url.host, status.value),
        )
    }
}

internal fun validateGithubUploadFile(file: File): Long {
    require(file.isFile) { "Upload file does not exist" }
    val size = file.length()
    require(size in 1..Github.MAX_UPLOAD_BYTES) { UiStrings.file_too_large }
    return size
}

private class GithubCleanupFailure(val diagnostic: String) : IOException(diagnostic)

private val githubCleanupLogger = Logger.getLogger("li.gkd.app.util.Github")

private fun logGithubCleanupFailure(operation: String, diagnostic: String) {
    githubCleanupLogger.warning("GitHub upload cleanup failed ($operation): $diagnostic")
}

private suspend fun <T> bestEffortGithubCleanup(
    operation: String,
    confirmedAsset: GithubPoliciesAsset,
    action: suspend () -> T,
): T? {
    return try {
        action()
    } catch (cancelled: CancellationException) {
        cancelled.attachGithubUploadConfirmedAsset(confirmedAsset)
        throw cancelled
    } catch (failure: GithubCleanupFailure) {
        logGithubCleanupFailure(operation, failure.diagnostic)
        null
    } catch (failure: Exception) {
        val failureType = failure.javaClass.simpleName.ifBlank { "Exception" }
        logGithubCleanupFailure(operation, "request failed ($failureType)")
        null
    }
}

private suspend fun graphqlMutationPayload(
    httpClient: HttpClient,
    cookie: String,
    data: String,
    mutationField: String,
): JsonObject {
    val response = graphqlFetch(httpClient, cookie, data)
    if (!response.status.isSuccess()) {
        throw GithubCleanupFailure("HTTP " + response.status.value)
    }

    val result = try {
        json.decodeFromString<JsonElement>(response.bodyAsText())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        throw GithubCleanupFailure("invalid GraphQL response")
    }
    val resultObject = result as? JsonObject
        ?: throw GithubCleanupFailure("invalid GraphQL response")
    val errors = resultObject["errors"]
    if (errors != null && (errors !is JsonArray || errors.isNotEmpty())) {
        throw GithubCleanupFailure("GraphQL errors")
    }

    val dataObject = resultObject["data"] as? JsonObject
        ?: throw GithubCleanupFailure("missing GraphQL data")
    val payload = dataObject[mutationField]
    if (payload == null || payload is JsonNull) {
        throw GithubCleanupFailure("missing $mutationField payload")
    }
    return payload as? JsonObject
        ?: throw GithubCleanupFailure("invalid $mutationField payload")
}

private suspend fun graphqlFetch(
    httpClient: HttpClient,
    cookie: String,
    data: String,
): HttpResponse {
    return httpClient.post("https://github.com/_graphql") {
        setCommonHeaders(cookie)
        header("Accept", "application/json")
        header("Content-Type", "text/plain;charset=UTF-8")
        header("GitHub-Verified-Fetch", "true")
        setBody(data)
    }
}

object Github {
    const val MAX_UPLOAD_BYTES: Long = 32L * 1024 * 1024

    // https://github.com/lisonge/user-attachments
    suspend fun uploadFileToGithub(
        cookie: String,
        file: File,
        listener: ((progress: Float) -> Unit),
        httpClient: HttpClient = client,
        onConfirmedAsset: suspend (GithubPoliciesAsset) -> Unit = {},
    ): GithubPoliciesAsset {
        val size = validateGithubUploadFile(file)
        // prepare upload asset
        val policiesRawResp = httpClient.post("https://github.com/upload/policies/assets") {
            setCommonHeaders(cookie)
            header("GitHub-Verified-Fetch", "true")
            header("X-Requested-With", "XMLHttpRequest")
            setBody(MultiPartFormDataContent(formData {
                append("repository_id", "661952005")
                append("name", "file.zip")
                append("size", size.toString())
                append("content_type", "application/x-zip-compressed")
            }))
        }
        if (policiesRawResp.status == HttpStatusCode.Unauthorized) {
            throw GithubCookieException(UiStrings.github_cookie_expired)
        }
        policiesRawResp.requireUploadSuccess()
        val policiesResp = policiesRawResp.body<UploadPoliciesAssetsResponse>()

        // upload to s3 without materializing the archive in memory
        httpClient.post(policiesResp.upload_url) {
            // upload_url points to external storage, so GitHub credentials must not be sent.
            setBody(MultiPartFormDataContent(formData {
                policiesResp.form.forEach { (key, value) ->
                    append(key, value)
                }
                append("file", ChannelProvider(size) { file.readChannel() }, Headers.build {
                    append(HttpHeaders.ContentType, "application/x-zip-compressed")
                    append(HttpHeaders.ContentDisposition, "filename=\"file.zip\"")
                })
            }))
            onUpload { bytesSentTotal, contentLength ->
                listener(bytesSentTotal / (contentLength ?: size).toFloat())
            }
        }.requireUploadSuccess()

        // check assets
        val assetResp = httpClient.put("https://github.com" + policiesResp.asset_upload_url) {
            setCommonHeaders(cookie)
            header("Accept", "application/json")
            setBody(MultiPartFormDataContent(formData {
                append("authenticity_token", policiesResp.asset_upload_authenticity_token)
            }))
        }
        if (assetResp.status == HttpStatusCode.Unauthorized) {
            throw GithubCookieException(UiStrings.github_cookie_expired)
        }
        assetResp.requireUploadSuccess()
        try {
            onConfirmedAsset(policiesResp.asset)
        } catch (cancelled: CancellationException) {
            cancelled.attachGithubUploadConfirmedAsset(policiesResp.asset)
            throw cancelled
        }

        // Once confirmation succeeds, comment cleanup is best-effort and cannot invalidate the asset.
        val commentId = bestEffortGithubCleanup("create issue comment", policiesResp.asset) {
            val payload = graphqlMutationPayload(
                httpClient,
                cookie,
                """
                {
                    persistedQueryName: 'addCommentMutation',
                    query: 'edafa18ab5734f05c9893cbc92d0dfb1',
                    variables: {
                      connections: [
                        'client:I_kwDOJ3SWBc6viUWN:__Issue__backTimelineItems_connection(visibleEventsOnly:true)',
                      ],
                      input: {
                        body: '${policiesResp.asset.href}',
                        subjectId: 'I_kwDOJ3SWBc6viUWN',
                      },
                    },
                }
                """.json5ToJsonString(),
                mutationField = "addComment",
            )
            val id = ((payload["timelineEdge"] as? JsonObject)
                ?.get("node") as? JsonObject)
                ?.get("id") as? JsonPrimitive
            if (id == null || !id.isString) {
                throw GithubCleanupFailure("missing comment ID")
            }
            id.toString()
        } ?: return policiesResp.asset

        // Delay is needed before deleting the newly-created comment.
        try {
            delay(1000)
        } catch (cancelled: CancellationException) {
            cancelled.attachGithubUploadConfirmedAsset(policiesResp.asset)
            throw cancelled
        }

        // Each cleanup mutation is independent; a failure does not prevent the later delete.
        bestEffortGithubCleanup("unsubscribe from issue", policiesResp.asset) {
            graphqlMutationPayload(
                httpClient,
                cookie,
                """
                {
                    persistedQueryName: 'updateIssueSubscriptionMutation',
                    query: 'd0752b2e49295017f67c84f21bfe41a3',
                    variables: {
                        input: { state: 'UNSUBSCRIBED', subscribableId: 'I_kwDOJ3SWBc6viUWN' },
                    },
                }
                """.json5ToJsonString(),
                mutationField = "updateIssueSubscription",
            )
        }

        bestEffortGithubCleanup("delete issue comment", policiesResp.asset) {
            graphqlMutationPayload(
                httpClient,
                cookie,
                """
                {
                    persistedQueryName: 'deleteIssueCommentMutation',
                    query: 'b0f125991160e607a64d9407db9c01b3',
                    variables: {
                        connections: [
                            'client:I_kwDOJ3SWBc6viUWN:__Issue__frontTimelineItems_connection(visibleEventsOnly:true)',
                            'client:I_kwDOJ3SWBc6viUWN:__Issue__backTimelineItems_connection(visibleEventsOnly:true)',
                        ],
                        input: { id: $commentId },
                    },
                }
                """.json5ToJsonString(),
                mutationField = "deleteIssueComment",
            )
        }
        return policiesResp.asset
    }
}
