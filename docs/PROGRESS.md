# Прогресс HealthBridge
Обновлено: 02.12.2026, сессия S2 «ПК-часть» (обновил: Claude)

## Сейчас
S0 и S2 завершены, S1 ждёт отчёт каталога с телефона. Следующий после S1 — S3 (чтение и отправка).
Репозиторий: https://github.com/MaximilianDeLesion/HealthBridge (публичный, ветка main).

## Сделано
- [x] 02.12  ТЗ сохранено в docs/TZ.md; написаны CLAUDE.md, PLAN.md, PROTOCOL.md, README, LICENSE (MIT) (коммит aaa71df)
- [x] 02.12  Публичный репозиторий создан, открывается без входа (проверено: curl → 200)
- [x] 02.12  S1: android/ — приложение «Каталог данных» (Health Connect: 36 типов, фон, история; Samsung Health: версия,
  годность для Data SDK ≥ 6.30.2; «Скопировать отчёт каталога» без значений) + workflow android.yml.
  CI зелёный, APK-артефакт: https://github.com/MaximilianDeLesion/HealthBridge/actions/runs/46819985243
  (тесты отчёта: `testDebugUnitTest` в CI; на телефоне НЕ проверено)
- [x] 02.12  S2: pc/ — пакет healthbridge: SQLite (records/series/workouts/sync_log/devices), HTTPS-приёмник по
  PROTOCOL.md, `pair`/`devices`/`revoke [--purge]`/`install-claude`, MCP-сервер (SDK mcp 2.3, 8 инструментов P-9,
  только чтение, лимит 200), имитатор `pc/tools/fake_phone.py`, CI `.github/workflows/pc.yml`.
  Проверено на ПК: `uv run pytest -q` (63 passed); `fake_phone.py --repeat 2 --new-batch-id` → повтор пакета даёт
  тот же ответ, те же записи под новым batch_id — duplicates=66, в БД 66 записей; `claude mcp list` → ✔ Connected;
  `sync_status`/`get_records` вызваны MCP-клиентом по stdio (`claude -p` здесь не залогинен).
  `install-claude` прописал сервер в Claude Desktop, копия `claude_desktop_config.json.bak-20261202-163056`.

- [x] 02.12  Найдено: Claude Desktop (Store) читает `%LOCALAPPDATA%\Claude-Data\claude_<id>\claude_desktop_config.json`,
  а `install-claude` писал в `%APPDATA%\Claude` — сервер не запускался (в main.log только solidcraft).
  Исправлено (коммит 5eb0d47), сервер прописан в Claude-Data; проверено на ПК: та же команда по stdio
  отдаёт 8 инструментов и `sync_status`. В самом Claude Desktop — не проверено.

## Дальше (по порядку)
1. Пользователь: полностью перезапустить Claude Desktop, в чате спросить «вызови sync_status из healthbridge» —
   должны прийти счётчики демо-данных (не чтение файлов). Убрать демо:
   `uv run healthbridge revoke b5688501-3430-43de-b3e4-f591928dc0f1 --purge` (в pc/).
2. S1: получить отчёт каталога целиком (пришёл только хвост; файл на Диске — Google Doc, не читается локально)
   → записать решение: нужен ли SDK и импорт архива, приоритетные категории.
   Предварительно по хвосту: в Health Connect нет VO2max, температуры кожи, почти нет SpO2 — признак, что SDK нужен.

## Открытые вопросы
- Название (пока HealthBridge). У кого: пользователь.
- Локальной сборки Android пока нет: JDK 17 есть, Android SDK нет; APK собирается в CI. AGP отказывается
  собирать из пути с кириллицей («Мой диск») — для локальной сборки нужен ASCII-путь (subst) или android.overridePathCheck.
- S1: проверка самого Samsung Health Data SDK требует AAR с сайта Samsung (условия лицензии) — решаем по отчёту. У кого: пользователь.

- S2: брандмауэр Windows для приёмника (порт 8765, частная сеть) — проверить в S3 с настоящим телефоном.
- S2: Claude Desktop и сессии Claude Code — MSIX: их запись в %APPDATA%/%LOCALAPPDATA% уходит в папку пакета
  (`...\Packages\Claude_*\LocalCache`). Поэтому данные в `%USERPROFILE%\HealthBridge`. venv, созданный из Claude,
  лежит в папке пакета; приёмник из обычного терминала требует своего `uv sync` (тот же путь).

## Нельзя забыть
- Папка на Google Диске: build/ и .venv — вне её (см. CLAUDE.md).
- Никаких данных здоровья, ключей, сертификатов в git.
- «Проверено на телефоне» ставит только пользователь.

## Журнал
- 02.12  S0: каркас репозитория, протокол v1, план этапов.
- 02.12  S1: каталог данных Android, APK в CI (AGP 9.5.3, Gradle 9.9.3, compileSdk 37.2, HC connect-client 1.1.0).
- 02.12  S2: ПК-часть: приёмник, хранилище, MCP, имитатор, CI pc/; данные в %USERPROFILE%\HealthBridge.
