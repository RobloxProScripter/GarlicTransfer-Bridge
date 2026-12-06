package com.garlictransfer.android.settings

import android.content.Context
import java.io.File
import java.util.Properties

data class AppSettings(
    val useRemoteOracle: Boolean = true,
    val serverUrl: String = "https://garlicsaves.com",
    val workerKey: String = "",
    val oracleHost: String = "192.168.0.125",
    val oraclePort: Int = 9022,
    val hardware: Int = 0,
    val preferIpv6: Boolean = false,
    val systemVersion: String = "14200007",
    val rootNoticeHidden: Boolean = false,
    val bridgeEnabled: Boolean = false,
    val sshAlias: String = "tomate",
    val bridgeHost: String = "192.168.75.194",
    val bridgeUser: String = "u0_a86",
    val bridgePort: Int = 8022,
    val bridgeKeyPath: String = "~/.ssh/id_ed25519",
    val phoneAddressOverride: String = "",
) {
    fun toProperties(): Properties = Properties().apply {
        setProperty("useRemoteOracle", useRemoteOracle.toString())
        setProperty("serverUrl", serverUrl)
        setProperty("workerKey", workerKey)
        setProperty("oracleHost", oracleHost)
        setProperty("oraclePort", oraclePort.toString())
        setProperty("hardware", hardware.toString())
        setProperty("preferIpv6", preferIpv6.toString())
        setProperty("systemVersion", systemVersion)
        setProperty("rootNoticeHidden", rootNoticeHidden.toString())
        setProperty("bridgeEnabled", bridgeEnabled.toString())
        setProperty("sshAlias", sshAlias)
        setProperty("bridgeHost", bridgeHost)
        setProperty("bridgeUser", bridgeUser)
        setProperty("bridgePort", bridgePort.toString())
        setProperty("bridgeKeyPath", bridgeKeyPath)
        setProperty("phoneAddressOverride", phoneAddressOverride)
    }

    companion object {
        private fun file(context: Context): File = File(context.filesDir, "config.ini")

        fun load(context: Context): AppSettings {
            val target = file(context.applicationContext)
            if (!target.isFile) return AppSettings()
            val props = Properties()
            runCatching { target.inputStream().use(props::load) }
            return AppSettings(
                useRemoteOracle = props.getProperty("useRemoteOracle", "true").toBoolean(),
                serverUrl = props.getProperty("serverUrl", "https://garlicsaves.com"),
                workerKey = props.getProperty("workerKey", ""),
                oracleHost = props.getProperty("oracleHost", "192.168.0.125"),
                oraclePort = props.getProperty("oraclePort", "9022").toIntOrNull() ?: 9022,
                hardware = props.getProperty("hardware", "0").toIntOrNull() ?: 0,
                preferIpv6 = props.getProperty("preferIpv6", "false").toBoolean(),
                systemVersion = props.getProperty("systemVersion", "14200007"),
                rootNoticeHidden = props.getProperty("rootNoticeHidden", "false").toBoolean(),
                bridgeEnabled = props.getProperty("bridgeEnabled", "false").toBoolean(),
                sshAlias = props.getProperty("sshAlias", "tomate"),
                bridgeHost = props.getProperty("bridgeHost", "192.168.75.194"),
                bridgeUser = props.getProperty("bridgeUser", "u0_a86"),
                bridgePort = props.getProperty("bridgePort", "8022").toIntOrNull() ?: 8022,
                bridgeKeyPath = props.getProperty("bridgeKeyPath", "~/.ssh/id_ed25519"),
                phoneAddressOverride = props.getProperty("phoneAddressOverride", ""),
            )
        }

        fun save(context: Context, settings: AppSettings) {
            val target = file(context.applicationContext)
            target.parentFile?.mkdirs()
            target.outputStream().use { settings.toProperties().store(it, "GarlicTransfer settings") }
        }
    }
}
