"""Command line: healthbridge receiver | tray | mcp | pair | devices | revoke | purge-deleted | import-export |
install-claude."""

from __future__ import annotations

import argparse
import json
import sys
import time
from urllib.parse import quote

from healthbridge import __version__, auth, netutil, tls
from healthbridge.config import ensure_home, load_settings
from healthbridge.db import connect_rw


def _utf8_stdout() -> None:
    for s in (sys.stdout, sys.stderr):
        try:
            s.reconfigure(encoding="utf-8")
        except (AttributeError, ValueError):
            pass


def cmd_receiver(args) -> int:
    from healthbridge import receiver

    return receiver.run(load_settings(), args.host, args.port)


def cmd_tray(args) -> int:
    from healthbridge import tray

    return tray.run(load_settings())


def cmd_mcp(args) -> int:
    from healthbridge import mcp_server

    return mcp_server.main()


def pair_uri(host: str, port: int, fp: str, key: str, name: str) -> str:
    return f"healthbridge://pair?h={host}&p={port}&fp={fp}&k={key}&n={quote(name, safe='')}"


def cmd_pair(args) -> int:
    import segno

    settings = load_settings()
    ensure_home(settings.home)
    fp = tls.ensure(settings.tls_dir, settings.name, netutil.lan_ipv4s())
    host = args.host or netutil.primary_lan_ip() or "127.0.0.1"
    port = args.port or settings.port
    conn = connect_rw(settings.db_path)
    key = auth.new_pair_key(conn)
    uri = pair_uri(host, port, fp, key, settings.name)
    if args.json:
        print(json.dumps({"uri": uri, "host": host, "port": port, "fp": fp, "pair_key": key}))
        return 0
    if args.window:
        from healthbridge import pairwin

        def paired_device() -> str | None:
            device_id = auth.pair_key_used(conn, key)
            if not device_id:
                return None
            row = conn.execute("SELECT name FROM devices WHERE device_id=?", (device_id,)).fetchone()
            return (row["name"] if row else None) or device_id

        return pairwin.show(uri, host, port, fp, key, settings.name, paired_device)
    if not args.no_qr:
        segno.make(uri, error="m").terminal(compact=True)
    print(f"Адрес:     {host}:{port}")
    print(f"Ключ:      {key}   (действует 5 минут, один раз)")
    print(f"Отпечаток: {' '.join(fp[i:i + 4] for i in range(0, 64, 4))}")
    print("Сверьте отпечаток с тем, что показывает телефон. Приёмник (healthbridge receiver) должен быть запущен.")
    if args.no_wait:
        return 0
    print("Жду сопряжения... (Ctrl+C — выйти)")
    deadline = time.time() + 5 * 60
    try:
        while time.time() < deadline:
            device_id = auth.pair_key_used(conn, key)
            if device_id:
                row = conn.execute("SELECT name FROM devices WHERE device_id=?", (device_id,)).fetchone()
                print(f"Сопряжено: {row['name'] if row else '?'} ({device_id})")
                return 0
            time.sleep(1)
    except KeyboardInterrupt:
        return 130
    print("Ключ истёк. Запустите healthbridge pair ещё раз.")
    return 1


def cmd_devices(args) -> int:
    conn = connect_rw(load_settings().db_path)
    devices = auth.list_devices(conn)
    if not devices:
        print("Сопряжённых устройств нет.")
    for d in devices:
        state = f"отозвано {d['revoked_at']}" if d["revoked_at"] else "активно"
        print(f"{d['device_id']}  {d['name'] or '-'}  сопряжено {d['paired_at']}  "
              f"последний обмен {d['last_seen_at'] or '-'}  {state}")
    return 0


def cmd_revoke(args) -> int:
    if not args.device_id and not args.all:
        print("Укажите device_id (см. healthbridge devices) или --all", file=sys.stderr)
        return 2
    conn = connect_rw(load_settings().db_path)
    n = auth.revoke(conn, None if args.all else args.device_id, purge=args.purge)
    if n == 0:
        print("Устройство не найдено.", file=sys.stderr)
        return 1
    print(f"Отозвано устройств: {n}" + (" (данные удалены)" if args.purge else ""))
    return 0


def cmd_purge_deleted(args) -> int:
    from healthbridge.ingest import deleted_summary, purge_deleted
    from healthbridge.timeutil import now_ms

    conn = connect_rw(load_settings().db_path)
    before = now_ms() - int(args.older_than) * 86_400_000
    summary = deleted_summary(conn, before)
    n = sum(summary["records"].values())
    if not n and not summary["points"]:
        print("Удалённых записей нет — очищать нечего.")
        return 0
    print("Записи, удалённые в источнике" + (f" более {args.older_than} дн. назад" if args.older_than else "")
          + " (сейчас скрыты от MCP):")
    for t, c in summary["records"].items():
        print(f"  {t}: {c}")
    print(f"  точек рядов: {summary['points']}")
    if args.dry_run:
        print("--dry-run: ничего не удалено.")
        return 0
    if not args.yes:
        try:
            answer = input("Удалить их из хранилища безвозвратно? [y/N] ").strip().lower()
        except EOFError:
            answer = ""
        if answer not in ("y", "yes", "д", "да"):
            print("Отменено.")
            return 1
    purge_deleted(conn, before)
    print(f"Удалено записей: {n}, точек рядов: {summary['points']}.")
    return 0


def cmd_import_export(args) -> int:
    from pathlib import Path

    from healthbridge import export_import as ei

    path = Path(args.path).expanduser()
    try:
        if args.list:
            info = ei.survey(path)
            if args.json:
                print(json.dumps(info, ensure_ascii=False))
                return 0
            print(f"Архив: {path} (папка выгрузки: {info['root']})")
            if info["other_exports"]:
                print(f"В папке ещё выгрузок: {info['other_exports']} — взята самая новая.")
            for s in info["streams"]:
                mark = "импорт" if s["imported"] else "  —   "
                print(f"[{mark}] {s['stream']}  строк: {s['rows']}")
                print(f"           колонки: {', '.join(s['columns'])}")
            return 0
        settings = load_settings()
        ensure_home(settings.home)
        conn = connect_rw(settings.db_path)
        print(f"Импорт архива {path}" + (" — пробный прогон, ничего не сохраняется" if args.dry_run else ""))
        res = ei.run_import(conn, path, dry_run=args.dry_run, progress=lambda s: print(f"  готово: {s}"))
    except ei.ExportError as exc:
        print(str(exc), file=sys.stderr)
        return 1
    if args.json:
        print(json.dumps(res, ensure_ascii=False))
        return 0
    if res["other_exports"]:
        print(f"В папке ещё выгрузок: {res['other_exports']} — взята самая новая ({res['root']}).")
    print("Итог по типам (новые или изменённые / уже были / отклонены):")
    for t, c in res["by_type"].items():
        print(f"  {t}: {c['accepted']} / {c['duplicates']} / {c['rejected']}")
    for t in res["missing"]:
        print(f"  {ei.KEY_TYPES[t]} ({t}): в архиве нет")
    if res["streams_skipped"]:
        print(f"Не импортируются (другие потоки): {len(res['streams_skipped'])}; список — с ключом --list.")
    for e in res["errors"][:5]:
        print(f"  ошибка: {e.get('key')}: {e.get('message')}")
    tc = res.get("time_check") or {}
    for t, c in tc.items():
        state = "время совпадает" if c["same_start"] == c["matched"] else "ВРЕМЯ РАСХОДИТСЯ — сообщите разработчику"
        print(f"Сверка с SDK, {t}: общих записей {c['matched']}, с тем же началом {c['same_start']} — {state}")
    if not args.dry_run:
        print("Готово. Перезапускать ничего не нужно: Claude Desktop увидит новые данные при следующем вопросе.")
    return 0


def cmd_install_claude(args) -> int:
    from healthbridge import install_claude as ic

    settings = load_settings()
    entry = ic.server_entry(settings.home, args.python)
    paths = [ic.Path(p) for p in args.config] if args.config else ic.candidate_configs()
    if not paths:
        print("Не найден путь к конфигурации Claude Desktop; укажите --config.", file=sys.stderr)
        return 1
    print(ic.WARNING_RU)
    print("Будет добавлен сервер:")
    print(json.dumps({ic.SERVER_KEY: entry}, ensure_ascii=False, indent=2))
    print("В файлы:\n  " + "\n  ".join(str(p) for p in paths))
    if args.dry_run:
        for p in paths:
            ic.install(p, entry, dry_run=True)
        print("--dry-run: ничего не изменено.")
        return 0
    if not args.yes:
        if input("Продолжить? [y/N] ").strip().lower() not in ("y", "yes", "д", "да"):
            print("Отменено.")
            return 1
    for p in paths:
        backup, _ = ic.install(p, entry)
        print(f"Обновлён {p}" + (f"; резервная копия: {backup}" if backup else " (создан)"))
    print("Перезапустите Claude Desktop (полностью, через значок в трее), чтобы он увидел сервер healthbridge.")
    return 0


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="healthbridge", description="HealthBridge: приёмник данных телефона и MCP-сервер")
    p.add_argument("--version", action="version", version=__version__)
    sub = p.add_subparsers(dest="cmd", required=True)

    r = sub.add_parser("receiver", help="запустить HTTPS-приёмник")
    r.add_argument("--host", help="адрес для прослушивания (по умолчанию из config.json, 0.0.0.0)")
    r.add_argument("--port", type=int)
    r.set_defaults(fn=cmd_receiver)

    t = sub.add_parser("tray", help="приёмник с иконкой в трее (автозапуск при входе в Windows)")
    t.set_defaults(fn=cmd_tray)

    m = sub.add_parser("mcp", help="MCP-сервер по stdio (запускает Claude Desktop)")
    m.set_defaults(fn=cmd_mcp)

    pa = sub.add_parser("pair", help="показать QR-код и одноразовый ключ сопряжения")
    pa.add_argument("--host", help="адрес ПК для телефона (по умолчанию — LAN-адрес)")
    pa.add_argument("--port", type=int)
    pa.add_argument("--no-wait", action="store_true", help="не ждать сопряжения")
    pa.add_argument("--no-qr", action="store_true", help="не рисовать QR-код")
    pa.add_argument("--window", action="store_true", help="показать QR-код в окне (пункт «Сопрячь» в трее)")
    pa.add_argument("--json", action="store_true", help="вывести данные сопряжения JSON-строкой (для имитатора)")
    pa.set_defaults(fn=cmd_pair)

    d = sub.add_parser("devices", help="список сопряжённых устройств")
    d.set_defaults(fn=cmd_devices)

    rv = sub.add_parser("revoke", help="отозвать устройство")
    rv.add_argument("device_id", nargs="?")
    rv.add_argument("--all", action="store_true", help="отозвать все устройства")
    rv.add_argument("--purge", action="store_true", help="удалить и данные, присланные устройством")
    rv.set_defaults(fn=cmd_revoke)

    pd = sub.add_parser("purge-deleted", help="окончательно удалить записи, удалённые в источнике (сейчас скрыты)")
    pd.add_argument("--older-than", type=int, default=0, metavar="DAYS",
                    help="только удалённые больше DAYS дней назад (по умолчанию все)")
    pd.add_argument("--dry-run", action="store_true", help="показать, что будет удалено, ничего не менять")
    pd.add_argument("--yes", "-y", action="store_true", help="не спрашивать подтверждение")
    pd.set_defaults(fn=cmd_purge_deleted)

    ie = sub.add_parser("import-export",
                        help="импортировать архив Samsung Health «Загрузить личные данные» (папка или zip)")
    ie.add_argument("path", help="папка выгрузки samsunghealth_..., папка над ней или zip")
    ie.add_argument("--list", action="store_true", help="только показать потоки архива (без значений), не импортировать")
    ie.add_argument("--dry-run", action="store_true", help="разобрать и посчитать, ничего не сохранять")
    ie.add_argument("--json", action="store_true", help="вывести итог JSON-строкой")
    ie.set_defaults(fn=cmd_import_export)

    ic = sub.add_parser("install-claude", help="прописать MCP-сервер в конфигурацию Claude Desktop")
    ic.add_argument("--yes", "-y", action="store_true", help="не спрашивать подтверждение")
    ic.add_argument("--dry-run", action="store_true", help="показать изменения, ничего не менять")
    ic.add_argument("--config", action="append", help="путь к claude_desktop_config.json (можно несколько)")
    ic.add_argument("--python", help="интерпретатор для запуска сервера (по умолчанию текущий)")
    ic.set_defaults(fn=cmd_install_claude)
    return p


def main(argv: list[str] | None = None) -> int:
    _utf8_stdout()
    args = build_parser().parse_args(argv)
    return int(args.fn(args) or 0)
