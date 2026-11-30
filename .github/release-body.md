## XREAL Stream 0.2.8

- Буфер для HLS: телефон держит в памяти уже скачанные фрагменты и заранее загружает следующие (по умолчанию около 20 с для записей и 12 с для эфира). Очки получают фрагменты из памяти телефона, а не ждут CDN.
- Размер буфера задаётся extra `buffer` (`-1` — авто, `0` — выключить, `N` — секунд вперёд). Аддон Kodi передаёт его из своей настройки «Буфер».
- Запуск из Kodi открывает видео в уже запущенном плеере, а не создаёт новый поверх.

Для установленного на Android 8 или новее XREAL Stream скачайте `xreal-stream-debug.apk`. APK подписан прежним отладочным ключом. Установка с компьютера через `adb install -r -t xreal-stream-debug.apk`.

На очках используйте [XREAL Launcher v0.2.2](https://github.com/davnozdu/xreal-launcher/releases/tag/v0.2.2) и [XREAL MiniPlay v0.2.3](https://github.com/davnozdu/xreal-one-pro-player/releases/tag/v0.2.3).
