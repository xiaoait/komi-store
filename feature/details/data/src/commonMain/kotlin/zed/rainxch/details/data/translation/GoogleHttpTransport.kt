package zed.rainxch.details.data.translation

data class PlainHttpResponse(
    val statusCode: Int,
    val headers: Map<String, List<String>>,
    val body: String,
)

interface GoogleHttpTransport {
    suspend fun get(
        url: String,
        headers: Map<String, String>,
    ): PlainHttpResponse
}
