package zed.rainxch.details.data.translation

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText

internal class KtorGoogleHttpTransport(
    private val httpClient: () -> HttpClient,
) : GoogleHttpTransport {
    override suspend fun get(
        url: String,
        headers: Map<String, String>,
    ): PlainHttpResponse {
        val response =
            httpClient().get(url) {
                headers.forEach { (name, value) -> header(name, value) }
            }
        val headerMap = mutableMapOf<String, List<String>>()
        response.headers.entries().forEach { (name, values) -> headerMap[name] = values }
        return PlainHttpResponse(
            statusCode = response.status.value,
            headers = headerMap,
            body = response.bodyAsText(),
        )
    }
}
