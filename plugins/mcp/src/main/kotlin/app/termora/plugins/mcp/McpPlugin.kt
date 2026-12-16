package app.termora.plugins.mcp

import app.termora.ApplicationRunnerExtension
import app.termora.SettingsOptionExtension
import app.termora.plugin.Extension
import app.termora.plugin.ExtensionSupport
import app.termora.plugin.Plugin

/**
 * MCP 插件入口
 *
 * 此插件类不应该做任何业务操作，初始化在 [ApplicationRunnerExtension.ready] 中完成
 */
class McpPlugin : Plugin {
    private val support = ExtensionSupport()

    init {
        support.addExtension(ApplicationRunnerExtension::class.java) { McpService.getInstance() }
        support.addExtension(SettingsOptionExtension::class.java) { McpSettingsOptionExtension.instance }
    }

    override fun getAuthor(): String {
        return "TermoraDev"
    }

    override fun getName(): String {
        return "MCP"
    }

    override fun <T : Extension> getExtensions(clazz: Class<T>): List<T> {
        return support.getExtensions(clazz)
    }
}
