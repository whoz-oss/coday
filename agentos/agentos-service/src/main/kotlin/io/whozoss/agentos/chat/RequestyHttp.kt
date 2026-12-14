package io.whozoss.agentos.chat

import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** OkHttp hooks for what Requesty needs in a body that the provider SDKs do not write. */
internal object RequestyHttp {
    private val mapper = JsonMapper()

    /** Requesty gives every Responses item a blank id, which Spring AI sends back: a blank id is not one to send. */
    val dropBlankItemIds =
        editBody { body ->
            body.path("input").filterIsInstance<ObjectNode>().forEach { if (it.path("id").asString("x").isBlank()) it.remove("id") }
        }

    private fun editBody(edit: (ObjectNode) -> Unit) =
        Interceptor { chain ->
            val request = chain.request()
            val sent = request.body ?: return@Interceptor chain.proceed(request)
            val json = mapper.readTree(Buffer().also { sent.writeTo(it) }.readByteArray()) as ObjectNode
            edit(json)
            chain.proceed(request.newBuilder().method(request.method, mapper.writeValueAsBytes(json).toRequestBody(sent.contentType())).build())
        }
}

/** The HTTP call in flight. Closing an SDK stream waits for its next byte and can leave the connection open: [cancel] cuts it. */
internal class InFlightCall : Interceptor {
    @Volatile
    private var call: Call? = null

    override fun intercept(chain: Interceptor.Chain): Response {
        call = chain.call()
        return chain.proceed(chain.request())
    }

    fun cancel() {
        call?.cancel()
    }
}
