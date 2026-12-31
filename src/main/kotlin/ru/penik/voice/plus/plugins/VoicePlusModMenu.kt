package ru.penik.voice.plus.plugins

import com.terraformersmc.modmenu.api.ConfigScreenFactory
import com.terraformersmc.modmenu.api.ModMenuApi
import ru.penik.voice.plus.gui.VoicePlusConfigScreen

class VoicePlusModMenu : ModMenuApi {
    override fun getModConfigScreenFactory(): ConfigScreenFactory<*> =
        ConfigScreenFactory { parent ->
            VoicePlusConfig.load()
            VoicePlusConfigScreen(parent)
        }
}
