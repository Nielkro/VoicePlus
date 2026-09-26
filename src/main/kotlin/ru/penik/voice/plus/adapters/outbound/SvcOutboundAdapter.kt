package ru.penik.voice.plus.adapters.outbound

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import java.util.UUID
import ru.penik.voice.plus.util.VoicePlusLogger
import ru.penik.voice.plus.util.FabricNetworkBridge
import ru.penik.voice.plus.util.ProfileUtils
import io.netty.buffer.Unpooled
import net.minecraft.client.Minecraft
import net.minecraft.network.FriendlyByteBuf
import ru.penik.voice.plus.core.OutboundGateway
import ru.penik.voice.plus.core.PlayerRegistry
import ru.penik.voice.plus.core.UniversalVoicePacket
import ru.penik.voice.plus.crypto.SvcEncryption

/**
 * Outbound side: we act as a Simple Voice Chat CLIENT connecting to a real SVC server.
 *
 * Implements:
 * 1. Minecraft plugin channel exchange:
 *    - sends RequestSecretPacket (compat version 20) via "voicechat:request_secret".
 *    - receives SecretPacket via "voicechat:secret".
 *    - receives PlayerStatesPacket via "voicechat:states".
 * 2. UDP client to the remote SVC server:
 *    - performs handshake with AuthenticatePacket (0x05) and ConnectionCheckPacket (0x09).
 *    - maintains session with periodic KeepAlivePacket (0x08).
 *    - receives incoming voice via PlayerSoundPacket (0x02), decrypts AES/GCM and forwards to [UniversalVoicePacket].
 *    - transmits mic audio via MicPacket (0x01) encrypted with AES/GCM.
 */
class SvcOutboundAdapter : OutboundGateway {
    private val LOGGER = VoicePlusLogger.getLogger("VoicePlus-SvcOutbound")

    /** Fired when SecretPacket arrives from SVC server. */
    var onConnectionEstablished: ((playerUuid: UUID, secretBytes: ByteArray, distance: Double) -> Unit)? = null
    /** Fired when an SVC player state is discovered/updated. */
    var onPlayerDiscovered: ((uuid: UUID, nick: String) -> Unit)? = null

    private var incomingCb: ((UniversalVoicePacket) -> Unit)? = null
    private var micPacketsSent = 0
    private var serverPacketsReceived = 0

    override fun onIncomingAudio(cb: (UniversalVoicePacket) -> Unit) { incomingCb = cb }

    // Session / Auth state from SecretPacket
    private var svcSecret: ByteArray? = null
    private var localPlayerUuid: UUID? = null
    var voiceChatDistance: Double = 48.0
        private set

    // UDP Client state
    private var udpSocket: DatagramSocket? = null
    private var udpRunning = false
    private var udpThread: Thread? = null
    private var keepAliveThread: Thread? = null
    private var serverAddress: InetAddress? = null
    private var serverPort: Int = 0

    override fun initialize() {
        FabricNetworkBridge.initSvc(
            onSecretReceived = { bytes -> handleSecretPacket(bytes) },
            onStatesReceived = { bytes -> handleStatesPacket(bytes) }
        )
    }

    /** Sends the secret request packet (version 20) to the SVC server. */
    fun requestSecret() {
        LOGGER.info("Sending RequestSecretPacket (compat version 20) to SVC server...")
        FabricNetworkBridge.sendSvcRequestSecret(20)
    }

    private fun isLocalPlayer(uuid: UUID): Boolean {
        val localUuid = localPlayerUuid ?: ProfileUtils.getLocalPlayerUuid()
        return localUuid != null && localUuid == uuid
    }

    private fun handleSecretPacket(bytes: ByteArray) {
        try {
            val buf = FriendlyByteBuf(Unpooled.wrappedBuffer(bytes))
            val secret = ByteArray(16)
            buf.readBytes(secret)
            val port = buf.readInt()
            val playerUuid = buf.readUUID()
            val codec = buf.readByte()
            val mtuSize = buf.readInt()
            val distance = buf.readDouble()
            val keepAlive = buf.readInt()
            val groupsEnabled = buf.readBoolean()
            val voiceHost = buf.readUtf(32767)
            val allowRecording = buf.readBoolean()

            this.svcSecret = secret
            this.localPlayerUuid = playerUuid
            this.voiceChatDistance = distance

            var ip = voiceHost.trim()
            if (ip.isEmpty() || ip == "0.0.0.0") {
                ip = Minecraft.getInstance().connection?.connection?.remoteAddress?.let {
                    if (it is java.net.InetSocketAddress) it.address.hostAddress else "127.0.0.1"
                } ?: "127.0.0.1"
            }

            LOGGER.info("Received SecretPacket from SVC server: host=$ip, port=$port, playerUuid=$playerUuid, distance=$distance, keepAlive=$keepAlive")

            udpConnect(ip, port, secret, playerUuid, keepAlive)
            FabricNetworkBridge.sendSvcUpdateState(false)
            onConnectionEstablished?.invoke(playerUuid, secret, distance)
        } catch (e: Exception) {
            LOGGER.error("Failed to parse SecretPacket from SVC server", e)
        }
    }

    private fun handleStatesPacket(bytes: ByteArray) {
        try {
            val buf = FriendlyByteBuf(Unpooled.wrappedBuffer(bytes))
            val count = buf.readInt()
            for (i in 0 until count) {
                val disabled = buf.readBoolean()
                val disconnected = buf.readBoolean()
                val uuid = buf.readUUID()
                val name = buf.readUtf(32767)
                val hasGroup = buf.readBoolean()
                if (hasGroup) {
                    buf.readUUID()
                }

                if (!isLocalPlayer(uuid)) {
                    PlayerRegistry.registerPlayer(uuid, name)
                    onPlayerDiscovered?.invoke(uuid, name)
                }
            }
        } catch (e: Exception) {
            LOGGER.error("Failed to parse PlayerStatesPacket from SVC server", e)
        }
    }

    // ============================ UDP Client ============================

    private fun udpConnect(ip: String, port: Int, secret: ByteArray, playerUuid: UUID, keepAliveInterval: Int) {
        disconnect()

        try {
            this.serverAddress = InetAddress.getByName(ip)
            this.serverPort = port
            this.udpRunning = true
            this.udpSocket = DatagramSocket()
            LOGGER.info("SVC UDP Client bound on local port ${udpSocket?.localPort} -> target $ip:$port")
        } catch (e: Exception) {
            LOGGER.error("Failed to initialize DatagramSocket for SVC outbound client", e)
            return
        }

        val socket = udpSocket ?: return
        val sAddr = serverAddress ?: return

        // 1. Send AuthenticatePacket (0x05) and ConnectionCheckPacket (0x09)
        sendAuthenticate(socket, sAddr, port, playerUuid, secret)
        sendConnectionCheck(socket, sAddr, port, playerUuid, secret)

        // 2. Start KeepAlive loop (Packet 0x08)
        val interval = if (keepAliveInterval > 0) keepAliveInterval.toLong() else 1000L
        keepAliveThread = Thread({
            while (udpRunning) {
                try {
                    Thread.sleep(interval)
                    val currentSocket = udpSocket ?: break
                    val currentAddr = serverAddress ?: break
                    sendKeepAlive(currentSocket, currentAddr, serverPort, playerUuid, secret)
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    LOGGER.error("Error in SVC UDP KeepAlive loop", e)
                }
            }
        }, "VoicePlus-SvcOutbound-KeepAlive").apply {
            isDaemon = true
            start()
        }

        // 3. Start listen loop
        udpThread = Thread({ listenLoop(secret) }, "VoicePlus-SvcOutbound-Listener").apply {
            isDaemon = true
            start()
        }
    }

    override fun disconnect() {
        udpRunning = false
        udpSocket?.close()
        udpSocket = null
        udpThread?.interrupt()
        udpThread = null
        keepAliveThread?.interrupt()
        keepAliveThread = null
        serverAddress = null
        serverPort = 0
        svcSecret = null
        localPlayerUuid = null
        LOGGER.info("SVC Outbound UDP client stopped")
    }

    private fun sendAuthenticate(socket: DatagramSocket, addr: InetAddress, port: Int, playerUuid: UUID, secret: ByteArray) {
        try {
            val innerBuf = FriendlyByteBuf(Unpooled.buffer())
            innerBuf.writeByte(0x05) // AuthenticatePacket ID
            innerBuf.writeUUID(playerUuid)
            innerBuf.writeBytes(secret)

            val payload = ByteArray(innerBuf.readableBytes())
            innerBuf.readBytes(payload)

            sendEncrypted(socket, addr, port, playerUuid, secret, payload)
            LOGGER.info("Sent AuthenticatePacket (0x05) to SVC server")
        } catch (e: Exception) {
            LOGGER.error("Failed to send AuthenticatePacket to SVC server", e)
        }
    }

    private fun sendConnectionCheck(socket: DatagramSocket, addr: InetAddress, port: Int, playerUuid: UUID, secret: ByteArray) {
        try {
            val innerBuf = FriendlyByteBuf(Unpooled.buffer())
            innerBuf.writeByte(0x09) // ConnectionCheckPacket ID

            val payload = ByteArray(innerBuf.readableBytes())
            innerBuf.readBytes(payload)

            sendEncrypted(socket, addr, port, playerUuid, secret, payload)
            LOGGER.info("Sent ConnectionCheckPacket (0x09) to SVC server")
        } catch (e: Exception) {
            LOGGER.error("Failed to send ConnectionCheckPacket to SVC server", e)
        }
    }

    private fun sendKeepAlive(socket: DatagramSocket, addr: InetAddress, port: Int, playerUuid: UUID, secret: ByteArray) {
        try {
            val innerBuf = FriendlyByteBuf(Unpooled.buffer())
            innerBuf.writeByte(0x08) // KeepAlivePacket ID

            val payload = ByteArray(innerBuf.readableBytes())
            innerBuf.readBytes(payload)

            sendEncrypted(socket, addr, port, playerUuid, secret, payload)
        } catch (e: Exception) {
            LOGGER.error("Failed to send KeepAlivePacket to SVC server", e)
        }
    }

    private fun sendEncrypted(socket: DatagramSocket, addr: InetAddress, port: Int, playerUuid: UUID, secret: ByteArray, unencrypted: ByteArray) {
        val encrypted = SvcEncryption.encrypt(unencrypted, secret)

        val outBuf = FriendlyByteBuf(Unpooled.buffer())
        outBuf.writeByte(0b11111111.toInt()) // MAGIC_BYTE
        outBuf.writeUUID(playerUuid)
        outBuf.writeByteArray(encrypted)

        val outData = ByteArray(outBuf.readableBytes())
        outBuf.readBytes(outData)

        val datagram = DatagramPacket(outData, outData.size, addr, port)
        socket.send(datagram)
    }

    // --- mic path: local mic (universal) -> SVC MicPacket (0x01) ---
    override fun sendMicAudio(pkt: UniversalVoicePacket) {
        val socket = udpSocket ?: return
        val serverAddr = serverAddress ?: return
        val secret = svcSecret ?: return
        val playerUuid = localPlayerUuid ?: return

        try {
            val innerBuf = FriendlyByteBuf(Unpooled.buffer())
            innerBuf.writeByte(0x01) // MicPacket ID
            innerBuf.writeByteArray(pkt.opus)
            innerBuf.writeLong(pkt.seq)
            innerBuf.writeBoolean(pkt.whisper)

            val unencrypted = ByteArray(innerBuf.readableBytes())
            innerBuf.readBytes(unencrypted)

            sendEncrypted(socket, serverAddr, serverPort, playerUuid, secret, unencrypted)

            micPacketsSent++
            if (micPacketsSent % 50 == 1) {
                LOGGER.info("Forwarding microphone audio to SVC server. Packet count: $micPacketsSent, bytes: ${pkt.opus.size}")
            }
        } catch (e: Exception) {
            LOGGER.error("Failed to forward mic audio to SVC server", e)
        }
    }

    private fun listenLoop(secret: ByteArray) {
        val buffer = ByteArray(4096)
        while (udpRunning) {
            val socket = udpSocket ?: break
            try {
                val datagram = DatagramPacket(buffer, buffer.size)
                socket.receive(datagram)

                val length = datagram.length
                if (length < 2) continue

                val rawBuf = Unpooled.wrappedBuffer(buffer, 0, length)
                val friendlyBuf = FriendlyByteBuf(rawBuf)

                val magicByte = friendlyBuf.readByte()
                if (magicByte != 0b11111111.toByte()) {
                    continue
                }

                val encryptedPayload = friendlyBuf.readByteArray()
                val decrypted = SvcEncryption.decrypt(encryptedPayload, secret)
                if (decrypted.isEmpty()) continue

                val packetType = decrypted[0]
                val payloadBuf = FriendlyByteBuf(Unpooled.wrappedBuffer(decrypted, 1, decrypted.size - 1))

                when (packetType) {
                    0x06.toByte() -> { // AuthenticateAckPacket
                        LOGGER.info("SVC server acknowledged UDP authentication (AuthenticateAckPacket 0x06)")
                    }
                    0x0A.toByte() -> { // ConnectionCheckAckPacket
                        LOGGER.info("SVC server acknowledged connection check (ConnectionCheckAckPacket 0x0A)")
                    }
                    0x08.toByte() -> { // KeepAlivePacket
                        // Server keep-alive ack
                    }
                    0x02.toByte() -> { // PlayerSoundPacket
                        handlePlayerSoundPacket(payloadBuf)
                    }
                }
            } catch (_: SocketException) {
                break
            } catch (e: Exception) {
                LOGGER.error("Error in SVC Outbound UDP listener loop", e)
            }
        }
    }

    private fun handlePlayerSoundPacket(buf: FriendlyByteBuf) {
        try {
            val channelId = buf.readUUID()
            val sender = buf.readUUID()
            val audioData = buf.readByteArray(8192)
            val sequenceNumber = buf.readLong()
            val distance = buf.readFloat()
            val flags = buf.readByte()
            val whispering = (flags.toInt() and 1) != 0

            if (isLocalPlayer(sender)) return

            serverPacketsReceived++
            if (serverPacketsReceived % 50 == 1) {
                LOGGER.info("Received sound packet from SVC server: count=$serverPacketsReceived, sender=$sender, bytes=${audioData.size}, dist=$distance, whisper=$whispering")
            }

            incomingCb?.invoke(
                UniversalVoicePacket(
                    uuid = sender,
                    opus = audioData,
                    distance = distance.toInt().toShort(),
                    whisper = whispering,
                    seq = sequenceNumber
                )
            )
        } catch (e: Exception) {
            LOGGER.error("Failed to parse PlayerSoundPacket from SVC server", e)
        }
    }
}
