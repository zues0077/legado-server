package io.legado.server

import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.cookies.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 回归测试：书源「搜索规则体检」端点 `POST /api/sources/hub-check`。
 *
 * 这个端点是生产诊断数据的入口 —— 现状是「1739 个书源只有 5.3% 搜得到书」，
 * 而 41.1% 直接抛错。要能逐个源回答「搜到没 / 没搜到是为什么」，就必须把
 * **三态分类**（OK / EMPTY / FAILED）与**错误归类**（network / ssrf / url_option /
 * js_error / parse_query / json …）落成契约，不能被后续重构悄悄改掉。
 *
 * 三个层次分别锁：
 * 1. 路由契约：未登录 401、正常返回结构（total / checkedAt / keyword / results）；
 * 2. 分类映射**纯函数**（`classifyHubCheckError` / `summarizeHubCheckError`）的
 *    判据逐条对应生产实测的 224 条 ERR 形态；
 * 3. 三态端到端：注入假 fetcher 的 `RuleRunner`，让「有结果 / 0 结果 / 抛错」三种源
 *    各自得到 OK / EMPTY / FAILED，无需触网。
 */
class HubCheckRouteTest {

    private suspend fun setupAuthenticatedClient(client: HttpClient, password: String) {
        val resp = client.post("/api/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(LoginRequest(password))
        }
        assertEquals(HttpStatusCode.OK, resp.status)
    }

    // ------------------------------------------------------------------
    // 1. 路由契约：未登录 401
    // ------------------------------------------------------------------

    @Test
    fun `hub-check requires authentication`() = testApplication {
        val dbPath = Files.createTempFile("legado-hubcheck-unauth", ".sqlite").toString()
        val tempDir = Files.createTempDirectory("legado-hubcheck-covers")
        try {
            val config = ServerConfig(
                host = "0.0.0.0", port = 8080, databasePath = dbPath,
                coverCacheDirectory = tempDir, webDavDirectory = tempDir.resolve("webdav"),
                initialAdminPassword = "test-password-1234", secureCookies = false,
            )
            application { legadoApplication(config) }
            val client = createClient {
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            }

            val resp = client.post("/api/sources/hub-check") {
                contentType(ContentType.Application.Json)
                setBody(HubCheckRequest())
            }
            assertEquals(HttpStatusCode.Unauthorized, resp.status)
        } finally {
            Files.deleteIfExists(Path.of(dbPath))
            tempDir.toFile().deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 2. 路由契约：返回结构与三态分类（注入假 fetcher，不触网）
    // ------------------------------------------------------------------

    /**
     * 三种书源各一，分别命中 OK / EMPTY / FAILED：
     * - `https://ok.example`  → 返回 1 条，`bookList: $.data` 取出 ⇒ status=OK, resultCount=1；
     * - `https://empty.example` → 返回 `{"data":[]}` ⇒ 跑通但 0 条 ⇒ status=EMPTY；
     * - `https://bad.example` → fetcher 抛 `RuleExecutionException("上游返回 HTTP 404")`
     *   ⇒ FAILED，category=http_4xx，error 含状态码。
     */
    @Test
    fun `hub-check classifies ok empty and failed sources with categories`() = testApplication {
        val dbPath = Files.createTempFile("legado-hubcheck-route", ".sqlite").toString()
        val tempDir = Files.createTempDirectory("legado-hubcheck-covers")
        try {
            val runner = RuleRunner { url ->
                when {
                    url.contains("ok.example") ->
                        """{"data":[{"title":"满级魔帝","id":"1","url":"/book/1"}]}"""
                    url.contains("empty.example") -> """{"data":[]}"""
                    url.contains("bad.example") -> throw RuleExecutionException("上游返回 HTTP 404")
                    else -> error("unexpected url: $url")
                }
            }
            val config = ServerConfig(
                host = "0.0.0.0", port = 8080, databasePath = dbPath,
                coverCacheDirectory = tempDir, webDavDirectory = tempDir.resolve("webdav"),
                initialAdminPassword = "test-password-1234", secureCookies = false,
            )
            application { legadoApplication(config, injectedRunner = runner) }
            val client = createClient {
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; explicitNulls = false }) }
                install(HttpCookies)
            }
            setupAuthenticatedClient(client, "test-password-1234")

            val sources = listOf(
                """{"bookSourceUrl":"https://ok.example","bookSourceName":"有结果源","searchUrl":"/search?key={{key}}","ruleSearch":{"bookList":"$.data","name":"$.title","bookUrl":"$.url"}}""",
                """{"bookSourceUrl":"https://empty.example","bookSourceName":"零结果源","searchUrl":"/search?key={{key}}","ruleSearch":{"bookList":"$.data","name":"$.title","bookUrl":"$.url"}}""",
                """{"bookSourceUrl":"https://bad.example","bookSourceName":"故障源","searchUrl":"/search?key={{key}}","ruleSearch":{"bookList":"$.data","name":"$.title","bookUrl":"$.url"}}""",
            )
            val importResp = client.post("/api/sources/import") {
                contentType(ContentType.Application.Json)
                setBody(ImportRequest(sources))
            }
            assertEquals(HttpStatusCode.OK, importResp.status)

            val resp = client.post("/api/sources/hub-check") {
                contentType(ContentType.Application.Json)
                setBody(HubCheckRequest(keyword = "我的", timeoutMs = 5000L))
            }
            assertEquals(HttpStatusCode.OK, resp.status)
            val body = resp.body<HubCheckResponse>()

            assertEquals(3, body.total)
            assertEquals("我的", body.keyword)
            assertTrue("checkedAt 应是毫秒时间戳", body.checkedAt > 0L)
            assertEquals(3, body.results.size)

            val byId = body.results.associateBy { it.id }
            val ok = byId.getValue("https://ok.example")
            assertEquals("OK", ok.status)
            assertEquals(1, ok.resultCount)
            assertNull("成功路径不应带 category", ok.category)
            assertNull("成功路径不应带 error", ok.error)

            val empty = byId.getValue("https://empty.example")
            assertEquals("EMPTY", empty.status)
            assertEquals(0, empty.resultCount)
            assertNull(empty.category)

            val failed = byId.getValue("https://bad.example")
            assertEquals("FAILED", failed.status)
            assertEquals("http_4xx", failed.category)
            assertNotNull("失败必须带错误摘要", failed.error)
            assertTrue("错误摘要应含 HTTP 状态码，实际：${failed.error}", failed.error!!.contains("404"))
            assertEquals(0, failed.resultCount)
        } finally {
            Files.deleteIfExists(Path.of(dbPath))
            tempDir.toFile().deleteRecursively()
        }
    }

    /** `ids` 过滤：只体检指定书源（与 `health-check` 口径一致）。 */
    @Test
    fun `hub-check honors ids filter`() = testApplication {
        val dbPath = Files.createTempFile("legado-hubcheck-filter", ".sqlite").toString()
        val tempDir = Files.createTempDirectory("legado-hubcheck-covers")
        try {
            val runner = RuleRunner { _ -> """{"data":[]}""" }
            val config = ServerConfig(
                host = "0.0.0.0", port = 8080, databasePath = dbPath,
                coverCacheDirectory = tempDir, webDavDirectory = tempDir.resolve("webdav"),
                initialAdminPassword = "test-password-1234", secureCookies = false,
            )
            application { legadoApplication(config, injectedRunner = runner) }
            val client = createClient {
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; explicitNulls = false }) }
                install(HttpCookies)
            }
            setupAuthenticatedClient(client, "test-password-1234")

            client.post("/api/sources/import") {
                contentType(ContentType.Application.Json)
                setBody(
                    ImportRequest(
                        listOf(
                            """{"bookSourceUrl":"https://a.example","bookSourceName":"A","searchUrl":"/s?k={{key}}","ruleSearch":{"bookList":"$.data","name":"$.title","bookUrl":"$.url"}}""",
                            """{"bookSourceUrl":"https://b.example","bookSourceName":"B","searchUrl":"/s?k={{key}}","ruleSearch":{"bookList":"$.data","name":"$.title","bookUrl":"$.url"}}""",
                        )
                    )
                )
            }

            val resp = client.post("/api/sources/hub-check") {
                contentType(ContentType.Application.Json)
                setBody(HubCheckRequest(ids = listOf("https://b.example"), keyword = "我的"))
            }
            assertEquals(HttpStatusCode.OK, resp.status)
            val body = resp.body<HubCheckResponse>()
            assertEquals(1, body.total)
            assertEquals("https://b.example", body.results.single().id)
            assertEquals("EMPTY", body.results.single().status)
        } finally {
            Files.deleteIfExists(Path.of(dbPath))
            tempDir.toFile().deleteRecursively()
        }
    }

    /** 不存在的 id 不报错（与 `health-check` 一致：过滤后为空列表即返回 total=0）。 */
    @Test
    fun `hub-check with unknown ids returns empty result list`() = testApplication {
        val dbPath = Files.createTempFile("legado-hubcheck-unknown", ".sqlite").toString()
        val tempDir = Files.createTempDirectory("legado-hubcheck-covers")
        try {
            val runner = RuleRunner { _ -> """{"data":[]}""" }
            val config = ServerConfig(
                host = "0.0.0.0", port = 8080, databasePath = dbPath,
                coverCacheDirectory = tempDir, webDavDirectory = tempDir.resolve("webdav"),
                initialAdminPassword = "test-password-1234", secureCookies = false,
            )
            application { legadoApplication(config, injectedRunner = runner) }
            val client = createClient {
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; explicitNulls = false }) }
                install(HttpCookies)
            }
            setupAuthenticatedClient(client, "test-password-1234")

            val resp = client.post("/api/sources/hub-check") {
                contentType(ContentType.Application.Json)
                setBody(HubCheckRequest(ids = listOf("https://nonexistent.example")))
            }
            assertEquals(HttpStatusCode.OK, resp.status)
            assertEquals(0, resp.body<HubCheckResponse>().total)
        } finally {
            Files.deleteIfExists(Path.of(dbPath))
            tempDir.toFile().deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // 3. 错误归类纯函数（逐条对应生产实测的 ERR 形态）
    // ------------------------------------------------------------------

    /** 每条判据都取自**生产实测的错误消息原文**（220 条 ERR 的真实样本）。 */
    @Test
    fun `classifyHubCheckError maps real production error shapes`() {
        val cases: List<Pair<Throwable, String>> = listOf(
            // —— 网络类（68 条）——
            RuleExecutionException("javax.net.ssl.SSLHandshakeException: PKIX path building failed") to "network",
            RuleExecutionException("java.net.SocketTimeoutException: request timed out") to "network",
            RuleExecutionException("java.net.UnknownHostException: no such host") to "network",
            RuleExecutionException("无法解析 书源 域名: bad.example (DNS解析失败)") to "network",
            RuleExecutionException("java.net.ConnectException: Connection refused") to "network",
            // —— SSRF（12 条）——
            RuleExecutionException("拒绝访问内网或本机地址") to "ssrf",
            // —— 上游 HTTP（4xx 36 条 / 5xx 9 条）——
            RuleExecutionException("上游返回 HTTP 404") to "http_4xx",
            RuleExecutionException("上游返回 HTTP 403") to "http_4xx",
            RuleExecutionException("上游返回 HTTP 502") to "http_5xx",
            // —— URL/选项未解析（33 条）——
            RuleExecutionException("URL 格式无效或包含未解析变量: /api-search,{ 'method': 'POST' }") to "url_option",
            RuleExecutionException("URL 解析失败: https://x.example/a?b={} (Illegal character in path)") to "url_option",
            RuleExecutionException("重定向次数超过限制") to "url_option",
            // —— JS 沙箱报错（35 条）——
            RuleExecutionException(
                "searchUrl JS 计算未返回有效地址：TypeError: Cannot find function headers in object <!DOCTYPE html>"
            ) to "js_error",
            RuleExecutionException("SyntaxError: invalid flag 'a' after regular expression (rule.js#1)") to "js_error",
            RuleExecutionException("ReferenceError: \"QDSign\" is not defined.") to "js_error",
            RuleExecutionException("ReferenceError: \"org\" is not defined.") to "js_error",
            RuleExecutionException("ReferenceError: \"cache\" is not defined.") to "js_error",
            // —— 选择器/路径解析（21 条）——
            RuleExecutionException(
                "Could not parse query 'tag.tr||id.bookdetail': unexpected character"
            ) to "parse_query",
            RuleExecutionException("Invalid path: $..books[*] (missing)") to "parse_query",
            // —— JSON 结构不符（3 条）——
            RuleExecutionException(
                "Element class kotlinx.serialization.json.JsonLiteral is not a JsonObject"
            ) to "json",
            // —— 其它 ——
            RuleExecutionException("String must not be empty") to "json",
            RuleExecutionException("Invalid header name: \"@js\\") to "other",
            RuleExecutionException("restricted header name: \"Connection\"") to "other",
        )
        for ((error, expected) in cases) {
            assertEquals(
                "「${error.message}」应归类为 $expected",
                expected,
                classifyHubCheckError(error),
            )
        }
        // null 异常（理论上不该出现）也必须给出兜底分类而不是崩
        assertEquals("other", classifyHubCheckError(null))
    }

    /** 错误摘要必须**截断到 300 字符内、单行化**（大段堆栈会把响应体撑爆）。 */
    @Test
    fun `summarizeHubCheckError truncates long messages and collapses newlines`() {
        val long = RuleExecutionException("line1\nline2\n" + "x".repeat(1000))
        val summary = summarizeHubCheckError(long)
        assertTrue("摘要应 ≤ ${HUB_CHECK_ERROR_MAX_CHARS} 字符，实际 ${summary.length}", summary.length <= HUB_CHECK_ERROR_MAX_CHARS)
        assertTrue("摘要不得含换行", !summary.contains('\n'))
        assertTrue("摘要应以省略号收尾", summary.endsWith("…"))
        // 空 message 的异常也要有可读摘要（用类名兜底），而不是空串
        val blank = summarizeHubCheckError(RuleExecutionException("   "))
        assertTrue("空 message 应回退到类名", blank.isNotEmpty())
    }

    /** 分类必须是**纯函数**：同一个异常反复调用结论一致（无隐藏状态）。 */
    @Test
    fun `classifyHubCheckError is deterministic and order independent`() {
        val err = RuleExecutionException("上游返回 HTTP 503")
        assertEquals(classifyHubCheckError(err), classifyHubCheckError(err))
        assertEquals("http_5xx", classifyHubCheckError(err))
    }
}
