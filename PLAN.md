# PulseVPN Android — План разработки

Отдельный нативный Android VPN-клиент на **Kotlin + Jetpack Compose + sing-box 1.14.9 + hev-socks5-tunnel**, в стиле **Монохромный Liquid Glass** со сменой акцентных цветов и полным автопилотом.

## Архитектура
- **UI:** Jetpack Compose (Material 3, тёмное и светлое стекло, 6 акцентных цветов, нижняя стеклянная навигация, 5 экранов).
- **VPN-движок:** системный `VpnService` (`PulseVpnService`) → `hev-socks5-tunnel.aar` (TCP+UDP+DNS через `tunFd`) → `libsingbox.so` (`sing-box 1.14.9` arm64, `extractNativeLibs=true`).
- **Автопилот:** прогрев пула, пакетный сканер 15–20 подписок (исключённый из VPN через `addDisallowedApplication(packageName)`), скоринг + гистерезис + failover через Clash API без обрыва TUN, авто-пауза при выключенном экране и мгновенная проверка при смене Wi-Fi ↔ 4G/5G.
- **Функции:**
  - Парсеры `VLESS` (Reality/Vision/WS/gRPC/HTTPUpgrade), `Hysteria2`, `VMess`, `Trojan`, Base64, Clash YAML, Xray JSON-массивы, sing-box JSON.
  - Автоопределение названий подписок (`profile-title` / `name-title`), защита от дубликатов, массовая вставка списком.
  - Split Tunneling по установленным приложениям Android (банки, Госуслуги, игры мимо VPN) + РФ обход (`.srs`) + DNS AdBlock + пресеты сервисов.
  - Карточка проверки IP, страны, 5 сайтов и утечек DNS.
  - Плитка в шторке Android (`Quick Settings Tile`) + уведомление со скоростью и быстрой сменой узла.
  - Экспорт / Импорт настроек в `.json`.
