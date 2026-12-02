# Протокол HealthBridge v1 (телефон → ПК)

Контракт между Android-приложением и приёмником на ПК. Основа — ТЗ, раздел 6. Меняется только вместе с кодом
обеих сторон; несовместимые изменения — только через `/v2`.

## Транспорт
- HTTPS, самоподписанный сертификат приёмника. Телефон получает SHA-256 отпечаток сертификата из QR-кода
  и при каждом соединении сверяет его (certificate pinning). Других проверок цепочки нет.
- Порт по умолчанию: 8765 (настраивается). Приёмник слушает только адреса локальной сети и отклоняет
  клиентов не из своих подсетей (403 `forbidden_network`).
- mDNS-служба: `_healthbridge._tcp.local.`, TXT: `proto=1`, `name=<имя ПК>`, `fp=<первые 16 hex отпечатка>`.
- После сопряжения каждый запрос, кроме `GET /v1/hello` и `POST /v1/pair`, несёт
  `Authorization: Bearer <device_token>`.
- Тело JSON в UTF-8. Тела больше 64 КБ отправляются с `Content-Encoding: gzip`.
- Время — ISO 8601 со смещением (`2026-12-02T18:05:00+03:00`).

## QR-код сопряжения
Строка: `healthbridge://pair?h=<ip>&p=<port>&fp=<sha256 hex, 64 символа>&k=<одноразовый ключ>&n=<имя ПК>`.
Одноразовый ключ: 8 символов `[A-Z0-9]` без похожих (0/O, 1/I), действует 5 минут, используется один раз.
Ручной ввод: адрес, порт и тот же ключ; отпечаток показывается на ПК и на телефоне для сверки глазами.

## Точки
### `GET /v1/hello`
Ответ 200: `{"proto": 1, "server": "healthbridge", "version": "0.1.0", "name": "DESKTOP-X", "paired": false,
"features": ["deleted", "present"]}` (`paired` = true, если запрос пришёл с действующим токеном).
`features` — необязательные возможности приёмника внутри v1: `deleted` и `present` — поля пакета из раздела
«Удаления и сверка». Нет поля или нет значения — возможности нет: телефон такие поля не отправляет (старый приёмник
молча проигнорировал бы их) и не сдвигает свои отметки, чтобы отправить удаления, когда приёмник обновят.

### `POST /v1/pair`
Запрос: `{"pair_key": "K7M2QX9P", "device_id": "<uuid>", "device_name": "Galaxy Z Fold8"}`
Ответ 200: `{"device_token": "<43+ символа base64url>", "device_id": "<uuid>"}`.
Ошибки: 403 `pair_key_invalid` (неверный, использованный или просроченный ключ).

### `POST /v1/records`
Запрос — пакет:
```json
{
  "batch_id": "uuid",
  "device_id": "uuid",
  "sent_at": "2026-12-02T20:15:00+03:00",
  "records": [ { "...": "запись" } ],
  "series":  [ { "type": "heart_rate", "source": "health_connect", "ref": "id записи или null",
                 "unit": "bpm", "points": [["2026-12-02T18:05:00+03:00", 92]] } ]
}
```
Запись:
```json
{
  "source": "health_connect",
  "type": "exercise_session",
  "id": "id записи в источнике",
  "start": "2026-12-02T18:05:00+03:00",
  "end": "2026-12-02T18:50:00+03:00",
  "values": { "sport": "swimming_pool", "distance_m": 1500, "avg_hr_bpm": 128 },
  "device": "Galaxy Watch Ultra",
  "origin_app": "com.sec.android.app.shealth",
  "raw": {}
}
```
Тренировки (`type` = `exercise_session`) могут нести `values.laps` и `values.segments` — массивы объектов
с полями `start`, `end` (необязательны) и значениями с единицами в именах (`distance_m`, `duration_s`, `stroke`...),
и объект `values.swim` (итоги заплыва, см. «Отрезки плавания»). Приёмник раскладывает их в таблицу `workouts`.

Ответ 200:
```json
{
  "batch_id": "uuid",
  "accepted": 120, "duplicates": 3, "rejected": 1,
  "by_type": { "exercise_session": {"accepted": 2, "duplicates": 0, "rejected": 0} },
  "errors": [ { "index": 17, "key": "health_connect/steps/abc", "code": "schema", "message": "end before start" } ]
}
```
Повтор того же `batch_id` возвращает тот же результат (идемпотентность пакета).
Счёт (уточнено в S2): `accepted` — новая запись/точка или обновление существующей (содержимое по ключу изменилось);
`duplicates` — ключ уже есть и содержимое то же; `rejected` — не прошла проверку. Для рядов считаются точки.
`errors` — не больше 100 элементов; для точки ряда `index` — номер точки в `points`, `key` = `source/type@time`.
`device_id` пакета должен совпадать с устройством, которому выдан токен, иначе 401 `unauthorized`.

### `GET /v1/status`
Ответ 200: `{"receiver": "ok", "last_receive_at": "...|null", "last_mcp_call_at": "...|null",
"counts": {"exercise_session": 42, "heart_rate": 18000}, "db_records": 1234}`.
`counts` — записи и точки рядов по типам; `db_records` — число записей без точек рядов.

### `GET /v1/log?since=<ISO или id>`
Ответ 200: `{"entries": [{"id": 1, "at": "...", "step": "receive", "level": "info", "code": "batch_ok",
"message": "accepted=120 duplicates=3", "batch_id": "uuid"}]}` — без значений здоровья.
Не больше 500 последних записей новее `since` (`since` — id записи журнала или время ISO 8601 со смещением; `+` в URL
кодируется как `%2B`).

## Правила формата
- Ключ записи: `source` + `type` + `id`. Повторная запись с тем же ключом обновляет существующую.
  Ключ точки ряда: `source` + `type` + `time` (+ `ref`, если есть).
- Единицы — в именах полей: `distance_m`, `duration_s`, `avg_hr_bpm`, `max_hr_bpm`, `energy_kcal`,
  `weight_kg`, `temp_c`, `spo2_pct`, `pace_s_per_100m`.
- Тип, неизвестный приёмнику, сохраняется как есть. `raw` — исходные поля источника.
- Пакет: не больше 500 записей (настраивается); ряды отправляются отдельными пакетами (`records` пуст),
  не больше 20 000 точек на пакет. Тело — не больше 16 МБ в сжатом виде и 64 МБ после распаковки (настраивается).
- Новые поля всегда необязательные; приёмник игнорирует незнакомые поля.
- Значения `source`: `health_connect`, `samsung_sdk`, `samsung_export`.

## Ошибки
Тело ошибки: `{"error": "<code>", "message": "<текст на английском>"}`.

| HTTP | `error` | Когда |
|---|---|---|
| 401 | `unauthorized` | нет токена, токен неверен или устройство отозвано |
| 403 | `forbidden_network`, `pair_key_invalid` | клиент не из локальной сети; ключ сопряжения неверен |
| 404 | `not_found` | нет такой точки |
| 409 | `proto_mismatch` | несовместимая версия протокола: путь `/vN/...` с N ≠ 1 |
| 413 | `batch_too_large` | превышен лимит записей/точек/размера |
| 415 | `unsupported_encoding` | не JSON или неизвестный `Content-Encoding` |
| 422 | `schema` | пакет не проходит схему; при ошибках отдельных записей — 200 с `rejected` и `errors` |
| 5xx | `internal` | внутренняя ошибка приёмника |

## Рекомендуемые типы и поля (для сводок MCP)
Схема хранилища типы не зашивает; эти имена приёмник использует для `get_daily_summary` и `get_period_summary`
(добавлено в S2; телефон в S3 отображает Health Connect в эти имена, остальные типы — как удобно, в snake_case).

| `type` | Вид | Поля `values` |
|---|---|---|
| `steps` | запись за интервал | `count` |
| `distance` | запись за интервал | `distance_m` |
| `active_calories_burned` | запись за интервал | `energy_kcal` |
| `sleep_session` | запись (start–end), ночь относится к дню окончания | `duration_s`, стадии `deep_s`, `rem_s`, `light_s`..., `sleep_score` |
| `resting_heart_rate` | мгновенная запись (без `end`) | `bpm` |
| `weight` | мгновенная запись | `weight_kg` (сводки берут вес и из `body_composition`) |
| `exercise_session` | запись (start–end) | `sport`, `distance_m`, `avg_hr_bpm`, `max_hr_bpm`, `energy_kcal`, `laps`, `segments` |
| `heart_rate` | ряд (`series`), `unit` = `bpm` | точки `[время, число]` |

## Источник `samsung_sdk` (добавлено в S3)
Samsung Health Data SDK — основной источник (итог пробы SDK). Изменения совместимы с v1: только новые
необязательные поля и типы.

### Ключи и общие поля
- `id` — `uid` точки SDK (`HealthDataPoint.uid`). Если в одной точке несколько сессий (тренировка, сон),
  первая получает `<uid>`, следующие — `<uid>#2`, `<uid>#3`… (номер по порядку в точке).
- Суточные агрегаты (шаги, сводка активности) и Energy score: `id` = `daily:ГГГГ-ММ-ДД` (местный день),
  `start` — местная полночь, `end` — следующая полночь (у Energy score `end` нет). Пересчитанный за день агрегат
  приходит с тем же ключом и обновляет запись.
- `origin_app` — `DataSource.appId`; `device` — имя устройства, если SDK его отдаёт, иначе нет поля.
- Время — момент точки SDK со смещением её `zoneOffset` (если нет — смещение телефона).

### Типы
| SDK | `type` | Вид | Поля `values` |
|---|---|---|---|
| EXERCISE (каждая сессия) | `exercise_session` | запись | `sport` (имя вида SDK в snake_case: `pool_swimming`, `running`…), `title`, `duration_s`, `distance_m`, `energy_kcal`, `avg_hr_bpm`, `max_hr_bpm`, `min_hr_bpm`, `avg_speed_m_s`, `max_speed_m_s`, `avg_cadence_per_min`, `max_cadence_per_min`, `avg_power_w`, `max_power_w`, `altitude_gain_m`, `altitude_loss_m`, `count`, `count_type`, `vo2max_ml_kg_min`, `auto_detected`, `swim`, `laps` |
| журнал тренировки (пульс) | `exercise_heart_rate` | ряд, `ref` = `id` тренировки, `unit` = `bpm` | точки `[время, число]` |
| SLEEP (каждая сессия) | `sleep_session` | запись | `duration_s`, `awake_s`, `light_s`, `deep_s`, `rem_s`, `sleep_score`, `stages` (`[{start, end, stage}]`, `stage`: `awake`/`light`/`deep`/`rem`) |
| HEART_RATE | `heart_rate` | ряд, `bpm` | точка на каждый элемент ряда SDK (или одна точка, если ряда нет) |
| BLOOD_OXYGEN | `oxygen_saturation` | ряд, `pct` | то же |
| SKIN_TEMPERATURE | `skin_temperature` | ряд, `c` | то же |
| ENERGY_SCORE | `energy_score` | мгновенная запись за день | `score` |
| STEPS (агрегат по дням) | `steps` | запись за день | `count` |
| ACTIVITY_SUMMARY (агрегат по дням) | `activity_summary` | запись за день | `active_time_s`, `active_energy_kcal`, `total_energy_kcal`, `distance_m` |
| FLOORS_CLIMBED | `floors_climbed` | запись | `floors` |
| BODY_COMPOSITION | `body_composition` | мгновенная запись | `weight_kg`, `height_cm`, `body_fat_pct`, `body_fat_mass_kg`, `skeletal_muscle_pct`, `skeletal_muscle_mass_kg`, `muscle_mass_kg`, `fat_free_mass_kg`, `total_body_water_kg`, `bmi`, `bmr_kcal` |
| WATER_INTAKE | `hydration` | запись | `volume_ml` |
| NUTRITION | `nutrition` | запись | `meal_type`, `title`, `energy_kcal`, `protein_g`, `fat_g`, `saturated_fat_g`, `carbohydrate_g`, `sugar_g`, `fiber_g`, `cholesterol_mg`, `sodium_mg`, `potassium_mg` |
| BLOOD_PRESSURE | `blood_pressure` | мгновенная запись | `systolic_mmhg`, `diastolic_mmhg`, `mean_mmhg`, `pulse_bpm` |
| BODY_TEMPERATURE | `body_temperature` | мгновенная запись | `temp_c` |
| BLOOD_GLUCOSE | `blood_glucose` | мгновенная запись | `glucose_mmol_l` |

Маршруты тренировок (координаты) в S3 не передаются.

### Отрезки плавания (SwimmingLog)
У тренировки с `SwimmingLog` в `values` есть объект `swim` и массив `laps` (один элемент — одна длина бассейна,
в порядке SDK):
```json
"swim": {"pool_length": 25, "pool_length_unit": "meter", "pool_length_m": 25,
         "distance_m": 1500, "duration_s": 1980, "lengths": 60},
"laps": [{"index": 1, "interval": 1, "duration_s": 31.5, "strokes": 18, "stroke": "freestyle", "distance_m": 25}]
```
- `pool_length`, `pool_length_unit` — как в SDK; `pool_length_m` — длина в метрах (ярды × 0,9144).
- `distance_m`, `duration_s` в `swim` — итоги заплыва из SwimmingLog (могут отличаться от итогов тренировки).
- `laps[]`: `index` — номер с 1, `interval` — номер серии из SDK как есть, `duration_s`, `strokes` — число гребков,
  `stroke`: `freestyle`, `breaststroke`, `backstroke`, `butterfly`, `kickboard`, `mixed` (неизвестный стиль — без поля),
  `distance_m` — длина бассейна в метрах. Времени начала у отрезков SDK нет, поэтому `start`/`end` в `laps`
  необязательны (у Health Connect они есть).
- Отрезков может не быть совсем (бывает у части заплывов) — тогда есть только `swim`.

### Дедупликация с Health Connect (по origin)
- Телефон: пока SDK подключён и разрешение на тип выдано, записи Health Connect, у которых
  `dataOrigin` = Samsung Health (`com.sec.android.app.shealth`), не отправляются — их отдаёт SDK. Записи других
  приложений (встроенный трекер телефона, сторонние приложения) идут с `source: health_connect`. Если SDK
  недоступен, Health Connect отправляет всё, в том числе записи Samsung Health.
- ПК (страховка для старых данных): MCP не показывает записи `health_connect` с `origin_app` = Samsung Health,
  если в хранилище есть записи `samsung_sdk` того же `type`. Суммы за день (`steps`, `distance`,
  `active_calories_burned`) берутся из одного источника на день: `samsung_sdk`, если у него есть данные за этот день,
  иначе остальные источники. Хранилище ничего не удаляет — фильтр только при чтении.

### Учёт изменений (телефон, A-7, A-8)
- Первая синхронизация — за последние 30 дней (настраивается).
- Дальше SDK читается через `readChanges` с момента последней успешной синхронизации типа минус 10 минут
  (запас); суточные агрегаты перечитываются за последние 3 дня. Health Connect — по токену изменений на тип;
  истёкший токен → перечитать 30 дней. Повторно отправленные записи приёмник считает `duplicates`.
- Удаления в источнике передаются полем `deleted`, пропущенные удаления ловит сверка `present` (см. ниже).

## Удаления и сверка (добавлено после S3)
Записи, удалённые в Samsung Health или в приложении-источнике Health Connect, должны пропасть из MCP.
Пакет может нести два новых необязательных массива — вместе с `records` или в отдельном пакете (`records` пуст):
```json
"deleted": [ {"source": "samsung_sdk", "type": "exercise_session", "id": "<uid>"} ],
"present": [ {"source": "samsung_sdk", "type": "exercise_session",
              "from": "2026-11-02T21:00:00+03:00", "to": "2026-12-02T20:50:00+03:00",
              "ids": ["<uid>", "<uid>#2", "..."]} ]
```
- `deleted` — удаление по ключу `source` + `type` + `id`. Удаление `id` удаляет и сессии той же точки SDK
  (`id#2`, `id#3`…). Телефон берёт удаления из `readChanges` (ChangeType DELETE, `deleteDataUid`) и из
  Health Connect `getChanges` (DeletionChange, `recordId`). Идемпотентно: повтор или неизвестный ключ не ошибка.
- `present` — сверка: полный список `id` записей типа, которые есть в источнике, у которых `start` в окне
  [`from`, `to`). Записи этого `source` и `type` на ПК с `start` в окне, `id` которых нет в `ids` (точное
  совпадение: у точки SDK стало меньше сессий — лишняя `uid#2` удаляется), помечаются удалёнными. Телефон отправляет сверку, только если тип за окно прочитан полностью: без ошибок,
  без пропущенных точек и без упора в лимит. Записи Health Connect, которые телефон не отправляет (копии Samsung
  Health), в `ids` всё равно входят. Сверка делается для типов-записей, не для рядов и не для суточных записей `daily:`.
- Защита ПК: пустой `ids` при пяти и более записях в окне отклоняется (`errors[].code` = `reconcile_refused`) —
  скорее всего, чтение на телефоне было неполным.
- Лимиты: `deleted` — до 5000 элементов в пакете, `ids` — до 20 000 в одном элементе `present`, иначе 413.
- Ответ получает счётчики: `deleted` — сколько записей помечено удалёнными (по `deleted` и `present` вместе),
  из них `deleted_by_key` — по `deleted`, `deleted_by_present` — по сверке; `deleted_unknown` — сколько ключей из
  `deleted` не нашлось или уже было удалено; `present` — сколько элементов сверки применено, `present_refused` —
  сколько отклонено. Те же счётчики пишутся в журнал приёмника (`/v1/log`, шаг `receive`). Если в ответе на пакет
  с `deleted`/`present` поля `deleted` нет, телефон считает приёмник устаревшим (как при отсутствии `features`).

На ПК удаление мягкое: у записи ставится отметка времени удаления; её отрезки (таблица тренировок) и ряды с
`ref` = её `id` того же источника скрываются вместе с ней во всех инструментах MCP. Если запись с тем же ключом
придёт снова, отметка снимается (запись восстановлена). Окончательно удаляет только команда
`healthbridge purge-deleted` — сама она не запускается. Точки рядов без `ref` (пульс, SpO2, температура кожи)
по удалениям не скрываются.
