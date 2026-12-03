#!/bin/sh
# HealthBridge: установка или обновление серверной части на Linux (Debian/Ubuntu, systemd). Повторный запуск безопасен.
#
#   sudo sh deploy/install.sh --public-url https://hb.<ip-через-дефисы>.sslip.io [--repo URL] [--branch main]
#
# Что делает: пользователь healthbridge (данные в /var/lib/healthbridge, 0700), uv и Python в /opt/healthbridge,
# клон/обновление репозитория в /opt/healthbridge/src, окружение /opt/healthbridge/venv, config.json (режим server),
# обёртка /usr/local/bin/healthbridge, юниты systemd (приёмник, mcp-http, ежесуточная копия базы).
# Чего не делает: Caddy и firewall (ufw) — по месту, см. docs/SERVER.md и deploy/Caddyfile.example.
set -eu

PUBLIC_URL=""
REPO="https://github.com/MaximilianDeLesion/HealthBridge.git"
BRANCH="main"
BASE=/opt/healthbridge
DATA=/var/lib/healthbridge

while [ $# -gt 0 ]; do
    case "$1" in
        --public-url) PUBLIC_URL="$2"; shift 2 ;;
        --repo) REPO="$2"; shift 2 ;;
        --branch) BRANCH="$2"; shift 2 ;;
        -h|--help) sed -n '2,10p' "$0"; exit 0 ;;
        *) echo "unknown argument: $1" >&2; exit 2 ;;
    esac
done

[ "$(id -u)" -eq 0 ] || { echo "run as root (sudo)" >&2; exit 1; }
command -v systemctl >/dev/null || { echo "systemd is required" >&2; exit 1; }
command -v git >/dev/null || { apt-get update -q && apt-get install -y -q git; }
command -v curl >/dev/null || { apt-get update -q && apt-get install -y -q curl; }

# 1. Пользователь и папка данных
if ! id healthbridge >/dev/null 2>&1; then
    useradd --system --home-dir "$DATA" --shell /usr/sbin/nologin --user-group healthbridge
fi
install -d -m 0700 -o healthbridge -g healthbridge "$DATA"

# 2. uv (в /usr/local/bin) и Python 3.11+ (в /opt/healthbridge/python)
if ! command -v uv >/dev/null; then
    curl -LsSf https://astral.sh/uv/install.sh | env UV_INSTALL_DIR=/usr/local/bin UV_NO_MODIFY_PATH=1 sh
fi
install -d -m 0755 "$BASE"
export UV_PYTHON_INSTALL_DIR="$BASE/python"
export UV_PROJECT_ENVIRONMENT="$BASE/venv"
export UV_CACHE_DIR="$BASE/.uv-cache"

# 3. Код
if [ -d "$BASE/src/.git" ]; then
    git -C "$BASE/src" fetch -q origin "$BRANCH"
    git -C "$BASE/src" checkout -q "$BRANCH"
    git -C "$BASE/src" reset -q --hard "origin/$BRANCH"
else
    git clone -q --branch "$BRANCH" "$REPO" "$BASE/src"
fi
uv sync --locked --no-dev --project "$BASE/src/pc" -q
chmod -R go-w "$BASE"

# 4. Настройки (не перезаписываются, если уже есть)
CFG="$DATA/config.json"
if [ ! -f "$CFG" ]; then
    [ -n "$PUBLIC_URL" ] || { echo "first install: pass --public-url https://hb.<ip>.sslip.io" >&2; exit 2; }
    umask 077
    printf '{\n  "mode": "server",\n  "public_url": "%s",\n  "name": "HealthBridge"\n}\n' "$PUBLIC_URL" > "$CFG"
    chown healthbridge:healthbridge "$CFG"
    umask 022
elif [ -n "$PUBLIC_URL" ]; then
    echo "config.json already exists, public_url left as is: $CFG"
fi

# 5. Обёртка: команды от имени healthbridge с нужной папкой данных
cat > /usr/local/bin/healthbridge <<EOF
#!/bin/sh
# HealthBridge CLI as the healthbridge user (pair, devices, set-owner-password, mcp-tokens, import-db ...)
if [ "\$(id -un)" = healthbridge ]; then
    exec env HEALTHBRIDGE_HOME=$DATA $BASE/venv/bin/healthbridge "\$@"
fi
exec sudo -u healthbridge env HEALTHBRIDGE_HOME=$DATA $BASE/venv/bin/healthbridge "\$@"
EOF
chmod 0755 /usr/local/bin/healthbridge

# 6. systemd
chmod 0755 "$BASE/src/deploy/backup.sh"
for unit in healthbridge-receiver.service healthbridge-mcp-http.service healthbridge-backup.service \
            healthbridge-backup.timer; do
    install -m 0644 "$BASE/src/deploy/systemd/$unit" "/etc/systemd/system/$unit"
done
systemctl daemon-reload
systemctl enable -q healthbridge-receiver.service healthbridge-mcp-http.service healthbridge-backup.timer
systemctl restart healthbridge-receiver.service healthbridge-mcp-http.service
systemctl start healthbridge-backup.timer

echo
echo "HealthBridge $(sudo -u healthbridge "$BASE/venv/bin/healthbridge" --version) установлен."
systemctl --no-pager --lines=0 status healthbridge-receiver.service healthbridge-mcp-http.service | grep -E 'Active|●' || true
cat <<'EOF'

Дальше (docs/SERVER.md):
  1. Caddy: прокси для hb.<ip>.sslip.io по deploy/Caddyfile.example; firewall: открыть 22, 80, 443.
  2. sudo healthbridge set-owner-password      — пароль для входа Claude
  3. sudo healthbridge pair                    — QR-код для телефона (Подключение → Сервер)
  4. В Claude: Настройки → Коннекторы → свой коннектор https://hb.<ip>.sslip.io/mcp
EOF
