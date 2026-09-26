package ru.penik.voice.plus.util

import io.netty.buffer.ByteBuf
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
//? if <=1.21.4 {
import net.minecraft.resources.ResourceLocation
//?} else {
/*import net.minecraft.resources.Identifier*/
//?}

class PlasmoVoicePayload(val data: ByteArray) : CustomPacketPayload {
    override fun type(): CustomPacketPayload.Type<PlasmoVoicePayload> = TYPE

    companion object {
        //? if <=1.21.4 {
        val ID: ResourceLocation = ResourceLocation.fromNamespaceAndPath("plasmo", "voice/v2")
        //?} else {
        /*val ID: Identifier = Identifier.fromNamespaceAndPath("plasmo", "voice/v2")*/
        //?}

        val TYPE: CustomPacketPayload.Type<PlasmoVoicePayload> = CustomPacketPayload.Type(ID)

        val CODEC: StreamCodec<ByteBuf, PlasmoVoicePayload> = object : StreamCodec<ByteBuf, PlasmoVoicePayload> {
            override fun encode(buf: ByteBuf, payload: PlasmoVoicePayload) {
                buf.writeBytes(payload.data)
            }

            override fun decode(buf: ByteBuf): PlasmoVoicePayload {
                val bytes = ByteArray(buf.readableBytes())
                buf.readBytes(bytes)
                return PlasmoVoicePayload(bytes)
            }
        }
    }
}

class SvcRequestSecretPayload(val compatibilityVersion: Int = 20) : CustomPacketPayload {
    override fun type(): CustomPacketPayload.Type<SvcRequestSecretPayload> = TYPE

    companion object {
        //? if <=1.21.4 {
        val ID: ResourceLocation = ResourceLocation.fromNamespaceAndPath("voicechat", "request_secret")
        //?} else {
        /*val ID: Identifier = Identifier.fromNamespaceAndPath("voicechat", "request_secret")*/
        //?}

        val TYPE: CustomPacketPayload.Type<SvcRequestSecretPayload> = CustomPacketPayload.Type(ID)

        val CODEC: StreamCodec<ByteBuf, SvcRequestSecretPayload> = object : StreamCodec<ByteBuf, SvcRequestSecretPayload> {
            override fun encode(buf: ByteBuf, payload: SvcRequestSecretPayload) {
                buf.writeInt(payload.compatibilityVersion)
            }

            override fun decode(buf: ByteBuf): SvcRequestSecretPayload {
                val version = buf.readInt()
                return SvcRequestSecretPayload(version)
            }
        }
    }
}

class SvcSecretPayload(val data: ByteArray) : CustomPacketPayload {
    override fun type(): CustomPacketPayload.Type<SvcSecretPayload> = TYPE

    companion object {
        //? if <=1.21.4 {
        val ID: ResourceLocation = ResourceLocation.fromNamespaceAndPath("voicechat", "secret")
        //?} else {
        /*val ID: Identifier = Identifier.fromNamespaceAndPath("voicechat", "secret")*/
        //?}

        val TYPE: CustomPacketPayload.Type<SvcSecretPayload> = CustomPacketPayload.Type(ID)

        val CODEC: StreamCodec<ByteBuf, SvcSecretPayload> = object : StreamCodec<ByteBuf, SvcSecretPayload> {
            override fun encode(buf: ByteBuf, payload: SvcSecretPayload) {
                buf.writeBytes(payload.data)
            }

            override fun decode(buf: ByteBuf): SvcSecretPayload {
                val bytes = ByteArray(buf.readableBytes())
                buf.readBytes(bytes)
                return SvcSecretPayload(bytes)
            }
        }
    }
}

class SvcStatesPayload(val data: ByteArray) : CustomPacketPayload {
    override fun type(): CustomPacketPayload.Type<SvcStatesPayload> = TYPE

    companion object {
        //? if <=1.21.4 {
        val ID: ResourceLocation = ResourceLocation.fromNamespaceAndPath("voicechat", "states")
        //?} else {
        /*val ID: Identifier = Identifier.fromNamespaceAndPath("voicechat", "states")*/
        //?}

        val TYPE: CustomPacketPayload.Type<SvcStatesPayload> = CustomPacketPayload.Type(ID)

        val CODEC: StreamCodec<ByteBuf, SvcStatesPayload> = object : StreamCodec<ByteBuf, SvcStatesPayload> {
            override fun encode(buf: ByteBuf, payload: SvcStatesPayload) {
                buf.writeBytes(payload.data)
            }

            override fun decode(buf: ByteBuf): SvcStatesPayload {
                val bytes = ByteArray(buf.readableBytes())
                buf.readBytes(bytes)
                return SvcStatesPayload(bytes)
            }
        }
    }
}

class SvcUpdateStatePayload(val disabled: Boolean = false) : CustomPacketPayload {
    override fun type(): CustomPacketPayload.Type<SvcUpdateStatePayload> = TYPE

    companion object {
        //? if <=1.21.4 {
        val ID: ResourceLocation = ResourceLocation.fromNamespaceAndPath("voicechat", "update_state")
        //?} else {
        /*val ID: Identifier = Identifier.fromNamespaceAndPath("voicechat", "update_state")*/
        //?}

        val TYPE: CustomPacketPayload.Type<SvcUpdateStatePayload> = CustomPacketPayload.Type(ID)

        val CODEC: StreamCodec<ByteBuf, SvcUpdateStatePayload> = object : StreamCodec<ByteBuf, SvcUpdateStatePayload> {
            override fun encode(buf: ByteBuf, payload: SvcUpdateStatePayload) {
                buf.writeBoolean(payload.disabled)
            }

            override fun decode(buf: ByteBuf): SvcUpdateStatePayload {
                val disabled = buf.readBoolean()
                return SvcUpdateStatePayload(disabled)
            }
        }
    }
}

object FabricNetworkBridge {
    private val LOGGER = VoicePlusLogger.getLogger("VoicePlus-NetworkBridge")

    fun init(onPacketReceived: (ByteArray) -> Unit) {
        try {
            try {
                //? if <26.1 {
                PayloadTypeRegistry.playS2C().register(PlasmoVoicePayload.TYPE, PlasmoVoicePayload.CODEC)
                PayloadTypeRegistry.playC2S().register(PlasmoVoicePayload.TYPE, PlasmoVoicePayload.CODEC)
                PayloadTypeRegistry.configurationS2C().register(PlasmoVoicePayload.TYPE, PlasmoVoicePayload.CODEC)
                PayloadTypeRegistry.configurationC2S().register(PlasmoVoicePayload.TYPE, PlasmoVoicePayload.CODEC)
                //?} else {
                /*PayloadTypeRegistry.clientboundPlay().register(PlasmoVoicePayload.TYPE, PlasmoVoicePayload.CODEC)
                PayloadTypeRegistry.serverboundPlay().register(PlasmoVoicePayload.TYPE, PlasmoVoicePayload.CODEC)
                PayloadTypeRegistry.clientboundConfiguration().register(PlasmoVoicePayload.TYPE, PlasmoVoicePayload.CODEC)
                PayloadTypeRegistry.serverboundConfiguration().register(PlasmoVoicePayload.TYPE, PlasmoVoicePayload.CODEC)*/
                //?}
            } catch (_: IllegalArgumentException) {}

            try {
                ClientPlayNetworking.registerGlobalReceiver(PlasmoVoicePayload.TYPE) { payload, _ ->
                    onPacketReceived(payload.data)
                }
            } catch (_: IllegalArgumentException) {}
            LOGGER.info("Successfully initialized Plasmo Voice network bridge")
        } catch (e: Throwable) {
            LOGGER.error("Failed to initialize FabricNetworkBridge", e)
        }
    }

    fun initSvc(onSecretReceived: (ByteArray) -> Unit, onStatesReceived: (ByteArray) -> Unit) {
        try {
            try {
                //? if <26.1 {
                PayloadTypeRegistry.playC2S().register(SvcRequestSecretPayload.TYPE, SvcRequestSecretPayload.CODEC)
                PayloadTypeRegistry.playC2S().register(SvcUpdateStatePayload.TYPE, SvcUpdateStatePayload.CODEC)
                PayloadTypeRegistry.playS2C().register(SvcSecretPayload.TYPE, SvcSecretPayload.CODEC)
                PayloadTypeRegistry.playS2C().register(SvcStatesPayload.TYPE, SvcStatesPayload.CODEC)
                //?} else {
                /*PayloadTypeRegistry.serverboundPlay().register(SvcRequestSecretPayload.TYPE, SvcRequestSecretPayload.CODEC)
                PayloadTypeRegistry.serverboundPlay().register(SvcUpdateStatePayload.TYPE, SvcUpdateStatePayload.CODEC)
                PayloadTypeRegistry.clientboundPlay().register(SvcSecretPayload.TYPE, SvcSecretPayload.CODEC)
                PayloadTypeRegistry.clientboundPlay().register(SvcStatesPayload.TYPE, SvcStatesPayload.CODEC)*/
                //?}
            } catch (_: IllegalArgumentException) {}

            try {
                ClientPlayNetworking.registerGlobalReceiver(SvcSecretPayload.TYPE) { payload, _ ->
                    onSecretReceived(payload.data)
                }
            } catch (_: IllegalArgumentException) {}

            try {
                ClientPlayNetworking.registerGlobalReceiver(SvcStatesPayload.TYPE) { payload, _ ->
                    onStatesReceived(payload.data)
                }
            } catch (_: IllegalArgumentException) {}
            LOGGER.info("Successfully initialized Simple Voice Chat network bridge")
        } catch (e: Throwable) {
            LOGGER.error("Failed to initialize SVC payloads in FabricNetworkBridge", e)
        }
    }

    fun send(bytes: ByteArray) {
        try {
            ClientPlayNetworking.send(PlasmoVoicePayload(bytes))
        } catch (e: Exception) {
            LOGGER.error("Failed to send packet via FabricNetworkBridge", e)
        }
    }

    fun sendSvcRequestSecret(compatibilityVersion: Int = 20) {
        try {
            ClientPlayNetworking.send(SvcRequestSecretPayload(compatibilityVersion))
            LOGGER.info("Sent SvcRequestSecretPayload (compat version $compatibilityVersion)")
        } catch (e: Exception) {
            LOGGER.error("Failed to send SvcRequestSecretPayload", e)
        }
    }

    fun sendSvcUpdateState(disabled: Boolean = false) {
        try {
            ClientPlayNetworking.send(SvcUpdateStatePayload(disabled))
            LOGGER.info("Sent SvcUpdateStatePayload (disabled=$disabled)")
        } catch (e: Exception) {
            LOGGER.error("Failed to send SvcUpdateStatePayload", e)
        }
    }
}
