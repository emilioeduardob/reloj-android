package com.example.relojandroid.awtrix

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class AwtrixClient {

    private val client = HttpClient(CIO) {
        install(HttpTimeout) {
            requestTimeoutMillis = 10_000
            connectTimeoutMillis = 5_000
        }
    }

    /** Names, without extension, of the icons stored on the clock. */
    suspend fun icons(host: String): Set<String> {
        val response = client.get("http://$host/list?dir=/ICONS")
        check(response.status.isSuccess()) { "Clock answered ${response.status}" }
        return Json.parseToJsonElement(response.bodyAsText()).jsonArray
            .map { it.jsonObject.getValue("name").jsonPrimitive.content.substringBeforeLast('.') }
            .toSet()
    }

    /** Create or replace the custom app [name]. An empty [body] removes it. */
    suspend fun putApp(host: String, name: String, body: String) {
        val response = client.post("http://$host/api/custom?name=$name") {
            setBody(TextContent(body, ContentType.Application.Json))
        }
        check(response.status.isSuccess()) { "Clock answered ${response.status}" }
    }
}
