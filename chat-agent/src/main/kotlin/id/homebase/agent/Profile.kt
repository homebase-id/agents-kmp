package id.homebase.agent

import id.homebase.api.file.JvmFileSystemUtil
import id.homebase.chat.services.ChatProtocol
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

internal val DIR_PERMS = PosixFilePermissions.fromString("rwx------")
internal val FILE_PERMS = PosixFilePermissions.fromString("rw-------")
private val EXEC_FILE_PERMS = PosixFilePermissions.fromString("rwx------")

object Profile {
    // odin-core delivers a live-relay call signal only to clients of the sender's app, so the bot must be the Chat app.
    val APP_ID = ChatProtocol.ChatAppId.toHexString()
    const val APP_NAME = "Homebase - Chat"
    const val APP_SLUG = "chat"

    // Must run before anything touches SecureStorage, which resolves its directory once.
    fun select(name: String) {
        require(Regex("[a-z0-9_-]+").matches(name)) { "invalid profile name '$name'" }
        System.setProperty(JvmFileSystemUtil.DATA_DIR_OVERRIDE_PROPERTY, dataDir(name).absolutePath)
        // headless: no Secret Service in a container, and the JNA jars are trimmed, so the key stays in the 0600 profile dir
        System.setProperty("homebase.secureStorage", "file")
        harden(dataDir(name))
    }

    fun harden(dir: File) {
        dir.mkdirs()
        dir.parentFile?.let { runCatching { Files.setPosixFilePermissions(it.toPath(), DIR_PERMS) } }
        dir.walkTopDown().forEach {
            // group/other bits always go; an owner-executable file (an operator script, e.g. for publishCommand) stays 0700
            runCatching {
                val p = it.toPath()
                val perms = when {
                    it.isDirectory -> DIR_PERMS
                    PosixFilePermission.OWNER_EXECUTE in Files.getPosixFilePermissions(p) -> EXEC_FILE_PERMS
                    else -> FILE_PERMS
                }
                Files.setPosixFilePermissions(p, perms)
            }
        }
    }

    fun dataDir(
        name: String,
        osName: String = System.getProperty("os.name"),
        home: String = System.getProperty("user.home"),
        env: Map<String, String> = System.getenv(),
    ): File = File(baseDir(osName, home, env), name)

    fun baseDir(osName: String, home: String, env: Map<String, String>): File {
        env["CHAT_AGENT_HOME"]?.takeIf { it.isNotBlank() }?.let { return File(it) }
        val os = osName.lowercase()
        return when {
            "mac" in os -> File(home, "Library/Application Support/HomebaseChatAgent")
            "win" in os -> File(env["APPDATA"]?.takeIf { it.isNotBlank() } ?: File(home, "AppData/Roaming").path, "HomebaseChatAgent")
            else -> File(env["XDG_DATA_HOME"]?.takeIf { it.isNotBlank() } ?: File(home, ".local/share").path, "homebase-chat-agent")
        }
    }
}
