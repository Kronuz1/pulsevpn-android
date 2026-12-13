# PulseVPN for Android

Нативный Android VPN-клиент на **Kotlin + Jetpack Compose** с ядром **sing-box 1.14.9** и **hev-socks5-tunnel**, умным автовыбором узлов среди десятков подписок, автоопределением российских приложений и банков для обхода VPN и интерфейсом в стиле **Liquid Glass**.

## Основные возможности

- **Zero-Touch Автопилот и умный автовыбор**
  - Автоматический прогрев пула при запуске, фоновое обновление устаревших подписок (с прокси-фолбеком при активном VPN), батчевое сканирование 15–20+ подписок с возможностью отмены и проверки одной выбранной подписки.
  - Пул **Топ-25** с оценкой по EMA + джиттеру + доле успехов, фильтром **предпочитаемых и исключённых стран**, защитой от частых переключений (гистерезис + cooldown с автосбросом при смене сети), Watchdog ядра `sing-box` и быстрым failover через Clash API без обрыва TUN.
  - Экономия батареи: пауза проверок при выключенном экране и мгновенная перепроверка при переключении Wi-Fi ↔ 4G/5G.
- **Протоколы и форматы подписок**
  - `VLESS` (Reality / Vision / WS / gRPC / HTTPUpgrade), `Hysteria2` (`hy2`), `VMess`, `Trojan`, `Shadowsocks` (`ss`), `TUIC` (`tuic`).
  - Парсинг Base64 URI-списков, Clash YAML, Xray JSON-массивов/объектов и sing-box JSON.
  - Автоопределение названия подписки (`profile-title` / `name-title` / `content-disposition`), нормализация URL и защита от дубликатов, вставка из буфера в 1 тап, встроенный оффлайн QR-сканер и массовый импорт списком.
- **Умное раздельное туннелирование приложений (Per-App Split Tunneling)**
  - Режимы **«Без VPN (белый список)»** и **«Только выбранные в VPN»**.
  - Встроенный **автодетектор 120+ российских приложений и банков** (Сбер, Т-Банк, Альфа, ВТБ, Газпромбанк, Госуслуги, Ozon, Wildberries, Яндекс, МТС/МегаФон/Билайн/T2, VK, RuStore и др. + эвристика для переименованных клонов банков).
- **Маршрутизация, AdBlock и защита от утечек DNS / IPv6**
  - Режимы `По правилам (Split)` / `Весь трафик (Global)` / `Напрямую (Direct)`.
  - Обход РФ-доменов и IP через локальные `.srs`-базы (`geosite-category-ru`, `geoip-ru`), DNS AdBlock (`geosite-category-ads-all`), 12 пресетов сервисов и мобильных игр.
  - `FakeIP` / `RealIP` Split DNS, полный захват IPv4 и IPv6 в TUN с блокировкой `AAAA` и `::/0` против утечек DNS/IPv6.
  - Встроенная проверка внешнего IP, страны и пинга по 5 сервисам + EDNS-проверка утечек DNS.
- **Дизайн Liquid Glass и удобство**
  - Тёмное и светлое стекло + **6 акцентных тем** (`Монохром`, `Мята`, `Лёд`, `Аметист`, `Янтарь`, `Коралл`).
  - Плитка быстрых настроек (Quick Settings Tile) в шторке Android (совместима с Android 10–15).
  - Экспорт и импорт профиля в `.json`, встроенная проверка обновлений с GitHub Releases и компактный R8 APK (~28 MB).

## Установка

Скачайте готовый `PulseVPN-Android.apk` со страницы **[Releases](../../releases)** (требуется Android 10+, `arm64-v8a`).

## Сборка из исходников

Требования: **JDK 17**, **Android SDK (API 35)**, **Gradle 8.11+**.

1. Скачайте нативные ядра (`sing-box 1.14.9` arm64 и `hev-socks5-tunnel 2.21.0`):
   ```powershell
   # Windows (PowerShell)
   .\scripts\download-cores.ps1
   ```
   ```bash
   # Linux / macOS
   bash scripts/download-cores.sh
   ```
2. Соберите релизный APK:
   ```bash
   gradle :app:assembleRelease
   ```
   Готовый файл появится в `app/build/outputs/apk/release/app-release.apk`.

## Архитектура

- `app/src/main/java/dev/pulsevpn/android/data/` — SQLite хранилище, парсеры подписок, пресеты маршрутизации, автодетектор РФ-приложений (`RuAppDetector`).
- `app/src/main/java/dev/pulsevpn/android/engine/` — генератор конфига `sing-box 1.14`, клиент Clash API, движок автовыбора (`AutoSelector`), менеджер `.srs`, проверка IP/DNS (`NetworkCheck`), контроллер (`VpnEngineController`).
- `app/src/main/java/dev/pulsevpn/android/service/` — Android `VpnService` (`PulseVpnService`) и плитка шторки (`PulseTileService`).
- `app/src/main/java/dev/pulsevpn/android/ui/` — экраны и компоненты Jetpack Compose в стиле Liquid Glass.
