package io.whozoss.agentos.chat

import okhttp3.Interceptor
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/**
 * OkHttp hook that sends the items of a Responses request without the `id` and the `status` they had in the answer.
 * Nothing is stored by the provider, so an id refers to nothing, and Requesty gives blank ones, which it refuses back.
 * An item is then the same on the next turns, where it is rebuilt from the case events, so the cached prefix holds.
 */
internal object ResponsesItems {
    private val mapper = JsonMapper()

    val withoutIds =
        Interceptor { chain ->
            val request = chain.request()
            val sent = checkNotNull(request.body) { "A Responses request has a body" }
            val body = mapper.readTree(Buffer().also { sent.writeTo(it) }.readByteArray())
            body.path("input").filterIsInstance<ObjectNode>().forEach { it.remove(listOf("id", "status")) }
            chain.proceed(
                request.newBuilder().method(request.method, mapper.writeValueAsBytes(body).toRequestBody(sent.contentType())).build(),
            )
        }
}
