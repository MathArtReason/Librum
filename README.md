# Librum

<img src="Librum%20Logo.png" alt="Логотип Librum" width="104">

Librum 0.1 — читалка для Android с интерфейсом для экранов E Ink. Приложение открывает FB2, FB2.ZIP, EPUB, TXT, PDF, RTF, MOBI и AZW3. Для DjVu используется установленное приложение, которое поддерживает этот формат.

Каталог читает книги из папки Download и запоминает позицию чтения. Для раздела «Скачать книгу» можно указать свою HTTPS-подписку или профиль VLESS. Профиль хранится на устройстве в зашифрованном виде с ключом Android Keystore.

## Сборка

Нужны JDK 17, Android SDK Platform 34 и Build Tools 34.0.0. Укажите путь к SDK через `ANDROID_HOME` или откройте проект в Android Studio, чтобы она создала `local.properties`. Включённый Gradle Wrapper использует Gradle 8.7. Приложение рассчитано на Android 10 и новее на устройствах ARM64.

Windows

```powershell
.\gradlew.bat :app:assembleDebug
```

Linux и macOS

```sh
./gradlew :app:assembleDebug
```

Отладочный APK появится в `app/build/outputs/apk/debug/app-debug.apk`. Чтобы собрать неподписанный APK для выпуска, запустите `:app:assembleRelease`.

## Исходники и лицензии

Librum основан на SimpleReader с модулем BookBrowser. Сохранена исходная лицензия проекта [GNU AGPL 3.0](COPYING). Лицензии сторонних компонентов и шрифтов находятся в [ресурсах приложения](app/src/main/assets/licenses/).

В `app/libs/` включён libXray 26.11.9 для ARM64. AAR получен из официального Android-архива, из него удалены бинарники остальных архитектур. SHA-256 исходного Android ZIP `1b1aa12124a7112af983a6cea74c77f27aadc6b650acf3c5a57019619ba9fa48`. [Релиз libXray](https://github.com/XTLS/libXray/releases/tag/v26.11.9) · [Исходники libXray](https://github.com/XTLS/libXray/tree/v26.11.9) · [Исходники Xray-core](https://github.com/XTLS/Xray-core/tree/v26.11.9)

SHA-256 включённого AAR `ba791f03e9ac20c5975e9ed1f4129a96b896cf9cc0150cddfc0d818d587ebf37`.

[Справка Remnawave по ограничению устройств через HWID](https://docs.rw/features/hwid-device-limit/)
