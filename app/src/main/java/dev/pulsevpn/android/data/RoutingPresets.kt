package dev.pulsevpn.android.data

data class RoutingPresetDef(
    val id: String,
    val category: String, // "services" | "games"
    val name: String,
    val description: String,
    val domains: List<String> = emptyList(),
    val ipCidrs: List<String> = emptyList(),
    val packages: List<String> = emptyList()
)

object RoutingPresets {
    val all: List<RoutingPresetDef> = listOf(
        // === Сервисы и ИИ ===
        RoutingPresetDef(
            id = "youtube",
            category = "services",
            name = "YouTube",
            description = "Видео, CDN googlevideo и превью",
            domains = listOf(
                "youtube.com", "youtu.be", "googlevideo.com",
                "ytimg.com", "ggpht.com", "youtubei.googleapis.com"
            )
        ),
        RoutingPresetDef(
            id = "discord",
            category = "services",
            name = "Discord",
            description = "Чат, голос и медиа Discord",
            domains = listOf(
                "discord.com", "discord.gg", "discordapp.com",
                "discordapp.net", "discord.media", "discordstatus.com"
            )
        ),
        RoutingPresetDef(
            id = "ai_services",
            category = "services",
            name = "ИИ (ChatGPT / Claude / Gemini)",
            description = "OpenAI, Anthropic, Google AI, Perplexity",
            domains = listOf(
                "openai.com", "chatgpt.com", "oaistatic.com", "oaiusercontent.com",
                "anthropic.com", "claude.ai", "gemini.google.com",
                "aistudio.google.com", "perplexity.ai"
            )
        ),
        RoutingPresetDef(
            id = "telegram",
            category = "services",
            name = "Telegram",
            description = "Домены и DC IP-подсети Telegram",
            domains = listOf("telegram.org", "t.me", "tdesktop.com", "telesco.pe"),
            ipCidrs = listOf(
                "91.108.4.0/22", "91.108.8.0/22", "91.108.12.0/22",
                "91.108.16.0/22", "91.108.56.0/22", "149.154.160.0/20"
            )
        ),
        RoutingPresetDef(
            id = "social",
            category = "services",
            name = "Instagram / X / Meta",
            description = "Instagram, Threads, Facebook, X",
            domains = listOf(
                "instagram.com", "cdninstagram.com", "fbcdn.net",
                "facebook.com", "threads.net", "x.com", "twitter.com", "twimg.com", "t.co"
            )
        ),
        RoutingPresetDef(
            id = "music",
            category = "services",
            name = "Spotify / SoundCloud",
            description = "Музыкальные стриминги",
            domains = listOf(
                "spotify.com", "scdn.co", "spotifycdn.com",
                "soundcloud.com", "sndcdn.com"
            )
        ),
        RoutingPresetDef(
            id = "twitch",
            category = "services",
            name = "Twitch",
            description = "Стримы и видеопотоки Twitch",
            domains = listOf("twitch.tv", "ttvnw.net", "jtvnw.net", "ext-twitch.tv")
        ),
        RoutingPresetDef(
            id = "ru_banks",
            category = "services",
            name = "РФ Банки, Госуслуги и маркетплейсы",
            description = "Сбер, Т-Банк, Альфа, ВТБ, Госуслуги, Ozon, WB, Яндекс",
            domains = listOf(
                "gosuslugi.ru", "sberbank.ru", "tbank.ru", "tinkoff.ru",
                "alfabank.ru", "vtb.ru", "raiffeisen.ru", "nalog.gov.ru",
                "ozon.ru", "wildberries.ru", "wb.ru", "avito.ru",
                "yandex.ru", "ya.ru", "vk.com", "kinopoisk.ru"
            ),
            packages = listOf(
                "ru.sberbankmobile",
                "com.idamob.tinkoff.android",
                "ru.alfabank.mobile.android",
                "ru.vtb24.mobilebanking.android",
                "ru.rostel",
                "ru.ozon.app.android",
                "com.wildberries.ru"
            )
        ),
        // === Мобильные игры ===
        RoutingPresetDef(
            id = "supercell",
            category = "games",
            name = "Supercell (Brawl Stars / Clash)",
            description = "Brawl Stars, Clash Royale, Clash of Clans",
            domains = listOf("supercell.com", "brawlstarsgame.com", "clashroyaleapp.com"),
            packages = listOf(
                "com.supercell.brawlstars",
                "com.supercell.clashroyale",
                "com.supercell.clashofclans"
            )
        ),
        RoutingPresetDef(
            id = "pubg_cod",
            category = "games",
            name = "PUBG / Standoff 2 / COD Mobile",
            description = "Шутеры — напрямую для минимального пинга",
            packages = listOf(
                "com.tencent.ig",
                "com.axlebolt.standoff2",
                "com.activision.callofduty.shooter"
            )
        ),
        RoutingPresetDef(
            id = "genshin_hsr",
            category = "games",
            name = "Genshin Impact / HSR / ZZZ",
            description = "Игры HoYoverse",
            domains = listOf("hoyoverse.com", "mihoyo.com"),
            packages = listOf(
                "com.miHoYo.GenshinImpact",
                "com.HoYoverse.hkrpgoversea",
                "com.HoYoverse.Nap"
            )
        ),
        RoutingPresetDef(
            id = "roblox_mc",
            category = "games",
            name = "Roblox / Minecraft",
            description = "Мобильные клиенты и сервера",
            domains = listOf("roblox.com", "rbxcdn.com", "minecraft.net", "mojang.com"),
            packages = listOf("com.roblox.client", "com.mojang.minecraftpe")
        )
    )
}
