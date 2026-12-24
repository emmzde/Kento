package dev.kento.feature.chat

import dev.kento.core.ui.Reasoning
import dev.kento.data.settings.Settings

/** The levels the catalogue publishes for the selected model, for the model picker. */
internal fun Settings.reasoning() = Reasoning(levels = levels(model), defaultLevel = option()?.defaultEffort)
