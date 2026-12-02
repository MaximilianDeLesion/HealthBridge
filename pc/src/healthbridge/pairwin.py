"""Pairing window with the QR code (tray menu «Сопрячь», `healthbridge pair --window`). Tkinter, stdlib only."""

from __future__ import annotations

import base64
import time
from typing import Callable

import segno

from healthbridge.auth import PAIR_KEY_TTL_MS


def qr_png_base64(uri: str, scale: int = 7) -> str:
    data_uri = segno.make(uri, error="m").png_data_uri(scale=scale, border=3)
    return data_uri.split(",", 1)[1]


def group_fp(fp: str) -> str:
    return " ".join(fp[i:i + 4] for i in range(0, len(fp), 4))


def show(uri: str, host: str, port: int, fp: str, key: str, name: str,
         paired_device: Callable[[], str | None]) -> int:
    """Shows the window until the phone pairs (closes itself), the key expires or the user closes it."""
    import tkinter as tk

    root = tk.Tk()
    root.title("HealthBridge — сопряжение телефона")
    root.resizable(False, False)
    root.attributes("-topmost", True)
    img = tk.PhotoImage(data=base64.b64decode(qr_png_base64(uri)))
    tk.Label(root, image=img).pack(padx=16, pady=(16, 8))
    tk.Label(root, text="В приложении HealthBridge на телефоне нажмите «Сканировать QR-код ПК»",
             wraplength=420, justify="center").pack(padx=16)
    info = (f"ПК: {name}\nАдрес: {host}:{port}\nКлюч: {key}\n"
            f"Отпечаток:\n{group_fp(fp[:32])}\n{group_fp(fp[32:])}")
    tk.Label(root, text=info, font=("Consolas", 10), justify="left").pack(padx=16, pady=8)
    status = tk.StringVar()
    tk.Label(root, textvariable=status, wraplength=420).pack(padx=16, pady=(0, 8))
    tk.Button(root, text="Закрыть", command=root.destroy, width=12).pack(pady=(0, 16))
    deadline = time.time() + PAIR_KEY_TTL_MS / 1000
    result = {"code": 1}

    def tick() -> None:
        who = paired_device()
        if who:
            status.set(f"Сопряжено: {who}. Окно закроется само.")
            result["code"] = 0
            root.after(4000, root.destroy)
            return
        left = int(deadline - time.time())
        if left <= 0:
            status.set("Ключ истёк. Закройте окно и выберите «Сопрячь» ещё раз.")
            return
        status.set(f"Жду телефон… Ключ действует ещё {left // 60}:{left % 60:02d}, один раз.")
        root.after(1000, tick)

    tick()
    root.mainloop()
    return result["code"]
