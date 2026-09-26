package ru.penik.voice.plus

import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.fabricmc.loader.api.FabricLoader
import ru.penik.voice.plus.util.VoicePlusLogger
import ru.penik.voice.plus.adapters.inbound.SvcInboundAdapter
import ru.penik.voice.plus.adapters.outbound.PvOutboundAdapter
import ru.penik.voice.plus.adapters.inbound.PvInboundAdapter
import ru.penik.voice.plus.adapters.outbound.SvcOutboundAdapter
import ru.penik.voice.plus.core.PlayerRegistry
import ru.penik.voice.plus.core.VoiceHub
import ru.penik.voice.plus.plugins.BridgeMode
import ru.penik.voice.plus.plugins.VoicePlusConfig
import ru.penik.voice.plus.util.MetricsReporter
//? if <=1.21.4 {
import net.minecraft.resources.ResourceLocation
//?} else {
/*import net.minecraft.resources.Identifier*/
//?}
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object VoicePlusPV2SVC : ClientModInitializer {
	const val MOD_ID: String = "voice-plus-pv2svc"

	private val LOGGER = VoicePlusLogger.getLogger(MOD_ID)

	// SVC->PV bridge composition (SVC Client ⟷ PV Server)
	private val svcInbound = SvcInboundAdapter()
	private val pvOutbound = PvOutboundAdapter()
	private val hubSvcToPv = VoiceHub(svcInbound, pvOutbound)

	// PV->SVC bridge composition (PV Client ⟷ SVC Server)
	private val pvInbound = PvInboundAdapter()
	private val svcOutbound = SvcOutboundAdapter()
	private val hubPvToSvc = VoiceHub(pvInbound, svcOutbound)

	private var activeBridge: BridgeMode? = null
	private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
		Thread(r, "VoicePlus-BridgeScheduler").apply { isDaemon = true }
	}

	override fun onInitializeClient() {
		LOGGER.info("Initializing Voice Plus (Unified PV <-> SVC Bridge)...")

		try {
			val mcVer = FabricLoader.getInstance()
				.getModContainer("minecraft")
				.map { it.metadata.version.friendlyString }
				.orElse("unknown")
			MetricsReporter.reportLaunch(mcVer)
		} catch (_: Throwable) {}

		// --- Setup SVC Client ⟷ PV Server bridge ---
		pvOutbound.onConnectionEstablished = { playerUuid, secretBytes ->
			svcInbound.provideSecret(playerUuid, secretBytes)
			svcInbound.syncPlayerStates()
			MetricsReporter.startSession()
		}
		pvOutbound.onPlayerDiscovered = { uuid, nick ->
			svcInbound.registerAndInjectPlayer(uuid, nick)
		}
		hubSvcToPv.wire()
		pvOutbound.initialize()

		// --- Setup PV Client ⟷ SVC Server bridge ---
		svcOutbound.onConnectionEstablished = { playerUuid, secretBytes, distance ->
			pvInbound.onServerConnectionEstablished(playerUuid, secretBytes, distance)
			MetricsReporter.startSession()
		}
		svcOutbound.onPlayerDiscovered = { uuid, nick ->
			pvInbound.registerAndInjectPlayer(uuid, nick)
		}
		hubPvToSvc.wire()
		svcOutbound.initialize()

		// --- Lifecycle Management on Join / Disconnect ---
		ClientPlayConnectionEvents.JOIN.register { handler, sender, client ->
			VoicePlusConfig.load()
			val configMode = VoicePlusConfig.bridgeMode

			val hasSvcClient = FabricLoader.getInstance().isModLoaded("voicechat")
			val hasPvClient = FabricLoader.getInstance().isModLoaded("plasmovoice")

			val sendable = try { ClientPlayNetworking.getSendable() } catch (_: Throwable) { emptySet() }
			//? if <=1.21.4 {
			val isSvcServer = sendable.any { it.namespace == "voicechat" } ||
				try { ClientPlayNetworking.canSend(ResourceLocation.fromNamespaceAndPath("voicechat", "request_secret")) } catch (_: Throwable) { false }
			val isPvServer = sendable.any { it.namespace == "plasmo" } ||
				try { ClientPlayNetworking.canSend(ResourceLocation.fromNamespaceAndPath("plasmo", "voice/v2")) } catch (_: Throwable) { false }
			//?} else {
			/*val isSvcServer = sendable.any { it.namespace == "voicechat" } ||
				try { ClientPlayNetworking.canSend(Identifier.fromNamespaceAndPath("voicechat", "request_secret")) } catch (_: Throwable) { false }
			val isPvServer = sendable.any { it.namespace == "plasmo" } ||
				try { ClientPlayNetworking.canSend(Identifier.fromNamespaceAndPath("plasmo", "voice/v2")) } catch (_: Throwable) { false }*/
			//?}

			LOGGER.info("Client mods: SVC=$hasSvcClient, PV=$hasPvClient; Server channels: SVC=$isSvcServer, PV=$isPvServer; Configured mode: $configMode")

			val targetMode = when (configMode) {
				BridgeMode.DISABLED -> null
				BridgeMode.SVC_TO_PV -> BridgeMode.SVC_TO_PV
				BridgeMode.PV_TO_SVC -> BridgeMode.PV_TO_SVC
				BridgeMode.AUTO -> {
					if (hasSvcClient && isPvServer && !isSvcServer) {
						BridgeMode.SVC_TO_PV
					} else if (hasPvClient && isSvcServer && !isPvServer) {
						BridgeMode.PV_TO_SVC
					} else if (hasPvClient && !hasSvcClient) {
						BridgeMode.PV_TO_SVC
					} else if (hasSvcClient && !hasPvClient) {
						BridgeMode.SVC_TO_PV
					} else {
						null
					}
				}
			}

			activeBridge = targetMode
			when (targetMode) {
				BridgeMode.PV_TO_SVC -> {
					LOGGER.info("Activated PV Client ⟷ SVC Server bridge")
					svcOutbound.requestSecret()
					scheduler.schedule({
						if (activeBridge == BridgeMode.PV_TO_SVC) {
							svcOutbound.requestSecret()
						}
					}, 1000, TimeUnit.MILLISECONDS)
				}
				BridgeMode.SVC_TO_PV -> {
					LOGGER.info("Activated SVC Client ⟷ PV Server bridge")
				}
				null, BridgeMode.DISABLED, BridgeMode.AUTO -> {
					LOGGER.info("VoicePlus bridge is idle (pass-through / disabled)")
				}
				else -> {
					LOGGER.info("VoicePlus bridge is idle (pass-through / disabled)")
				}
			}
		}

		ClientPlayConnectionEvents.DISCONNECT.register { handler, client ->
			LOGGER.info("Disconnected from server, stopping UDP proxy clients and virtual servers...")
			svcInbound.stop()
			pvOutbound.disconnect()
			pvInbound.stop()
			svcOutbound.disconnect()
			PlayerRegistry.clear()
			ru.penik.voice.plus.plugins.SvcConnectionManager.reset()
			activeBridge = null

			val mcVer = client?.launchedVersion ?: "unknown"
			MetricsReporter.endSession(mcVer)
		}
	}
}
