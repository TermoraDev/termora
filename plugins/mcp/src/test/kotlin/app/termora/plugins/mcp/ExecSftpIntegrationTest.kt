package app.termora.plugins.mcp

import app.termora.Authentication
import app.termora.AuthenticationType
import app.termora.Host
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * exec_command / sftp_* 的端到端测试，需要 Docker
 */
@Testcontainers(disabledWithoutDocker = true)
class ExecSftpIntegrationTest {

    @Container
    private val sshd: GenericContainer<*> = GenericContainer("linuxserver/openssh-server:9.3_p2-r1-ls147")
        .withEnv("PUID", "1000")
        .withEnv("PGID", "1000")
        .withEnv("TZ", "Etc/UTC")
        .withEnv("PASSWORD_ACCESS", "true")
        .withEnv("USER_NAME", "foo")
        .withEnv("USER_PASSWORD", "pass")
        .withExposedPorts(2222)

    private val host: Host
        get() = Host(
            name = "mcp-test",
            protocol = "SSH",
            host = "127.0.0.1",
            port = sshd.getMappedPort(2222),
            username = "foo",
            authentication = Authentication.No.copy(type = AuthenticationType.Password, password = "pass"),
        )

    private fun args(vararg pairs: Pair<String, String>): kotlinx.serialization.json.JsonObject {
        return buildJsonObject { pairs.forEach { (k, v) -> put(k, v) } }
    }

    @Test
    fun testExecCommand() {
        val tool = ExecCommandTool { host }
        val result = tool.call(args("host" to "mcp-test", "command" to "echo hello-mcp"))
        assertTrue(!result.isError, result.text)
        assertTrue(result.text.contains("exitCode: 0"), result.text)
        assertTrue(result.text.contains("hello-mcp"), result.text)
    }

    @Test
    fun testExecCommandNotFound() {
        val tool = ExecCommandTool { host }
        val result = tool.call(args("host" to "mcp-test", "command" to "exit 3"))
        assertTrue(result.text.contains("exitCode: 3"), result.text)
    }

    @Test
    fun testSftpRoundtrip() {
        val put = SftpPutTool { host }
        val get = SftpGetTool { host }
        val list = SftpListTool { host }

        val putResult = put.call(
            args(
                "host" to "mcp-test",
                "path" to "/tmp/mcp-test.txt",
                "content" to "hello sftp",
            )
        )
        assertTrue(!putResult.isError, putResult.text)

        val getResult = get.call(args("host" to "mcp-test", "path" to "/tmp/mcp-test.txt"))
        assertTrue(!getResult.isError, getResult.text)
        val content = Json.parseToJsonElement(getResult.text).jsonObject["content"]!!.jsonPrimitive.content
        assertEquals("hello sftp", content)

        val listResult = list.call(args("host" to "mcp-test", "path" to "/tmp"))
        assertTrue(!listResult.isError, listResult.text)
        assertTrue(listResult.text.contains("mcp-test.txt"), listResult.text)
    }

    @Test
    fun testSftpDirectoryOps() {
        val mkdir = SftpMkdirTool { host }
        val put = SftpPutTool { host }
        val rename = SftpRenameTool { host }
        val chmod = SftpChmodTool { host }
        val del = SftpDeleteTool { host }
        val list = SftpListTool { host }

        assertTrue(!mkdir.call(args("host" to "mcp-test", "path" to "/tmp/mcp-dir/sub")).isError)
        assertTrue(!put.call(args("host" to "mcp-test", "path" to "/tmp/mcp-dir/sub/a.txt", "content" to "x")).isError)
        assertTrue(!rename.call(args("host" to "mcp-test", "from" to "/tmp/mcp-dir/sub/a.txt", "to" to "/tmp/mcp-dir/b.txt")).isError)
        assertTrue(!chmod.call(args("host" to "mcp-test", "path" to "/tmp/mcp-dir/b.txt", "mode" to "0644")).isError)

        val listResult = list.call(args("host" to "mcp-test", "path" to "/tmp/mcp-dir"))
        assertTrue(listResult.text.contains("b.txt"), listResult.text)

        assertTrue(!del.call(args("host" to "mcp-test", "path" to "/tmp/mcp-dir", "recursive" to "true")).isError)
        val after = list.call(args("host" to "mcp-test", "path" to "/tmp"))
        assertTrue(!after.text.contains("mcp-dir/sub"), after.text)
    }

    @Test
    fun testAsyncCommand() {
        val start = StartCommandTool { host }
        val startResult = start.call(args("host" to "mcp-test", "command" to "sleep 1; echo async-ok"))
        assertTrue(!startResult.isError, startResult.text)
        val commandId = Json.parseToJsonElement(startResult.text).jsonObject["commandId"]!!.jsonPrimitive.content

        val get = GetCommandOutputTool()
        var text = ""
        repeat(30) {
            Thread.sleep(500)
            val r = get.call(args("commandId" to commandId))
            val obj = Json.parseToJsonElement(r.text).jsonObject
            text = obj["output"]!!.jsonPrimitive.content
            if (obj["status"]!!.jsonPrimitive.content == "Done") return@repeat
        }
        assertTrue(text.contains("async-ok"), text)
    }

    @Test
    fun testStopCommand() {
        val start = StartCommandTool { host }
        val startResult = start.call(args("host" to "mcp-test", "command" to "sleep 300"))
        assertTrue(!startResult.isError, startResult.text)
        val commandId = Json.parseToJsonElement(startResult.text).jsonObject["commandId"]!!.jsonPrimitive.content

        val stop = StopCommandTool()
        val stopResult = stop.call(args("commandId" to commandId))
        assertTrue(stopResult.text.contains("Stopped"), stopResult.text)
    }
}
