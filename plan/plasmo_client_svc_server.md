# План реализации: Plasmo Voice (клиент) ⟷ Simple Voice Chat (сервер)

Документ описывает детальный план и техническую спецификацию для реализации режима моста, позволяющего игроку с установленным модом **Plasmo Voice** на клиенте подключаться и общаться на сервере, где установлен **Simple Voice Chat** (SVC).

---

## 1. Архитектурный контекст VoicePlus

Проект `VoicePlus` построен на шаблоне портов и адаптеров (Hexagonal Architecture):

```mermaid
flowchart LR
    subgraph Local Client
        ClientMod["Voice Mod (Client)"]
    end

    subgraph VoicePlus Bridge
        Inbound["InboundGateway\n(Локальный виртуальный сервер)"]
        Hub["VoiceHub\n(Маршрутизатор аудио)"]
        Outbound["OutboundGateway\n(Клиент к удаленному серверу)"]
    end

    subgraph Remote Server
        ServerMod["Voice Mod (Server)"]
    end

    ClientMod <-->|Локальный сокет/пакеты| Inbound
    Inbound <-->|UniversalVoicePacket| Hub
    Hub <-->|UniversalVoicePacket| Outbound
    Outbound <-->|Сеть интернет (UDP + MC)| ServerMod
```

* **Существующий режим (`SVC Client ⟷ PV Server`)**:
  * `InboundGateway`: [`SvcInboundAdapter`](../src/main/kotlin/ru/penik/voice/plus/adapters/inbound/SvcInboundAdapter.kt) — эмулирует сервер SVC для клиента Simple Voice Chat.
  * `OutboundGateway`: [`PvOutboundAdapter`](../src/main/kotlin/ru/penik/voice/plus/adapters/outbound/PvOutboundAdapter.kt) — подключается как клиент к серверу Plasmo Voice.
* **Новый режим (`PV Client ⟷ SVC Server`)**:
  * `InboundGateway`: `PvInboundAdapter` — эмулирует сервер Plasmo Voice для установленного на клиенте мода Plasmo Voice.
  * `OutboundGateway`: `SvcOutboundAdapter` — выступает в роли клиента Simple Voice Chat для реального сервера SVC.

---

## 2. Спецификация протокола Simple Voice Chat (по исходникам `simple-voice-chat`)

### 2.1. Minecraft Plugin Channels (TCP / Custom Payload)
1. **`voicechat:request_secret`** (`RequestSecretPacket`):
   * Отправляется клиентом на сервер при входе в мир.
   * Полезная нагрузка: `compatibilityVersion: int` = **`20`** (для SVC 2.6.x).
2. **`voicechat:secret`** (`SecretPacket`):
   * Сервер отвечает клиенту параметрами подключения:
     * `secret`: 16 байт (`UUID` / `Secret`).
     * `serverPort`: `int` (порт UDP-сервера).
     * `playerUUID`: `UUID`.
     * `codec`: `byte` (0 = VOIP Opus).
     * `mtuSize`: `int` (размер MTU, по умолчанию 1024).
     * `voiceChatDistance`: `double` (радиус слышимости, по умолчанию 48.0).
     * `keepAlive`: `int` (интервал keep-alive в мс, обычно 1000).
     * `groupsEnabled`: `boolean`.
     * `voiceHost`: `String` (хост/IP войс-сервера, если пустой — берется адрес сервера Minecraft).
     * `allowRecording`: `boolean`.
3. **`voicechat:states`** (`PlayerStatesPacket`):
   * Сервер рассылает список состояний игроков:
     * `playerStates`: массив `PlayerState` (`disabled: boolean`, `disconnected: boolean`, `uuid: UUID`, `name: String`, `group: UUID?`, `whispering: boolean`).

### 2.2. UDP Протокол и шифрование Simple Voice Chat
* **Заголовок пакета Клиент $\rightarrow$ Сервер**:
  `[MAGIC_BYTE (1 байт = 0xFF)] + [playerUUID (16 байт)] + [VarInt(len) + Encrypted Payload]`
* **Заголовок пакета Сервер $\rightarrow$ Клиент**:
  `[MAGIC_BYTE (1 байт = 0xFF)] + [VarInt(len) + Encrypted Payload]`
* **Криптография**:
  * Алгоритм: `AES/GCM/NoPadding`.
  * Ключ: 16 байт `secret` из `SecretPacket`.
  * Структура Encrypted Payload: `[IV (12 байт)] + [GCM Encrypted Data with 128-bit Auth Tag]`.
* **Идентификаторы пакетов (первый байт расшифрованных данных)**:
  * `0x05` (`AuthenticatePacket`): `[UUID playerUUID] + [16 байт secret]`.
  * `0x06` (`AuthenticateAckPacket`): подтверждение авторизации сервером.
  * `0x09` (`ConnectionCheckPacket`): проверка доступности UDP канала.
  * `0x0A` (`ConnectionCheckAckPacket`): подтверждение соединения сервером.
  * `0x01` (`MicPacket`): аудио микрофона от клиента:
    * `data: byte[]` (Opus-фрейм с префиксом VarInt длины).
    * `sequenceNumber: long` (8 байт).
    * `whispering: boolean` (1 байт).
  * `0x02` (`PlayerSoundPacket`): входящий голос игрока от сервера:
    * `channelId: UUID`.
    * `sender: UUID`.
    * `data: byte[]` (Opus-фрейм с префиксом VarInt длины).
    * `sequenceNumber: long`.
    * `distance: float`.
    * `flags: byte` (бит 0: whispering, бит 1: hasCategory).
    * Если есть категория: `category: String (max 16)`.
  * `0x08` (`KeepAlivePacket`): пинг-пакет для поддержания NAT/соединения (каждые 1-2 сек).

---

## 3. Спецификация протокола Plasmo Voice (по исходникам `plasmo-voice`)

### 3.1. Minecraft Plugin Channels (`plasmo:voice` / `plasmo:voice/v2`)
1. Клиент отправляет `PlayerInfoPacket` с открытым RSA-ключом клиента (2048 бит) и токеном авторизации.
2. Сервер отвечает `ConfigPacket`:
   * Сессионный AES-ключ (16 байт), зашифрованный открытым RSA-ключом клиента.
   * `sampleRate`: 48000 Hz.
   * `captureInfo`: битрейт, размер MTU.
   * Список активаций: UUID активации микрофона (голос / PTT / проксимити).
3. Сервер отправляет `ConnectionPacket`: IP и UDP-порт сервера.
4. Сервер рассылает `PlayerListPacket` / `PlayerInfoUpdatePacket` с данными об окружающих игроках.

### 3.2. UDP Протокол Plasmo Voice
* Алгоритм шифрования: `AES/CBC/PKCS5Padding`.
* Клиент отправляет `PlayerAudioPacket`:
  * `sequenceNumber: long`.
  * `activationId: UUID`.
  * `data: byte[]` (Opus-фрейм).
  * `distance: short`.
* Сервер отправляет клиенту `SourceAudioPacket`:
  * `sourceId: UUID`.
  * `sequenceNumber: long`.
  * `data: byte[]` (Opus-фрейм).
  * `distance: short`.

---

## 4. Детальный план реализации

```mermaid
sequenceDiagram
    autonumber
    participant PVClient as Plasmo Voice (Client)
    participant PVIn as PvInboundAdapter
    participant Hub as VoiceHub
    participant SVCOut as SvcOutboundAdapter
    participant SVCServer as Simple Voice Chat (Server)

    Note over PVIn,SVCOut: Фаза 1: Инициализация и Handshake
    SVCOut->>SVCServer: voicechat:request_secret (compat=20)
    SVCServer-->>SVCOut: voicechat:secret (secret, port, host)
    SVCOut->>SVCServer: UDP AuthenticatePacket (0x05)
    SVCServer-->>SVCOut: UDP AuthenticateAckPacket (0x06)
    SVCOut->>SVCServer: UDP ConnectionCheckPacket (0x09)
    SVCServer-->>SVCOut: UDP ConnectionCheckAckPacket (0x0A)

    PVClient->>PVIn: plasmo:voice PlayerInfoPacket (RSA Key)
    PVIn-->>PVClient: plasmo:voice ConfigPacket (AES Key, Activations)
    PVIn-->>PVClient: plasmo:voice ConnectionPacket (127.0.0.1:localPort)

    Note over PVIn,SVCOut: Фаза 2: Передача аудио (Микрофон)
    PVClient->>PVIn: UDP PlayerAudioPacket (PV AES/CBC)
    PVIn->>Hub: onMicAudio(UniversalVoicePacket)
    Hub->>SVCOut: sendMicAudio(UniversalVoicePacket)
    SVCOut->>SVCServer: UDP MicPacket (SVC AES/GCM)

    Note over PVIn,SVCOut: Фаза 3: Прием входящего звука
    SVCServer->>SVCOut: UDP PlayerSoundPacket (SVC AES/GCM)
    SVCOut->>Hub: onIncomingAudio(UniversalVoicePacket)
    Hub->>PVIn: deliverToClient(UniversalVoicePacket)
    PVIn->>PVClient: UDP SourceAudioPacket (PV AES/CBC)
```

---

### Этап 1. Разработка `SvcOutboundAdapter`
Файл: `src/main/kotlin/ru/penik/voice/plus/adapters/outbound/SvcOutboundAdapter.kt`
* Реализует [`OutboundGateway`](../src/main/kotlin/ru/penik/voice/plus/core/Gateways.kt#L32).
* **Сетевой клиент Minecraft**:
  * Регистрация приемника канала `voicechat:secret` через Fabric Networking.
  * Отправка `RequestSecretPacket(compatibilityVersion = 20)` при подключении к миру.
  * Обработка `PlayerStatesPacket` (`voicechat:states`) и регистрация игроков в `PlayerRegistry`.
* **UDP-клиент к серверу Simple Voice Chat**:
  * Создание `DatagramSocket`.
  * Реализация `AuthThread` (авторизация через `AuthenticatePacket (0x05)` и `ConnectionCheckPacket (0x09)`).
  * Фоновый поток KeepAlive: отправка `KeepAlivePacket (0x08)` каждую секунду.
  * Цикл прослушивания UDP: получение `PlayerSoundPacket (0x02)`, расшифровка AES/GCM, создание `UniversalVoicePacket` и передача в `onIncomingAudio`.
* **Отправка микрофона**:
  * Реализация `sendMicAudio(pkt: UniversalVoicePacket)`:
    * Формирование payload `MicPacket (0x01)` с Opus-данными и sequence number.
    * Шифрование AES/GCM с секретом сессии.
    * Добавление заголовка `MAGIC_BYTE (0xFF) + playerUUID`.
    * Отправка в сокет сервера SVC.

### Этап 2. Разработка `PvInboundAdapter`
Файл: `src/main/kotlin/ru/penik/voice/plus/adapters/inbound/PvInboundAdapter.kt`
* Реализует [`InboundGateway`](../src/main/kotlin/ru/penik/voice/plus/core/Gateways.kt#L7).
* **Эмуляция сервера Plasmo Voice**:
  * Перехват канала `plasmo:voice` от локального клиента.
  * Прием `PlayerInfoPacket` с открытым RSA-ключом клиента.
  * Генерация сессионного ключа AES (16 байт) и шифрование его RSA-ключом клиента.
  * Отправка клиенту `ConfigPacket` с параметрами (битрейт, дистанция из SVC, UUID активаций).
  * Отправка `ConnectionPacket` с адресом `127.0.0.1` и локальным портом (например, `34454`).
* **Локальный UDP-сервер Plasmo Voice**:
  * Открытие `DatagramSocket` на порту `34454`.
  * Прием пакетов микрофона `PlayerAudioPacket`, расшифровка AES/CBC, извлечение Opus-фрейма и передача в `onMicAudio`.
  * Реализация `deliverToClient(pkt: UniversalVoicePacket)`:
    * Упаковка входящего звука удаленного игрока в `SourceAudioPacket`.
    * Шифрование локальным AES-ключом.
    * Отправка на UDP-адрес локального клиента PV.
  * Регулярная синхронизация списка игроков через `PlayerListPacket` / `SourceInfoPacket`.

### Этап 3. Автоопределение модов и переключение режима моста
Файлы: `VoicePlusPV2SVC.kt`, `VoicePlusConfig.kt`
1. **Детекция на клиенте**:
   * Определение установленного клиентского мода:
     ```kotlin
     val hasSvcClient = FabricLoader.getInstance().isModLoaded("voicechat")
     val hasPvClient = FabricLoader.getInstance().isModLoaded("plasmovoice")
     ```
2. **Детекция сервера**:
   * При событии `ClientPlayConnectionEvents.JOIN` проверка поддерживаемых каналов сервера:
     * Если сервер анонсирует каналы `voicechat:*` $\rightarrow$ сервер SVC.
     * Если сервер анонсирует каналы `plasmo:voice*` $\rightarrow$ сервер Plasmo Voice.
3. **Выбор пары адаптеров**:
   * `hasSvcClient && isPvServer` $\rightarrow$ `SvcInboundAdapter` + `PvOutboundAdapter` (режим по умолчанию).
   * `hasPvClient && isSvcServer` $\rightarrow$ `PvInboundAdapter` + `SvcOutboundAdapter` (новый режим).
   * Одинаковые типы $\rightarrow$ мост не вмешивается (pass-through).
4. **Конфигурация**:
   * Параметр `bridgeMode` в `voiceplus.properties`: `AUTO` (по умолчанию), `SVC_TO_PV`, `PV_TO_SVC`, `DISABLED`.

### Этап 4. Тестирование и валидация
1. Тест аутентификации UDP сокета SVC (`AuthenticatePacket` $\rightarrow$ `AuthenticateAckPacket`).
2. Проверка задержки и непрерывности аудиопотока при 20 мс Opus-фреймах (48000 Hz, mono).
3. Проверка позиционирования и затухания звука (distance calculations).
4. Проверка корректного освобождения сокетов и таймеров при смене мира или дисконнекте.
