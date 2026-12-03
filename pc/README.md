# HealthBridge — ПК-часть

Пакет `healthbridge`: HTTPS-приёмник данных с телефона (по [docs/PROTOCOL.md](../docs/PROTOCOL.md)),
хранилище SQLite и MCP-сервер только на чтение для Claude Desktop. Python 3.11+, менеджер [uv](https://docs.astral.sh/uv/).

## Установка
Папка проекта лежит на Google Диске, поэтому окружение выносим из неё:

```powershell
cd pc
$env:UV_PROJECT_ENVIRONMENT = "$env:LOCALAPPDATA\HealthBridge\venv"
uv sync
uv run pytest -q
```

Короче — скриптом `tools\hb.ps1`: он задаёт `UV_PROJECT_ENVIRONMENT` и запускает `uv run healthbridge …`
(например, `powershell -ExecutionPolicy Bypass -File pc\tools\hb.ps1 receiver`). Без этой переменной `uv run`
создаёт окружение `pc\.venv` прямо на Диске.

**Переход с `pc\.venv` на окружение вне Диска.** Остановите приёмник, затем запустите
`hb.ps1 install-claude` (конфиг Claude Desktop укажет на Python из нового окружения) и `hb.ps1 receiver`,
перезапустите Claude Desktop. После этого папку `pc\.venv` можно удалить.

`.python-version` = 3.13 (интерпретатор uv). Python из Microsoft Store не подходит: он работает в «песочнице» и
перенаправляет запись в `%LOCALAPPDATA%`.

## Автозапуск и иконка в трее (S4)
Одной командой (из папки репозитория):

```powershell
powershell -ExecutionPolicy Bypass -File pc\tools\hb.ps1 install-autostart
```
Она обновляет окружение (`uv sync`), кладёт ярлык `HealthBridge` в папку «Автозагрузка» и сразу запускает приёмник
в трее (`pythonw`, без окна консоли). Ярлык запускает `%LOCALAPPDATA%\HealthBridge\autostart.pyw`: он ждёт, пока
Google Диск подключит папку репозитория (до 15 минут), и стартует `healthbridge tray`. Ошибки лаунчера —
в `%LOCALAPPDATA%\HealthBridge\autostart.log`, приёмника — в `%USERPROFILE%\HealthBridge\logs\receiver.log`.

Иконка показывает приёмник и связь с телефоном:
- **зелёная** — приёмник работает, и сопряжённый телефон выходил на связь за последние 45 минут (любой запрос,
  даже без новых данных: телефон заходит при подключении к Wi-Fi и каждые 15 минут, пока он в домашней сети);
- **жёлтая** — приёмник работает, но телефона не было дольше 45 минут (он вне дома, Wi-Fi выключен, система
  отложила фоновую работу — ночью это нормально) или телефон ещё не сопряжён; также если нет локальной сети или
  не работает mDNS (это допишется в подсказке);
- **красная** — приёмник не работает (например, порт 8765 занят другим приёмником) — подробности в «Открыть журнал».
В подсказке значка и в первой строке меню — время последней связи с телефоном и последнего пакета.
ПК не узнаёт мгновенно, что телефон ушёл из дома: связь проверяется только когда телефон сам заходит,
поэтому значок желтеет не сразу, а через 45 минут тишины.
Меню: строка статуса, «Сопрячь телефон…» (окно с QR-кодом), «Открыть журнал», «Выход».
Приёмник в трее и `hb.ps1 receiver` одновременно не работают — порт один.

Выключить автозапуск и остановить приёмник в трее:
```powershell
powershell -ExecutionPolicy Bypass -File pc\tools\hb.ps1 uninstall-autostart
```
После обновления кода перезапустите приёмник: «Выход» в меню иконки и снова `hb.ps1 install-autostart`
(или выйти и войти в Windows).

Приёмник объявляет себя по mDNS (`_healthbridge._tcp`, ТЗ P-2): телефон находит ПК по отпечатку сертификата,
даже если у ПК сменился IP. Выключить — `"mdns": false` в `config.json`. Брандмауэр Windows: для `pythonw.exe`
разрешите доступ в частных сетях (TCP 8765 и UDP 5353 для mDNS).

## Команды
| Команда | Что делает |
|---|---|
| `uv run healthbridge receiver` | HTTPS-приёмник на порту 8765 и объявление mDNS; отвечает только клиентам из своих локальных подсетей |
| `uv run healthbridge tray` | то же с иконкой в трее (так его запускает автозапуск) |
| `uv run healthbridge pair` | QR-код, одноразовый ключ (5 мин) и отпечаток сертификата; ждёт сопряжения (`--window` — в окне) |
| `uv run healthbridge devices` | сопряжённые устройства |
| `uv run healthbridge revoke <device_id>` | отозвать устройство (`--all` — все, `--purge` — удалить и его данные) |
| `uv run healthbridge import-export <папка или zip>` | импорт архива Samsung Health «Загрузить личные данные» (`--list` — только список потоков, `--dry-run` — без сохранения) |
| `uv run healthbridge install-claude` | прописать MCP-сервер в конфиг Claude Desktop (с резервной копией; `--dry-run` — только показать) |
| `uv run healthbridge mcp` | MCP-сервер по stdio; его запускает Claude Desktop, вручную не нужен |

Сервер на VPS (режим `server` в `config.json`, подробно — [docs/SERVER.md](../docs/SERVER.md)): `mcp-http` — тот же MCP
по Streamable HTTP с OAuth для коннектора Claude; `set-owner-password` — пароль входа; `mcp-tokens [--revoke-all]` —
токены Claude; `import-db <копия healthbridge.db с ПК>` — перенос истории (повтор безопасен); `pair` печатает QR
с адресом сервера (`m=server`).

После `install-claude` перезапустите Claude Desktop полностью (через значок в трее).
При первом запуске приёмника Windows спросит про брандмауэр — разрешите доступ в **частных** сетях.

## Где данные
`%USERPROFILE%\HealthBridge\` (или папка из переменной `HEALTHBRIDGE_HOME`): `healthbridge.db`, `tls\`
(сертификат; ключ зашифрован, пароль к нему защищён DPAPI), `config.json` (необязательный), `logs\`.
В репозиторий ничего из этого не попадает. Не `%LOCALAPPDATA%`: Claude Desktop из Store перенаправляет
свою запись туда в скрытую папку пакета, и приёмник с MCP-сервером видели бы разные копии.

`config.json` (все поля необязательны):
```json
{"port": 8765, "mdns": true, "max_records": 500, "max_points": 20000,
 "mcp": {"max_items": 200, "allowed_types": null, "denied_types": ["weight"]}}
```
`mcp.allowed_types` / `mcp.denied_types` — какие типы данных MCP-сервер вправе отдавать Claude (ТЗ S-3).

## MCP-инструменты (ТЗ P-9)
`list_data_types`, `get_records`, `get_workouts`, `get_workout`, `get_series`, `get_daily_summary`,
`get_period_summary`, `sync_status`. Ответы — компактный JSON, единицы в именах полей, не больше 200 элементов,
длинные ряды прореживаются. `get_workout` у заплыва отдаёт отрезки (`laps`: длительность, гребки, стиль, темп на 100 м) и
`swim_summary` (длина бассейна, число длин, итоги по стилям, отдых).
Из архива (S6): записи `stress`, `heart_rate_variability`, `respiratory_rate`, `resting_heart_rate`, ряды
`stress_bins`, `hrv_rmssd`, `hrv_sdnn`, `respiratory_rate_bins`; сводки — `stress_avg`, `hrv_rmssd_ms`,
`respiratory_rate_per_min`. Где у типа есть данные SDK, архив не показывается (PROTOCOL.md, «Приоритет SDK»).

## Имитатор телефона
Данные выдуманные. Удобно запускать с отдельной папкой данных, чтобы не смешивать с настоящими:

```powershell
$env:HEALTHBRIDGE_HOME = "$env:USERPROFILE\HealthBridge-demo"
uv run healthbridge receiver            # в отдельном окне
$uri = (uv run healthbridge pair --json | ConvertFrom-Json).uri
uv run python tools/fake_phone.py --pair-uri $uri --repeat 2 --new-batch-id
```
Второй и третий ответы показывают `accepted=0` или тот же результат — дублей нет.
`--profile sdk` (по умолчанию) — данные в форме Samsung Health Data SDK: заплывы с отрезками (длины бассейна,
гребки, стиль), сон с фазами, пульс; `--profile hc` — форма Health Connect; `--profile both` — оба сразу, чтобы
увидеть дедупликацию по origin (копии записей Samsung Health из Health Connect MCP не показывает). `--delete-last-workout` и
`--reconcile` после отправки присылают удаление последней тренировки и сверку без самой ранней — обе пропадают из MCP.

## Удалённые записи
Запись, удалённая в Samsung Health или в приложении-источнике, приходит с телефона как удаление (или находится
сверкой) и **скрывается** во всех инструментах MCP вместе со своими отрезками и пульсом тренировки; в хранилище
она остаётся с отметкой. Если та же запись придёт снова, она восстановится. Окончательно удалить скрытое:

```powershell
uv run healthbridge purge-deleted --dry-run   # показать, что будет удалено
uv run healthbridge purge-deleted             # спросит подтверждение; --older-than 30 — только старше 30 дней
```
