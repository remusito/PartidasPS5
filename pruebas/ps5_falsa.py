"""PS5 simulada para probar Partidas PS5 sin la consola.

Imita el payload mounter.elf (puerto 9090) y el FTP (2121) sobre una carpeta local.
En la simulación, una "imagen" de partida descifrable es una CARPETA; si es un
ARCHIVO, se trata como un .zip (así se simula una partida cifrada importada).

Uso: python ps5_falsa.py RAIZ [--sin-payload]
  --sin-payload: el 9090 no arranca hasta que se instala SaveMounter.elf en pldmgr.
"""
import os
import shutil
import socket
import sqlite3
import sys
import threading
import time
import zipfile
from pathlib import Path

from pyftpdlib.authorizers import DummyAuthorizer
from pyftpdlib.handlers import FTPHandler
from pyftpdlib.servers import FTPServer

R = Path(sys.argv[1]).resolve()
SIN_PAYLOAD = "--sin-payload" in sys.argv
PADRE, HIJO = 0x10000001, 0x10000002


def p(ruta):
    return R / ruta.lstrip("/")


def preparar():
    if R.exists():
        return
    for uid in (PADRE, HIJO):
        base = p(f"/user/home/{uid:x}/savedata_prospero/PPSA01234")
        (base / "sdimg_SAVEDATA00" / "sce_sys").mkdir(parents=True)
        (base / "sdimg_SAVEDATA00" / "sce_sys" / "param.sfo").write_bytes(f"SFO-de-{uid:x}".encode())
        (base / "sdimg_SAVEDATA00" / "partida.dat").write_text(f"progreso 3% de {uid:x}")
        (base / "sdimg_SAVEDATA00" / "viejo.tmp").write_text("basura")
    ps4 = p(f"/user/home/{HIJO:x}/savedata/CUSA11111")
    (ps4 / "sdimg_SAVE0" / "sce_sys").mkdir(parents=True)
    (ps4 / "sdimg_SAVE0" / "sce_sys" / "param.sfo").write_bytes(b"SFO-hijo-ps4")
    (ps4 / "sdimg_SAVE0" / "data.bin").write_text("ps4 hijo")
    (ps4 / "SAVE0.bin").write_bytes(b"\0" * 96)
    p("/system_data/priv/mms").mkdir(parents=True)
    con = sqlite3.connect(p("/system_data/priv/mms/app.db"))
    con.execute("CREATE TABLE tbl_contentinfo (titleId TEXT, titleName TEXT)")
    con.executemany("INSERT INTO tbl_contentinfo VALUES (?,?)",
                    [("PPSA01234", "Juego de Prueba PS5"), ("CUSA11111", "Juego PS4")])
    con.commit()
    con.close()
    p("/data/pldmgr/payloads/local").mkdir(parents=True)
    p("/mnt/pfs").mkdir(parents=True)


montada = {}


def responder(c):
    f = c.makefile("rwb", buffering=0)

    def env(s):
        f.write((s + "\n").encode())

    for linea in f:
        a = linea.decode().strip().split(" ")
        cmd = a[0]
        print("<", " ".join(a), flush=True)
        if cmd == "GET_FW":
            env("OK 4.03")
        elif cmd == "GET_USERS":
            env("OK 1")
            env(f"{PADRE:x} Ruben")
        elif cmd == "LIST_SAVES":
            uid = a[1]
            t = set()
            for d in ("savedata", "savedata_prospero"):
                if p(f"/user/home/{uid}/{d}").exists():
                    t |= {x.name for x in p(f"/user/home/{uid}/{d}").iterdir()}
            env(f"OK {len(t)}")
            for x in t:
                env(x)
        elif cmd == "SEARCH":
            uid, tid = a[1], a[2]
            res = []
            for d in ("savedata", "savedata_prospero"):
                b = p(f"/user/home/{uid}/{d}/{tid}")
                if b.exists():
                    for x in b.iterdir():
                        if x.name.endswith(".bin"):
                            continue
                        n = x.name[6:] if x.name.startswith("sdimg_") else x.name
                        res.append(f"{n}\t\tGuardado {n}\tCapítulo 1\t{int(x.stat().st_mtime)}")
            env(f"OK {len(res)}")
            for r in res:
                env(r)
        elif cmd == "MOUNT":
            uid, tid, n = a[1:4]
            img = None
            for d in ("savedata", "savedata_prospero"):
                cand = p(f"/user/home/{uid}/{d}/{tid}/sdimg_{n}")
                if cand.exists():
                    img = cand
            if not img:
                env("ERR open: No such file or directory")
                continue
            mp = f"/mnt/pfs/savedata_{uid}_{tid}_{n}"
            if p(mp).exists():
                shutil.rmtree(p(mp))
            if img.is_dir():
                shutil.copytree(img, p(mp))
            else:
                try:
                    zipfile.ZipFile(img).extractall(p(mp))
                except zipfile.BadZipFile:
                    env("ERR key decryption failed (ret=-1)")
                    continue
            montada.update(img=img, mp=p(mp))
            env(f"OK {mp}")
        elif cmd == "UMOUNT":
            if not montada:
                env("ERR nothing mounted")
                continue
            img, mp = montada.pop("img"), montada.pop("mp")
            if img.is_dir():
                shutil.rmtree(img)
                shutil.copytree(mp, img)
            shutil.rmtree(mp)
            env("OK")
        elif cmd == "READ_FILE":
            ruta = p(a[1])
            if not ruta.is_file():
                env("ERR No such file or directory")
                continue
            d = ruta.read_bytes()
            env(f"OK {len(d)}")
            f.write(d)
        elif cmd == "EXIT":
            env("OK")
            return
        else:
            env(f"ERR unknown: {cmd}")


def servidor_payload():
    if SIN_PAYLOAD:
        elf = p("/data/pldmgr/payloads/local/SaveMounter/SaveMounter.elf")
        print("esperando a que se instale y 'lance' el payload…", flush=True)
        while not elf.exists():
            time.sleep(0.5)
        time.sleep(2)
    s = socket.socket()
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind(("127.0.0.1", 9090))
    s.listen(2)
    print("payload escuchando en 9090", flush=True)
    while True:
        c, _ = s.accept()
        try:
            responder(c)
        except Exception as e:
            print("error:", e, flush=True)
        if montada:  # como el real: desmonta al desconectar
            img, mp = montada.pop("img"), montada.pop("mp")
            if img.is_dir():
                shutil.rmtree(img)
                shutil.copytree(mp, img)
            shutil.rmtree(mp)
        c.close()


preparar()
threading.Thread(target=servidor_payload, daemon=True).start()
auth = DummyAuthorizer()
auth.add_anonymous(str(R), perm="elradfmwMT")


class ComoPS5(FTPHandler):
    """El FTP de la PS5 contesta 226 al borrar (no 250)."""

    def respond(self, resp, logfun=None):
        if resp.startswith("250 File removed"):
            resp = "226 File deleted"
        super().respond(resp, logfun) if logfun else super().respond(resp)


h = ComoPS5
h.authorizer = auth
h.passive_ports = range(60000, 60011)  # fijos, para poder reenviarlos al móvil con adb reverse
FTPServer(("127.0.0.1", 2121), h).serve_forever()
