package io.legado.server

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class SubscriptionServiceHttpTest {

    @Test
    fun `subscription service allows user supplied intranet urls on first hop`() = runBlocking {
        val tempDb = Files.createTempFile("legado-sub-ssrf", ".sqlite").toString()
        try {
            val db = Database(tempDb)
            db.initialize("test-password-1234")
            // 不注入 fetcher：走真实 download，验证首跳内网地址不再被 SSRF 拦在门口。
            // 用本地未监听端口，连接会快速失败（connection refused），不会拖到超时。
            val service = SubscriptionService(db) {}
            val sub = db.saveSubscription(SubscriptionWriteRequest("http://127.0.0.1:1/sources.json", enabled = true))

            val err = assertThrows(Exception::class.java) {
                runBlocking { service.updateOne(sub.id) }
            }
            // 失败原因必须是连接层面，绝不再是「拒绝访问内网」——否则说明首跳放行没生效。
            assertFalse(err.message?.contains("拒绝访问内网") == true)
        } finally {
            Files.deleteIfExists(Path.of(tempDb))
        }
    }

    @Test
    fun `subscription service start and stop lifecycle`() = runBlocking {
        val tempDb = Files.createTempFile("legado-sub-lifecycle", ".sqlite").toString()
        try {
            val db = Database(tempDb)
            db.initialize("test-password-1234")
            val service = SubscriptionService(db) {}

            service.start()
            // Repeated start is a no-op
            service.start()
            service.stop()
        } finally {
            Files.deleteIfExists(Path.of(tempDb))
        }
    }
}
