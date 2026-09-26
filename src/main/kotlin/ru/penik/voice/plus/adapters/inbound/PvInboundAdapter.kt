package ru.penik.voice.plus.adapters.inbound

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketAddress
import java.net.SocketException
import java.security.PublicKey
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import ru.penik.voice.plus.util.VoicePlusLogger
import ru.penik.voice.plus.util.ProfileUtils
import com.google.common.io.ByteStreams
import net.minecraft.client.Minecraft
import net.minecraft.network.Connection
import ru.penik.voice.plus.core.InboundGateway
import ru.penik.voice.plus.core.PlayerRegistry
import ru.penik.voice.plus.core.UniversalVoicePacket
import ru.penik.voice.plus.crypto.SvcEncryption
import su.plo.voice.proto.data.audio.capture.CaptureInfo
import su.plo.voice.proto.data.audio.capture.VoiceActivation
import su.plo.voice.proto.data.audio.codec.CodecInfo
import su.plo.voice.proto.data.audio.line.VoiceSourceLine
import su.plo.voice.proto.data.audio.source.PlayerSourceInfo
import su.plo.voice.proto.data.encryption.EncryptionInfo
import su.plo.voice.proto.data.player.VoicePlayerInfo
import su.plo.voice.proto.packets.Packet
import su.plo.voice.proto.packets.PacketDirection
import su.plo.voice.proto.packets.tcp.PacketTcpCodec
import su.plo.voice.proto.packets.tcp.clientbound.*
import su.plo.voice.proto.packets.tcp.serverbound.*
import su.plo.voice.proto.packets.udp.PacketUdpCodec
import su.plo.voice.proto.packets.udp.bothbound.PingPacket
import su.plo.voice.proto.packets.udp.clientbound.SourceAudioPacket
import su.plo.voice.proto.packets.udp.serverbound.PlayerAudioPacket

/**
 * Inbound side: we pretend to be a Plasmo Voice SERVER to the local Plasmo Voice client.
 *
 * Implements:
 * 1. Emulates Plasmo Voice control-plane handshake with the local client:
 *    - triggers client initialization with PlayerInfoRequestPacket.
 *    - retrieves client's RSA public key.
 *    - generates session AES key, encrypts with RSA and sends ConfigPacket.
 *    - sends ConnectionPacket pointing to our local UDP virtual server (127.0.0.1:localPort).
 * 2. Runs local UDP virtual server:
 *    - receives PlayerAudioPacket (mic audio from local client), decrypts AES/CBC, passes to [UniversalVoicePacket].
 *    - responds to client UDP PingPacket so the client marks UDP connection as active.
 *    - encodes and delivers remote audio packets to local client as SourceAudioPacket.
 * 3. Keeps player volume settings and entities synchronized via PlayerListPacket and SourceInfoPacket.
 */
class PvInboundAdapter : InboundGateway {
    private val LOGGER = VoicePlusLogger.getLogger("VoicePlus-PvInbound")

    private var micCb: ((UniversalVoicePacket) -> Unit)? = null
    override fun onMicAudio(cb: (UniversalVoicePacket) -> Unit) { micCb = cb }

    var localPort: Int = 34454
        private set

    private var socket: DatagramSocket? = null
    private var running = false
    private var thread: Thread? = null
    private var keepAliveThread: Thread? = null

    private var localPlayerUuid: UUID? = null
    private var localPvAesKey: ByteArray? = null
    private var secretUuid: UUID? = null
    private var clientAddress: SocketAddress? = null

    private val knownClientSources = ConcurrentHashMap.newKeySet<UUID>()
    private var clientPacketsSent = 0
    private var micPacketsReceived = 0

    private var configSent = false
    private var encryptedAesKey: ByteArray? = null
    private var configuredDistance: Double = 48.0

    override fun start() {
        if (running) return
        running = true
        configSent = false

        var attempts = 0
        var bound = false
        while (!bound && attempts < 10) {
            try {
                socket = DatagramSocket(localPort, InetAddress.getByName("127.0.0.1"))
                bound = true
                LOGGER.info("Local Plasmo Voice virtual server started on 127.0.0.1:$localPort")
            } catch (_: SocketException) {
                LOGGER.warn("Port $localPort busy, trying next one...")
                localPort++
                attempts++
            }
        }

        if (!bound) {
            LOGGER.error("Could not bind PvInboundAdapter to any port!")
            return
        }

        thread = Thread({ listenLoop() }, "VoicePlus-LocalPvProxy-Listener").apply {
            isDaemon = true
            start()
        }

        keepAliveThread = Thread({
            while (running) {
                try {
                    Thread.sleep(500)
                    val sock = socket ?: continue
                    val sec = secretUuid ?: continue
                    val addr = clientAddress ?: continue

                    val ping = PingPacket()
                    val encoded = PacketUdpCodec.encode(ping, sec)
                    if (encoded != null) {
                        sock.send(DatagramPacket(encoded, encoded.size, addr))
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    LOGGER.error("Error in local PV KeepAlive loop", e)
                }
            }
        }, "VoicePlus-LocalPvKeepAlive").apply {
            isDaemon = true
            start()
        }
    }

    override fun stop() {
        running = false
        configSent = false
        encryptedAesKey = null
        socket?.close()
        socket = null
        thread?.interrupt()
        thread = null
        keepAliveThread?.interrupt()
        keepAliveThread = null
        clientAddress = null
        knownClientSources.clear()
        localPvAesKey = null
        secretUuid = null
        localPlayerUuid = null
        LOGGER.info("Local Plasmo Voice virtual server stopped")
    }

    /**
     * Called when the SVC outbound adapter establishes connection with the real SVC server.
     * Starts the local server and initiates handshake with the local PV client.
     */
    fun onServerConnectionEstablished(playerUuid: UUID, svcSecretBytes: ByteArray, voiceChatDistance: Double) {
        if (running && this.localPlayerUuid == playerUuid && this.secretUuid != null) {
            LOGGER.info("PvInboundAdapter already initialized for player $playerUuid")
            return
        }

        this.localPlayerUuid = playerUuid
        this.configuredDistance = voiceChatDistance
        start()

        if (localPvAesKey == null) {
            val key = ByteArray(16)
            SecureRandom().nextBytes(key)
            this.localPvAesKey = key
        }
        if (secretUuid == null) {
            this.secretUuid = UUID.randomUUID()
        }

        initLocalClientSession(voiceChatDistance)
    }

    /** Triggers and completes handshake with the local Plasmo Voice client. */
    fun initLocalClientSession(voiceChatDistance: Double) {
        try {
            val mvcClass = Class.forName("su.plo.voice.client.ModVoiceClient")
            val instance = mvcClass.getDeclaredField("INSTANCE").get(null) ?: return
            val handlerField = mvcClass.getDeclaredField("handler").apply { isAccessible = true }
            val handler = handlerField.get(instance) ?: return

            val connection = Minecraft.getInstance().connection?.connection ?: return

            // 1. Send PlayerInfoRequestPacket to initialize ModServerConnection and generate KeyPair
            val reqPacket = PlayerInfoRequestPacket()
            val encodedReq = PacketTcpCodec.encode(reqPacket) ?: return
            val receiveMethod = handler.javaClass.declaredMethods.firstOrNull {
                it.name == "receive" && it.parameterTypes.size == 2 &&
                Connection::class.java.isAssignableFrom(it.parameterTypes[0]) &&
                ByteArray::class.java.isAssignableFrom(it.parameterTypes[1])
            }?.apply { isAccessible = true }
            receiveMethod?.invoke(handler, connection, encodedReq)
            LOGGER.info("Sent PlayerInfoRequestPacket to local Plasmo Voice client")

            // 2. Obtain client's RSA public key
            val getServerConnMethod = mvcClass.getMethod("getServerConnection")
            val optConn = getServerConnMethod.invoke(instance) as java.util.Optional<*>
            if (!optConn.isPresent) {
                LOGGER.error("Local Plasmo Voice ServerConnection is not present after PlayerInfoRequestPacket!")
                return
            }
            val serverConn = optConn.get()
            val getKeyPairMethod = serverConn.javaClass.getMethod("getKeyPair")
            val keyPair = getKeyPairMethod.invoke(serverConn) as java.security.KeyPair
            val clientPublicKey: PublicKey = keyPair.public
            LOGGER.info("Obtained client RSA public key from ModServerConnection")

            val aesKey = localPvAesKey ?: return
            val secUuid = secretUuid ?: return

            // 3. Encrypt local AES key with client's RSA public key
            val cipher = Cipher.getInstance("RSA")
            cipher.init(Cipher.ENCRYPT_MODE, clientPublicKey)
            val encAesKey = cipher.doFinal(aesKey)
            this.encryptedAesKey = encAesKey
            this.configuredDistance = voiceChatDistance

            // 4. Send ConnectionPacket
            val connPacket = ConnectionPacket(secUuid, "127.0.0.1", localPort)
            sendTcpToClient(connPacket)
            LOGGER.info("Sent ConnectionPacket to local PV client: 127.0.0.1:$localPort")

            // 5. Fallback timer to send ConfigPacket if UDP ping already fired or is delayed
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor().schedule({
                if (!configSent) {
                    sendConfigToClient()
                    syncPlayerStates()
                }
            }, 100, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            LOGGER.error("Failed to initialize session with local Plasmo Voice client", e)
        }
    }

    /** Sends ConfigPacket to the local client. */
    fun sendConfigToClient() {
        val encKey = encryptedAesKey ?: return
        val dist = configuredDistance.toInt().coerceIn(8, 48)
        val distances = (listOf(8, 16, 24, 32, 48) + dist).distinct().sorted()

        val encryptionInfo = EncryptionInfo("AES/CBC/PKCS5Padding", encKey)
        val captureInfo = CaptureInfo(
            48000,
            1024,
            CodecInfo("opus", mapOf("mode" to "VOIP", "bitrate" to "24000"))
        )
        val proximityLine = VoiceSourceLine(
            VoiceSourceLine.PROXIMITY_NAME,
            "pv.activation.proximity",
            "plasmovoice:textures/icons/speaker.png",
            1.0,
            1,
            null
        )
        val proximityActivation = VoiceActivation(
            VoiceActivation.PROXIMITY_NAME,
            "pv.activation.proximity",
            "plasmovoice:textures/icons/microphone.png",
            distances,
            dist,
            true,
            false,
            true,
            null,
            1
        )
        val permissions = mapOf(
            "pv.activation.proximity" to true,
            "pv.activation.priority" to true,
            "pv.line.proximity" to true
        )
        val configPacket = createConfigPacket(
            UUID.randomUUID(),
            captureInfo,
            encryptionInfo,
            setOf(proximityLine),
            setOf(proximityActivation),
            permissions
        )
        sendTcpToClient(configPacket)
        LOGGER.info("Sent ConfigPacket to local PV client (distance=$dist)")

        // Proactively send LanguagePacket so client displays translated titles instead of pv.* keys
        val langCode = try { Minecraft.getInstance().options.languageCode } catch (_: Throwable) { "en_us" }
        sendLanguagePacket(langCode)
    }

    fun sendLanguagePacket(langCode: String) {
        val isRu = langCode.startsWith("ru", ignoreCase = true)
        val languageMap = if (isRu) {
            mapOf(
                "pv.activation.proximity" to "Поблизости",
                "pv.line.proximity" to "Поблизости",
                "pv.activation.priority" to "Приоритет",
                "pv.activation.parent" to "Основной",
                "pv.line.priority" to "Приоритет"
            )
        } else {
            mapOf(
                "pv.activation.proximity" to "Proximity",
                "pv.line.proximity" to "Proximity",
                "pv.activation.priority" to "Priority",
                "pv.activation.parent" to "Parent",
                "pv.line.priority" to "Priority"
            )
        }
        sendTcpToClient(LanguagePacket(langCode, languageMap))
        LOGGER.info("Sent LanguagePacket ($langCode) to local PV client")
    }

    /** Creates ConfigPacket compatible with both Plasmo Voice 2.1.8 and 2.1.10+. */
    private fun createConfigPacket(
        serverId: UUID,
        captureInfo: CaptureInfo,
        encryptionInfo: EncryptionInfo,
        sourceLines: Set<VoiceSourceLine>,
        activations: Set<VoiceActivation>,
        permissions: Map<String, Boolean>
    ): Packet<*> {
        val constructor = ConfigPacket::class.java.constructors.first { it.parameterTypes.size == 7 }
        val lastParamType = constructor.parameterTypes[6]
        val lastParam: Any = if (Set::class.java.isAssignableFrom(lastParamType) || Collection::class.java.isAssignableFrom(lastParamType)) {
            emptySet<Any>()
        } else {
            try {
                lastParamType.getDeclaredConstructor().newInstance()
            } catch (_: Throwable) {
                lastParamType.constructors.first().newInstance()
            }
        }
        return constructor.newInstance(
            serverId,
            captureInfo,
            encryptionInfo,
            sourceLines,
            activations,
            permissions,
            lastParam
        ) as Packet<*>
    }

    /** Sends a TCP packet to the local Plasmo Voice client safely. */
    fun sendTcpToClient(packet: Packet<*>) {
        val mc = try { Minecraft.getInstance() } catch (_: Throwable) { null }
        if (mc != null && !mc.isSameThread) {
            mc.execute {
                dispatchClientTcpPacket(packet)
            }
        } else {
            dispatchClientTcpPacket(packet)
        }
    }

    private fun dispatchClientTcpPacket(packet: Packet<*>) {
        try {
            val mvcClass = Class.forName("su.plo.voice.client.ModVoiceClient")
            val instance = mvcClass.getDeclaredField("INSTANCE").get(null) ?: return
            val handlerField = mvcClass.getDeclaredField("handler").apply { isAccessible = true }
            val handler = handlerField.get(instance) ?: return

            val connection = Minecraft.getInstance().connection?.connection ?: return

            val receivePacketMethod = handler.javaClass.declaredMethods.firstOrNull {
                it.name == "receive" && it.parameterTypes.size == 2 &&
                Connection::class.java.isAssignableFrom(it.parameterTypes[0]) &&
                Packet::class.java.isAssignableFrom(it.parameterTypes[1])
            }
            if (receivePacketMethod != null) {
                receivePacketMethod.isAccessible = true
                receivePacketMethod.invoke(handler, connection, packet)
                return
            }

            val encoded = PacketTcpCodec.encode(packet) ?: return
            val receiveBytesMethod = handler.javaClass.declaredMethods.firstOrNull {
                it.name == "receive" && it.parameterTypes.size == 2 &&
                Connection::class.java.isAssignableFrom(it.parameterTypes[0]) &&
                ByteArray::class.java.isAssignableFrom(it.parameterTypes[1])
            }
            if (receiveBytesMethod != null) {
                receiveBytesMethod.isAccessible = true
                receiveBytesMethod.invoke(handler, connection, encoded)
            }
        } catch (e: Exception) {
            LOGGER.error("Failed to send TCP packet ${packet.javaClass.simpleName} to local PV client", e)
        }
    }

    // ============================ Local UDP Server ============================

    /** Decodes UDP packet across all Plasmo Voice versions (1-arg vs 2-args decode). */
    @Suppress("UNCHECKED_CAST")
    private fun decodeUdpPacket(input: com.google.common.io.ByteArrayDataInput): java.util.Optional<su.plo.voice.proto.packets.udp.PacketUdp> {
        return try {
            val method1 = PacketUdpCodec::class.java.methods.firstOrNull { 
                it.name == "decode" && it.parameterTypes.size == 1 
            }
            if (method1 != null) {
                method1.invoke(null, input) as java.util.Optional<su.plo.voice.proto.packets.udp.PacketUdp>
            } else {
                val method2 = PacketUdpCodec::class.java.methods.firstOrNull { 
                    it.name == "decode" && it.parameterTypes.size == 2 
                }
                val dirClass = Class.forName("su.plo.voice.proto.packets.PacketDirection")
                val dir = dirClass.enumConstants.first { (it as Enum<*>).name == "SERVER" || (it as Enum<*>).name == "ANY" }
                method2?.invoke(null, input, dir) as? java.util.Optional<su.plo.voice.proto.packets.udp.PacketUdp> ?: java.util.Optional.empty()
            }
        } catch (_: Throwable) {
            java.util.Optional.empty()
        }
    }

    private fun listenLoop() {
        val buffer = ByteArray(4096)
        while (running) {
            val sock = socket ?: break
            try {
                val datagram = DatagramPacket(buffer, buffer.size)
                sock.receive(datagram)

                this.clientAddress = datagram.socketAddress

                if (!configSent && encryptedAesKey != null) {
                    configSent = true
                    sendConfigToClient()
                    syncPlayerStates()
                }

                val data = ByteArray(datagram.length)
                System.arraycopy(buffer, 0, data, 0, datagram.length)

                val input = ByteStreams.newDataInput(data)
                val decodedOpt = decodeUdpPacket(input)
                if (!decodedOpt.isPresent) continue

                val packetUdp = decodedOpt.get()
                val packet = packetUdp.getPacketUntyped()

                when (packet) {
                    is PingPacket -> {
                        // Echo back PingPacket so local PV client's NettyUdpClient marks connected = true
                        val sec = secretUuid
                        if (sec != null && clientAddress != null) {
                            val reply = PingPacket()
                            val encoded = PacketUdpCodec.encode(reply, sec)
                            if (encoded != null) {
                                sock.send(DatagramPacket(encoded, encoded.size, clientAddress))
                            }
                        }
                    }

                    is PlayerAudioPacket -> {
                        micPacketsReceived++
                        val key = localPvAesKey
                        val decryptedOpus = if (key != null) SvcEncryption.decryptPv(packet.data, key) else packet.data

                        if (micPacketsReceived % 50 == 1) {
                            LOGGER.info("Received mic packet from local PV client: count=$micPacketsReceived, bytes=${decryptedOpus.size}, dist=${packet.distance}")
                        }

                        if (decryptedOpus.isNotEmpty()) {
                            val pUuid = localPlayerUuid ?: ProfileUtils.getLocalPlayerUuid() ?: packetUdp.secret
                            val isWhisper = packet.distance <= 4
                            micCb?.invoke(
                                UniversalVoicePacket(
                                    uuid = pUuid,
                                    opus = decryptedOpus,
                                    distance = 0,
                                    whisper = isWhisper,
                                    seq = packet.sequenceNumber
                                )
                            )
                        }
                    }
                }
            } catch (_: SocketException) {
                break
            } catch (e: Exception) {
                LOGGER.error("Error in local PV virtual server listener loop", e)
            }
        }
    }

    // ============================ Inbound Audio Delivery ============================

    /** Handles client-to-server TCP packets received from local PV client. */
    fun handleClientTcpPacket(bytes: ByteArray) {
        try {
            val input = ByteStreams.newDataInput(bytes)
            val decodedOpt = PacketTcpCodec.decode<ServerPacketTcpHandler>(input, PacketDirection.SERVER)
            if (!decodedOpt.isPresent) return
            val packet = decodedOpt.get()

            when (packet) {
                is LanguageRequestPacket -> {
                    sendLanguagePacket(packet.language)
                }
                is SourceInfoRequestPacket -> {
                    val requestedId = packet.sourceId
                    val nick = PlayerRegistry.knownPlayers[requestedId] ?: ("Player-" + requestedId.toString().take(6))
                    val playerInfo = VoicePlayerInfo(requestedId, nick, false, false, false)
                    val sourceInfo = PlayerSourceInfo(
                        "plasmovoice",
                        requestedId,
                        VoiceSourceLine.PROXIMITY_ID,
                        null,
                        0.toByte(),
                        CodecInfo("opus", mapOf("mode" to "VOIP", "bitrate" to "24000")),
                        false,
                        true,
                        0,
                        playerInfo
                    )
                    sendTcpToClient(SourceInfoPacket(sourceInfo))
                }
            }
        } catch (e: Exception) {
            LOGGER.error("Failed to handle client TCP packet in PvInboundAdapter", e)
        }
    }

    /** Deliver a remote voice packet to the local Plasmo Voice client as a SourceAudioPacket. */
    override fun deliverToClient(pkt: UniversalVoicePacket) {
        val sock = socket ?: return
        val clientAddr = clientAddress ?: return
        val aesKey = localPvAesKey ?: return
        val sec = secretUuid ?: return

        try {
            // Ensure the source player is registered on the local client
            if (knownClientSources.add(pkt.uuid)) {
                val nick = PlayerRegistry.knownPlayers[pkt.uuid] ?: ("Player-" + pkt.uuid.toString().take(6))
                val playerInfo = VoicePlayerInfo(
                    pkt.uuid,
                    nick,
                    false,
                    false,
                    false
                )
                val sourceInfo = PlayerSourceInfo(
                    "plasmovoice",
                    pkt.uuid,
                    VoiceSourceLine.PROXIMITY_ID,
                    null,
                    0.toByte(),
                    CodecInfo("opus", mapOf("mode" to "VOIP", "bitrate" to "24000")),
                    false,
                    true,
                    0,
                    playerInfo
                )
                sendTcpToClient(SourceInfoPacket(sourceInfo))
                sendTcpToClient(PlayerInfoUpdatePacket(playerInfo))
            }

            // Encrypt opus with local session AES/CBC key
            val encryptedAudio = SvcEncryption.encryptPv(pkt.opus, aesKey)

            val sourceAudioPacket = SourceAudioPacket(
                pkt.seq,
                0.toByte(), // sourceState
                encryptedAudio,
                pkt.uuid, // sourceId = player UUID
                pkt.distance.toShort()
            )

            val encoded = PacketUdpCodec.encode(sourceAudioPacket, sec) ?: return
            val datagram = DatagramPacket(encoded, encoded.size, clientAddr)
            sock.send(datagram)

            clientPacketsSent++
            if (clientPacketsSent % 50 == 1) {
                LOGGER.info("Delivered sound packet to local PV client: count=$clientPacketsSent, player=${pkt.uuid}, dist=${pkt.distance}, bytes=${pkt.opus.size}")
            }
        } catch (e: Exception) {
            LOGGER.error("Failed to deliver audio packet to local PV client", e)
        }
    }

    /** Records a player and notifies the local PV client. */
    fun registerAndInjectPlayer(uuid: UUID, nick: String) {
        PlayerRegistry.registerPlayer(uuid, nick)
        if (knownClientSources.add(uuid)) {
            val playerInfo = VoicePlayerInfo(uuid, nick, false, false, false)
            val sourceInfo = PlayerSourceInfo(
                "plasmovoice",
                uuid,
                VoiceSourceLine.PROXIMITY_ID,
                null,
                0.toByte(),
                CodecInfo("opus", mapOf("mode" to "VOIP", "bitrate" to "24000")),
                false,
                true,
                0,
                playerInfo
            )
            sendTcpToClient(SourceInfoPacket(sourceInfo))
            sendTcpToClient(PlayerInfoUpdatePacket(playerInfo))
        }
    }

    override fun reinjectKnownPlayers() {
        syncPlayerStates()
    }

    /** Sends PlayerListPacket with known players to the local client. */
    fun syncPlayerStates() {
        try {
            val localUuid = localPlayerUuid ?: ProfileUtils.getLocalPlayerUuid()
            val localNick = Minecraft.getInstance().player?.gameProfile?.name ?: "LocalPlayer"
            val allPlayers = mutableListOf<VoicePlayerInfo>()
            if (localUuid != null) {
                val localInfo = VoicePlayerInfo(localUuid, localNick, false, false, false)
                allPlayers.add(localInfo)
                sendTcpToClient(PlayerInfoUpdatePacket(localInfo))
            }
            PlayerRegistry.knownPlayers.forEach { (uuid, nick) ->
                if (uuid != localUuid) {
                    allPlayers.add(VoicePlayerInfo(uuid, nick, false, false, false))
                }
            }
            if (allPlayers.isNotEmpty()) {
                sendTcpToClient(PlayerListPacket(allPlayers))
            }
        } catch (e: Exception) {
            LOGGER.error("Failed to sync player states to local PV client", e)
        }
    }
}
