# Как выпускается релиз

Релиз собирает `.github/workflows/release.yml` по тегу `v*`: APK **без** Samsung Health Data SDK, пакет ПК-части
(`healthbridge-pc-<версия>.zip`, wheel, sdist), контрольные суммы и GitHub Release с заметками на русском.

## Один раз: ключ подписи APK
Чтобы каждая версия APK ставилась поверх предыдущей, подпись должна быть всегда одна и та же. Ключ создаёте вы, он не попадает в git:
```powershell
powershell -ExecutionPolicy Bypass -File android\tools\new-release-key.ps1 -SetGitHubSecrets
```
Скрипт создаёт `%USERPROFILE%\HealthBridge-release-key\` (keystore и пароль) и записывает секреты репозитория
`HB_KEYSTORE_BASE64`, `HB_KEYSTORE_PASSWORD`, `HB_KEY_ALIAS`, `HB_KEY_PASSWORD`. **Сделайте копию этой папки в надёжном месте**:
потеряете ключ — новые релизы придётся ставить, удалив старый. Без `-SetGitHubSecrets` секреты не записываются.
Без секретов release.yml подписывает APK временным отладочным ключом и пишет об этом в заметках: такие релизы поверх друг друга не ставятся.

## Каждый релиз
1. Поднимите версию: `android/app/build.gradle.kts` (`versionName`, `versionCode`), `pc/pyproject.toml`, `pc/src/healthbridge/__init__.py`,
   `uv lock` в `pc/`. Версии Android и ПК должны совпадать, иначе workflow остановится.
2. Напишите заметки: `docs/release-notes/v<версия>.md`.
3. Проверьте без публикации: Actions → release → Run workflow (workflow_dispatch). Релиз не создаётся, файлы — в артефактах запуска.
4. Тег: `git tag v1.0.0` и `git push origin v1.0.0`. Тег должен совпадать с версией в коде.

APK с SDK в релиз класть нельзя (условия Samsung): workflow собирает с `-PnoSamsungSdk` и проверяет, что классов SDK в APK нет.
