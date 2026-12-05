# Как продолжить работу над HealthBridge с нуля (новый аккаунт Claude, Codex, другой ПК)

Документ для человека и для ИИ-агента, который видит проект впервые. Правила работы — в [CLAUDE.md](../CLAUDE.md)
(Codex читает [AGENTS.md](../AGENTS.md), он ссылается туда же).

## Первое сообщение агенту
> Прочитай `CLAUDE.md`, `docs/HANDOVER.md` и `docs/PROGRESS.md`. Назови текущий этап и следующий шаг по `docs/PLAN.md`
> и продолжай. Ничего не публикуй (теги, релизы) и не трогай сервер без моего явного «да».

Вся история решений — в git (`git log`), `docs/PLAN.md` (этапы и критерии), `docs/PROGRESS.md` (где мы сейчас),
`docs/PROTOCOL.md` (контракт телефон ↔ ПК/сервер), `docs/SERVER.md` (VPS), `docs/SDK_SETUP.md` (сборка с Samsung SDK),
`docs/WATCH.md` (часы), `docs/CHECKS.md` и `docs/ACCEPTANCE.md` (проверки), `docs/RELEASE.md` (выпуск).
Переписки прежних сессий Claude не нужны: всё важное записано в этих файлах.

## Что лежит не в git и откуда это взять
| Что | Зачем | Где хранится / как восстановить |
|---|---|---|
| Ключ подписи релизов (`healthbridge-release.jks` + пароль) | релизы из GitHub ставятся поверх прежних | `%USERPROFILE%\HealthBridge-release-key\` + копия у владельца; в GitHub — секреты `HB_*` |
| Отладочный ключ `%USERPROFILE%\.android\debug.keystore` | им подписаны сборка телефона с SDK **и** приложение часов; другой ключ — придётся удалять приложения и сопрягать заново, а часы перестанут видеть телефон | копия в бекапе (`keys\debug.keystore`) → положить на место до первой сборки |
| Samsung Health Data SDK (zip / AAR) | сборка с полным набором данных; распространять нельзя | скачать на developer.samsung.com/health/data или из личной копии; скрипт `android/tools/build-with-sdk.ps1 -Sdk <zip>` |
| Данные ПК `%USERPROFILE%\HealthBridge\` (база, `tls\` — сертификат, отпечаток которого закреплён на телефоне в режиме «ПК дома») | история и сопряжение «ПК дома» | бекап `pc-data\` → вернуть в `%USERPROFILE%\HealthBridge\` при выключенном приёмнике |
| Сервер (VPS): `/var/lib/healthbridge` (база, OAuth, `config.json`), Caddy, sudoers бота | режим «Сервер» и удалённый MCP | на самом VPS; ежедневные копии — `/var/lib/healthbridge/backups/` (docs/SERVER.md). Адрес, логин и SSH-ключ — у владельца (в git не пишем) |
| Конфиг Claude Desktop (MCP `healthbridge`) | локальный MCP | восстанавливается командой `pc\tools\hb.ps1 install-claude` |
| Коннектор Claude к серверу | MCP на всех устройствах аккаунта | на новом аккаунте: Настройки → Коннекторы → `https://<host>/mcp`, вход паролем владельца |

## Подготовка нового ПК / окружения (Windows)
1. `git clone https://github.com/MaximilianDeLesion/HealthBridge.git` — лучше в путь **из латиницы**
   (иначе сборка Android идёт через `subst`, скрипты делают это сами).
2. GitHub CLI: `winget install GitHub.cli`, затем `gh auth login` (нужен доступ к репозиторию для push и релизов).
3. Python-часть: `winget install astral-sh.uv`; запуск всегда через `pc\tools\hb.ps1` (окружение вне папки проекта).
4. Android: JDK 17 (`winget install EclipseAdoptium.Temurin.17.JDK`), Android SDK (Android Studio или command-line
   tools) с пакетами из `docs/SDK_SETUP.md`; `adb` — `winget install Google.PlatformTools`, если нет.
5. Вернуть ключи и данные из бекапа (таблица выше).

## Подводные камни, на которые уже наступали
- **Claude Desktop из Microsoft Store (MSIX)**: всё, что сессии Claude пишут в `%LOCALAPPDATA%`/`%APPDATA%`, на деле
  лежит в `%LOCALAPPDATA%\Packages\Claude_*\LocalCache\...`. Claude видит обычный путь, окно PowerShell пользователя —
  нет (так «пропадал» `adb.exe`). Скрипты проекта ищут и там. Данные ПК поэтому в `%USERPROFILE%\HealthBridge`.
- **Папка на Google Диске**: однажды Диск вернул старую копию файла — перед коммитом смотреть `git diff`.
  Сборки и окружения — вне папки проекта (см. CLAUDE.md).
- **AGP не принимает путь с кириллицей** → `subst` на свободную букву (делают `build-with-sdk.ps1`, `install-watch.ps1`).
- **Подписи**: сборка с SDK и часы — отладочный ключ; релиз из CI — релизный. Поверх ставится только сборка с той же подписью.
- **После изменения кода ПК** приёмник надо перезапустить (`hb.ps1 install-autostart`), сервер — обновить `install.sh`
  (docs/SERVER.md): старый процесс однажды молча игнорировал новые поля.
- **Пользователю** трудно запускать `.ps1` двойным щелчком (окно закрывается) — давать команды для открытого окна
  PowerShell, APK собирать самому в «Загрузки».
- Данные здоровья, их числа и даты, ключи, AAR, имя/IP сервера — **никогда в git** (репозиторий публичный).

## Если работать в Codex
Codex читает `AGENTS.md` в корне. Инструменты, которых у него может не быть: `gh` (поставить и войти), доступ к Android SDK
и к телефону (сборки и проверки на телефоне делает человек). Порядок работы тот же: этап из PLAN → код → тесты
(`uv run pytest -q` в `pc/`, `gradlew testDebugUnitTest` с SDK и с `-PnoSamsungSdk`) → коммит → PROGRESS.
