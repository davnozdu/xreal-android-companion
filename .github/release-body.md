## XREAL Stream 0.2.2

- Исправлена потеря звука при выключенном усилении, если аудиодекодер передаёт пустой буфер.
- После долгой паузы Android заново открывает аудиовыход. При временной ошибке плеер пробует восстановить дорожку и позицию.
- StreamTube XREAL может запускать видео на очках в фоне. Управление остаётся в StreamTube.

Для установленного на Android 8 или новее XREAL Stream скачайте `xreal-stream-debug.apk`. APK подписан прежним отладочным ключом. Установка с компьютера через `adb install -r -t xreal-stream-debug.apk`.

На очках используйте [XREAL Launcher v0.2.1](https://github.com/davnozdu/xreal-launcher/releases/tag/v0.2.1) и [XREAL MiniPlay v0.2.1](https://github.com/davnozdu/xreal-one-pro-player/releases/tag/v0.2.1).
