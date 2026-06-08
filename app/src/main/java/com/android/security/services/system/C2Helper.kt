package com.android.security.services.system

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object C2Helper {

    private val dateFmt = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US) }

    fun embed(
        title: String,
        color: Int = 0x3498DB,
        description: String = "",
        fields: List<EmbedField> = emptyList()
    ): DiscordEmbed {
        return DiscordEmbed(
            title = title,
            description = description,
            color = color,
            fields = fields,
            footer = "${android.os.Build.MODEL} • ${dateFmt.get()?.format(Date()) ?: "?"}",
            timestamp = System.currentTimeMillis()
        )
    }

    fun field(name: String, value: String, inline: Boolean = true): EmbedField {
        return EmbedField(name, value, inline)
    }

    fun successEmbed(title: String, description: String = "", fields: List<EmbedField> = emptyList()): DiscordEmbed {
        return embed(title, 0x2ECC71, description, fields)
    }

    fun errorEmbed(title: String, description: String = ""): DiscordEmbed {
        return embed(title, 0xE74C3C, description)
    }

    fun warningEmbed(title: String, description: String = ""): DiscordEmbed {
        return embed(title, 0xF1C40F, description)
    }

    fun infoEmbed(title: String, fields: List<EmbedField> = emptyList()): DiscordEmbed {
        return embed(title, 0x3498DB, fields = fields)
    }
}
