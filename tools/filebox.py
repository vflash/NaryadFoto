#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""НарядФото — файловый ящик (filebox).

Зачем: раздача интернета вокруг нестабильна (catbox лежит, tmpfiles режется
Cloudflare), а тестовый цикл «APK на телефон → журнал с телефона» нужен каждый
день. Сервис слушает 127.0.0.1:3000 и [::1]:3000, наружу выводится туннелем
aica-tunnel (ssh-aica → aica.ooko.pro, http и https). Со страницы телефона
можно:

  • скачать APK (и любой файл из tmp_build/);
  • отправить обратно журнал: форма «Выбрать файл» → «Отправить отчёт»,
    файл попадёт в tmp_build/inbox/ на этом ПК.

Доступ наружу закрыт путь-токеном: все адреса выглядят как
https://aica.ooko.pro/<Токен>/... ; без токена — обычный 404 без подсказок.
Источник токена — переменная окружения AICA_TOKEN или нехранимый в git файл
tools/filebox_token.txt (репозиторий публичный, токен в git не лежит; в
ИИ-сборках 24–44 токен жил в этом файле и в AiEngine.kt — в git-истории он
вычищен заменой); /ping открыт — это только здоровье.

Запуск:  python tools/filebox.py [порт]      (по умолчанию 3000)
Останов: Ctrl+C (или завершение фоновой задачи агента).
"""

import email
import html
import os
import re
import socket
import sys
import threading
import time
from email import policy
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
DL_DIR = os.path.join(ROOT, "tmp_build")          # что отдаём на скачивание
INBOX = os.path.join(DL_DIR, "inbox")             # куда падают отчёты с телефона
MAX_UPLOAD = 300 * 1024 * 1024                    # потолок запроса, 300 МБ
STARTED = time.time()

CT_BY_EXT = {
    ".apk": "application/vnd.android.package-archive",
    ".txt": "text/plain; charset=utf-8",
    ".log": "text/plain; charset=utf-8",
    ".json": "application/json; charset=utf-8",
}

# путь-пароль: сам токен в git не лежит (репозиторий публичный). Источники по
# порядку: 1) переменная окружения AICA_TOKEN; 2) нехранимый файл
# tools/filebox_token.txt (в .gitignore). В ИИ-сборках 24–44 токен лежал здесь
# и в AiEngine.kt; в git-истории он вычищен заменой. Приложение без ИИ
# (сборка 45) токена не содержит. Возврат ИИ: тег ai-v44, SPEC §7.
def load_token() -> str:
    tok = os.environ.get("AICA_TOKEN") or ""
    if not tok:
        try:
            with open(os.path.join(HERE, "filebox_token.txt"), encoding="utf-8") as f:
                tok = f.read().strip()
        except OSError:
            tok = ""
    if not tok:
        sys.exit("AICA_TOKEN пуст — без токена ящик наружу не открываем "
                 "(задайте переменную AICA_TOKEN или запишите токен в "
                 "tools/filebox_token.txt — этот файл в .gitignore)")
    return tok


TOKEN = load_token()


def human(n: int) -> str:
    for unit in ("Б", "КБ", "МБ", "ГБ"):
        if n < 1024 or unit == "ГБ":
            return f"{n:.0f} {unit}" if unit == "Б" else f"{n / 1:.1f} {unit}"
        n /= 1024.0
    return f"{n:.1f} ГБ"


def safe_name(raw: str) -> str:
    """Только базовое имя, без путей и «..»; небезопасные символы — на «_»."""
    raw = os.path.basename(raw.replace("\\", "/")).strip()
    raw = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", raw)
    return raw or "file"


class Box(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def gate(self):
        """Срезает путь-префикс с токеном; чужой/без токена путь = None (404 без
        подсказок — чтобы сканер не понимал, что тут вообще что-то есть)."""
        p = self.path.split("?", 1)[0]
        pre = "/" + TOKEN + "/"
        return p[len(pre) - 1:] if p.startswith(pre) else None

    # ---------- отдача ----------

    def do_GET(self):
        if self.path.split("?", 1)[0] == "/ping":  # здоровье оставляем открытым
            self.send(200, "text/plain; charset=utf-8", b"pong\n")
            return
        p = self.gate()
        if p is None:
            self.send(404, "text/plain; charset=utf-8", "нет такой страницы\n".encode())
        elif p in ("/", ""):
            self.page()
        elif p.startswith("/f/"):
            self.give(p[3:])
        else:
            self.send(404, "text/plain; charset=utf-8", "нет такой страницы\n".encode())

    def do_HEAD(self):
        # заголовки скачивания полезны проверкам («жив ли сборка N») и загрузчикам;
        # тело по HEAD не шлётся — только заголовки
        p = self.gate()
        if p is not None and p.startswith("/f/"):
            name = safe_name(p[3:])
            path = os.path.join(DL_DIR, name)
            if os.path.isfile(path):
                self.send_response(200)
                self.send_header("Content-Type", CT_BY_EXT.get(
                    os.path.splitext(name)[1].lower(), "application/octet-stream"))
                self.send_header("Content-Length", str(os.path.getsize(path)))
                self.end_headers()
                return
        self.send_response(404)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def page(self):
        rows = []
        try:
            names = sorted(
                (f for f in os.listdir(DL_DIR) if os.path.isfile(os.path.join(DL_DIR, f))),
                key=lambda f: -os.path.getmtime(os.path.join(DL_DIR, f)),
            )
        except OSError as e:
            names = []
            rows.append(f"<li>папка скачивания недоступна: {html.escape(str(e))}</li>")
        for f in names:
            st = os.stat(os.path.join(DL_DIR, f))
            rows.append(
                f'<li><a href="/{TOKEN}/f/{f}">{html.escape(f)}</a> — {human(st.st_size)}, '
                f"{time.strftime('%d.%m %H:%M', time.localtime(st.st_mtime))}</li>"
            )
        inbox = []
        for f in sorted(os.listdir(INBOX)) if os.path.isdir(INBOX) else []:
            st = os.stat(os.path.join(INBOX, f))
            inbox.append(
                f'<li>{html.escape(f)} — {human(st.st_size)}, '
                f"{time.strftime('%d.%m %H:%M', time.localtime(st.st_mtime))}</li>"
            )
        body = f"""<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>НарядФото — ящик</title>
<style>body{{font-family:sans-serif;margin:1em auto;max-width:40em;padding:0 .8em}}
li{{margin:.35em 0}}input[type=file]{{margin:.4em 0}}
button{{padding:.6em 1.2em;font-size:1em}}</style></head><body>
<h2>НарядФото — файловый ящик</h2>
<p>Работает с {time.strftime('%d.%m %H:%M', time.localtime(STARTED))}.
Скачивание APK — списком ниже; отчёт (журнал) — формой вниз.</p>
<h3>Скачать (tmp_build)</h3><ul>{''.join(rows) or '<li>пусто</li>'}</ul>
<h3>Отправить отчёт с телефона</h3>
<form method="post" action="/{TOKEN}/upload" enctype="multipart/form-data">
<input type="file" name="отчёт" multiple accept=".txt,.log,.json"><br>
<button type="submit">Отправить отчёт</button>
</form>
<h3>Уже получено (inbox)</h3><ul>{''.join(inbox) or '<li>пока пусто</li>'}</ul>
</body></html>"""
        self.send(200, "text/html; charset=utf-8", body.encode("utf-8"))

    def give(self, name: str):
        name = safe_name(name)
        path = os.path.join(DL_DIR, name)
        if not os.path.isfile(path):
            self.send(404, "text/plain; charset=utf-8", "нет такого файла\n".encode())
            return
        with open(path, "rb") as fh:
            data = fh.read()
        ct = CT_BY_EXT.get(os.path.splitext(name)[1].lower(), "application/octet-stream")
        self.send(200, ct, data, extra={"Content-Disposition": f'attachment; filename="{name}"'})

    # ---------- приём ----------

    def do_POST(self):
        if self.gate() != "/upload":
            self.send(404, "text/plain; charset=utf-8", "нет такой страницы\n".encode())
            return
        clen = int(self.headers.get("Content-Length") or 0)
        if clen <= 0 or clen > MAX_UPLOAD:
            self.send(413, "text/plain; charset=utf-8", "размер не годится\n".encode())
            return
        body = self.rfile.read(clen)
        ctype = self.headers.get("Content-Type", "")
        saved = []
        try:
            msg = email.message_from_bytes(
                f"MIME-Version: 1.0\r\nContent-Type: {ctype}\r\n\r\n".encode() + body,
                policy=policy.default,
            )
            for part in msg.walk():
                if part.is_multipart():
                    continue
                fn = part.get_filename()
                if not fn:
                    continue
                data = part.get_payload(decode=True)
                if not data:
                    continue
                stamp = time.strftime("%d.%m_%H%M%S")
                dest = os.path.join(INBOX, f"{stamp}_{safe_name(fn)}")
                os.makedirs(INBOX, exist_ok=True)
                with open(dest, "wb") as fh:
                    fh.write(data)
                saved.append(os.path.basename(dest))
                self.log_message("принят отчёт %s (%d байт)", os.path.basename(dest), len(data))
        except Exception as e:  # любой сбой разбора — в ответ и в лог
            self.log_message("разбор загрузки не удался: %s", e)
            self.send(400, "text/plain; charset=utf-8",
                      f"не смог прочитать загрузку: {e}\n".encode("utf-8"))
            return
        ok = ("<ul>" + "".join(f"<li>{html.escape(s)}</li>" for s in saved) + "</ul>") if saved \
            else "<p>ни одного файла не пришло (выбран ли файл в форме?)</p>"
        self.send(200, "text/html; charset=utf-8",
                  (f"<!doctype html><meta charset='utf-8'><h3>Принято {len(saved)} "
                   f"файл(ов) на ПК:</h3>{ok}<p><a href='/'>назад</a></p>").encode("utf-8"))

    # ---------- мелочь ----------

    def send(self, code: int, ctype: str, data: bytes, extra: dict | None = None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, fmt, *args):
        sys.stderr.write("%s — %s\n" % (time.strftime("%H:%M:%S"), fmt % args))
        sys.stderr.flush()


class BoxV6(ThreadingHTTPServer):
    # ssh-туннель зовёт «localhost:3000», а Windows разрешает localhost сначала
    # в ::1 — слушать только 127.0.0.1 мало, снаружи 502 (сборка ящика v1).
    address_family = socket.AF_INET6


def main():
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 3000
    os.makedirs(INBOX, exist_ok=True)
    srv4 = ThreadingHTTPServer(("127.0.0.1", port), Box)
    srv6 = BoxV6(("::1", port), Box)
    threading.Thread(target=srv6.serve_forever, daemon=True).start()
    print(f"ящик: http://127.0.0.1:{port}/{TOKEN}/  наружу: https://aica.ooko.pro/{TOKEN}/  "
          f"скачивание={DL_DIR}  приём={INBOX}", flush=True)
    srv4.serve_forever()


if __name__ == "__main__":
    main()
