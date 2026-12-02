# Прогресс HealthBridge
Обновлено: 02.12.2026, сессия S0 «каркас» (обновил: Claude)

## Сейчас
S0 завершён. Следующие: S1 (android/) и S2 (pc/) — независимы.
Репозиторий: https://github.com/MaximilianDeLesion/HealthBridge (публичный, ветка main).

## Сделано
- [x] 02.12  ТЗ сохранено в docs/TZ.md; написаны CLAUDE.md, PLAN.md, PROTOCOL.md, README, LICENSE (MIT) (коммит aaa71df)
- [x] 02.12  Публичный репозиторий создан, открывается без входа (проверено: curl → 200)
- [x] 02.12  S1: android/ — приложение «Каталог данных» (Health Connect: 36 типов, фон, история; Samsung Health: версия,
  годность для Data SDK ≥ 6.30.2; «Скопировать отчёт каталога» без значений) + workflow android.yml.
  CI зелёный, APK-артефакт: https://github.com/MaximilianDeLesion/HealthBridge/actions/runs/46819985243
  (тесты отчёта: `testDebugUnitTest` в CI; на телефоне НЕ проверено)

## Дальше (по порядку)
1. S2: ПК-часть по docs/PLAN.md (раздел S2) и docs/PROTOCOL.md — её Claude может проверить сам целиком.
2. S1 (ждёт пользователя): поставить APK на Fold 8 по README «Этап 0», прислать отчёт каталога →
   записать решение: нужен ли SDK и импорт архива, приоритетные категории.

## Открытые вопросы
- Название (пока HealthBridge). У кого: пользователь.
- Локальной сборки Android пока нет: JDK 17 есть, Android SDK нет; APK собирается в CI. AGP отказывается
  собирать из пути с кириллицей («Мой диск») — для локальной сборки нужен ASCII-путь (subst) или android.overridePathCheck.
- S1: проверка самого Samsung Health Data SDK требует AAR с сайта Samsung (условия лицензии) — решаем по отчёту. У кого: пользователь.

## Нельзя забыть
- Папка на Google Диске: build/ и .venv — вне её (см. CLAUDE.md).
- Никаких данных здоровья, ключей, сертификатов в git.
- «Проверено на телефоне» ставит только пользователь.

## Журнал
- 02.12  S0: каркас репозитория, протокол v1, план этапов.
- 02.12  S1: каталог данных Android, APK в CI (AGP 9.5.3, Gradle 9.9.3, compileSdk 37.2, HC connect-client 1.1.0).
