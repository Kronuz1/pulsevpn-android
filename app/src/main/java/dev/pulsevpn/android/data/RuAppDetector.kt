package dev.pulsevpn.android.data

/**
 * Smart automatic detector of Russian banks, government portals, marketplaces,
 * Yandex/VK/telecom services and other local RU Android apps that work best
 * directly without VPN (bypass whitelist).
 */
object RuAppDetector {

    private val exactPackages: Map<String, String> = mapOf(
        // === Банки и финансы ===
        "ru.sberbankmobile" to "Банк",
        "ru.sberbank.sberbankonline" to "Банк",
        "ru.sberbank.sberkids" to "Банк",
        "ru.sberbank.sberbusiness" to "Банк",
        "ru.sberbank.investor" to "Банк",
        "com.idamob.tinkoff.android" to "Банк",
        "ru.tinkoff.investing" to "Банк",
        "ru.tinkoff.sme" to "Банк",
        "ru.tbank.android" to "Банк",
        "ru.alfabank.mobile.android" to "Банк",
        "ru.alfabank.oavdo.amc" to "Банк",
        "ru.alfadirect.app" to "Банк",
        "ru.vtb24.mobilebanking.android" to "Банк",
        "ru.vtb.mobilebanking" to "Банк",
        "ru.vtb.invest" to "Банк",
        "ru.gazprombank.android.mobilebank.app" to "Банк",
        "ru.sovcomcard.halva.v1" to "Банк",
        "ru.raiffeisennews" to "Банк",
        "ru.raiffeisen.rmobile" to "Банк",
        "logo.com.mbanking" to "Банк", // ПСБ
        "ru.rshb.dbo" to "Банк",
        "ru.mkb.mobile" to "Банк",
        "ru.otpbank.mobile" to "Банк",
        "ru.letobank.Prometheus" to "Банк", // Почта Банк
        "ru.ozon.fintech.finance" to "Банк",
        "com.yandex.bank" to "Банк",
        "ru.mts.bank" to "Банк",
        "ru.mts.money" to "Банк",
        "ru.uralsib.mb" to "Банк",
        "ru.akbars.mobile" to "Банк",
        "ru.nspk.sbpay" to "Банк",
        "ru.nspk.mirpay" to "Банк",
        "ru.yoo.money" to "Банк",
        "ru.mw" to "Банк", // ЮMoney old
        "com.gnivc.selfemployed" to "Гос", // Мой налог
        "ru.bcs.bcsx" to "Банк",
        "ru.homecredit.mycredit" to "Банк",
        "ru.rencredit.app.mobile" to "Банк",
        "ru.rosbank.android" to "Банк",
        "ru.bspb" to "Банк",
        "ru.unicredit.android" to "Банк",
        "ru.openbank" to "Банк",
        "ru.simpls.brs2.mobbank" to "Банк", // Русский Стандарт

        // === Госуслуги, транспорт, медицина, почта ===
        "ru.rostel" to "Гос",
        "ru.gosuslugi.auto" to "Гос",
        "ru.gosuslugi.goskey" to "Гос",
        "ru.gosuslugi.pos" to "Гос",
        "ru.gosuslugi.culture" to "Гос",
        "ru.gosuslugi.dom" to "Гос",
        "ru.fns.lkfl" to "Гос",
        "com.octopod.russianpost.client.android" to "Гос",
        "ru.rzd.pass" to "РФ",
        "ru.mos.app" to "Гос",
        "ru.mos.emias" to "Гос",
        "ru.mos.parking" to "Гос",
        "ru.mos.transport" to "РФ",
        "com.emias.info" to "Гос",
        "ru.gibdd.fines" to "Гос",
        "ru.shtrafy.gibdd" to "Гос",

        // === Маркетплейсы, доставка, магазины ===
        "ru.ozon.app.android" to "Маркет",
        "ru.ozon.seller" to "Маркет",
        "com.wildberries.ru" to "Маркет",
        "ru.wildberries.seller" to "Маркет",
        "ru.beru.android" to "Маркет", // Яндекс Маркет
        "com.avito.android" to "Маркет",
        "ru.sbermegamarket.app" to "Маркет",
        "ru.goods.marketplace" to "Маркет",
        "com.lamoda.lite" to "Маркет",
        "ru.dns.shop.android" to "Маркет",
        "ru.mvideo.app" to "Маркет",
        "ru.eldorado.app" to "Маркет",
        "ru.citilink.app" to "Маркет",
        "ru.tander.magnit" to "Маркет",
        "ru.pyaterochka.app.browser" to "Маркет",
        "ru.x5.pyaterochka" to "Маркет",
        "ru.perekrestok.app" to "Маркет",
        "ru.samokat.app" to "Маркет",
        "ru.vkusvill" to "Маркет",
        "ru.lenta.app" to "Маркет",
        "ru.instamart" to "Маркет", // Купер / СберМаркет
        "ru.kuper.app" to "Маркет",
        "goldapple.ru.goldapple.customers" to "Маркет",
        "com.cdek.courier" to "Маркет",
        "ru.cdek.app" to "Маркет",
        "ru.boxberry.app" to "Маркет",
        "ru.apteka.app" to "Маркет",
        "ru.eapteka.app" to "Маркет",
        "ru.dodopizza.app" to "РФ",
        "ru.vkusnoitochka.app" to "РФ",
        "ru.burgerking.app" to "РФ",
        "ru.rostics.app" to "РФ",
        "ru.sportmaster.app" to "Маркет",
        "ru.detmir.app" to "Маркет",
        "ru.lemanapro.app" to "Маркет",
        "ru.leroymerlin.app" to "Маркет",
        "ru.fixprice.app" to "Маркет",
        "ru.krasnoeibeloe.app" to "Маркет",
        "ru.aviasales" to "РФ",
        "ru.tutu.app" to "РФ",

        // === Яндекс, карты, такси, самокаты ===
        "ru.yandex.taxi" to "Яндекс",
        "ru.yandex.yandexmaps" to "Яндекс",
        "ru.yandex.yandexnavi" to "Яндекс",
        "ru.yandex.music" to "Яндекс",
        "ru.foodfox.client" to "Яндекс",
        "com.yandex.browser" to "Яндекс",
        "com.yandex.searchapp" to "Яндекс",
        "ru.yandex.searchplugin" to "Яндекс",
        "ru.yandex.disk" to "Яндекс",
        "ru.yandex.mail" to "Яндекс",
        "ru.yandex.translate" to "Яндекс",
        "ru.yandex.weatherplugin" to "Яндекс",
        "ru.yandex.metro" to "Яндекс",
        "ru.yandex.rasp" to "Яндекс",
        "ru.yandex.auto.zapravki" to "Яндекс",
        "ru.yandex.drive" to "Яндекс",
        "com.yandex.iot" to "Яндекс",
        "ru.kinopoisk" to "Яндекс",
        "ru.dublgis.dgismobile" to "РФ", // 2ГИС
        "com.carsharing" to "РФ", // Делимобиль
        "ru.whoosh.app" to "РФ",
        "ru.urentbike.app" to "РФ",
        "com.taxsee.taxsee" to "РФ", // Maxim

        // === Операторы связи РФ ===
        "ru.mts.mymts" to "Связь",
        "ru.megafon.mlk" to "Связь",
        "ru.beeline.services" to "Связь",
        "ru.tele2.mytele2" to "Связь",
        "ru.yota.android" to "Связь",
        "com.dartit.rtk" to "Связь", // Ростелеком
        "ru.tinkoff.mvno" to "Связь",
        "ru.sbermobile.app" to "Связь",

        // === VK, медиа, почта, RuStore ===
        "com.vkontakte.android" to "РФ",
        "com.vk.im" to "РФ",
        "com.uma.musicvk" to "РФ",
        "com.vk.vkvideo" to "РФ",
        "com.vk.clips" to "РФ",
        "ru.vk.store" to "РФ", // RuStore
        "ru.ok.android" to "РФ",
        "ru.rutube.app" to "РФ",
        "ru.zen.android" to "РФ",
        "com.zen.android" to "РФ",
        "ru.mail.mailapp" to "РФ",
        "ru.mail.cloud" to "РФ",
        "ru.ivi.client" to "РФ",
        "ru.more.play" to "РФ",
        "ru.okko.android" to "РФ",
        "ru.rt.video.app.mobile" to "РФ", // Wink
        "ru.mts.mtstv" to "РФ", // KION
        "ru.start.androidmobile" to "РФ",
        "ru.tnt_premier" to "РФ",
        "ru.litres.android" to "РФ",
        "ru.pikabu.android" to "РФ",
        "ru.hh.android" to "РФ",
        "ru.auto.ara" to "РФ", // Авто.ру
        "ru.cian.main" to "РФ",
        "ru.domclick.app" to "РФ",
        "ru.drom.auto.android.application" to "РФ",
        "com.stepik.droid" to "РФ",
        "ru.gismeteo.gismeteo" to "РФ"
    )

    private val prefixCategories: List<Pair<String, String>> = listOf(
        "ru.sber" to "Банк",
        "com.sber" to "Банк",
        "ru.tinkoff" to "Банк",
        "ru.tbank" to "Банк",
        "ru.alfabank" to "Банк",
        "ru.vtb" to "Банк",
        "ru.gazprombank" to "Банк",
        "ru.sovcom" to "Банк",
        "ru.raiffeisen" to "Банк",
        "ru.rshb" to "Банк",
        "ru.mkb" to "Банк",
        "ru.otpbank" to "Банк",
        "ru.uralsib" to "Банк",
        "ru.akbars" to "Банк",
        "ru.nspk" to "Банк",
        "ru.gosuslugi" to "Гос",
        "ru.fns" to "Гос",
        "ru.mos." to "Гос",
        "ru.ozon" to "Маркет",
        "ru.wildberries" to "Маркет",
        "com.wildberries" to "Маркет",
        "ru.yandex" to "Яндекс",
        "com.yandex" to "Яндекс",
        "ru.mts" to "Связь",
        "ru.megafon" to "Связь",
        "ru.beeline" to "Связь",
        "ru.tele2" to "Связь",
        "ru.yota" to "Связь",
        "com.vk." to "РФ",
        "ru.vk." to "РФ",
        "ru.mail." to "РФ",
        "ru.ok." to "РФ",
        "ru.rutube" to "РФ",
        "ru.cdek" to "Маркет"
    )

    // Never auto-whitelist apps that users typically NEED VPN for
    private val neverAutoWhitelistTokens = listOf(
        "youtube", "instagram", "facebook", "discord", "twitter", "tiktok",
        "spotify", "netflix", "openai", "chatgpt", "claude", "gemini",
        "telegram", "whatsapp", "viber", "signal", "v2ray", "singbox",
        "xray", "hiddify", "nekobox", "clash", "vpn", "proxy", "torproject",
        "proton", "twitch", "patreon", "medium", "linkedin", "reddit",
        "roblox", "brawlstars", "supercell", "steam"
    )

    private val bankLabelKeywords = listOf(
        "сбер", "sber", "т-банк", "t-bank", "тинькофф", "tinkoff", "альфа-банк",
        "альфа банк", "alfabank", "втб", "vtb", "газпромбанк", "совкомбанк",
        "халва", "райффайзен", "raiffeisen", "почта банк", "мтс банк",
        "озон банк", "ozon банк", "яндекс пэй", "сбпэй", "mir pay", "мир пэй",
        "юmoney", "юмани", "росбанк", "уралсиб", "ак барс", "отп банк",
        "псб", "россельхоз", "мкб онлайн", "бкс мир"
    )

    private val govLabelKeywords = listOf(
        "госуслуги", "госключ", "мой налог", "налоги фл", "почта россии",
        "емиас", "мос.ру", "моя москва", "штрафы гибдд"
    )

    private val marketLabelKeywords = listOf(
        "ozon", "озон", "wildberries", "вайлдберриз", "авито", "avito",
        "мегамаркет", "пятёрочка", "пятерочка", "магнит", "перекрёсток",
        "перекресток", "самокат", "вкусвилл", "купер", "сбермаркет",
        "золотое яблоко", "ламода", "lamoda", "ситилинк", "м.видео",
        "эльдорадо", "детский мир", "спортмастер", "сдэк", "cdek", "boxberry",
        "лента онлайн", "чижик", "фикс прайс", "аптека.ру"
    )

    private val yandexLabelKeywords = listOf(
        "яндекс", "yandex", "кинопоиск", "kinopoisk"
    )

    private val telecomLabelKeywords = listOf(
        "мой мтс", "мегафон", "билайн", "tele2", "мой t2", "yota", "ростелеком"
    )

    private val generalRuLabelKeywords = listOf(
        "вконтакте", "vk видео", "vk музыка", "vk мессенджер", "одноклассники",
        "rutube", "рутуб", "дзен", "rustore", "2гис", "2gis", "ржд",
        "делимобиль", "whoosh", "urent", "пикабу", "авто.ру", "циан", "домклик",
        "дром", "авиасейлс", "туту", "литрес", "wink", "kion", "okko", "иви",
        "додо пицца", "вкусно — и точка", "вкусно и точка"
    )

    /**
     * Returns a short Russian category label ("Банк", "Гос", "Маркет", "Яндекс", "Связь", "РФ")
     * if the app is detected as a Russian local service that should bypass VPN, or null otherwise.
     */
    fun detectCategory(packageName: String, label: String, isSystem: Boolean): String? {
        val pkg = packageName.lowercase()
        val lbl = label.lowercase()

        // Never auto-whitelist VPN / blocked foreign apps
        if (neverAutoWhitelistTokens.any { pkg.contains(it) || lbl.contains(it) }) {
            return null
        }

        // 1. Exact known package match
        exactPackages[pkg]?.let { return it }

        // 2. Known Russian vendor package prefixes
        for ((prefix, cat) in prefixCategories) {
            if (pkg.startsWith(prefix)) return cat
        }

        // 3. Label keyword heuristics (catches bank clones / renamed APKs like СБОЛ / Учёт Онлайн!)
        if (bankLabelKeywords.any { lbl.contains(it) }) return "Банк"
        if (govLabelKeywords.any { lbl.contains(it) }) return "Гос"
        if (yandexLabelKeywords.any { lbl.contains(it) }) return "Яндекс"
        if (marketLabelKeywords.any { lbl.contains(it) }) return "Маркет"
        if (telecomLabelKeywords.any { lbl.contains(it) }) return "Связь"
        if (generalRuLabelKeywords.any { lbl.contains(it) }) return "РФ"

        // 4. Generic non-system `ru.*` package heuristic (Russian developer domain)
        if (!isSystem && pkg.startsWith("ru.")) {
            return "РФ"
        }

        return null
    }
}
