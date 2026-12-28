# SMS в Telegram

**Приложение предоставляется «как есть», без каких-либо гарантий.**

Пересылает новые входящие текстовые SMS с Android в личный чат с вашим Telegram-ботом. Telegram на телефоне с SIM необязателен.

**0.3.2 — первая публичная версия проекта.** Приложение проверено на Xiaomi Mi 6 с Android 9 (MIUI 11). Собственный код распространяется по [0BSD](LICENSE). [Лицензии зависимостей](app/src/main/assets/licenses/THIRD-PARTY.txt).

## Установка и настройка

1. На телефоне с Android 9 или новее откройте APK из раздела Releases или соберите его по инструкции ниже. Если Android попросит, разрешите установку из выбранного источника.
2. В Telegram создайте отдельного бота командой `/newbot` у [@BotFather](https://t.me/BotFather). Вставьте токен в пересыльщик и нажмите **Проверить Telegram**.
3. Нажмите **Создать ссылку привязки**. Откройте ссылку в Telegram, в том числе на другом своём устройстве, и нажмите **Запустить** у бота. Вернитесь в пересыльщик и нажмите **Проверить результат привязки**.
4. Сверьте адресата, нажмите **Отправить проверочную фразу**, введите фразу из чата и нажмите **Подтвердить чат**.
5. Добавьте отправителей в разрешённый список или выберите **От любых отправителей**. Запрещённый список имеет приоритет. Выберите тип SMS и нажмите **Сохранить фильтр**. Распознавание кодов зависит от текста сообщения.
6. Выдайте разрешение на приём SMS и включите **Пересылать SMS**. Отправьте с разрешённого номера тестовое SMS с вымышленным текстом. Если Android не выдаёт разрешение, проверьте установку через `adb install app/build/outputs/apk/debug/app-debug.apk`.

Копии SMS остаются в Telegram. Галка **Удалять пересланные SMS через 24 часа** включает удаление новых пересылок, включая закреплённые. Удаление может задержаться, если телефон без сети.

### WEB-прокси Telegram

1. Сначала привяжите бота через прямое подключение.
2. В разделе **API development tools** на [my.telegram.org](https://my.telegram.org/apps) получите `api_id` и `api_hash`. В **Настройках WEB-прокси** вставьте их и полную ссылку WEB-прокси из Telegram.
3. Сохраните и нажмите **Проверить и включить WEB-прокси**. Маршрут переключится после доставки тестового сообщения. Для возврата нажмите **Перейти на прямое подключение**.

## Сборка

Нужны JDK 17–25, Android SDK Platform 37 и Build Tools 36.0.0. Откройте проект в Android Studio или укажите путь к SDK в переменной `ANDROID_HOME`.

```powershell
.\gradlew.bat assembleDebug assembleRelease
```

На Linux и macOS используйте `sh ./gradlew assembleDebug assembleRelease`. Установочный debug APK находится в `app/build/outputs/apk/debug/app-debug.apk`. Неподписанный release APK находится в `app/build/outputs/apk/release/app-release-unsigned.apk`.

## Подпись release APK

Один раз создайте ключ. Храните его вне репозитория и сделайте резервную копию. Пример для PowerShell с заданной переменной `ANDROID_HOME`.

```powershell
$tools = Join-Path $env:ANDROID_HOME 'build-tools\36.0.0'
$key = Join-Path $env:USERPROFILE 'sms-forward.jks'
$release = 'app/build/outputs/apk/release'

keytool -genkeypair -keystore $key -alias sms-forward -keyalg RSA -keysize 3072 -validity 10000
& "$tools\zipalign.exe" -P 16 -f 4 "$release/app-release-unsigned.apk" "$release/app-aligned.apk"
& "$tools\apksigner.bat" sign --ks $key --ks-key-alias sms-forward --out "$release/app-signed.apk" "$release/app-aligned.apk"
& "$tools\apksigner.bat" verify "$release/app-signed.apk"
adb install -r "$release/app-signed.apk"
```

Для обновлений подписывайте APK тем же ключом. Если установленная версия подписана другим ключом, Android потребует удалить её. После удаления потребуется заново настроить пересылку.
