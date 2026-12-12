package com.nodeseek.app.data.tgcloud.remote

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class TgCloudDaemonPythonIntegrationTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun assumePython3Available() {
        val ok = runCatching {
            val p = ProcessBuilder("python3", "-c", "import sys; raise SystemExit(0 if sys.version_info >= (3, 8) else 1)").start()
            p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
        }.getOrDefault(false)
        Assume.assumeTrue("Python 3.8+ is required for live daemon integration tests", ok)
    }

    private fun writeDaemonScript(workDir: File): File {
        val scriptFile = File(workDir, TgCloudDaemonScriptBuilder.REMOTE_SCRIPT_NAME)
        scriptFile.writeText(TgCloudDaemonScriptBuilder.buildPythonDaemonScript(), StandardCharsets.UTF_8)
        return scriptFile
    }

    private fun runPython(
        args: List<String>,
        env: Map<String, String> = emptyMap(),
    ): Pair<Int, String> {
        val pb = ProcessBuilder(listOf("python3") + args).apply {
            redirectErrorStream(true)
            environment().putAll(env)
        }
        val proc = pb.start()
        val output = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        assertTrue("python3 timed out: $output", proc.waitFor(25, TimeUnit.SECONDS))
        return proc.exitValue() to output
    }

    private fun runSh(script: String, fakeHome: File): Pair<Int, String> {
        val proc = ProcessBuilder("/bin/sh", "-c", script).apply {
            environment()["HOME"] = fakeHome.absolutePath
            redirectErrorStream(true)
        }.start()
        val output = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        assertTrue("sh timed out: $output", proc.waitFor(25, TimeUnit.SECONDS))
        return proc.exitValue() to output
    }

    private fun HttpExchange.respond(
        status: Int,
        body: String,
        contentType: String = "application/json; charset=utf-8",
        extraHeaders: Map<String, List<String>> = emptyMap(),
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        responseHeaders.set("Content-Type", contentType)
        extraHeaders.forEach { (k, vals) -> vals.forEach { responseHeaders.add(k, it) } }
        if (status == 304) {
            sendResponseHeaders(304, -1)
            close()
            return
        }
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private fun startMockServer(handler: (HttpExchange) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            try {
                handler(ex)
            } catch (t: Throwable) {
                ex.respond(500, """{"error":"${t.message}"}""")
            }
        }
        server.start()
        return server
    }

    @Test
    fun `generated python script compiles cleanly has zero restock or secret vault references and reports version`() {
        assumePython3Available()
        val dir = Files.createTempDirectory("tgcloud_syntax_").toFile()
        try {
            val scriptText = TgCloudDaemonScriptBuilder.buildPythonDaemonScript()
            assertFalse("Must never reference FlareSolverr", scriptText.contains("flaresolverr", ignoreCase = true))
            assertFalse("Must never reference OverseasApiSecretVault", scriptText.contains("OverseasApiSecretVault"))
            assertFalse("Must never reference ForumWatchActivitySecretVault", scriptText.contains("ForumWatchActivitySecretVault"))
            assertFalse("Must never touch restock daemon", scriptText.contains("anode_restockd"))
            assertFalse("Must never touch ~/.anode/restock", scriptText.contains(".anode/restock"))

            val scriptFile = writeDaemonScript(dir)
            val (rc1, out1) = runPython(listOf("-m", "py_compile", scriptFile.absolutePath))
            assertEquals("py_compile failed: $out1", 0, rc1)

            val (rc2, out2) = runPython(listOf(scriptFile.absolutePath, "--version"))
            assertEquals(0, rc2)
            assertEquals(TgCloudDaemonScriptBuilder.CURRENT_SCRIPT_VERSION.toString(), out2.trim())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `staging pull round-trip enforces 0700 and 0600 permissions and uninstall leaves restock untouched`() {
        assumePython3Available()
        val fakeHome = Files.createTempDirectory("tgcloud_stage_home_").toFile()
        try {
            // Create a sibling restock directory to verify strict isolation
            val restockDir = File(fakeHome, ".anode/restock").apply { mkdirs() }
            val restockSentinel = File(restockDir, "config.json").apply { writeText("""{"keep":"restock"}""") }

            val statePayload = """{"scriptVersion":1,"daemonPid":null,"startedAtEpochMillis":100,"lastHeartbeatEpochMillis":200,"statusCommandConflictDisabled":false,"modules":{},"watermarks":{}}"""
            val eventsPayload = """{"id":"e1","telegramType":"RADAR_KEYWORD_HIT","dedupKey":"kw:1:dmit","title":"old","occurredAtEpochMillis":1000}""" + "\n" +
                """{"id":"e2","telegramType":"RADAR_KEYWORD_HIT","dedupKey":"kw:2:dmit","title":"new","occurredAtEpochMillis":2500}""" + "\n"

            val stageScript = TgCloudDaemonScriptBuilder.buildStageFilesViaPythonScript(
                listOf(
                    TgCloudDaemonScriptBuilder.StagedRemoteFile(
                        fileName = TgCloudDaemonScriptBuilder.REMOTE_STATE_NAME,
                        payloadBytes = statePayload.toByteArray(StandardCharsets.UTF_8),
                        modeOctal = "600",
                    ),
                    TgCloudDaemonScriptBuilder.StagedRemoteFile(
                        fileName = TgCloudDaemonScriptBuilder.REMOTE_EVENTS_NAME,
                        payloadBytes = eventsPayload.toByteArray(StandardCharsets.UTF_8),
                        modeOctal = "600",
                    ),
                ),
            )
            val (rcStage, outStage) = runSh(stageScript, fakeHome)
            assertEquals("staging failed: $outStage", 0, rcStage)

            val tgDir = File(fakeHome, ".anode/tg_monitor")
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(tgDir.toPath())))
            val stateFile = File(tgDir, TgCloudDaemonScriptBuilder.REMOTE_STATE_NAME)
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(stateFile.toPath())))
            assertEquals(statePayload, stateFile.readText(StandardCharsets.UTF_8))

            val pullScript = TgCloudDaemonScriptBuilder.buildPullStatusScript(
                includePayloads = true,
                afterEpochMillis = 1500L,
            )
            val (rcPull, outPull) = runSh(pullScript, fakeHome)
            assertEquals("pull failed: $outPull", 0, rcPull)
            val pullStatus = TgCloudDaemonScriptBuilder.parsePullStatusOutput(outPull)
            assertNotNull(pullStatus)

            val decodedState = TgCloudDaemonScriptBuilder.extractMarkedGzipBase64Text(
                rawOutput = outPull,
                beginMarker = TgCloudDaemonScriptBuilder.STATE_B64_BEGIN_MARKER,
                endMarker = TgCloudDaemonScriptBuilder.STATE_B64_END_MARKER,
            )
            assertEquals(statePayload, decodedState)

            val decodedEvents = TgCloudDaemonScriptBuilder.extractMarkedGzipBase64Text(
                rawOutput = outPull,
                beginMarker = TgCloudDaemonScriptBuilder.EVENTS_B64_BEGIN_MARKER,
                endMarker = TgCloudDaemonScriptBuilder.EVENTS_B64_END_MARKER,
            )
            assertNotNull(decodedEvents)
            assertFalse("Old event <= 1500 must be filtered out", decodedEvents!!.contains("\"e1\""))
            assertTrue("New event > 1500 must be kept", decodedEvents.contains("\"e2\""))

            // Uninstall TG monitor and verify sibling restock dir stays 100% untouched
            val (rcUn, outUn) = runSh(TgCloudDaemonScriptBuilder.buildUninstallAndWipeScript(), fakeHome)
            assertEquals("uninstall failed: $outUn", 0, rcUn)
            assertFalse("tg_monitor dir must be wiped", tgDir.exists())
            assertTrue("Sibling restock config must remain completely untouched", restockSentinel.exists())
            assertEquals("""{"keep":"restock"}""", restockSentinel.readText())
        } finally {
            fakeHome.deleteRecursively()
        }
    }

    @Test
    fun `rss keyword hit respects exclude words category safe regex and ETag 304`() {
        assumePython3Available()
        val workDir = Files.createTempDirectory("tgcloud_rss_").toFile()
        val rssPhase = AtomicInteger(1)
        val sentTelegram = CopyOnWriteArrayList<String>()
        val sawIfNoneMatch = CopyOnWriteArrayList<String>()

        val server = startMockServer { ex ->
            val path = ex.requestURI.path
            when {
                path == "/rss.xml" -> {
                    val inm = ex.requestHeaders.getFirst("If-None-Match")
                    if (!inm.isNullOrBlank()) sawIfNoneMatch.add(inm)
                    when (rssPhase.get()) {
                        1 -> ex.respond(
                            200,
                            """
                            <rss version="2.0"><channel>
                              <item><title>[出] 旧贴 DMIT Pro</title><link>https://www.nodeseek.com/post-100-1</link><category>trade</category><description>old</description></item>
                            </channel></rss>
                            """.trimIndent(),
                            contentType = "application/xml",
                            extraHeaders = mapOf("ETag" to listOf("\"etag-v1\"")),
                        )
                        2 -> ex.respond(
                            200,
                            """
                            <rss version="2.0"><channel>
                              <item><title>[收] DMIT LAX Pro</title><link>https://www.nodeseek.com/post-101-1</link><category>trade</category><description>排除词命中</description></item>
                              <item><title>[出] DMIT LAX.Pro.Tiny 36.9刀</title><link>https://www.nodeseek.com/post-102-1</link><category>trade</category><description>明盘出</description></item>
                              <item><title>[日常] DMIT 闲聊</title><link>https://www.nodeseek.com/post-103-1</link><category>daily</category><description>非交易版</description></item>
                              <item><title>BWH-9929 限量款</title><link>https://www.nodeseek.com/post-104-1</link><category>info</category><description>正则命中</description></item>
                            </channel></rss>
                            """.trimIndent(),
                            contentType = "application/xml",
                            extraHeaders = mapOf("ETag" to listOf("\"etag-v2\"")),
                        )
                        else -> ex.respond(304, "")
                    }
                }
                path.endsWith("/sendMessage") -> {
                    sentTelegram.add(ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText())
                    ex.respond(200, """{"ok":true,"result":{"message_id":1}}""")
                }
                else -> ex.respond(404, "{}")
            }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val scriptFile = writeDaemonScript(workDir)
            val configFile = File(workDir, "config.json")
            configFile.writeText(
                """
                {
                  "schemaVersion": 1,
                  "serverAlias": "TestVPS",
                  "pollingTier": "standard",
                  "interactiveStatusCommandEnabled": false,
                  "selectedTelegramTypes": ["RADAR_KEYWORD_HIT"],
                  "pushChannels": {
                    "telegram": { "enabled": true, "botToken": "123:TEST", "chatId": "999", "apiBaseUrl": "$base" }
                  },
                  "keywordRules": [
                    { "id": 1, "keyword": "DMIT", "excludeWords": "收, 求", "categorySlug": "trade", "matchMode": "CONTAINS", "isEnabled": true },
                    { "id": 2, "keyword": "(a+)+", "excludeWords": "", "categorySlug": "", "matchMode": "REGEX", "isEnabled": true },
                    { "id": 3, "keyword": "bwh-\\d{4}", "excludeWords": "", "categorySlug": "", "matchMode": "REGEX", "isEnabled": true }
                  ]
                }
                """.trimIndent(),
            )
            val env = mapOf(
                "ANODE_TGCLOUD_NODESEEK_RSS_URL" to "$base/rss.xml",
                "ANODE_TGCLOUD_NODESEEK_ORIGIN" to base,
            )

            // Pass 1: seeds baseline without spamming old post 100
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals(0, sentTelegram.size)

            // Pass 2: hits post 102 (CONTAINS in trade) & post 104 (safe REGEX); skips 101 (exclude) & 103 (wrong category)
            rssPhase.set(2)
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals("Expected exactly 2 keyword hits, got: $sentTelegram", 2, sentTelegram.size)
            assertTrue(sentTelegram[0].contains("post-102-1"))
            assertTrue(sentTelegram[1].contains("post-104-1"))
            assertTrue("Expected ETag If-None-Match header", sawIfNoneMatch.contains("\"etag-v1\""))

            // Pass 3: 304 Not Modified sends zero duplicates
            rssPhase.set(3)
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals(2, sentTelegram.size)
            assertTrue(sawIfNoneMatch.contains("\"etag-v2\""))
        } finally {
            server.stop(0)
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `inbox polls unread count deduplicates reply and mention rotates cookies and trips single-alert CF 403 circuit breaker`() {
        assumePython3Available()
        val workDir = Files.createTempDirectory("tgcloud_inbox_cf_").toFile()
        val phase = AtomicInteger(1)
        val sentTelegram = CopyOnWriteArrayList<String>()
        val observedCookies = CopyOnWriteArrayList<String>()

        val server = startMockServer { ex ->
            val path = ex.requestURI.path
            ex.requestHeaders.getFirst("Cookie")?.let { observedCookies.add(it) }
            when {
                path == "/api/notification/unread-count" -> {
                    when (phase.get()) {
                        1 -> ex.respond(200, """{"success":true,"unreadCount":{"all":0,"reply":0,"at":0,"message":0}}""")
                        2 -> ex.respond(
                            200,
                            """{"success":true,"unreadCount":{"all":3,"reply":1,"at":1,"message":1}}""",
                            extraHeaders = mapOf("Set-Cookie" to listOf("session=rotated_v2; Path=/; HttpOnly")),
                        )
                        else -> ex.respond(
                            403,
                            "<html><title>Just a moment...</title><body>cf-browser-verification</body></html>",
                            contentType = "text/html",
                            extraHeaders = mapOf("cf-mitigated" to listOf("challenge")),
                        )
                    }
                }
                path == "/api/notification/reply-to-me/list" -> {
                    if (phase.get() == 1) {
                        ex.respond(200, """{"success":true,"data":[{"id":10,"viewed":true,"post_id":500,"title":"Old","floor_id":2,"commenter_name":"bob"}]}""")
                    } else {
                        ex.respond(200, """{"success":true,"data":[{"id":11,"viewed":false,"post_id":777,"title":"出小鸡","floor_id":5,"commenter_name":"alice"}]}""")
                    }
                }
                path == "/api/notification/at-me/list" -> {
                    if (phase.get() == 1) {
                        ex.respond(200, """{"success":true,"data":[{"id":20,"viewed":true,"post_id":500,"title":"Old","floor_id":2,"commenter_name":"bob"}]}""")
                    } else {
                        // id=21 duplicates (777, 5) from reply -> must be deduped; id=22 is distinct -> must alert
                        ex.respond(
                            200,
                            """{"success":true,"data":[
                              {"id":21,"viewed":false,"post_id":777,"title":"出小鸡","floor_id":5,"commenter_name":"alice"},
                              {"id":22,"viewed":false,"post_id":888,"title":"求评测","floor_id":3,"commenter_name":"carol"}
                            ]}""",
                        )
                    }
                }
                path == "/api/notification/message/list" -> {
                    if (phase.get() == 1) {
                        ex.respond(200, """{"success":true,"msgArray":[{"id":30,"sender_id":2001,"sender_name":"dave","receiver_id":900,"content":"old","viewed":true}]}""")
                    } else {
                        ex.respond(
                            200,
                            """{"success":true,"msgArray":[
                              {"id":31,"sender_id":900,"sender_name":"me","receiver_id":2001,"content":"self","viewed":false},
                              {"id":32,"sender_id":2001,"sender_name":"dave","receiver_id":900,"content":"明盘多少","viewed":false},
                              {"id":33,"sender_id":1,"sender_name":"系统通知","receiver_id":900,"content":"系统广播","viewed":false,"is_system":true}
                            ]}""",
                        )
                    }
                }
                path == "/rss.xml" -> {
                    val rssId = if (phase.get() < 4) 50 else 51
                    ex.respond(
                        200,
                        """<rss version="2.0"><channel><item><title>[出] DMIT-CF存活验证</title><link>https://www.nodeseek.com/post-$rssId-1</link><category>trade</category></item></channel></rss>""",
                        contentType = "application/xml",
                    )
                }
                path.endsWith("/sendMessage") -> {
                    sentTelegram.add(ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText())
                    ex.respond(200, """{"ok":true}""")
                }
                else -> ex.respond(404, "{}")
            }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val scriptFile = writeDaemonScript(workDir)
            File(workDir, "config.json").writeText(
                """
                {
                  "schemaVersion": 1,
                  "serverAlias": "HK-Node",
                  "pollingTier": "standard",
                  "interactiveStatusCommandEnabled": false,
                  "selectedTelegramTypes": ["FORUM_REPLY", "FORUM_MENTION", "DIRECT_MESSAGE", "RADAR_KEYWORD_HIT"],
                  "pushChannels": {
                    "telegram": { "enabled": true, "botToken": "123:TEST", "chatId": "999", "apiBaseUrl": "$base" }
                  },
                  "nodeSeekAuth": {
                    "cookies": {"session": "initial_v1"},
                    "boundUid": 900,
                    "boundUsername": "me"
                  },
                  "keywordRules": [
                    { "id": 1, "keyword": "DMIT", "categorySlug": "trade", "matchMode": "CONTAINS", "isEnabled": true }
                  ]
                }
                """.trimIndent(),
            )
            val env = mapOf(
                "ANODE_TGCLOUD_NODESEEK_ORIGIN" to base,
                "ANODE_TGCLOUD_NODESEEK_RSS_URL" to "$base/rss.xml",
            )

            // Pass 1: baseline seed
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals(0, sentTelegram.size)

            // Pass 2: reply(777:5), mention(888:3, deduping 777:5), DM(32, skipping self 31) => 3 pushes + cookie rotated
            phase.set(2)
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals("Expected 3 inbox pushes (reply + distinct mention + DM, skipping system DM): $sentTelegram", 3, sentTelegram.size)
            assertTrue(sentTelegram.any { it.contains("帖子新回复") && it.contains("777") })
            assertTrue(sentTelegram.any { it.contains("@提及通知") && it.contains("888") })
            assertTrue(sentTelegram.any { it.contains("新私信") && it.contains("明盘多少") })
            assertFalse("System DM row (is_system=true) must be skipped", sentTelegram.any { it.contains("系统广播") })

            val stateAfterRotate = json.parseToJsonElement(File(workDir, "state.json").readText()).jsonObject
            assertEquals(
                "rotated_v2",
                stateAfterRotate["_rotatedNodeSeekCookies"]!!.jsonObject["session"]!!.jsonPrimitive.content,
            )

            // Pass 3: CF 403 -> INBOX enters PAUSED_CF_CHALLENGE and sends AT MOST ONE alert; also verifies rotated cookie was sent!
            phase.set(3)
            observedCookies.clear()
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertTrue("Expected rotated_v2 cookie to be sent", observedCookies.any { it.contains("session=rotated_v2") })
            assertEquals("Expected 1 circuit-breaker alert added", 4, sentTelegram.size)
            assertTrue(sentTelegram.last().contains("安全验证已暂停"))
            val st3 = json.parseToJsonElement(File(workDir, "state.json").readText()).jsonObject
            assertEquals("PAUSED_CF_CHALLENGE", st3["modules"]!!.jsonObject["INBOX"]!!.jsonObject["status"]!!.jsonPrimitive.content)

            // Pass 4: INBOX stays paused (ZERO extra CF alerts) while RADAR_KEYWORD (public RSS) STILL runs and fires post-51!
            phase.set(4)
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals("Expected ONLY the RSS keyword hit (no 2nd CF alert): $sentTelegram", 5, sentTelegram.size)
            assertTrue(sentTelegram.last().contains("DMIT-CF存活验证"))
            val st4 = json.parseToJsonElement(File(workDir, "state.json").readText()).jsonObject
            assertEquals("PAUSED_CF_CHALLENGE", st4["modules"]!!.jsonObject["INBOX"]!!.jsonObject["status"]!!.jsonPrimitive.content)
            assertEquals("HEALTHY", st4["modules"]!!.jsonObject["RADAR_KEYWORD"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        } finally {
            server.stop(0)
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `tracked topic extracts temp-script skips self comments and alerts on new floor`() {
        assumePython3Available()
        val workDir = Files.createTempDirectory("tgcloud_tracked_").toFile()
        val sentTelegram = CopyOnWriteArrayList<String>()

        val tempJson = """
            {
              "user": {"member_id": 900, "member_name": "me"},
              "postData": {
                "postId": 4242,
                "postPage": 1,
                "postPageCount": 1,
                "title": "追更测试帖",
                "categoryWord": "交易",
                "comments": [
                  {"commentId": 1, "floorIndex": 5, "poster": {"uid": 900, "name": "me"}, "markdown": "自己顶一下"},
                  {"commentId": 2, "floorIndex": 6, "poster": {"uid": 1001, "name": "buyerA"}, "markdown": "已PM收了"}
                ]
              }
            }
        """.trimIndent()
        val b64 = Base64.getEncoder().encodeToString(tempJson.toByteArray(StandardCharsets.UTF_8))

        val server = startMockServer { ex ->
            when {
                ex.requestURI.path == "/post-4242-1" -> ex.respond(
                    200,
                    """<html><body><script id="temp-script" type="application/json">$b64</script></body></html>""",
                    contentType = "text/html",
                )
                ex.requestURI.path.endsWith("/sendMessage") -> {
                    sentTelegram.add(ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText())
                    ex.respond(200, """{"ok":true}""")
                }
                else -> ex.respond(404, "{}")
            }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val scriptFile = writeDaemonScript(workDir)
            File(workDir, "config.json").writeText(
                """
                {
                  "schemaVersion": 1,
                  "serverAlias": "SG-VPS",
                  "interactiveStatusCommandEnabled": false,
                  "selectedTelegramTypes": ["RADAR_TRACKED_REPLY"],
                  "pushChannels": {
                    "telegram": { "enabled": true, "botToken": "123:TEST", "chatId": "999", "apiBaseUrl": "$base" }
                  },
                  "nodeSeekAuth": { "cookies": {"session": "ok"}, "boundUid": 900, "boundUsername": "me" },
                  "trackedTopics": [
                    { "topicId": 4242, "title": "追更测试帖", "categoryName": "交易", "lastKnownFloor": 4, "isActive": true }
                  ]
                }
                """.trimIndent(),
            )
            val env = mapOf("ANODE_TGCLOUD_NODESEEK_ORIGIN" to base)

            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals(1, sentTelegram.size)
            assertTrue(sentTelegram[0].contains("追更贴新回复 (+1)"))
            assertTrue(sentTelegram[0].contains("buyerA"))
            assertTrue(sentTelegram[0].contains("#6"))

            // Second run: floor watermark is now 6 -> zero duplicate alerts
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals(1, sentTelegram.size)
        } finally {
            server.stop(0)
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `telegram status command validates chat and thread redacts secrets and auto-disables after 3x 409 conflict`() {
        assumePython3Available()
        val workDir = Files.createTempDirectory("tgcloud_status_cmd_").toFile()
        val getUpdatesCalls = AtomicInteger(0)
        val return409 = AtomicInteger(0)
        val sentTelegram = CopyOnWriteArrayList<String>()

        val server = startMockServer { ex ->
            val path = ex.requestURI.path
            when {
                path.endsWith("/getUpdates") -> {
                    getUpdatesCalls.incrementAndGet()
                    if (return409.get() == 1) {
                        ex.respond(409, """{"ok":false,"error_code":409,"description":"Conflict: terminated by other getUpdates request"}""")
                    } else {
                        ex.respond(
                            200,
                            """
                            {
                              "ok": true,
                              "result": [
                                {"update_id": 1, "message": {"chat": {"id": 111111}, "message_thread_id": 42, "text": "/status"}},
                                {"update_id": 2, "message": {"chat": {"id": 999888}, "message_thread_id": 99, "text": "/status"}},
                                {"update_id": 3, "message": {"chat": {"id": 999888}, "message_thread_id": 42, "text": "/status@anode_test_bot"}}
                              ]
                            }
                            """.trimIndent(),
                        )
                    }
                }
                path.endsWith("/sendMessage") -> {
                    sentTelegram.add(ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText())
                    ex.respond(200, """{"ok":true}""")
                }
                else -> ex.respond(404, "{}")
            }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val scriptFile = writeDaemonScript(workDir)
            File(workDir, "config.json").writeText(
                """
                {
                  "schemaVersion": 1,
                  "serverAlias": "Tokyo-01",
                  "pollingTier": "fast",
                  "interactiveStatusCommandEnabled": true,
                  "selectedTelegramTypes": [],
                  "pushChannels": {
                    "telegram": {
                      "enabled": true,
                      "botToken": "SUPER_SECRET_BOT_TOKEN_123",
                      "chatId": "999888",
                      "messageThreadId": 42,
                      "botUsername": "anode_test_bot",
                      "apiBaseUrl": "$base"
                    }
                  },
                  "nodeSeekAuth": { "cookieHeader": "session=TOP_SECRET_COOKIE_XYZ" },
                  "seekMailOtpConfig": { "enabled": false, "apiKey": "TOP_SECRET_SEEKMAIL_KEY" }
                }
                """.trimIndent(),
            )

            // Pass 1: ONLY update_id=3 (exact chat 999888 + thread 42) receives reply; zero secrets leaked!
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once")).first)
            assertEquals("Only authorized chat+thread should get /status reply", 1, sentTelegram.size)
            val reply = sentTelegram[0]
            assertTrue(reply.contains("Anode 7×24 云端监控状态"))
            assertTrue(reply.contains("Tokyo-01"))
            assertFalse("Must never leak botToken", reply.contains("SUPER_SECRET_BOT_TOKEN_123"))
            assertFalse("Must never leak cookie", reply.contains("TOP_SECRET_COOKIE_XYZ"))
            assertFalse("Must never leak seekMail key", reply.contains("TOP_SECRET_SEEKMAIL_KEY"))

            // Passes 2, 3, 4: 3 consecutive HTTP 409 Conflict responses -> auto-disable getUpdates
            return409.set(1)
            repeat(3) {
                assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once")).first)
            }
            val stateAfter3 = json.parseToJsonElement(File(workDir, "state.json").readText()).jsonObject
            assertEquals(true, stateAfter3["statusCommandConflictDisabled"]!!.jsonPrimitive.booleanOrNull)
            val callsAfter3 = getUpdatesCalls.get()

            // Pass 5: getUpdates MUST NOT be called again, while --test-push (sendMessage) STILL works!
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once")).first)
            assertEquals("getUpdates must stay disabled after 3x 409", callsAfter3, getUpdatesCalls.get())

            val (rcTestPush, outTestPush) = runPython(
                listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--test-push"),
            )
            assertEquals("test-push should still succeed after getUpdates auto-disable: $outTestPush", 0, rcTestPush)
            assertEquals(2, sentTelegram.size)
            assertTrue(sentTelegram.last().contains("测试推送"))
        } finally {
            server.stop(0)
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `fleet probe enforces 2-strike offline debounce recovery and billing cycle traffic alert across Nezha v1 and Komari`() {
        assumePython3Available()
        val workDir = Files.createTempDirectory("tgcloud_probe_").toFile()
        val probeOnline = AtomicInteger(1)
        val trafficUsedBytes = CopyOnWriteArrayList(listOf(100L * 1024 * 1024 * 1024L))
        val sentTelegram = CopyOnWriteArrayList<String>()

        val server = startMockServer { ex ->
            val path = ex.requestURI.path
            when {
                path == "/nezha/api/v1/server" -> {
                    val online = probeOnline.get() == 1
                    val used = trafficUsedBytes.last()
                    ex.respond(
                        200,
                        """
                        {
                          "success": true,
                          "data": [{
                            "id": 7,
                            "name": "LAX-Pro",
                            "country_code": "US",
                            "online": $online,
                            "state": { "net_in_transfer": $used, "net_out_transfer": 0, "uptime": 3600 }
                          }]
                        }
                        """.trimIndent(),
                    )
                }
                path == "/komari/api/nodes" -> ex.respond(
                    200,
                    """{"status":"success","data":[{"uuid":"km-1","name":"HK-Komari","region":"HK","traffic_limit":107374182400}]}""",
                )
                path == "/komari/api/rpc2" -> {
                    val online = probeOnline.get() == 1
                    ex.respond(
                        200,
                        """{"jsonrpc":"2.0","id":2,"result":{"km-1":{"online":$online,"network":{"totalDown":95000000000,"totalUp":0},"uptime":500}}}""",
                    )
                }
                path.endsWith("/sendMessage") -> {
                    sentTelegram.add(ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText())
                    ex.respond(200, """{"ok":true}""")
                }
                else -> ex.respond(404, "{}")
            }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val scriptFile = writeDaemonScript(workDir)
            File(workDir, "config.json").writeText(
                """
                {
                  "schemaVersion": 1,
                  "serverAlias": "MonitorVPS",
                  "interactiveStatusCommandEnabled": false,
                  "selectedTelegramTypes": ["PROBE_OFFLINE", "PROBE_RECOVERED", "TRAFFIC_THRESHOLD"],
                  "pushChannels": {
                    "telegram": { "enabled": true, "botToken": "123:TEST", "chatId": "999", "apiBaseUrl": "$base" }
                  },
                  "probePanels": [
                    { "id": "nz1", "name": "NezhaV1", "baseUrl": "$base/nezha", "panelType": "NEZHA_V1", "apiToken": "tok", "notifyOnOffline": true, "notifyOnRecovery": true, "enabled": true },
                    { "id": "km1", "name": "KomariPanel", "baseUrl": "$base/komari", "panelType": "KOMARI", "apiToken": "", "notifyOnOffline": true, "notifyOnRecovery": true, "enabled": true }
                  ],
                  "renewalTargets": [
                    { "assetId": "a1", "assetName": "LAX-Pro", "linkedProbeKey": "nz1:7", "monthlyTrafficQuotaGb": 1000.0, "trafficResetDay": 1 }
                  ]
                }
                """.trimIndent(),
            )

            // Pass 1: Both online; Komari is already >= 88% traffic so 1 traffic alert fires
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once")).first)
            assertEquals("Only Komari >=80% traffic alert on Pass 1", 1, sentTelegram.size)
            assertTrue(sentTelegram[0].contains("流量预警"))
            assertTrue(sentTelegram[0].contains("HK-Komari"))

            // Pass 2: First offline strike -> MUST NOT fire PROBE_OFFLINE yet (2-strike debounce!)
            probeOnline.set(0)
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once")).first)
            assertEquals("1st offline strike must be debounced", 1, sentTelegram.size)

            // Pass 3: Second consecutive offline strike -> fires PROBE_OFFLINE for both nodes!
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once")).first)
            assertEquals("2nd offline strike must alert both nodes", 3, sentTelegram.size)
            assertTrue(sentTelegram.drop(1).all { it.contains("探针离线") })

            // Pass 4: Third offline check -> deduped (zero extra alerts)
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once")).first)
            assertEquals(3, sentTelegram.size)

            // Pass 5: Back online -> fires PROBE_RECOVERED for both nodes!
            probeOnline.set(1)
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once")).first)
            assertEquals(5, sentTelegram.size)
            assertTrue(sentTelegram.drop(3).all { it.contains("探针恢复") })
        } finally {
            server.stop(0)
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `overseas LET filter community lottery classifier RDAP renewal and SeekMail OTP work end to end`() {
        assumePython3Available()
        val workDir = Files.createTempDirectory("tgcloud_extras_").toFile()
        val phase = AtomicInteger(1)
        val sentTelegram = CopyOnWriteArrayList<String>()
        val futureMs = System.currentTimeMillis() + 86_400_000L * 2
        val pastMs = System.currentTimeMillis() - 86_400_000L
        val soonExpiry = LocalDate.now().plusDays(2).toString()

        val server = startMockServer { ex ->
            val path = ex.requestURI.path
            when {
                path == "/let.rss" -> {
                    val xml = if (phase.get() == 1) {
                        """<rss version="2.0"><channel><item><title>Old Deal $10/yr KVM</title><link>https://lowendtalk.com/discussion/1</link><guid>let-old</guid></item></channel></rss>"""
                    } else {
                        """
                        <rss version="2.0"><channel>
                          <item><title>99.9% Uptime High powered Cloud 20+ locations world wide</title><link>https://lowendtalk.com/discussion/2</link><guid>let-spam</guid><description>LowEndTalk 海外服务器与 VPS 促销情报</description></item>
                          <item><title>[WTB] Looking for a cheap VPS in Tokyo</title><link>https://lowendtalk.com/discussion/3</link><guid>let-wtb</guid><description></description></item>
                          <item><title>RackNerd 2vCPU / 2GB RAM NVMe KVM - $18/year</title><link>https://lowendtalk.com/discussion/4</link><guid>let-good</guid><dc:creator xmlns:dc="http://purl.org/dc/elements/1.1/">RackNerd</dc:creator><description>Great LA KVM deal</description></item>
                        </channel></rss>
                        """.trimIndent()
                    }
                    ex.respond(200, xml, contentType = "application/xml")
                }
                path == "/ns.rss" -> {
                    val xml = if (phase.get() == 1) {
                        """<rss version="2.0"><channel><item><title>旧贴</title><link>https://www.nodeseek.com/post-500-1</link></item></channel></rss>"""
                    } else {
                        """
                        <rss version="2.0"><channel>
                          <item><title>已过期抽奖</title><link>https://www.nodeseek.com/post-501-1</link><description>链接 https://www.nodeseek.com/lucky?post=501&amp;time=$pastMs</description></item>
                          <item><title>裸工具首页讨论</title><link>https://www.nodeseek.com/post-502-1</link><description>看看 https://www.nodeseek.com/lucky 怎么用</description></item>
                          <item><title>周年庆抽一台日本小鸡</title><link>https://www.nodeseek.com/post-503-1</link><description>点击 https://www.nodeseek.com/jump?to=https%3A%2F%2Fwww.nodeseek.com%2Flucky%3Fpost%3D503%26time%3D$futureMs</description></item>
                        </channel></rss>
                        """.trimIndent()
                    }
                    ex.respond(200, xml, contentType = "application/xml")
                }
                path == "/rdap/example.org" -> ex.respond(
                    200,
                    """{"ldhName":"example.org","events":[{"eventAction":"expiration","eventDate":"${soonExpiry}T00:00:00Z"}]}""",
                )
                path == "/seek/openapi/v1/mails/unread" -> {
                    val auth = ex.requestHeaders.getFirst("Authorization")
                    if (auth != "Bearer seek_key_ok") {
                        ex.respond(401, """{"error":"unauthorized"}""")
                    } else if (phase.get() == 1) {
                        ex.respond(200, """{"data":[{"id":10,"fromAddress":"old@svc.com","toAddress":"u@seek.li","subject":"Old code 111111","bodyText":"Your verification code is 111111"}]}""")
                    } else if (phase.get() == 2) {
                        // Summary omits bodyText/bodyHtml -> daemon must fall back to GET /openapi/v1/mails/11
                        ex.respond(200, """{"data":[{"id":11,"fromAddress":"noreply@github.com","toAddress":"u@seek.li","subject":"Sign-in verification"}]}""")
                    } else {
                        ex.respond(429, """{"error":"rate_limited"}""", extraHeaders = mapOf("Retry-After" to listOf("60")))
                    }
                }
                path == "/seek/openapi/v1/mails/11" -> {
                    val auth = ex.requestHeaders.getFirst("Authorization")
                    if (auth != "Bearer seek_key_ok") {
                        ex.respond(401, """{"error":"unauthorized"}""")
                    } else {
                        ex.respond(
                            200,
                            """{"data":{"mail":{"id":11,"subject":"Sign-in verification","bodyText":"您的登录验证码为 739204 ，5分钟内有效"}}}""",
                        )
                    }
                }
                path.endsWith("/sendMessage") -> {
                    sentTelegram.add(ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText())
                    ex.respond(200, """{"ok":true}""")
                }
                else -> ex.respond(404, "{}")
            }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val scriptFile = writeDaemonScript(workDir)
            File(workDir, "config.json").writeText(
                """
                {
                  "schemaVersion": 1,
                  "serverAlias": "EU-VPS",
                  "interactiveStatusCommandEnabled": false,
                  "selectedTelegramTypes": ["OVERSEAS_PROMO", "COMMUNITY_ACTIVITY", "ASSET_RENEWAL", "SEEK_MAIL_OTP"],
                  "pushChannels": {
                    "telegram": { "enabled": true, "botToken": "123:TEST", "chatId": "999", "apiBaseUrl": "$base" }
                  },
                  "renewalTargets": [
                    { "assetId": "dom-1", "assetName": "example.org", "assetKind": "DOMAIN_CERT", "domainName": "example.org", "remindDaysBeforeExpiry": 7 }
                  ],
                  "overseasFilterConfig": {
                    "enabled": true,
                    "excludeGenericMarketingBuzz": true,
                    "excludeNonServerServices": true,
                    "requireMinimumHostingSignal": true
                  },
                  "seekMailOtpConfig": {
                    "enabled": true,
                    "apiKey": "seek_key_ok",
                    "baseUrl": "$base/seek"
                  }
                }
                """.trimIndent(),
            )
            val env = mapOf(
                "ANODE_TGCLOUD_LET_RSS_URL" to "$base/let.rss",
                "ANODE_TGCLOUD_NODESEEK_RSS_URL" to "$base/ns.rss",
                "ANODE_TGCLOUD_RDAP_BASE_URL" to "$base/rdap/",
            )

            // Pass 1: seeds LET/Activity/SeekMail baselines; fires RDAP domain renewal once
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals("Only RDAP renewal should alert on Pass 1", 1, sentTelegram.size)
            assertTrue(sentTelegram[0].contains("example.org"))
            assertTrue(sentTelegram[0].contains("到期提醒"))

            // Pass 2: LET accepts RackNerd only; Activity accepts unwrapped future lottery 503 only; SeekMail extracts 739204; RDAP deduped
            phase.set(2)
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals("Expected 3 new alerts (LET + Lottery + OTP): $sentTelegram", 4, sentTelegram.size)
            assertTrue(sentTelegram.any { it.contains("RackNerd") })
            assertFalse(sentTelegram.any { it.contains("99.9% Uptime") || it.contains("WTB") })
            assertTrue(sentTelegram.any { it.contains("周年庆抽一台日本小鸡") })
            assertFalse(sentTelegram.any { it.contains("已过期抽奖") || it.contains("裸工具首页讨论") })
            assertTrue(sentTelegram.any { it.contains("739204") })

            // Pass 3: SeekMail 429 triggers ERROR_BACKOFF cleanly without crashing daemon
            phase.set(3)
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            val st = json.parseToJsonElement(File(workDir, "state.json").readText()).jsonObject
            assertEquals("ERROR_BACKOFF", st["modules"]!!.jsonObject["SEEK_MAIL_OTP"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        } finally {
            server.stop(0)
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `auth 401 circuit breaker pauses inbox sends single alert and recovers when cookie updates`() {
        assumePython3Available()
        val workDir = Files.createTempDirectory("tgcloud_auth_401_").toFile()
        val sentTelegram = CopyOnWriteArrayList<String>()
        val server = startMockServer { ex ->
            val path = ex.requestURI.path
            val cookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
            when {
                path == "/api/notification/unread-count" -> {
                    if (cookie.contains("session=valid_v2")) {
                        ex.respond(200, """{"success":true,"unreadCount":{"all":0}}""")
                    } else {
                        ex.respond(401, """{"success":false,"message":"请先登录"}""")
                    }
                }
                path == "/api/notification/reply-to-me/list" -> ex.respond(200, """{"success":true,"data":[]}""")
                path.endsWith("/sendMessage") -> {
                    sentTelegram.add(ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText())
                    ex.respond(200, """{"ok":true}""")
                }
                else -> ex.respond(404, "{}")
            }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val scriptFile = writeDaemonScript(workDir)
            val cfgFile = File(workDir, "config.json")
            fun writeCfg(sessionVal: String) {
                cfgFile.writeText(
                    """
                    {
                      "schemaVersion": 1,
                      "serverAlias": "AuthTestVPS",
                      "interactiveStatusCommandEnabled": false,
                      "selectedTelegramTypes": ["FORUM_REPLY"],
                      "pushChannels": {
                        "telegram": { "enabled": true, "botToken": "123:TEST", "chatId": "999", "apiBaseUrl": "$base" }
                      },
                      "nodeSeekAuth": { "cookies": {"session": "$sessionVal"} }
                    }
                    """.trimIndent(),
                )
            }
            val env = mapOf("ANODE_TGCLOUD_NODESEEK_ORIGIN" to base)

            // Pass 1: 401 -> PAUSED_AUTH_EXPIRED + 1 alert
            writeCfg("expired_v1")
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals(1, sentTelegram.size)
            assertTrue(sentTelegram[0].contains("会话已过期"))
            val st1 = json.parseToJsonElement(File(workDir, "state.json").readText()).jsonObject
            assertEquals("PAUSED_AUTH_EXPIRED", st1["modules"]!!.jsonObject["INBOX"]!!.jsonObject["status"]!!.jsonPrimitive.content)

            // Pass 2: still expired -> stays paused with ZERO duplicate alerts
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals(1, sentTelegram.size)

            // Pass 3: user updates userAgent alone -> circuit breaker resets cleanly too!
            val serverAcceptUa = AtomicBoolean(false)
            fun writeCfgWithUa(sessionVal: String, ua: String) {
                cfgFile.writeText(
                    """
                    {
                      "schemaVersion": 1,
                      "serverAlias": "AuthTestVPS",
                      "interactiveStatusCommandEnabled": false,
                      "selectedTelegramTypes": ["FORUM_REPLY"],
                      "pushChannels": {
                        "telegram": { "enabled": true, "botToken": "123:TEST", "chatId": "999", "apiBaseUrl": "$base" }
                      },
                      "nodeSeekAuth": { "cookies": {"session": "$sessionVal"}, "userAgent": "$ua" }
                    }
                    """.trimIndent(),
                )
            }
            // Verify userAgent change resets PAUSED_AUTH_EXPIRED so the daemon retries (and if still 401, re-alerts once)
            writeCfgWithUa("expired_v1", "Custom-UA/2.0")
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals("Changing userAgent should reset pause and re-attempt", 2, sentTelegram.size)

            // Pass 4: user pushes fresh cookie -> circuit breaker resets and INBOX recovers to HEALTHY!
            writeCfg("valid_v2")
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            val st3 = json.parseToJsonElement(File(workDir, "state.json").readText()).jsonObject
            assertEquals("HEALTHY", st3["modules"]!!.jsonObject["INBOX"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        } finally {
            server.stop(0)
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `secret redaction scrubs botToken proxy credentials and apiKey from test push errors and state`() {
        assumePython3Available()
        val workDir = Files.createTempDirectory("tgcloud_redact_").toFile()
        val server = startMockServer { ex ->
            // Echo back the request URL & fake secret in HTTP 500 error body to simulate noisy upstream error
            ex.respond(500, "Upstream error for botToken=999111:SECRET_TG_TOK_ABC and proxy=socks5h://alice:s3cr3tPass@127.0.0.1:9 and key=SEEK_SECRET_987")
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val scriptFile = writeDaemonScript(workDir)
            val cfgFile = File(workDir, "config.json")
            cfgFile.writeText(
                """
                {
                  "schemaVersion": 1,
                  "serverAlias": "RedactVPS",
                  "outboundProxyUrl": "",
                  "selectedTelegramTypes": ["SEEK_MAIL_OTP"],
                  "pushChannels": {
                    "telegram": { "enabled": true, "botToken": "999111:SECRET_TG_TOK_ABC", "chatId": "555", "apiBaseUrl": "$base" }
                  },
                  "seekMailOtpConfig": { "enabled": true, "apiKey": "SEEK_SECRET_987", "baseUrl": "$base/seek" }
                }
                """.trimIndent(),
            )
            val (rc, out) = runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--test-push"))
            assertEquals("Expected test-push to fail on HTTP 500", 1, rc)
            assertFalse("botToken must be redacted in test-push output: $out", out.contains("SECRET_TG_TOK_ABC"))
            assertFalse("proxy password must be redacted in test-push output: $out", out.contains("s3cr3tPass"))
            assertFalse("seekMail apiKey must be redacted in test-push output: $out", out.contains("SEEK_SECRET_987"))
            assertTrue("Expected [REDACTED] marker in output: $out", out.contains("[REDACTED]"))
        } finally {
            server.stop(0)
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `outbound socks5h proxy tunnels requests cleanly and test push command wipes temp config`() {
        assumePython3Available()
        val fakeHome = Files.createTempDirectory("tgcloud_socks5_home_").toFile()
        val sentTelegram = CopyOnWriteArrayList<String>()
        val socksHandled = AtomicBoolean(false)

        val tgServer = startMockServer { ex ->
            if (ex.requestURI.path.endsWith("/sendMessage")) {
                sentTelegram.add(ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText())
                ex.respond(200, """{"ok":true}""")
            } else {
                ex.respond(404, "{}")
            }
        }
        val tgPort = tgServer.address.port

        // Minimal RFC 1928 SOCKS5 server forwarding connections to tgServer on 127.0.0.1:tgPort
        val socksServer = ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        val socksRunning = AtomicBoolean(true)
        val socksThread = thread(isDaemon = true) {
            while (socksRunning.get()) {
                val client = runCatching { socksServer.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    client.use { c ->
                        val inp = c.getInputStream()
                        val out = c.getOutputStream()
                        val ver = inp.read()
                        val nMethods = inp.read()
                        if (ver != 5 || nMethods <= 0) return@use
                        val methods = ByteArray(nMethods)
                        inp.read(methods)
                        // Reply: version 5, no auth (0x00)
                        out.write(byteArrayOf(0x05, 0x00))
                        out.flush()
                        val reqHdr = ByteArray(4)
                        if (inp.read(reqHdr) != 4 || reqHdr[0].toInt() != 5 || reqHdr[1].toInt() != 1) return@use
                        when (reqHdr[3].toInt() and 0xFF) {
                            1 -> inp.read(ByteArray(4))
                            3 -> {
                                val len = inp.read()
                                inp.read(ByteArray(len))
                            }
                            4 -> inp.read(ByteArray(16))
                            else -> return@use
                        }
                        val portBytes = ByteArray(2)
                        inp.read(portBytes)
                        val destPort = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
                        socksHandled.set(true)
                        Socket("127.0.0.1", destPort).use { upstream ->
                            out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
                            out.flush()
                            val t1 = thread(isDaemon = true) {
                                runCatching { inp.copyTo(upstream.getOutputStream()); upstream.shutdownOutput() }
                            }
                            runCatching { upstream.getInputStream().copyTo(out); c.shutdownOutput() }
                            t1.join(3000)
                        }
                    }
                }
            }
        }

        try {
            val testConfigJson = """
                {
                  "schemaVersion": 1,
                  "serverAlias": "SocksProxyVPS",
                  "pollingTier": "eco",
                  "outboundProxyUrl": "socks5h://127.0.0.1:${socksServer.localPort}",
                  "selectedTelegramTypes": ["RADAR_KEYWORD_HIT"],
                  "pushChannels": {
                    "telegram": { "enabled": true, "botToken": "123:SOCKS", "chatId": "555", "apiBaseUrl": "http://127.0.0.1:$tgPort" }
                  }
                }
            """.trimIndent()

            val stageScript = TgCloudDaemonScriptBuilder.buildStageFilesViaPythonScript(
                listOf(
                    TgCloudDaemonScriptBuilder.StagedRemoteFile(
                        fileName = ".${TgCloudDaemonScriptBuilder.REMOTE_SCRIPT_NAME}.tmp",
                        payloadBytes = TgCloudDaemonScriptBuilder.buildPythonDaemonScript().toByteArray(StandardCharsets.UTF_8),
                        modeOctal = "600",
                    ),
                    TgCloudDaemonScriptBuilder.StagedRemoteFile(
                        fileName = TgCloudDaemonScriptBuilder.REMOTE_TEST_CONFIG_NAME,
                        payloadBytes = testConfigJson.toByteArray(StandardCharsets.UTF_8),
                        modeOctal = "600",
                    ),
                ),
            )
            val testPushCmd = TgCloudDaemonScriptBuilder.buildTestPushCommand(
                promoteScriptTmp = true,
                useTempConfig = true,
            )
            val (rc, out) = runSh("$stageScript\nset +e\n$testPushCmd", fakeHome)
            assertEquals("test-push over socks5h failed: $out", 0, rc)
            val parsed = TgCloudDaemonScriptBuilder.parseTestPushOutput(out)
            assertNotNull(parsed)
            assertTrue("Expected ok=1 from test push marker: $out", parsed!!.first)
            assertTrue("Request must have traversed SOCKS5h proxy", socksHandled.get())
            assertEquals(1, sentTelegram.size)
            assertTrue(sentTelegram[0].contains("SocksProxyVPS"))

            val tempCfgFile = File(fakeHome, ".anode/tg_monitor/${TgCloudDaemonScriptBuilder.REMOTE_TEST_CONFIG_NAME}")
            assertFalse("Temporary test push config must be wiped after execution", tempCfgFile.exists())
        } finally {
            socksRunning.set(false)
            runCatching { socksServer.close() }
            socksThread.join(1000)
            tgServer.stop(0)
            fakeHome.deleteRecursively()
        }
    }

    @Test
    fun `pre-seeded local numeric LET and ns_topic watermarks do not spam history and align canonical IDs`() {
        assumePython3Available()
        val workDir = Files.createTempDirectory("tgcloud_wm_align_").toFile()
        val sentTelegram = CopyOnWriteArrayList<String>()
        val phase = AtomicInteger(1)
        val futureMs = System.currentTimeMillis() + 86_400_000L

        val server = startMockServer { ex ->
            when (ex.requestURI.path) {
                "/let.rss" -> {
                    val xml = if (phase.get() == 1) {
                        """
                        <rss version="2.0"><channel>
                          <item><title>Old Offer A 2vCPU 2GB RAM $12/yr</title><link>https://lowendtalk.com/discussion/223566/racknerd</link><guid>guid-223566</guid></item>
                          <item><title>Old Offer B 4vCPU 4GB RAM $25/yr</title><link>https://lowendtalk.com/discussion/223567/cloudcone</link><guid>guid-223567</guid></item>
                        </channel></rss>
                        """.trimIndent()
                    } else {
                        """
                        <rss version="2.0"><channel>
                          <item><title>Old Offer A 2vCPU 2GB RAM $12/yr</title><link>https://lowendtalk.com/discussion/223566/racknerd</link><guid>guid-223566</guid></item>
                          <item><title>Old Offer B 4vCPU 4GB RAM $25/yr</title><link>https://lowendtalk.com/discussion/223567/cloudcone</link><guid>guid-223567</guid></item>
                          <item><title>New Offer C 2vCPU 4GB RAM NVMe $15/yr</title><link>https://lowendtalk.com/discussion/223999/fresh-deal</link><guid>guid-223999</guid></item>
                        </channel></rss>
                        """.trimIndent()
                    }
                    ex.respond(200, xml, contentType = "application/xml")
                }
                "/ns.rss" -> {
                    val xml = if (phase.get() == 1) {
                        """
                        <rss version="2.0"><channel>
                          <item><title>抽奖活动一</title><link>https://www.nodeseek.com/post-700-1</link><description>https://www.nodeseek.com/lucky?post=700&amp;time=$futureMs</description></item>
                          <item><title>抽奖活动二（旧格式兼容）</title><link>https://www.nodeseek.com/post-701-1</link><description>https://www.nodeseek.com/lucky?post=701&amp;time=$futureMs</description></item>
                        </channel></rss>
                        """.trimIndent()
                    } else {
                        """
                        <rss version="2.0"><channel>
                          <item><title>抽奖活动一</title><link>https://www.nodeseek.com/post-700-1</link><description>https://www.nodeseek.com/lucky?post=700&amp;time=$futureMs</description></item>
                          <item><title>抽奖活动二（旧格式兼容）</title><link>https://www.nodeseek.com/post-701-1</link><description>https://www.nodeseek.com/lucky?post=701&amp;time=$futureMs</description></item>
                          <item><title>全新福利抽奖三</title><link>https://www.nodeseek.com/post-702-1</link><description>https://www.nodeseek.com/lucky?post=702&amp;time=$futureMs</description></item>
                        </channel></rss>
                        """.trimIndent()
                    }
                    ex.respond(200, xml, contentType = "application/xml")
                }
                else -> {
                    if (ex.requestURI.path.endsWith("/sendMessage")) {
                        sentTelegram.add(ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText())
                        ex.respond(200, """{"ok":true}""")
                    } else {
                        ex.respond(404, "{}")
                    }
                }
            }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val scriptFile = writeDaemonScript(workDir)
            File(workDir, "config.json").writeText(
                """
                {
                  "schemaVersion": 1,
                  "serverAlias": "AlignVPS",
                  "interactiveStatusCommandEnabled": false,
                  "selectedTelegramTypes": ["OVERSEAS_PROMO", "COMMUNITY_ACTIVITY"],
                  "pushChannels": {
                    "telegram": { "enabled": true, "botToken": "123:ALIGN", "chatId": "999", "apiBaseUrl": "$base" }
                  },
                  "initialWatermarks": {
                    "seenOverseasOfferIds": ["223566"],
                    "seenActivityIds": ["ns_topic:700", "ns-701"]
                  }
                }
                """.trimIndent(),
            )
            val env = mapOf(
                "ANODE_TGCLOUD_LET_RSS_URL" to "$base/let.rss",
                "ANODE_TGCLOUD_NODESEEK_RSS_URL" to "$base/ns.rss",
            )

            // Pass 1: even though initialWatermarks is non-empty, explicit baseline flags are false -> MUST NOT bomb!
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals("Pass 1 must seed baseline silently even with non-empty initialWatermarks", 0, sentTelegram.size)

            // Pass 2: only genuine new LET (223999) and new Activity (ns_topic:702) fire
            phase.set(2)
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals("Expected exactly 2 new alerts (223999 + ns_topic:702): $sentTelegram", 2, sentTelegram.size)
            assertTrue(sentTelegram.any { it.contains("New Offer C") })
            assertTrue(sentTelegram.any { it.contains("全新福利抽奖三") })

            val stateObj = json.parseToJsonElement(File(workDir, "state.json").readText()).jsonObject
            val wm = stateObj["watermarks"]!!.jsonObject
            val seenOverseas = wm["seenOverseasOfferIds"]!!.jsonArray.map { it.jsonPrimitive.content }
            val seenActivities = wm["seenActivityIds"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertTrue("Expected numeric LET ID 223999 in watermarks: $seenOverseas", "223999" in seenOverseas)
            assertTrue("Expected canonical ns_topic:702 in watermarks: $seenActivities", "ns_topic:702" in seenActivities)
            assertFalse("Must not store legacy ns-702 prefix: $seenActivities", "ns-702" in seenActivities)
        } finally {
            server.stop(0)
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `status command 409 conflict self-heals after cooldown expires`() {
        assumePython3Available()
        val workDir = Files.createTempDirectory("tgcloud_409_heal_").toFile()
        val return409 = AtomicBoolean(true)
        val statusReplies = CopyOnWriteArrayList<String>()

        val server = startMockServer { ex ->
            when {
                ex.requestURI.path.endsWith("/getUpdates") -> {
                    if (return409.get()) {
                        ex.respond(409, """{"ok":false,"description":"Conflict"}""")
                    } else {
                        ex.respond(
                            200,
                            """{"ok":true,"result":[{"update_id":10,"message":{"chat":{"id":999},"text":"/status"}}]}""",
                        )
                    }
                }
                ex.requestURI.path.endsWith("/sendMessage") -> {
                    statusReplies.add(ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText())
                    ex.respond(200, """{"ok":true}""")
                }
                else -> ex.respond(404, "{}")
            }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val scriptFile = writeDaemonScript(workDir)
            File(workDir, "config.json").writeText(
                """
                {
                  "schemaVersion": 1,
                  "serverAlias": "HealVPS",
                  "interactiveStatusCommandEnabled": true,
                  "selectedTelegramTypes": [],
                  "pushChannels": {
                    "telegram": { "enabled": true, "botToken": "123:HEAL", "chatId": "999", "apiBaseUrl": "$base" }
                  }
                }
                """.trimIndent(),
            )
            val env = mapOf("ANODE_TGCLOUD_409_COOLDOWN_SEC" to "0.15")
            // 3 consecutive 409s pause getUpdates
            repeat(3) {
                assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            }
            val pausedState = json.parseToJsonElement(File(workDir, "state.json").readText()).jsonObject
            assertTrue(pausedState["statusCommandConflictDisabled"]!!.jsonPrimitive.boolean)

            // Wait past cooldown, flip mock to 200 -> self-heals and responds to /status
            Thread.sleep(250L)
            return409.set(false)
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            val healedState = json.parseToJsonElement(File(workDir, "state.json").readText()).jsonObject
            assertFalse("Expected statusCommandConflictDisabled reset to false", healedState["statusCommandConflictDisabled"]!!.jsonPrimitive.boolean)
            assertEquals("Expected /status reply after self-heal", 1, statusReplies.size)
            assertTrue(statusReplies[0].contains("HealVPS"))
        } finally {
            server.stop(0)
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `radar tracked skips single-topic 404 and non-CF 403 without tripping circuit breaker while healthy topic alerts`() {
        assumePython3Available()
        val workDir = Files.createTempDirectory("tgcloud_tracked_iso_").toFile()
        val sentTelegram = CopyOnWriteArrayList<String>()

        val healthyPayload = Base64.getEncoder().encodeToString(
            """
            {
              "user": {"uid": 100, "name": "me"},
              "postData": {
                "title": "Healthy Tracked Thread",
                "categoryWord": "技术",
                "postPageCount": 1,
                "comments": [
                  {"floorIndex": 5, "poster": {"uid": 200, "name": "alice"}, "markdown": "New floor reply!"}
                ]
              }
            }
            """.trimIndent().toByteArray(StandardCharsets.UTF_8),
        )
        val server = startMockServer { ex ->
            when (ex.requestURI.path) {
                "/post-101-1" -> ex.respond(404, "<html><body>Not Found</body></html>", contentType = "text/html")
                "/post-102-1" -> ex.respond(403, "<html><body>权限不足，无权查看该内版帖子</body></html>", contentType = "text/html")
                "/post-103-1" -> ex.respond(
                    200,
                    """<html><body><script id="temp-script" type="application/json">$healthyPayload</script></body></html>""",
                    contentType = "text/html",
                )
                else -> {
                    if (ex.requestURI.path.endsWith("/sendMessage")) {
                        sentTelegram.add(ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText())
                        ex.respond(200, """{"ok":true}""")
                    } else {
                        ex.respond(404, "{}")
                    }
                }
            }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val scriptFile = writeDaemonScript(workDir)
            File(workDir, "config.json").writeText(
                """
                {
                  "schemaVersion": 1,
                  "serverAlias": "TrackedVPS",
                  "interactiveStatusCommandEnabled": false,
                  "selectedTelegramTypes": ["RADAR_TRACKED_REPLY"],
                  "nodeSeekAuth": { "cookieHeader": "session=ok_sess", "boundUid": 100, "boundUsername": "me" },
                  "trackedTopics": [
                    { "topicId": 101, "title": "Deleted Topic", "lastKnownFloor": 1, "isActive": true },
                    { "topicId": 102, "title": "Forbidden Topic", "lastKnownFloor": 1, "isActive": true },
                    { "topicId": 103, "title": "Healthy Topic", "lastKnownFloor": 2, "isActive": true }
                  ],
                  "pushChannels": {
                    "telegram": { "enabled": true, "botToken": "123:TRK", "chatId": "999", "apiBaseUrl": "$base" }
                  }
                }
                """.trimIndent(),
            )
            val env = mapOf("ANODE_TGCLOUD_NODESEEK_ORIGIN" to base)
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)

            val stateObj = json.parseToJsonElement(File(workDir, "state.json").readText()).jsonObject
            val modStatus = stateObj["modules"]!!.jsonObject["RADAR_TRACKED"]!!.jsonObject["status"]!!.jsonPrimitive.content
            assertEquals("Single-topic 404/non-CF-403 must NOT trip circuit breaker", "HEALTHY", modStatus)
            assertEquals("Healthy topic #103 must still emit notification", 1, sentTelegram.size)
            assertTrue(sentTelegram[0].contains("Healthy Tracked Thread"))
        } finally {
            server.stop(0)
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `telegram push retries 429 and preserves SeekMail OTP watermark when delivery permanently fails`() {
        assumePython3Available()
        val workDir = Files.createTempDirectory("tgcloud_push_retry_").toFile()
        val tgAttempts = AtomicInteger(0)
        val failAllTelegram = AtomicBoolean(true)
        val sentTelegram = CopyOnWriteArrayList<String>()

        val server = startMockServer { ex ->
            when (ex.requestURI.path) {
                "/seek/openapi/v1/mails/unread" -> ex.respond(
                    200,
                    """{"data":[{"id":55,"fromAddress":"auth@svc.com","toAddress":"u@seek.li","subject":"Code","bodyText":"Your verification code is 846219"}]}""",
                )
                else -> {
                    if (ex.requestURI.path.endsWith("/sendMessage")) {
                        val n = tgAttempts.incrementAndGet()
                        if (failAllTelegram.get()) {
                            ex.respond(429, """{"ok":false,"parameters":{"retry_after":1}}""", extraHeaders = mapOf("Retry-After" to listOf("1")))
                        } else if (n == 4) {
                            // First attempt on Pass 2 returns 502, second succeeds -> verifies 5xx retry!
                            ex.respond(502, "Bad Gateway")
                        } else {
                            sentTelegram.add(ex.requestBody.bufferedReader(StandardCharsets.UTF_8).readText())
                            ex.respond(200, """{"ok":true}""")
                        }
                    } else {
                        ex.respond(404, "{}")
                    }
                }
            }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val scriptFile = writeDaemonScript(workDir)
            File(workDir, "config.json").writeText(
                """
                {
                  "schemaVersion": 1,
                  "serverAlias": "RetryVPS",
                  "interactiveStatusCommandEnabled": false,
                  "selectedTelegramTypes": ["SEEK_MAIL_OTP"],
                  "seekMailOtpConfig": { "enabled": true, "apiKey": "seek_ok", "baseUrl": "$base/seek" },
                  "initialWatermarks": { "lastSeekMailId": 50 },
                  "pushChannels": {
                    "telegram": { "enabled": true, "botToken": "123:RETRY", "chatId": "999", "apiBaseUrl": "$base" }
                  }
                }
                """.trimIndent(),
            )
            // Seed baseline state with lastSeekMailId = 50
            File(workDir, "state.json").writeText("""{"_seekMailBaselineSeeded":true,"watermarks":{"lastSeekMailId":50}}""")
            val env = mapOf("ANODE_TGCLOUD_PUSH_RETRY_BASE_SEC" to "0")

            // Pass 1: all 3 attempts hit 429 -> watermark MUST stay at 50 (not lost!)
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals("Expected 1 initial + 2 retries on 429", 3, tgAttempts.get())
            val stateAfterFail = json.parseToJsonElement(File(workDir, "state.json").readText()).jsonObject
            assertEquals(50L, stateAfterFail["watermarks"]!!.jsonObject["lastSeekMailId"]!!.jsonPrimitive.long)
            assertEquals("ERROR_BACKOFF", stateAfterFail["modules"]!!.jsonObject["SEEK_MAIL_OTP"]!!.jsonObject["status"]!!.jsonPrimitive.content)

            // Pass 2: attempt 4 returns 502, attempt 5 succeeds -> OTP delivered and watermark advances to 55!
            failAllTelegram.set(false)
            assertEquals(0, runPython(listOf(scriptFile.absolutePath, "--dir", workDir.absolutePath, "--once"), env).first)
            assertEquals(5, tgAttempts.get())
            assertEquals(1, sentTelegram.size)
            assertTrue(sentTelegram[0].contains("846219"))
            val stateAfterOk = json.parseToJsonElement(File(workDir, "state.json").readText()).jsonObject
            assertEquals(55L, stateAfterOk["watermarks"]!!.jsonObject["lastSeekMailId"]!!.jsonPrimitive.long)
            assertEquals("HEALTHY", stateAfterOk["modules"]!!.jsonObject["SEEK_MAIL_OTP"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        } finally {
            server.stop(0)
            workDir.deleteRecursively()
        }
    }
}
