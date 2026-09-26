package ru.penik.voice.plus.plugins

import java.io.File
import java.util.Properties
import ru.penik.voice.plus.util.MetricsReporter

enum class BridgeMode {
    AUTO,
    SVC_TO_PV,
    PV_TO_SVC,
    DISABLED
}

object VoicePlusConfig {
    var bridgeMode: BridgeMode = BridgeMode.AUTO
    var socksHost: String = ""
    var socksPort: Int = 1080
    var socksUser: String = ""
    var socksPassword: String = ""
    var bypassTimeoutMs: Long = 5000
    var debug: Int = 0
    var enableMetrics: Boolean = MetricsReporter.TELEMETRY_ENABLED
    var metricsUrl: String = "https://stats.other.penik.ru/api/v1/metrics"

    init {
        load()
    }

    fun load() {
        val configDir = File("config")
        if (!configDir.exists()) {
            configDir.mkdirs()
        }
        val configFile = File(configDir, "voiceplus.properties")
        if (configFile.exists()) {
            try {
                val props = Properties()
                configFile.inputStream().use { props.load(it) }
                bridgeMode = props.getProperty("bridgeMode", "AUTO").let { str ->
                    try {
                        BridgeMode.valueOf(str.uppercase())
                    } catch (_: Exception) {
                        BridgeMode.AUTO
                    }
                }
                socksHost = props.getProperty("socksHost", "")
                socksPort = props.getProperty("socksPort", "1080").toIntOrNull() ?: 1080
                socksUser = props.getProperty("socksUser", "")
                socksPassword = props.getProperty("socksPassword", "")
                bypassTimeoutMs = props.getProperty("bypassTimeoutMs", "5000").toLongOrNull() ?: 5000
                debug = props.getProperty("debug", "0").toIntOrNull() ?: if (props.getProperty("debug", "false").toBoolean()) 1 else 0
                enableMetrics = MetricsReporter.TELEMETRY_ENABLED && props.getProperty("enableMetrics", MetricsReporter.TELEMETRY_ENABLED.toString()).toBoolean()
                metricsUrl = props.getProperty("metricsUrl", "https://stats.other.penik.ru/api/v1/metrics")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        } else {
            save()
        }
    }

    fun save() {
        val configDir = File("config")
        if (!configDir.exists()) {
            configDir.mkdirs()
        }
        val configFile = File(configDir, "voiceplus.properties")
        try {
            val props = Properties()
            props.setProperty("bridgeMode", bridgeMode.name)
            props.setProperty("socksHost", socksHost)
            props.setProperty("socksPort", socksPort.toString())
            props.setProperty("socksUser", socksUser)
            props.setProperty("socksPassword", socksPassword)
            props.setProperty("bypassTimeoutMs", bypassTimeoutMs.toString())
            props.setProperty("debug", debug.toString())
            props.setProperty("enableMetrics", enableMetrics.toString())
            props.setProperty("metricsUrl", metricsUrl)
            configFile.outputStream().use { props.store(it, "VoicePlus config") }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
