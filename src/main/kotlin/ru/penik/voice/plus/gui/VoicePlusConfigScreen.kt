package ru.penik.voice.plus.gui

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.MultiLineTextWidget
import net.minecraft.client.gui.components.StringWidget
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import ru.penik.voice.plus.plugins.BridgeMode
import ru.penik.voice.plus.plugins.VoicePlusConfig
import ru.penik.voice.plus.util.MetricsReporter

class VoicePlusConfigScreen(private val parent: Screen?) : Screen(Component.literal("Voice Plus Settings")) {
    private var bridgeMode: BridgeMode = VoicePlusConfig.bridgeMode
    private var enableMetrics: Boolean = VoicePlusConfig.enableMetrics

    override fun init() {
        val centerX = width / 2
        val buttonWidth = 220
        val buttonHeight = 20
        var y = (height / 2) - 58

        val titleWidget = StringWidget(
            centerX - 150,
            y - 26,
            300,
            16,
            title,
            font
        )
        addRenderableWidget(titleWidget)

        val bridgeModeButton = Button.builder(bridgeModeLabel()) { button ->
            val values = BridgeMode.entries
            bridgeMode = values[(values.indexOf(bridgeMode) + 1) % values.size]
            button.message = bridgeModeLabel()
        }.bounds(centerX - buttonWidth / 2, y, buttonWidth, buttonHeight).build()
        addRenderableWidget(bridgeModeButton)
        y += 26

        val telemetryButton = Button.builder(telemetryLabel()) { button ->
            if (!MetricsReporter.TELEMETRY_ENABLED) {
                enableMetrics = false
            } else {
                enableMetrics = !enableMetrics
            }
            button.message = telemetryLabel()
        }.bounds(centerX - buttonWidth / 2, y, buttonWidth, buttonHeight).build()
        telemetryButton.active = MetricsReporter.TELEMETRY_ENABLED
        addRenderableWidget(telemetryButton)
        y += 28

        val privacyText = Component.literal(
            if (MetricsReporter.TELEMETRY_ENABLED) {
                "Anonymous telemetry sends only MC/mod/Java version, OS family, session duration bucket, and SOCKS5 flag. No usernames, UUIDs, IPs, or audio."
            } else {
                "Telemetry is disabled in this build."
            }
        )
        val privacyWidget = MultiLineTextWidget(
            centerX - 150,
            y,
            privacyText,
            font
        ).setMaxWidth(300).setCentered(true)
        addRenderableWidget(privacyWidget)

        val doneButton = Button.builder(Component.translatable("gui.done")) {
            saveAndClose()
        }.bounds(centerX - 100, y + 48, 200, buttonHeight).build()
        addRenderableWidget(doneButton)
    }

    private fun bridgeModeLabel(): Component =
        Component.literal("Bridge Mode: ${bridgeMode.name}")

    private fun telemetryLabel(): Component {
        val state = when {
            !MetricsReporter.TELEMETRY_ENABLED -> "DISABLED (build)"
            enableMetrics -> "ON"
            else -> "OFF"
        }
        return Component.literal("Anonymous Telemetry: $state")
    }

    private fun saveAndClose() {
        VoicePlusConfig.bridgeMode = bridgeMode
        VoicePlusConfig.enableMetrics = MetricsReporter.TELEMETRY_ENABLED && enableMetrics
        VoicePlusConfig.save()
        onClose()
    }

    override fun onClose() {
        //? if <26.2 {
        Minecraft.getInstance().setScreen(parent)
        //?} else {
        /*Minecraft.getInstance().gui.setScreen(parent)*/
        //?}
    }
}
