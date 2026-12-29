# LocalMesh — локальный мессенджер (офлайн + онлайн)

Android-мессенджер (Kotlin + Jetpack Compose + Material 3), который работает **как без интернета, так и с интернетом**.  
**Все данные (профиль, ключи шифрования, переписки, группы, фото и файлы) хранятся строго локально на телефоне** (`Room SQLite` + `filesDir/attachments`).

## Архитектура

```text
c:\Antigravity\Messanger\
├── android/          # Android-приложение (LocalMesh)
└── relay-server/     # Лёгкий stateless WebSocket relay (ноль хранения на сервере)
```

### Каналы связи (приоритет доставки)
1. **LAN (Wi-Fi / точка доступа)** — автоматическое обнаружение через mDNS (`NsdManager`) и прямая отправка по TCP-сокетам. Интернет не нужен.
2. **Прямой P2P (Bluetooth + Wi-Fi Direct)** — через `Nearby Connections API` (`Strategy.P2P_CLUSTER`). Не нужны ни роутер, ни интернет.
3. **Интернет Relay (WebSocket)** — лёгкий Node.js сервер для маршрутизации зашифрованных пакетов через интернет. Сообщения на сервере **не сохраняются**.

### Безопасность (E2EE)
- Ключи устройства: EC `secp256r1` (P-256), создаются локально при первом запуске.
- Личные чаты: `ECDH` → `HKDF-SHA256` → `AES-256-GCM` + цифровая подпись `SHA256withECDSA`.
- Групповые чаты: отдельный 256-битный ключ группы (`AES-256-GCM`), передаваемый участникам в зашифрованном приглашении `GROUP_INVITE`.
- При отсутствии связи сообщения попадают в локальную очередь **Outbox** и автоматически отправляются, как только собеседник появится в любом из каналов (`LAN`, `P2P` или `Web`).

## Сборка Android-приложения

```powershell
cd android
.\gradlew.bat testDebugUnitTest assembleDebug
```

Готовый APK появится здесь:
`android\app\build\outputs\apk\debug\app-debug.apk`

## Запуск Relay-сервера (для работы через интернет)

```powershell
cd relay-server
npm install
npm start
```

По умолчанию сервер слушает `ws://0.0.0.0:8080`.
- В Android-эмуляторе укажите адрес: `ws://10.0.2.2:8080`
- На реальном телефоне в одной сети с ПК: `ws://<IP-компьютера>:8080`

Тесты relay-сервера:
```powershell
cd relay-server
npm test
```

## Git и выпуск обновлений (GitHub Releases + автообновление в приложении)

В проекте настроен GitHub Actions workflow `.github/workflows/release.yml`: при отправке тега вида `v1.0.1` автоматически прогоняются тесты, собирается APK и публикуется GitHub Release, откуда приложение может обновиться прямо из «Настроек».

### Первая публикация на GitHub
```powershell
git remote add origin https://github.com/<ВАШ_ПРОФИЛЬ>/<РЕПОЗИТОРИЙ>.git
git push -u origin main
git push origin v1.0.0
```

### Выпуск новой версии (например, `v1.0.1`)
1. Поднимите `versionCode` и `versionName` в `android/app/build.gradle.kts`.
2. Закоммитьте изменения и отправьте тег:
   ```powershell
   git add -A
   git commit -m "Release v1.0.1"
   git tag -a v1.0.1 -m "Release v1.0.1"
   git push origin main
   git push origin v1.0.1
   ```
3. В приложении откройте **Настройки → Обновления (GitHub Releases)**, укажите `owner/repo` и нажмите **«Проверить обновления»**.
