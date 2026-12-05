# HealthBridge на сервере (VPS)

Телефон отправляет данные на сервер в интернете из любой сети, Claude читает их через удалённый MCP-коннектор
(веб, мобильное приложение, Desktop, облачные задачи), а сервисы на самом сервере (например, Telegram-бот) берут
данные локально. ПК дома остаётся запасным вариантом: на телефоне выбирается «Сервер» или «ПК дома».
Контракт — `docs/PROTOCOL.md`, раздел «Сервер на VPS». Здесь адрес сервера — `<host>` (например,
`hb.<ip-через-дефисы>.sslip.io`); реальный IP и имя в репозиторий не пишем.

## Схема
```
телефон ──HTTPS──┐                       ┌─► 127.0.0.1:8765  healthbridge receiver   (/v1/*)
                 ├─► Caddy :443 <host> ──┤
Claude ───HTTPS──┘   (Let's Encrypt)     └─► 127.0.0.1:8766  healthbridge mcp-http   (/mcp, OAuth, /login)
Telegram-бот (на том же VPS) ── stdio ──► healthbridge mcp   (без сети и OAuth)
                                     все трое читают /var/lib/healthbridge/healthbridge.db
```
- Наружу открыты только 22, 80 (выпуск сертификата) и 443. Приёмник и MCP слушают только `127.0.0.1`, говорят
  обычным HTTP — TLS снимает Caddy.
- Режим `server` (`config.json`: `"mode": "server"`): нет проверки локальной сети, mDNS, трея и самоподписанного
  сертификата; телефон проверяет сертификат сервера системой Android. Ограничения: сопряжение — 5 попыток в минуту
  с адреса и 20 в час всего; 10 неверных токенов за 10 минут — адрес получает 429 на 10 минут.

## Файлы
| Где | Что |
|---|---|
| `/opt/healthbridge/src` | клон репозитория (владелец root) |
| `/opt/healthbridge/venv`, `/opt/healthbridge/python` | окружение и Python от uv |
| `/var/lib/healthbridge` (0700, пользователь `healthbridge`) | `config.json`, `healthbridge.db`, `mcp_oauth.db`, `logs/`, `backups/` |
| `/usr/local/bin/healthbridge` | обёртка: команды от имени `healthbridge` с нужной папкой данных |
| `/etc/systemd/system/healthbridge-*.{service,timer}` | приёмник, mcp-http, ежесуточная копия базы (из `deploy/systemd/`) |

`config.json` на сервере:
```json
{ "mode": "server", "public_url": "https://<host>", "name": "HealthBridge" }
```
Необязательно: `"port"` (приёмник, 8765), `"mcp_http": {"port": 8766, "allowed_redirect_uris": [...]}`,
`"mcp": {"allowed_types": [...], "denied_types": [...], "max_items": 200}` — как на ПК.

## Установка
1. DNS-имя: бесплатное `hb.<ip-через-дефисы>.sslip.io` ничего настраивать не требует (sslip.io отвечает IP из имени).
2. Код и службы (Debian/Ubuntu, от root):
   ```sh
   git clone https://github.com/MaximilianDeLesion/HealthBridge.git /tmp/hb && \
   sudo sh /tmp/hb/deploy/install.sh --public-url https://<host>
   ```
   Скрипт создаёт пользователя `healthbridge`, ставит uv и Python, окружение, `config.json`, юниты и запускает
   `healthbridge-receiver`, `healthbridge-mcp-http`, `healthbridge-backup.timer`. Повторный запуск — обновление.
3. Caddy: `apt install caddy`. Блок `hb.…` из `deploy/Caddyfile.example` держите отдельным файлом
   (например, `/etc/caddy/healthbridge.caddy`) и подключите его строкой `import /etc/caddy/healthbridge.caddy`
   в `/etc/caddy/Caddyfile`: так он не смешивается с чужими блоками (например, бота на корневом имени) и обновляется
   заменой одного файла. `caddy validate --config /etc/caddy/Caddyfile`, затем `systemctl reload caddy`.
   - Если 80/443 занимает другой веб-прокси — перенесите туда те же маршруты.
   - Если 443 занят не веб-сервером, а, например, VPN с Reality: он не умеет передавать чужие соединения по SNI.
     Тогда на 443 ставится SNI-распределитель (haproxy или nginx `stream` с `ssl_preread`): соединения с SNI `<host>`
     идут в Caddy на внутренний порт, остальные — в VPN. Передавайте адрес клиента через proxy protocol
     (haproxy `send-proxy-v2` / nginx `proxy_protocol on;`) и включите его приём в Caddy
     (`servers { listener_wrappers { proxy_protocol { allow 127.0.0.1/32 } tls } }`) и в VPN, если он это умеет;
     иначе лимиты входа и журнал увидят 127.0.0.1 вместо адреса клиента. Порт 80 оставьте Caddy для выпуска
     сертификата Let's Encrypt.
4. Firewall: `ufw allow 22,80,443/tcp && ufw enable` (сначала убедитесь, что SSH-порт разрешён).
5. Пароль владельца (для входа Claude): `sudo healthbridge set-owner-password` (не короче 10 символов;
   смена пароля отзывает все токены).
6. Проверка снаружи: `curl https://<host>/v1/hello` → `"mode":"server"`;
   `curl -i https://<host>/mcp` → `401` с `WWW-Authenticate`.

## Телефон
`sudo healthbridge pair` печатает в терминале (SSH) QR-код `healthbridge://pair?u=https%3A%2F%2F<host>&k=…&m=server`
и ключ (8 символов, 5 минут, один раз). На телефоне: Настройки → «Подключение» → «Сервер» → сканировать QR
(или ввести `https://<host>` и ключ). Список устройств — `sudo healthbridge devices`, отзыв — `sudo healthbridge revoke <id>`.

## Claude (удалённый MCP)
Claude → Настройки → Коннекторы → «Добавить свой коннектор» → адрес `https://<host>/mcp`. Claude сам
регистрируется (динамическая регистрация клиента) и открывает страницу входа HealthBridge — введите пароль
владельца, затем «Разрешить доступ». Коннектор появляется в Claude на всех устройствах этого аккаунта.
- Redirect принимается только на `https://claude.ai/api/mcp/auth_callback`, `https://claude.com/api/mcp/auth_callback`
  и `http://localhost:<порт>/…` (Claude Code). Другие — `mcp_http.allowed_redirect_uris` в `config.json`.
- Токены: access — 1 час, refresh — 30 дней (при обновлении меняется), в базе только хэши.
  `sudo healthbridge mcp-tokens` — клиенты и число действующих токенов; `--revoke-all` — отозвать все.
- Неверный пароль: 5 попыток за 10 минут с адреса и 20 в час всего, дальше 429.
- Каждый вызов инструмента — строка журнала `step=mcp, code=mcp_call, tool=<имя> client=<клиент>` (без аргументов
  и ответов); время последнего вызова видно телефону в `/v1/status`.

## Telegram-бот на том же сервере
Бот берёт данные локально, без сети и OAuth — тем же MCP по stdio: запускает процесс
`/usr/local/bin/healthbridge mcp` и говорит с ним по MCP (stdin/stdout). Папка данных закрыта (0700), поэтому
процесс должен работать от `healthbridge`: правило sudoers для пользователя бота, только на эту команду —
```
# /etc/sudoers.d/healthbridge-bot   (visudo -f …)
<bot-user> ALL=(healthbridge) NOPASSWD: /usr/local/bin/healthbridge mcp
```
и запуск `sudo -n -u healthbridge /usr/local/bin/healthbridge mcp` (обёртка сама подставляет папку данных).
MCP только читает; лимиты и `mcp.allowed_types` — те же.

Если бот работает как пользовательская служба (`systemctl --user`), без входа пользователя в систему она
не запустится и остановится после выхода из SSH. Включите для пользователя бота
`sudo loginctl enable-linger <bot-user>`: тогда его службы стартуют при загрузке сервера и работают постоянно.

## Перенос истории с ПК
Телефон после переключения на сервер пришлёт последние 30 дней; более старую историю переносит копия базы ПК.
1. На ПК закройте приёмник (иконка в трее → «Выход») и сделайте согласованную копию базы через sqlite backup API —
   простое копирование файла может захватить незаписанные изменения (WAL) не полностью. В PowerShell:
   ```powershell
   & "$env:LOCALAPPDATA\HealthBridge\venv\Scripts\python.exe" -c "import sqlite3,os; h=os.path.join(os.environ['USERPROFILE'],'HealthBridge'); s=sqlite3.connect(os.path.join(h,'healthbridge.db')); d=sqlite3.connect(os.path.join(h,'pc-export.db')); s.backup(d); print(d.execute('PRAGMA integrity_check').fetchone()[0]); d.close(); s.close()"
   ```
   Должно напечатать `ok`; копия — `%USERPROFILE%\HealthBridge\pc-export.db`.
2. На сервер — в свою домашнюю папку, а не в `/tmp`, где файл видят все пользователи:
   `scp "$env:USERPROFILE\HealthBridge\pc-export.db" <user>@<сервер>:pc-import.db`, затем на сервере
   `sudo install -o healthbridge -m 0600 ~/pc-import.db /var/lib/healthbridge/pc-import.db && rm ~/pc-import.db`.
3. `sudo healthbridge import-db /var/lib/healthbridge/pc-import.db --dry-run` — посчитать, затем без `--dry-run`.
   Повтор безопасен: записи сверяются по ключу (источник, тип, id), новее — обновляются, остальные не трогаются;
   устройства, ключи сопряжения и журнал ПК не переносятся. Потом файл можно удалить.
4. Архив Samsung Health («Загрузить личные данные») можно импортировать и на сервере: `sudo healthbridge import-export <папка или zip>`.

## Резервные копии и обновление
- `healthbridge-backup.timer` раз в сутки (около 04:30) делает согласованные копии `healthbridge.db` и `mcp_oauth.db`
  (sqlite backup API + `integrity_check`) в `/var/lib/healthbridge/backups/`, хранит 14 последних. Вручную:
  `sudo systemctl start healthbridge-backup.service`. Восстановление: остановить обе службы, распаковать копию
  (`gunzip`) на место `healthbridge.db`, `chown healthbridge`, запустить службы.
- Обновление: `sudo sh /opt/healthbridge/src/deploy/install.sh` (подтянет `main`, `uv sync`, перезапустит службы).
- Журналы: `journalctl -u healthbridge-receiver -u healthbridge-mcp-http`, файлы `/var/lib/healthbridge/logs/`.
  В журналах — коды, счётчики, id, имена инструментов; значений здоровья нет.

## Проверка без сервера (на ПК)
```powershell
$env:HEALTHBRIDGE_HOME = "$env:TEMP\hb-server-test"
New-Item -ItemType Directory -Force $env:HEALTHBRIDGE_HOME | Out-Null
'{"mode":"server","public_url":"http://127.0.0.1:8766"}' | Set-Content "$env:HEALTHBRIDGE_HOME\config.json"
"test-password-123" | uv run healthbridge set-owner-password --stdin
uv run healthbridge receiver    # и в другом окне: uv run healthbridge mcp-http
```
Полный OAuth-поток за тестовым прокси (регистрация → вход → токен → `sync_status` → refresh → отзыв) проверяет
`pc/tests/test_s10.py`.
