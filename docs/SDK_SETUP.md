# Полный набор данных: сборка HealthBridge с Samsung Health Data SDK

Готовые APK HealthBridge (GitHub Actions, релизы) читают данные только через Health Connect. Samsung Health передаёт
туда далеко не всё: нет отрезков плавания, почти нет сна с фазами, SpO2, температуры кожи, Energy score,
история короткая. Всё это отдаёт **Samsung Health Data SDK**. Библиотеку SDK Samsung распространять не разрешает,
поэтому в готовых сборках её нет. Получить полный набор можно одним способом: собрать приложение самому
с SDK, скачанным у Samsung.

## Прежде чем начать: ограничения

- **Режим разработчика.** HealthBridge не зарегистрирован у Samsung как партнёрское приложение. Поэтому SDK отдаёт данные
  только при включённом в Samsung Health режиме разработчика (Developer Mode for Data Read). Samsung пишет,
  что этот режим предназначен для тестирования и отладки собственного приложения, а не для обычных пользователей
  ([страница Samsung о режиме разработчика](https://developer.samsung.com/health/data/guide/developer-mode.html)).
  Собирая приложение для себя по этой инструкции, вы действуете как разработчик своей копии, и решение
  включать этот режим принимаете вы.
- **Samsung может это изменить.** Режим разработчика, условия SDK и набор данных могут поменяться
  или выключиться в любом обновлении Samsung Health. Тогда сборка с SDK перестанет читать данные,
  а Health Connect продолжит работать.
- **Условия SDK принимаете вы.** SDK вы скачиваете сами на developer.samsung.com и сами соглашаетесь с условиями
  Samsung. В репозитории HealthBridge SDK нет (`android/libs/*.aar` в `.gitignore`). **Не публикуйте и не передавайте
  другим** свою сборку APK с SDK: это было бы распространением библиотеки Samsung.
- **Только чтение.** HealthBridge ничего не пишет в Samsung Health, данные уходят только на ваш ПК в домашней сети
  (см. [README](../README.md#приватность)).
- Режим разработчика нельзя включить для детского аккаунта Samsung. SDK не работает в эмуляторе.

## Что понадобится

- Телефон с Android 10 или новее и Samsung Health 6.30.2 или новее, вход в аккаунт Samsung (часы по желанию:
  их данные приходят через Samsung Health).
- ПК с Windows, macOS или Linux. Для Windows есть скрипт, который делает всё сам. На macOS и Linux команды Gradle
  набираются вручную (ниже).
- [Git](https://git-scm.com/) — чтобы скачать код и потом обновлять его.
- **Android Studio** (проще всего, в ней уже есть JDK и Android SDK) **или** JDK 17+ (например, Eclipse Temurin 17)
  и [Android SDK command-line tools](https://developer.android.com/studio#command-line-tools-only).
- Из Android SDK — пакеты `platforms;android-37.2` и `build-tools;37.0.0`, а для установки через кабель ещё `platform-tools` (adb).
- Кабель USB или беспроводная отладка. Можно обойтись и без них: перенесите APK на телефон как обычный файл.
- Около 3 ГБ на диске: Android SDK, Gradle, зависимости.

## Шаги

### 1. Скачайте код HealthBridge

```powershell
git clone https://github.com/MaximilianDeLesion/HealthBridge.git
```

Путь может содержать кириллицу: в Windows скрипт обойдёт это сам. На macOS и Linux лучше клонировать в путь из латиницы.

### 2. Скачайте Samsung Health Data SDK

Откройте [developer.samsung.com/health/data/process.html](https://developer.samsung.com/health/data/process.html)
и скачайте **Samsung Health Data SDK** (zip, около 2 МБ). Может понадобиться войти в аккаунт Samsung и принять
условия. Распаковывать архив не нужно: скрипт сам возьмёт из него `libs/samsung-health-data-api-<версия>.aar`.

### 3. Поставьте JDK и Android SDK

- **Android Studio:** установите её, откройте Settings → Languages & Frameworks → Android SDK. На вкладке SDK Platforms
  включите Android 37.2, на вкладке SDK Tools — Build-Tools 37.0.0 и Platform-Tools. Android Studio ставит SDK
  в `%LOCALAPPDATA%\Android\Sdk` (Windows) или `~/Library/Android/sdk` (macOS); скрипт находит эту папку сам.
  JDK берите из Android Studio: задайте `JAVA_HOME` на `<папка Android Studio>\jbr`.
- **Без Android Studio:** поставьте JDK 17+, распакуйте command-line tools в `<SDK>\cmdline-tools\latest`,
  задайте `ANDROID_HOME=<SDK>` и выполните (сначала примите лицензии Android SDK):

```powershell
& "$env:ANDROID_HOME\cmdline-tools\latest\bin\sdkmanager.bat" --licenses
```

```powershell
& "$env:ANDROID_HOME\cmdline-tools\latest\bin\sdkmanager.bat" "platforms;android-37.2" "build-tools;37.0.0" "platform-tools"
```

### 4. Соберите APK

**Windows** — в папке HealthBridge:

```powershell
powershell -ExecutionPolicy Bypass -File android\tools\build-with-sdk.ps1 -Sdk "$HOME\Downloads\samsung-health-data-sdk-1.1.0.zip" -OutDir "$HOME\Downloads"
```

Запускайте команду в открытом окне PowerShell (Пуск → PowerShell → `cd` в папку HealthBridge). Если открыть скрипт
двойным щелчком или через «Выполнить с помощью PowerShell», окно закроется сразу по окончании, и сообщение
об ошибке или путь к APK не успеть прочитать.

Скрипт проверяет JDK и Android SDK и говорит, чего не хватает. Он копирует AAR в `android\libs\`, при необходимости
временно монтирует проект на свободную букву диска (`subst`), собирает APK и проверяет, что SDK попал внутрь.
В конце он печатает путь к APK. Первая сборка скачивает Gradle и зависимости, это несколько минут.
Без `-OutDir` APK остаётся в папке сборки `%LOCALAPPDATA%\HealthBridge-build\sdk-<хеш>\app\outputs\apk\debug\`
(если в пути профиля есть кириллица — `C:\HealthBridge-build\sdk-<хеш>\...`). Флаги:
- `-Install` — сразу поставить APK на телефон через adb (см. шаг 5);
- `-OutDir <папка>` — скопировать APK в эту папку (например, `"$HOME\Downloads"`);
- без `-Sdk` скрипт возьмёт AAR, уже лежащий в `android\libs\`.

**macOS / Linux:**

```bash
mkdir -p android/libs && unzip -j samsung-health-data-sdk-*.zip '*/libs/*.aar' -d android/libs
cd android && ./gradlew assembleDebug
```

В выводе Gradle должна быть строка `Samsung Health Data SDK включён`. APK лежит в `android/app/build/outputs/apk/debug/`
(если задана переменная `HEALTHBRIDGE_BUILD_DIR` — в `$HEALTHBRIDGE_BUILD_DIR/app/outputs/apk/debug/`).

### 5. Установите APK на телефон

Если на телефоне уже стоит HealthBridge из GitHub, сначала **удалите его**: у сборок разная подпись.
Удаляются только данные самого HealthBridge, данные Samsung Health не трогаются.

- **Кабель/беспроводная отладка:** на телефоне включите «Параметры разработчика» (Настройки → Сведения о телефоне →
  Сведения о ПО → 7 раз нажмите «Номер сборки»), затем «Отладка по USB» или «Беспроводная отладка».
  Запустите скрипт с `-Install` или выполните `adb install -r <путь к APK>`.
- **Без кабеля:** перенесите APK на телефон (Quick Share, облако) и откройте его. Разрешите установку из этого источника.

### 6. Включите режим разработчика Samsung Health

По [инструкции Samsung](https://developer.samsung.com/health/data/guide/developer-mode.html):
Samsung Health → ⋮ → Настройки → О Samsung Health → быстро нажмите на строку версии 10 раз или больше →
появится **Developer mode (Samsung Health Data SDK)** → откройте, примите уведомление → включите
**Developer Mode for Data Read**. Раздел про запись данных (Client ID, Access Code) не нужен: HealthBridge только читает.

### 7. Выдайте разрешения и проверьте

Откройте HealthBridge → **Настройки → Источники данных**. Блок «Samsung Health Data SDK» должен показывать `SDK <версия>`;
если там написано «Не включён в эту сборку», APK собран без AAR. Нажмите «Разрешения SDK»
и разрешите чтение всех типов, затем «Запустить пробу». В списке появятся типы с числом записей, а в разделе
«Тренировки по видам спорта» у плавания в бассейне — SwimmingLog и отрезки (раскройте «Результаты пробы SDK»). «Отчёт SDK» копирует текст
без значений здоровья: его можно приложить к issue, если что-то не работает.

## Обновление

```powershell
git pull
```

```powershell
powershell -ExecutionPolicy Bypass -File android\tools\build-with-sdk.ps1 -Install
```

AAR остаётся в `android\libs\`, поэтому `-Sdk` указывать не нужно. Новый SDK Samsung ставится так: запустите скрипт
с `-Sdk` и новым архивом.

Debug-APK подписывается вашим отладочным ключом `~/.android/debug.keystore` (Windows: `%USERPROFILE%\.android\debug.keystore`).
Пока сборка идёт на том же ПК, обновление ставится поверх. На другом ПК перенесите этот файл или удалите
приложение перед установкой.

## Типовые ошибки

| Что видно | Что делать |
|---|---|
| Сборка падает со странными ошибками путей, в пути к проекту кириллица или пробелы («Мой диск») | Android Gradle Plugin не собирает из не-ASCII путей. Скрипт обходит это через `subst`; вручную — `subst H: "<папка проекта>"` и сборка из `H:\android`, или клонируйте в путь из латиницы. Если кириллица в имени пользователя Windows, скрипт переносит папки сборки в `C:\HealthBridge-build` и `C:\gradle-home` (этот случай не проверялся). |
| `Не найден Java` / `Нужен JDK 17` | Поставьте JDK 17+ или задайте `JAVA_HOME` на JDK из Android Studio (`jbr`). |
| `В Android SDK не хватает пакетов` | Скрипт печатает готовую команду `sdkmanager`; или поставьте их в Android Studio → SDK Manager. |
| Карточка пишет «Эта сборка без Samsung Health Data SDK» | AAR не попал в сборку: проверьте `android\libs\samsung-health-data-api-*.aar` и пересоберите. |
| «Подключение: ошибка» с `ERR_ACCESS_CONTROL`, `ERR_INVALID_CALLER` или `ERR_INVALID_PLATFORM_SIGNATURE` | Скорее всего, выключен режим разработчика. Включите его (шаг 6). Режим может выключиться после обновления Samsung Health: проверьте ещё раз. |
| `ERR_OLD_VERSION_PLATFORM`, `ERR_PLATFORM_NOT_INSTALLED`, `ERR_PLATFORM_DISABLED` | Обновите, установите или включите Samsung Health; кнопка «Исправить» открывает нужный экран, если он есть. |
| `ERR_PLATFORM_NOT_INITIALIZED` | Откройте Samsung Health, войдите в аккаунт и пройдите первичную настройку. |
| Типы с «✗ нет разрешения» | Нажмите «Разрешения SDK» и разрешите все типы. |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` при установке | На телефоне HealthBridge с другой подписью (из GitHub или с другого ПК): удалите его и поставьте снова. |
| Телефон не виден в adb | Включите отладку по USB, подтвердите на телефоне запрос «Разрешить отладку», попробуйте другой кабель или порт. |

## Можно ли собирать в GitHub Actions

Только в **приватном** форке, где AAR хранится вне репозитория. В публичном репозитории артефакты сборки доступны всем,
и APK с SDK там был бы распространением библиотеки Samsung. Поэтому официальные сборки HealthBridge всегда без SDK.
