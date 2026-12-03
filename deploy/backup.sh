#!/bin/sh
# HealthBridge: ежесуточная копия баз (запускает healthbridge-backup.timer от пользователя healthbridge).
# Копия делается через sqlite3 backup API — согласованная, приёмник останавливать не нужно.
# Хранятся последние KEEP копий в $HEALTHBRIDGE_HOME/backups (0700). Значений здоровья в выводе нет.
set -eu

HOME_DIR="${HEALTHBRIDGE_HOME:-/var/lib/healthbridge}"
PY="${HEALTHBRIDGE_PYTHON:-/opt/healthbridge/venv/bin/python}"
KEEP="${KEEP:-14}"
DEST="$HOME_DIR/backups"
STAMP="$(date +%Y%m%d-%H%M%S)"

umask 077
mkdir -p "$DEST"
chmod 700 "$DEST"

for name in healthbridge.db mcp_oauth.db; do
    src="$HOME_DIR/$name"
    [ -f "$src" ] || continue
    out="$DEST/${name%.db}-$STAMP.db"
    "$PY" - "$src" "$out" <<'PYEOF'
import sqlite3, sys
src = sqlite3.connect(f"file:{sys.argv[1]}?mode=ro", uri=True, timeout=30)
dst = sqlite3.connect(sys.argv[2])
with dst:
    src.backup(dst)
ok = dst.execute("PRAGMA integrity_check").fetchone()[0]
dst.close(); src.close()
if ok != "ok":
    sys.exit(f"integrity_check failed: {ok}")
PYEOF
    gzip -f "$out"
    echo "backup ok: $(basename "$out").gz"
    # оставить последние KEEP копий этой базы
    ls -1t "$DEST/${name%.db}-"*.db.gz 2>/dev/null | tail -n +"$((KEEP + 1))" | while read -r old; do
        rm -f -- "$old"
    done
done
