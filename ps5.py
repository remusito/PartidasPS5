"""Comunicación con la PS5: payload mounter.elf (puerto 9090) + servidor FTP.

Protocolo del payload tomado de n0llptr/Playstation-5-Save-Mounter (MounterClient.cs).
"""
import ftplib
import io
import json
import os
import shutil
import socket
import sqlite3
import sys
import tempfile
import time
from datetime import datetime
from pathlib import Path

# En el .exe de Windows (PyInstaller) los archivos van en sys._MEIPASS
AQUI = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent))
ELF = AQUI / "mounter.elf"
PUERTO_MOUNTER = int(os.environ.get("PPS5_MOUNTER_PORT", 9090))
PUERTO_ELFLDR = int(os.environ.get("PPS5_ELFLDR_PORT", 9021))
PUERTO_FTP = int(os.environ.get("PPS5_FTP_PORT", 2121))
PLDMGR_DIR = "/data/pldmgr/payloads/local/SaveMounter"
TMP_IMPORT = "PPS5TMPIMPORT"


class ErrorPS5(Exception):
    pass


class NecesitaLanzar(ErrorPS5):
    """El payload no está corriendo y no hay cargador en 9021."""

    def __init__(self, hay_ftp):
        self.hay_ftp = hay_ftp
        super().__init__("El Save Mounter no está en marcha en la PS5")


def puerto_abierto(ip, puerto, espera=1.5):
    try:
        with socket.create_connection((ip, puerto), timeout=espera):
            return True
    except OSError:
        return False


# ── Payload ─────────────────────────────────────────────────

class Mounter:
    def __init__(self, ip):
        self.ip = ip
        self.s = None
        self.buf = b""

    def conectar(self, intentos=10):
        ultimo = None
        for _ in range(intentos):
            try:
                self.s = socket.create_connection((self.ip, PUERTO_MOUNTER), timeout=5)
                self.s.settimeout(60)
                self.buf = b""
                return
            except OSError as e:
                ultimo = e
                time.sleep(0.5)
        raise ErrorPS5(f"No se pudo conectar con el Save Mounter: {ultimo}")

    def cerrar(self):
        # No mandamos EXIT: así el payload sigue vivo para la próxima vez.
        # Al desconectar, el propio payload desmonta lo que hubiera montado.
        if self.s:
            try:
                self.s.close()
            except OSError:
                pass
        self.s = None

    def _enviar(self, cmd):
        if not self.s:
            raise ErrorPS5("No conectado")
        self.s.sendall((cmd + "\n").encode())

    def _linea(self):
        while b"\n" not in self.buf:
            d = self.s.recv(65536)
            if not d:
                raise ErrorPS5("La PS5 cerró la conexión")
            self.buf += d
        linea, self.buf = self.buf.split(b"\n", 1)
        return linea.rstrip(b"\r").decode("utf-8", "replace")

    def _bytes(self, n):
        while len(self.buf) < n:
            d = self.s.recv(max(65536, n - len(self.buf)))
            if not d:
                raise ErrorPS5("La PS5 cerró la conexión")
            self.buf += d
        datos, self.buf = self.buf[:n], self.buf[n:]
        return datos

    def _ok(self):
        l = self._linea()
        if l.startswith("ERR "):
            raise ErrorPS5(l[4:])
        if l == "OK":
            return ""
        if l.startswith("OK "):
            return l[3:]
        raise ErrorPS5("Respuesta inesperada: " + l)

    def firmware(self):
        self._enviar("GET_FW")
        return self._ok()

    def usuarios_activos(self):
        self._enviar("GET_USERS")
        n = int(self._ok())
        res = []
        for _ in range(n):
            l = self._linea()
            if " " in l:
                uid, nombre = l.split(" ", 1)
                res.append((int(uid, 16), nombre))
        return res

    def juegos(self, uid):
        self._enviar(f"LIST_SAVES {uid:x}")
        n = int(self._ok())
        return sorted({self._linea() for _ in range(n)})

    def partidas(self, uid, tid):
        self._enviar(f"SEARCH {uid:x} {tid}")
        n = int(self._ok())
        res = []
        for _ in range(n):
            p = self._linea().split("\t")
            p += [""] * (5 - len(p))
            try:
                ts = int(p[4])
            except ValueError:
                ts = 0
            res.append({"dir": p[0], "titulo": p[1], "subtitulo": p[2],
                        "detalle": p[3], "fecha": ts})
        return res

    def montar(self, uid, tid, nombre):
        self._enviar(f"MOUNT {uid:x} {tid} {nombre}")
        return self._ok()

    def desmontar(self):
        self._enviar("UMOUNT")
        self._ok()

    def leer(self, ruta, maximo=64 * 1024 * 1024):
        self._enviar(f"READ_FILE {ruta}")
        n = int(self._ok())
        if n > maximo:
            raise ErrorPS5("Archivo demasiado grande")
        return self._bytes(n)


# ── FTP ─────────────────────────────────────────────────────

class FTP:
    def __init__(self, ip):
        self.f = ftplib.FTP()
        self.f.connect(ip, PUERTO_FTP, timeout=30)
        self.f.login()
        self.f.voidcmd("TYPE I")
        self.f.set_pasv(True)

    def cerrar(self):
        try:
            self.f.quit()
        except Exception:
            try:
                self.f.close()
            except Exception:
                pass

    def listar(self, ruta):
        """Devuelve [(nombre, es_dir, tamaño)]."""
        self.f.cwd(ruta)
        lineas = []
        self.f.retrlines("LIST", lineas.append)
        res = []
        for l in lineas:
            partes = l.split(None, 8)
            if len(partes) < 9:
                continue
            nombre = partes[8]
            if nombre in (".", ".."):
                continue
            if partes[0].startswith("l") and " -> " in nombre:
                nombre = nombre.split(" -> ")[0]
            try:
                tam = int(partes[4])
            except ValueError:
                tam = 0
            res.append((nombre, partes[0].startswith("d"), tam))
        return res

    def existe_dir(self, ruta):
        try:
            self.f.cwd(ruta)
            return True
        except ftplib.error_perm:
            return False

    def mkdir(self, ruta):
        try:
            self.f.mkd(ruta)
        except ftplib.error_perm:
            pass

    def subir(self, local, remoto):
        with open(local, "rb") as fh:
            self.f.storbinary(f"STOR {remoto}", fh)

    def bajar(self, remoto, local):
        with open(local, "wb") as fh:
            self.f.retrbinary(f"RETR {remoto}", fh.write)

    def borrar(self, ruta):
        # El FTP de la PS5 contesta "226 File deleted" (ftplib solo acepta 250/200)
        resp = self.f.sendcmd(f"DELE {ruta}")
        if not resp.startswith("2"):
            raise ftplib.error_reply(resp)

    def bajar_arbol(self, remoto, local, aviso=None):
        os.makedirs(local, exist_ok=True)
        n = 0
        for nombre, es_dir, _ in self.listar(remoto):
            r = f"{remoto.rstrip('/')}/{nombre}"
            l = os.path.join(local, nombre)
            if es_dir:
                n += self.bajar_arbol(r, l, aviso)
            else:
                if aviso:
                    aviso(f"Bajando {nombre}")
                self.bajar(r, l)
                n += 1
        return n

    def borrar_arbol(self, remoto, quitar_raiz=True, excepto=()):
        for nombre, es_dir, _ in self.listar(remoto):
            if nombre in excepto:
                continue
            r = f"{remoto.rstrip('/')}/{nombre}"
            if es_dir:
                self.borrar_arbol(r)
            else:
                self.borrar(r)
        if quitar_raiz:
            self.f.cwd("/")
            self.f.rmd(remoto)

    def subir_arbol(self, local, remoto, excepto=(), aviso=None):
        n = 0
        for nombre in sorted(os.listdir(local)):
            if nombre in excepto:
                continue
            l = os.path.join(local, nombre)
            r = f"{remoto.rstrip('/')}/{nombre}"
            if os.path.isdir(l):
                self.mkdir(r)
                n += self.subir_arbol(l, r, aviso=aviso)
            else:
                if aviso:
                    aviso(f"Subiendo {nombre}")
                self.subir(l, r)
                n += 1
        return n


# ── Utilidades locales ──────────────────────────────────────

def nombre_seguro(s):
    s = "".join(c if c.isalnum() or c in " -_.()[]" else "_" for c in s).strip().rstrip(".")
    return s or "sin_nombre"


def detectar_origen(ruta):
    """Analiza lo que ha elegido el usuario.

    Devuelve (tipo, datos):
      ("descifrada", carpeta_raiz)        archivos sueltos de la partida
      ("ps4_cifrada", (imagen, bin))      exportada de PS4 (archivo + .bin de 96 bytes)
      ("ps5_cifrada", imagen)             imagen sdimg_ de PS5
    """
    ruta = Path(ruta)
    # 1) partida PS4 cifrada: <nombre>.bin de 96 bytes + <nombre> o sdimg_<nombre>
    for d, _, ficheros in os.walk(ruta):
        for f in ficheros:
            if f.endswith(".bin") and os.path.getsize(os.path.join(d, f)) == 96:
                base = f[:-4]
                for cand in (base, "sdimg_" + base):
                    if cand in ficheros:
                        return "ps4_cifrada", (Path(d) / cand, Path(d) / f)
    # 2) carpeta con sce_sys → la raíz es la que la contiene (la menos profunda)
    mejor = None
    for d, dirs, _ in os.walk(ruta):
        if "sce_sys" in dirs:
            prof = len(Path(d).relative_to(ruta).parts)
            if mejor is None or prof < mejor[0]:
                mejor = (prof, Path(d))
    if mejor:
        return "descifrada", mejor[1]
    # 3) imagen sdimg_ suelta (PS5 cifrada)
    for d, _, ficheros in os.walk(ruta):
        for f in ficheros:
            if f.startswith("sdimg_"):
                return "ps5_cifrada", Path(d) / f
    # 4) sin sce_sys: bajamos por carpetas "envoltorio" (una sola subcarpeta y nada más)
    raiz = ruta
    while True:
        hijos = [h for h in raiz.iterdir() if not h.name.startswith(".")]
        if len(hijos) == 1 and hijos[0].is_dir():
            raiz = hijos[0]
        else:
            break
    return "descifrada", raiz


def contenido_resumen(carpeta, maximo=15):
    items = []
    for d, dirs, ficheros in os.walk(carpeta):
        dirs[:] = [x for x in dirs if x != "sce_sys"]
        for f in ficheros:
            items.append(str(Path(d, f).relative_to(carpeta)))
    items.sort()
    total = sum(os.path.getsize(Path(carpeta, i)) for i in items)
    extra = f"\n… y {len(items) - maximo} más" if len(items) > maximo else ""
    return items, total, "\n".join(items[:maximo]) + extra


# ── Lógica de alto nivel ────────────────────────────────────

class PS5:
    def __init__(self, ip):
        self.ip = ip
        self.m = None
        self.montada = None

    # conexión
    def conectar(self, aviso=lambda m: None):
        if not puerto_abierto(self.ip, PUERTO_MOUNTER):
            if puerto_abierto(self.ip, PUERTO_ELFLDR):
                aviso("Enviando el Save Mounter a la PS5…")
                with socket.create_connection((self.ip, PUERTO_ELFLDR), timeout=10) as s:
                    s.sendall(ELF.read_bytes())
                time.sleep(1.5)
            else:
                raise NecesitaLanzar(puerto_abierto(self.ip, PUERTO_FTP))
        aviso("Conectando…")
        self.m = Mounter(self.ip)
        self.m.conectar()
        fw = self.m.firmware()
        if not puerto_abierto(self.ip, PUERTO_FTP):
            self.m.cerrar()
            raise ErrorPS5("Conectado al Save Mounter, pero el FTP de la PS5 no responde "
                           f"(puerto {PUERTO_FTP}). Cárgalo y vuelve a conectar.")
        return fw

    def esperar_payload(self, segundos=90, cancelar=lambda: False):
        fin = time.time() + segundos
        while time.time() < fin and not cancelar():
            if puerto_abierto(self.ip, PUERTO_MOUNTER, 1):
                return True
            time.sleep(1)
        return False

    def instalar_en_pldmgr(self):
        f = FTP(self.ip)
        try:
            if not f.existe_dir("/data/pldmgr/payloads/local"):
                raise ErrorPS5("No encuentro pldmgr en la PS5 (/data/pldmgr/payloads/local).")
            f.mkdir(PLDMGR_DIR)
            f.subir(str(ELF), f"{PLDMGR_DIR}/SaveMounter.elf")
            meta = {"schema": 2, "kind": "local", "filename": "SaveMounter.elf",
                    "installed_at": datetime.now().astimezone().strftime("%Y-%m-%dT%H:%M:%S%z"),
                    "origin": "ftp", "origin_detail": "PartidasPS5"}
            f.f.storbinary(f"STOR {PLDMGR_DIR}/meta.json",
                           io.BytesIO(json.dumps(meta, indent=2).encode()))
        finally:
            f.cerrar()

    def cerrar(self):
        if self.m:
            if self.montada:
                try:
                    self.m.desmontar()
                except Exception:
                    pass
                self.montada = None
            self.m.cerrar()
        self.m = None

    # información
    def usuarios(self):
        activos = dict(self.m.usuarios_activos())
        todos = dict(activos)
        try:
            f = FTP(self.ip)
            try:
                for nombre, es_dir, _ in f.listar("/user/home"):
                    if es_dir and len(nombre) == 8:
                        try:
                            todos.setdefault(int(nombre, 16), None)
                        except ValueError:
                            pass
            finally:
                f.cerrar()
        except Exception:
            pass
        return [(uid, nombre, uid in activos) for uid, nombre in todos.items()]

    def nombres_juegos(self):
        try:
            datos = self.m.leer("/system_data/priv/mms/app.db")
        except Exception:
            return {}
        with tempfile.NamedTemporaryFile(suffix=".db", delete=False) as t:
            t.write(datos)
        try:
            con = sqlite3.connect(f"file:{t.name}?mode=ro", uri=True)
            filas = con.execute("SELECT titleId, titleName FROM tbl_contentinfo "
                                "WHERE titleName IS NOT NULL").fetchall()
            con.close()
            return dict(filas)
        except Exception:
            return {}
        finally:
            os.unlink(t.name)

    def icono(self, tid):
        try:
            return self.m.leer(f"/user/appmeta/{tid}/icon0.png", 4 * 1024 * 1024)
        except Exception:
            return None

    # montaje seguro
    def _montar(self, uid, tid, nombre):
        mp = self.m.montar(uid, tid, nombre)
        self.montada = mp
        return mp

    def _desmontar(self):
        if self.montada:
            self.m.desmontar()
            self.montada = None

    def descargar_partida(self, uid, tid, nombre, destino, aviso=lambda m: None):
        """Monta, copia todo (incluido sce_sys) a 'destino' y desmonta."""
        aviso("Abriendo la partida en la PS5…")
        mp = self._montar(uid, tid, nombre)
        f = FTP(self.ip)
        try:
            n = f.bajar_arbol(mp, str(destino), aviso)
        finally:
            f.cerrar()
            self._desmontar()
        if n == 0:
            raise ErrorPS5("La partida estaba vacía o no se pudo leer.")
        return n

    def copia_seguridad(self, uid, alias, tid, juego, partida, carpeta_copias,
                        motivo="copia", aviso=lambda m: None):
        sello = datetime.now().strftime("%Y-%m-%d_%H-%M-%S")
        dest = (Path(carpeta_copias) / nombre_seguro(alias) /
                nombre_seguro(f"{juego} [{tid}]") / nombre_seguro(partida) /
                f"{sello} {motivo}")
        try:
            self.descargar_partida(uid, tid, partida, dest / "partida", aviso)
        except Exception:
            shutil.rmtree(dest, ignore_errors=True)
            raise
        (dest / "info.json").write_text(json.dumps(
            {"usuario": alias, "uid": f"{uid:x}", "juego": juego, "title_id": tid,
             "partida": partida, "fecha": sello, "motivo": motivo},
            indent=2, ensure_ascii=False))
        return dest

    def descifrar_importada(self, uid, tid, tipo, datos, destino, aviso=lambda m: None):
        """Sube una partida cifrada como partida temporal, la abre, la copia y la borra."""
        f = FTP(self.ip)
        if tipo == "ps4_cifrada":
            carpeta = f"/user/home/{uid:x}/savedata/{tid}"
            remotos = [(datos[0], f"{carpeta}/sdimg_{TMP_IMPORT}"),
                       (datos[1], f"{carpeta}/{TMP_IMPORT}.bin")]
        else:
            carpeta = f"/user/home/{uid:x}/savedata_prospero/{tid}"
            remotos = [(datos, f"{carpeta}/sdimg_{TMP_IMPORT}")]
        try:
            f.mkdir(carpeta)
            for local, remoto in remotos:
                aviso(f"Subiendo {Path(local).name} para abrirla…")
                f.subir(str(local), remoto)
        finally:
            f.cerrar()
        try:
            try:
                self.descargar_partida(uid, tid, TMP_IMPORT, destino, aviso)
            except ErrorPS5 as e:
                if tipo == "ps5_cifrada":
                    raise ErrorPS5("No se pudo abrir la partida cifrada de PS5 (" + str(e) +
                                   "). Las partidas de PS5 cifradas suelen ir atadas a la "
                                   "consola donde se crearon: busca la versión descifrada.")
                raise ErrorPS5("No se pudo abrir la partida cifrada de PS4: " + str(e))
        finally:
            f = FTP(self.ip)
            try:
                for _, remoto in remotos:
                    try:
                        f.borrar(remoto)
                    except Exception:
                        pass
            finally:
                f.cerrar()

    def cargar(self, uid, tid, partida, carpeta_local, aviso=lambda m: None):
        """Sustituye el contenido de la partida (menos sce_sys) por carpeta_local."""
        aviso("Abriendo la partida de destino…")
        mp = self._montar(uid, tid, partida)
        f = FTP(self.ip)
        try:
            aviso("Borrando el contenido antiguo…")
            f.borrar_arbol(mp, quitar_raiz=False, excepto=("sce_sys",))
            n = f.subir_arbol(str(carpeta_local), mp, excepto=("sce_sys",), aviso=aviso)
        except ftplib.Error as e:
            raise ErrorPS5(f"Fallo al escribir en la partida: {e}. Si dice que no hay "
                           "espacio, la partida descargada es más grande que la de la "
                           "consola. Restaura la copia automática.")
        finally:
            f.cerrar()
            aviso("Guardando y cerrando la partida…")
            self._desmontar()
        return n
