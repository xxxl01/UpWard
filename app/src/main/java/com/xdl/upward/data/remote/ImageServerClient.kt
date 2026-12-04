package com.xdl.upward.data.remote

import com.xdl.upward.data.repository.ConfigRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** 图片服务器配置：地址、数据源、令牌全部来自设置页，不写死。令牌只存本机，不进备份。 */
data class ImageServerConfig(
    val baseUrl: String,
    val source: String,
    val token: String
) {
    val isConfigured: Boolean get() = baseUrl.isNotBlank() && source.isNotBlank() && token.isNotBlank()

    companion object {
        const val KEY_URL = "image_server_url"
        const val KEY_SOURCE = "image_server_source"
        const val KEY_TOKEN = "image_server_token"

        suspend fun load(configRepository: ConfigRepository): ImageServerConfig = ImageServerConfig(
            baseUrl = configRepository.getValue(KEY_URL).orEmpty().trim().trimEnd('/'),
            source = configRepository.getValue(KEY_SOURCE).orEmpty().trim(),
            token = configRepository.getValue(KEY_TOKEN).orEmpty().trim()
        )
    }
}

class ImageServerException(message: String) : Exception(message)

/**
 * 图片服务接口（Bearer 令牌）：
 * 列表 GET /api/resources/items、下载 GET /api/resources/download、上传 POST /api/resources。
 * 路径参数统一交给 HttpUrl 编码；显示/下载用 file，上传用 path。
 */
class ImageServerClient(private val config: ImageServerConfig) {
    companion object {
        private val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
        private val octetStream = "application/octet-stream".toMediaType()
        // 单张图片下载上限，避免误读超大文件撑爆内存
        const val MAX_DOWNLOAD_BYTES = 30L * 1024 * 1024
    }

    private fun urlBuilder(path: String): okhttp3.HttpUrl.Builder {
        val base = (config.baseUrl + path).toHttpUrlOrNull()
            ?: throw ImageServerException("图片服务器地址格式不正确")
        return base.newBuilder().addQueryParameter("source", config.source)
    }

    private fun request(url: okhttp3.HttpUrl): Request.Builder =
        Request.Builder().url(url).header("Authorization", "Bearer ${config.token}")

    private fun errorFor(code: Int): ImageServerException = ImageServerException(
        when (code) {
            401 -> "令牌无效或已过期（401）"
            403 -> "权限不足（403）"
            404 -> "图片不存在（404）"
            409 -> "文件名冲突（409）"
            413 -> "上传文件超出服务器限制（413）"
            else -> "服务器返回 $code"
        }
    )

    /** 根目录下的文件名列表。 */
    suspend fun listFiles(): List<String> = withContext(Dispatchers.IO) {
        val url = urlBuilder("/api/resources/items")
            .addQueryParameter("path", "/")
            .addQueryParameter("only", "files")
            .build()
        execute(request(url).get().build()) { response ->
            val text = response.body?.string().orEmpty()
            val json = try { JSONObject(text) } catch (e: Exception) { throw ImageServerException("服务器返回的列表格式不正确") }
            // 目录里没有文件时服务器返回 {}（没有 files 字段）或 files 为 null，按空列表处理
            val files = json.optJSONArray("files") ?: return@execute emptyList()
            (0 until files.length()).map { files.getString(it) }
        }
    }

    /** 按文件名倒序（数字段按数值比较）取前 count 个文件名。 */
    suspend fun latestFiles(count: Int): List<String> =
        listFiles().sortedWith(NaturalNameComparator.reversed()).take(count)

    suspend fun download(fileName: String): ByteArray = withContext(Dispatchers.IO) {
        val url = urlBuilder("/api/resources/download")
            .addQueryParameter("file", "/$fileName")
            .addQueryParameter("inline", "true")
            .build()
        execute(request(url).get().build()) { response ->
            val body = response.body ?: throw ImageServerException("服务器没有返回图片内容")
            if (body.contentLength() > MAX_DOWNLOAD_BYTES) throw ImageServerException("图片超过 30MB，已跳过")
            body.bytes()
        }
    }

    /** 请求体直接是图片原始字节，不包 multipart。override=false：重名返回 409。 */
    suspend fun upload(fileName: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        val url = urlBuilder("/api/resources")
            .addQueryParameter("path", "/$fileName")
            .addQueryParameter("override", "false")
            .build()
        execute(request(url).post(bytes.toRequestBody(octetStream)).build()) { }
    }

    private fun <T> execute(request: Request, handle: (okhttp3.Response) -> T): T {
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw errorFor(response.code)
                return handle(response)
            }
        } catch (e: ImageServerException) {
            throw e
        } catch (e: java.io.IOException) {
            throw ImageServerException("无法连接图片服务器：${e.message ?: "网络错误"}")
        }
    }
}

/** 自然排序：连续数字按数值比较，其余按字符比较（photo-9 < photo-10）。 */
object NaturalNameComparator : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            if (a[i].isDigit() && b[j].isDigit()) {
                var ie = i
                while (ie < a.length && a[ie].isDigit()) ie++
                var je = j
                while (je < b.length && b[je].isDigit()) je++
                val na = a.substring(i, ie).trimStart('0')
                val nb = b.substring(j, je).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb)
                if (c != 0) return c
                i = ie
                j = je
            } else {
                if (a[i] != b[j]) return a[i].compareTo(b[j])
                i++
                j++
            }
        }
        return (a.length - i) - (b.length - j)
    }
}
