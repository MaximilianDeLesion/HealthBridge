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
Ответ 200: `{"proto": 1, "server": "healthbridge", "version": "0.1.0", "name": "DESKTOP-X", "paired": false}`
(`paired` = true, если запрос пришёл с действующим токеном).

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
с полями `start`, `end` и значениями с единицами в именах (`distance_m`, `duration_s`, `stroke`...).
Приёмник раскладывает их в таблицу `workouts`.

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

### `GET /v1/status`
Ответ 200: `{"receiver": "ok", "last_receive_at": "...|null", "last_mcp_call_at": "...|null",
"counts": {"exercise_session": 42, "heart_rate": 18000}, "db_records": 1234}`.

### `GET /v1/log?since=<ISO или id>`
Ответ 200: `{"entries": [{"id": 1, "at": "...", "step": "receive", "level": "info", "code": "batch_ok",
"message": "accepted=120 duplicates=3", "batch_id": "uuid"}]}` — без значений здоровья.

## Правила формата
- Ключ записи: `source` + `type` + `id`. Повторная запись с тем же ключом обновляет существующую.
  Ключ точки ряда: `source` + `type` + `time` (+ `ref`, если есть).
- Единицы — в именах полей: `distance_m`, `duration_s`, `avg_hr_bpm`, `max_hr_bpm`, `energy_kcal`,
  `weight_kg`, `temp_c`, `spo2_pct`, `pace_s_per_100m`.
- Тип, неизвестный приёмнику, сохраняется как есть. `raw` — исходные поля источника.
- Пакет: не больше 500 записей (настраивается); ряды отправляются отдельными пакетами (`records` пуст),
  не больше 20 000 точек на пакет.
- Новые поля всегда необязательные; приёмник игнорирует незнакомые поля.
- Значения `source`: `health_connect`, `samsung_sdk`, `samsung_export`.

## Ошибки
Тело ошибки: `{"error": "<code>", "message": "<текст на английском>"}`.

| HTTP | `error` | Когда |
|---|---|---|
| 401 | `unauthorized` | нет токена, токен неверен или устройство отозвано |
| 403 | `forbidden_network`, `pair_key_invalid` | клиент не из локальной сети; ключ сопряжения неверен |
| 409 | `proto_mismatch` | несовместимая версия протокола |
| 413 | `batch_too_large` | превышен лимит записей/точек/размера |
| 415 | `unsupported_encoding` | не JSON или неизвестный `Content-Encoding` |
| 422 | `schema` | пакет не проходит схему; при ошибках отдельных записей — 200 с `rejected` и `errors` |
| 5xx | `internal` | внутренняя ошибка приёмника |
