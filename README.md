# Librum

<img src="Librum%20Logo.png" alt="Логотип Librum" width="104">

Librum 0.1 сделан для повседневного чтения на электронной книге Bigme B6 с экраном E Ink. Открываешь каталог, касаешься плитки книги и продолжаешь с сохранённой страницы. Дальше страницы листаются касанием или горизонтальным свайпом.

Настроек намеренно мало, чтобы между запуском приложения и чтением было как можно меньше действий. Для текста доступны размер и жирность шрифта, а по счётчику можно перейти на нужную страницу. На небольшом экране E Ink крупные кнопки и контрастные надписи помогают быстро найти нужное действие.

Каталог показывает локальные книги из папки `Download`. Librum открывает FB2, FB2.ZIP, EPUB, TXT, PDF, RTF, MOBI и AZW3. Файлы DjVu передаются установленной читалке с поддержкой этого формата.

Поиск и загрузка книг вынесены во вкладку «Скачать книгу». Для неё можно указать свою HTTPS-подписку или профиль VLESS. Профиль хранится на устройстве в зашифрованном виде с ключом Android Keystore.

## Устройство разработки

Характеристики тестового устройства соответствуют **Bigme B6 Color 2/32 ГБ**. В Android оно отображается под именем `HiBreak`. [Bigme B6 Color на сайте производителя](https://store.bigme.vip/products/bigme-b6-6inch-color-ebook-reader-2-32gb-storage-with-android-14os)

| Характеристика | Значение |
| --- | --- |
| Экран | Сенсорный E Ink Kaleido 3, 6″, 1072 × 1448 пикселей |
| Плотность пикселей | 300 ppi для чёрно-белого изображения, 150 ppi для цветного |
| Процессор | MediaTek MT6765, 8 ядер, ARM64 |
| Память | 2 ГБ оперативной, 32 ГБ встроенной, слот microSD |
| Система | Android 14 |
| Подсветка | Фронтальная, 36 уровней яркости, регулировка цветовой температуры |
| Связь и разъём | Wi-Fi, Bluetooth, USB-C |
| Аккумулятор | 2100 мА·ч по спецификации B6 Color |

Разрешение экрана, платформу и версию Android сверили на устройстве. [Подробная спецификация Bigme B6 Color 2/32 ГБ](https://bigme.pl/produkt/bigme-b6-color-2-32gb-czarny/)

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
