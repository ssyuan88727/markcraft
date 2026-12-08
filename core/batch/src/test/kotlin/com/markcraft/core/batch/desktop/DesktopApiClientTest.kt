package com.markcraft.core.batch.desktop

import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.result.AppResult
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DesktopApiClientTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `health and pair endpoints work without Bearer token and parse responses`() = runTest {
        val client = OkHttpDesktopApiClient(StandardTestDispatcher(testScheduler))
        val baseUrl = server.url("/").toString().trimEnd('/')

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "status": "ok",
                      "server_id": "srv_4060ti_01",
                      "server_name": "DESKTOP-4060TI",
                      "gpu_name": "RTX 4060 Ti",
                      "vram_free_mb": 14500,
                      "queue_length": 1
                    }
                    """.trimIndent(),
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "server_id": "srv_4060ti_01",
                      "server_name": "DESKTOP-4060TI",
                      "access_token": "tok_abc_123"
                    }
                    """.trimIndent(),
                ),
        )

        val healthRes = client.checkHealth(baseUrl)
        assertTrue(healthRes is AppResult.Success)
        assertEquals("RTX 4060 Ti", healthRes.getOrNull()!!.gpuName)
        assertEquals(14500, healthRes.getOrNull()!!.vramFreeMb)

        val healthReq = server.takeRequest()
        assertEquals("GET", healthReq.method)
        assertEquals("/v1/health", healthReq.path)
        assertNull(healthReq.getHeader("Authorization"))

        val pairRes = client.pair(baseUrl, pairingCode = "482910", deviceName = "Pixel 9")
        assertTrue(pairRes is AppResult.Success)
        assertEquals("tok_abc_123", pairRes.getOrNull()!!.accessToken)

        val pairReq = server.takeRequest()
        assertEquals("POST", pairReq.method)
        assertEquals("/v1/pair", pairReq.path)
        assertTrue(pairReq.body.readUtf8().contains("482910"))
    }

    @Test
    fun `detect and full job lifecycle inject Bearer token and handle polling, cancel, and binary download`() =
        runTest {
            val client = OkHttpDesktopApiClient(StandardTestDispatcher(testScheduler))
            val endpoint = DesktopActiveEndpoint(
                baseUrl = server.url("/").toString().trimEnd('/'),
                accessToken = "bearer_xyz",
            )

            // 1. /v1/detect
            server.enqueue(
                MockResponse().setBody(
                    """
                    {
                      "candidates": [
                        {"norm_left": 0.75, "norm_top": 0.85, "norm_right": 0.95, "norm_bottom": 0.95, "score": 0.91, "label": "TEXT"}
                      ]
                    }
                    """.trimIndent(),
                ),
            )
            // 2. POST /v1/jobs
            server.enqueue(MockResponse().setBody("""{"job_id":"job_r1","status":"QUEUED","backup_dir":"backups/2026-12-07/job_r1"}"""))
            // 3. POST /v1/jobs/job_r1/items
            server.enqueue(MockResponse().setBody("""{"ok":true}"""))
            // 4. POST /v1/jobs/job_r1/start
            server.enqueue(MockResponse().setBody("""{"ok":true}"""))
            // 5. GET /v1/jobs/job_r1
            server.enqueue(
                MockResponse().setBody(
                    """
                    {
                      "job_id": "job_r1",
                      "status": "COMPLETED",
                      "backup_dir": "backups/2026-12-07/job_r1",
                      "completed_count": 1,
                      "failed_count": 0,
                      "total_count": 1,
                      "items": [{"client_item_id": "101", "status": "COMPLETED"}]
                    }
                    """.trimIndent(),
                ),
            )
            // 6. GET /v1/jobs/job_r1/items/101/result
            val binaryResult = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            server.enqueue(MockResponse().setBody(Buffer().write(binaryResult)))
            // 7. POST /v1/jobs/job_r1/cancel
            server.enqueue(MockResponse().setBody("""{"ok":true}"""))

            val detectRes = client.detect(endpoint, byteArrayOf(1, 2, 3))
            assertTrue(detectRes is AppResult.Success)
            assertEquals(1, detectRes.getOrNull()!!.size)
            assertEquals(0.91f, detectRes.getOrNull()!!.first().score, 1e-4f)
            assertEquals("Bearer bearer_xyz", server.takeRequest().getHeader("Authorization"))

            val createRes = client.createJob(endpoint, BatchJobType.REMOVE, totalItems = 1)
            assertTrue(createRes is AppResult.Success)
            assertEquals("job_r1", createRes.getOrNull()!!.jobId)
            val createReq = server.takeRequest()
            assertEquals("/v1/jobs", createReq.path)
            assertEquals("Bearer bearer_xyz", createReq.getHeader("Authorization"))

            val tempFile = File.createTempFile("mc_api_test_", ".jpg").apply {
                writeBytes(byteArrayOf(9, 8, 7))
                deleteOnExit()
            }
            val uploadRes = client.uploadJobItem(
                endpoint = endpoint,
                remoteJobId = "job_r1",
                clientItemId = "101",
                imageFile = tempFile,
                displayName = "sample.jpg",
                maskPngBytes = byteArrayOf(5, 6),
                itemConfigJson = """{"opacity":0.5}""",
            )
            assertTrue(uploadRes is AppResult.Success)
            val uploadReq = server.takeRequest()
            assertEquals("/v1/jobs/job_r1/items", uploadReq.path)
            assertEquals("Bearer bearer_xyz", uploadReq.getHeader("Authorization"))
            tempFile.delete()

            assertTrue(client.startJob(endpoint, "job_r1") is AppResult.Success)
            assertEquals("/v1/jobs/job_r1/start", server.takeRequest().path)

            val statusRes = client.getJobStatus(endpoint, "job_r1")
            assertTrue(statusRes is AppResult.Success)
            assertEquals("COMPLETED", statusRes.getOrNull()!!.status)
            assertEquals("101", statusRes.getOrNull()!!.items.first().clientItemId)
            assertEquals("/v1/jobs/job_r1", server.takeRequest().path)

            val dlRes = client.downloadItemResult(endpoint, "job_r1", "101")
            assertTrue(dlRes is AppResult.Success)
            assertArrayEquals(binaryResult, dlRes.getOrNull())
            assertEquals("/v1/jobs/job_r1/items/101/result", server.takeRequest().path)

            assertTrue(client.cancelJob(endpoint, "job_r1") is AppResult.Success)
            assertEquals("/v1/jobs/job_r1/cancel", server.takeRequest().path)
        }
}
