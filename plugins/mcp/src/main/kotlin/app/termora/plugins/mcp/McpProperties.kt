package app.termora.plugins.mcp

import app.termora.ApplicationScope
import app.termora.database.DatabaseManager
import org.apache.commons.lang3.StringUtils
import java.security.SecureRandom

/**
 * MCP 配置
 */
class McpProperties private constructor(databaseManager: DatabaseManager) :
    DatabaseManager.IProperties(databaseManager, "Setting.Mcp") {

    companion object {
        fun getInstance(): McpProperties {
            return ApplicationScope.forApplicationScope()
                .getOrCreate(McpProperties::class) { McpProperties(DatabaseManager.getInstance()) }
        }

        /**
         * 生成一个随机 Token
         */
        fun generateToken(): String {
            val bytes = ByteArray(24)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString(StringUtils.EMPTY) { "%02x".format(it) }
        }

        const val DEFAULT_PORT = 3210
    }

    /**
     * 是否启用
     */
    var enabled by BooleanPropertyDelegate(false)

    /**
     * 只读模式：拦截命令执行与文件修改
     */
    var readOnly by BooleanPropertyDelegate(false)

    /**
     * 监听端口
     */
    var port by IntPropertyDelegate(DEFAULT_PORT)

    /**
     * 访问令牌
     */
    var token by StringPropertyDelegate(StringUtils.EMPTY)

    /**
     * 如果没有 Token 则生成一个
     */
    fun ensureToken() {
        if (token.isEmpty()) {
            token = generateToken()
        }
    }
}
