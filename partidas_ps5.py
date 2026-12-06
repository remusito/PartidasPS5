#!/usr/bin/env python3
"""Partidas PS5: cargar, copiar y restaurar partidas guardadas por usuario."""
import json
import os
import shutil
import subprocess
import sys
import tempfile
import traceback
import zipfile
from datetime import datetime
from pathlib import Path

from PySide6.QtCore import QObject, QRunnable, QSize, Qt, QThreadPool, Signal
from PySide6.QtGui import QIcon, QPixmap
from PySide6.QtWidgets import (
    QApplication, QComboBox, QDialog, QDialogButtonBox, QFileDialog, QHBoxLayout,
    QInputDialog, QLabel, QLineEdit, QListWidget, QListWidgetItem, QMainWindow,
    QMessageBox, QPushButton, QVBoxLayout, QWidget, QGroupBox, QProgressBar,
)

sys.path.insert(0, str(Path(__file__).resolve().parent))
import ps5  # noqa: E402

if sys.platform == "win32":
    CONFIG = Path(os.environ.get("APPDATA", Path.home())) / "PartidasPS5" / "config.json"
else:
    CONFIG = Path.home() / ".config" / "partidas-ps5" / "config.json"
COPIAS = Path.home() / "PartidasPS5" / "Copias"


def cargar_config():
    try:
        return json.loads(CONFIG.read_text())
    except Exception:
        return {"ip": "", "usuario": None, "alias": {}}


def guardar_config(c):
    CONFIG.parent.mkdir(parents=True, exist_ok=True)
    CONFIG.write_text(json.dumps(c, indent=2, ensure_ascii=False))


# ── Trabajo en segundo plano ────────────────────────────────

class Señales(QObject):
    hecho = Signal(object)
    error = Signal(object)
    aviso = Signal(str)


class Tarea(QRunnable):
    def __init__(self, fn, *args):
        super().__init__()
        # Qt no debe borrar la tarea por su cuenta: Python la sigue usando
        # (si no, cierre inesperado al terminar, sobre todo en Windows).
        self.setAutoDelete(False)
        self.fn, self.args = fn, args
        self.s = Señales()

    def run(self):
        try:
            r = self.fn(*self.args, self.s.aviso.emit)
            self.s.hecho.emit(r)
        except Exception as e:
            traceback.print_exc()
            self.s.error.emit(e)


# ── Ventana ─────────────────────────────────────────────────

class Ventana(QMainWindow):
    def __init__(self):
        super().__init__()
        self.setWindowTitle("Partidas PS5")
        self.setWindowIcon(QIcon.fromTheme("applications-games"))
        self.resize(900, 620)
        self.cfg = cargar_config()
        self.cfg.setdefault("alias", {})
        self.ps = None
        self.nombres = {}
        self.usuarios = []   # [(uid, nombre, activo)]
        self.iconos = {}
        self.pool = QThreadPool()
        self.pool.setMaxThreadCount(1)
        self.ocupado = False
        self._tareas = set()

        w = QWidget()
        self.setCentralWidget(w)
        v = QVBoxLayout(w)

        # Conexión
        h = QHBoxLayout()
        h.addWidget(QLabel("IP de la PS5:"))
        self.ip = QLineEdit(self.cfg.get("ip", ""))
        self.ip.setMaximumWidth(160)
        h.addWidget(self.ip)
        self.b_conectar = QPushButton("Conectar")
        self.b_conectar.clicked.connect(self.conectar)
        h.addWidget(self.b_conectar)
        self.lbl_fw = QLabel("")
        h.addWidget(self.lbl_fw)
        h.addStretch()
        h.addWidget(QLabel("Usuario:"))
        self.c_usuario = QComboBox()
        self.c_usuario.setMinimumWidth(200)
        self.c_usuario.currentIndexChanged.connect(self.cambio_usuario)
        h.addWidget(self.c_usuario)
        self.b_alias = QPushButton("Ponerle nombre")
        self.b_alias.setToolTip("Para los usuarios que no tienen la sesión iniciada en la PS5")
        self.b_alias.clicked.connect(self.poner_alias)
        h.addWidget(self.b_alias)
        v.addLayout(h)

        # Juegos y partidas
        h = QHBoxLayout()
        g = QGroupBox("1. Elige el juego")
        gv = QVBoxLayout(g)
        self.l_juegos = QListWidget()
        self.l_juegos.setIconSize(QSize(48, 48))
        self.l_juegos.currentItemChanged.connect(self.cambio_juego)
        gv.addWidget(self.l_juegos)
        h.addWidget(g, 1)

        g = QGroupBox("2. Elige la partida")
        gv = QVBoxLayout(g)
        self.l_partidas = QListWidget()
        self.l_partidas.currentItemChanged.connect(self.actualizar_botones)
        gv.addWidget(self.l_partidas)
        h.addWidget(g, 1)

        g = QGroupBox("3. ¿Qué quieres hacer?")
        gv = QVBoxLayout(g)
        self.b_cargar = QPushButton("📥  Cargar partida desde archivo…")
        self.b_cargar.setToolTip("Mete en esta partida una que te hayas bajado (carpeta o .zip)")
        self.b_cargar.clicked.connect(self.cargar_archivo)
        self.b_traer = QPushButton("👥  Traer de otro usuario…")
        self.b_traer.setToolTip("Copia en esta partida la de otro usuario de la consola")
        self.b_traer.clicked.connect(self.traer_de_usuario)
        self.b_copia = QPushButton("💾  Hacer copia de seguridad")
        self.b_copia.clicked.connect(self.hacer_copia)
        self.b_restaurar = QPushButton("⏪  Restaurar una copia…")
        self.b_restaurar.clicked.connect(self.restaurar)
        self.b_carpeta = QPushButton("📂  Abrir carpeta de copias")
        self.b_carpeta.clicked.connect(self.abrir_copias)
        for b in (self.b_cargar, self.b_traer, self.b_copia, self.b_restaurar):
            b.setMinimumHeight(44)
            gv.addWidget(b)
        gv.addStretch()
        gv.addWidget(self.b_carpeta)
        h.addWidget(g)
        v.addLayout(h, 1)

        self.progreso = QProgressBar()
        self.progreso.setRange(0, 0)
        self.progreso.hide()
        v.addWidget(self.progreso)
        self.estado = QLabel("Enciende la PS5, activa el jailbreak y carga el FTP. "
                             "Después pulsa Conectar.")
        self.estado.setWordWrap(True)
        v.addWidget(self.estado)
        self.actualizar_botones()

    # utilidades
    def avisar(self, m):
        self.estado.setText(m)

    def lanzar(self, fn, *args, hecho=None, error=None):
        self.ocupado = True
        self.progreso.show()
        self.actualizar_botones()
        t = Tarea(fn, *args)
        self._tareas.add(t)

        def fin():
            self.ocupado = False
            self.progreso.hide()
            self._tareas.discard(t)
            self.actualizar_botones()

        def ok(r):
            fin()
            if hecho:
                hecho(r)

        def mal(e):
            fin()
            if error:
                error(e)
            else:
                self.fallo(e)

        t.s.aviso.connect(self.avisar)
        t.s.hecho.connect(ok)
        t.s.error.connect(mal)
        self.pool.start(t)

    def fallo(self, e):
        self.avisar(f"Error: {e}")
        QMessageBox.warning(self, "Algo ha fallado", str(e))

    def actualizar_botones(self, *_):
        conectado = self.ps is not None and not self.ocupado
        hay_partida = conectado and self.l_partidas.currentItem() is not None
        hay_juego = conectado and self.l_juegos.currentItem() is not None
        self.b_conectar.setEnabled(not self.ocupado)
        self.c_usuario.setEnabled(conectado)
        self.b_alias.setEnabled(conectado and self.c_usuario.currentIndex() >= 0)
        self.l_juegos.setEnabled(conectado)
        self.l_partidas.setEnabled(conectado)
        for b in (self.b_cargar, self.b_traer, self.b_copia):
            b.setEnabled(hay_partida)
        self.b_restaurar.setEnabled(hay_partida)
        self.b_traer.setEnabled(hay_partida and len(self.usuarios) > 1)

    def uid(self):
        return self.c_usuario.currentData()

    def alias(self, uid=None):
        uid = self.uid() if uid is None else uid
        a = self.cfg["alias"].get(f"{uid:x}")
        if a:
            return a
        for u, n, _ in self.usuarios:
            if u == uid and n:
                return n
        return f"Usuario {uid:x}"

    def juego(self):
        it = self.l_juegos.currentItem()
        return it.data(Qt.UserRole) if it else None

    def nombre_juego(self, tid=None):
        tid = tid or self.juego()
        return self.nombres.get(tid, tid)

    def partida(self):
        it = self.l_partidas.currentItem()
        return it.data(Qt.UserRole)["dir"] if it else None

    # ── conexión ──
    def conectar(self):
        if self.ps:
            ps, self.ps = self.ps, None
            self.lanzar(lambda a: ps.cerrar(), hecho=lambda _: self.desconectado())
            return
        ip = self.ip.text().strip()
        self.cfg["ip"] = ip
        guardar_config(self.cfg)
        ps_ = ps5.PS5(ip)

        def trabajo(aviso):
            fw = ps_.conectar(aviso)
            aviso("Leyendo usuarios y juegos…")
            return fw, ps_.usuarios(), ps_.nombres_juegos()

        def error(e):
            if isinstance(e, ps5.NecesitaLanzar):
                self.sin_payload(ps_, e.hay_ftp)
            else:
                self.fallo(e)

        self.lanzar(trabajo, hecho=lambda r: self.conectado(ps_, *r), error=error)

    def sin_payload(self, ps_, hay_ftp):
        if not hay_ftp:
            self.fallo(ps5.ErrorPS5(
                "No encuentro la PS5 en esa IP.\n\nComprueba que está encendida, con el "
                "jailbreak activo y con el FTP cargado (puerto 2121)."))
            return
        r = QMessageBox.question(
            self, "Falta el Save Mounter",
            "La PS5 responde, pero el Save Mounter no está en marcha y no hay cargador "
            "de payloads en el puerto 9021.\n\n¿Lo instalo en tu pldmgr? Solo se hace una "
            "vez; luego basta con lanzarlo desde pldmgr.")
        if r != QMessageBox.Yes:
            return

        def instalado(_):
            msg = QMessageBox(self)
            msg.setWindowTitle("Lánzalo en la PS5")
            msg.setText("Instalado. Ahora en la PS5 abre pldmgr y lanza «SaveMounter».\n\n"
                        "Esta ventana lo detecta sola en cuanto arranque.")
            msg.setStandardButtons(QMessageBox.Cancel)
            cancelado = {"v": False}
            msg.rejected.connect(lambda: cancelado.update(v=True))
            msg.show()

            def listo(ok):
                msg.done(0)
                if ok:
                    self.conectar()
                elif not cancelado["v"]:
                    self.fallo(ps5.ErrorPS5("No he visto arrancar el Save Mounter."))

            self.lanzar(lambda a: ps_.esperar_payload(180, lambda: cancelado["v"]),
                        hecho=listo)

        self.lanzar(lambda a: ps_.instalar_en_pldmgr(), hecho=instalado)

    def conectado(self, ps_, fw, usuarios, nombres):
        self.ps = ps_
        self.nombres = nombres
        self.usuarios = sorted(usuarios, key=lambda u: (not u[2], u[0]))
        self.b_conectar.setText("Desconectar")
        self.lbl_fw.setText(f"FW {fw}")
        self.rellenar_usuarios()
        self.avisar("Conectado. Elige el usuario y el juego.")

    def desconectado(self):
        self.b_conectar.setText("Conectar")
        self.lbl_fw.setText("")
        self.c_usuario.clear()
        self.l_juegos.clear()
        self.l_partidas.clear()
        self.avisar("Desconectado.")

    def rellenar_usuarios(self):
        preferido = self.cfg.get("usuario")
        self.c_usuario.blockSignals(True)
        self.c_usuario.clear()
        sel = 0
        for i, (uid, _, activo) in enumerate(self.usuarios):
            txt = self.alias(uid) + ("" if activo else "  (sin sesión)")
            self.c_usuario.addItem(txt, uid)
            if preferido == f"{uid:x}":
                sel = i
        self.c_usuario.setCurrentIndex(sel)
        self.c_usuario.blockSignals(False)
        self.cambio_usuario()

    def poner_alias(self):
        uid = self.uid()
        nombre, ok = QInputDialog.getText(self, "Nombre del usuario",
                                          f"Nombre para el usuario {uid:x}:",
                                          text=self.alias(uid))
        if ok and nombre.strip():
            self.cfg["alias"][f"{uid:x}"] = nombre.strip()
            guardar_config(self.cfg)
            self.rellenar_usuarios()

    # ── juegos y partidas ──
    def cambio_usuario(self, *_):
        uid = self.uid()
        self.l_juegos.clear()
        self.l_partidas.clear()
        if uid is None or not self.ps:
            return
        self.cfg["usuario"] = f"{uid:x}"
        guardar_config(self.cfg)

        def trabajo(aviso):
            aviso(f"Buscando juegos de {self.alias(uid)}…")
            tids = self.ps.m.juegos(uid)
            for t in tids:
                if t not in self.iconos:
                    self.iconos[t] = self.ps.icono(t)
            return tids

        self.lanzar(trabajo, hecho=lambda tids: self.mostrar_juegos(uid, tids))

    def mostrar_juegos(self, uid, tids):
        if uid != self.uid():
            return
        self.l_juegos.clear()
        for t in sorted(tids, key=lambda t: self.nombre_juego(t).lower()):
            it = QListWidgetItem(f"{self.nombre_juego(t)}\n{t}")
            it.setData(Qt.UserRole, t)
            if self.iconos.get(t):
                pm = QPixmap()
                pm.loadFromData(self.iconos[t])
                it.setIcon(QIcon(pm))
            self.l_juegos.addItem(it)
        self.avisar(f"{len(tids)} juegos con partidas de {self.alias(uid)}." if tids else
                    f"{self.alias(uid)} no tiene partidas guardadas.")

    def cambio_juego(self, *_):
        self.l_partidas.clear()
        tid, uid = self.juego(), self.uid()
        if not tid:
            self.actualizar_botones()
            return
        self.lanzar(lambda a: self.ps.m.partidas(uid, tid),
                    hecho=lambda r: self.mostrar_partidas(uid, tid, r))

    def mostrar_partidas(self, uid, tid, partidas):
        if tid != self.juego() or uid != self.uid():
            return
        self.l_partidas.clear()
        for p in sorted(partidas, key=lambda p: -p["fecha"]):
            fecha = datetime.fromtimestamp(p["fecha"]).strftime("%d/%m/%Y %H:%M") if p["fecha"] else ""
            lineas = [p["subtitulo"] or p["titulo"] or p["dir"], p["detalle"],
                      f"{p['dir']}   {fecha}"]
            it = QListWidgetItem("\n".join(l for l in lineas if l))
            it.setData(Qt.UserRole, p)
            self.l_partidas.addItem(it)
        if partidas:
            self.l_partidas.setCurrentRow(0)
            self.avisar("Elige la partida y lo que quieres hacer.")
        else:
            self.avisar("Este juego no tiene partidas. Entra al juego con este usuario y "
                        "guarda una vez; luego vuelve aquí.")
        self.actualizar_botones()

    def refrescar_partidas(self):
        self.cambio_juego()

    # ── acciones ──
    def confirmar_carga(self, carpeta, origen_txt):
        items, total, resumen = ps5.contenido_resumen(carpeta)
        if not items:
            raise ps5.ErrorPS5("No he encontrado archivos de partida en lo que has elegido.")
        txt = (f"Vas a sustituir la partida «{self.partida()}» de {self.alias()} en "
               f"{self.nombre_juego()} por:\n{origen_txt}\n\n"
               f"{len(items)} archivos ({total / 1024:.0f} KB):\n{resumen}\n\n"
               "Antes se hará una copia de seguridad automática de la partida actual.\n"
               "¿Seguimos?")
        return QMessageBox.question(self, "Confirmar", txt) == QMessageBox.Yes

    def _cargar_carpeta(self, carpeta, origen_txt, limpiar=None):
        """Copia de seguridad + carga. 'carpeta' ya es una partida descifrada."""
        try:
            if not self.confirmar_carga(carpeta, origen_txt):
                if limpiar:
                    limpiar()
                return
        except Exception as e:
            if limpiar:
                limpiar()
            self.fallo(e)
            return
        uid, tid, part = self.uid(), self.juego(), self.partida()
        alias, juego = self.alias(), self.nombre_juego()

        def trabajo(aviso):
            try:
                copia = self.ps.copia_seguridad(uid, alias, tid, juego, part, COPIAS,
                                                "antes de cargar", aviso)
                n = self.ps.cargar(uid, tid, part, carpeta, aviso)
                return n, copia
            finally:
                if limpiar:
                    limpiar()

        def hecho(r):
            n, copia = r
            self.avisar(f"¡Listo! Partida cargada ({n} archivos). Copia anterior en {copia}")
            QMessageBox.information(
                self, "Partida cargada",
                f"Partida cargada en {self.alias(uid)} ✔\n\nYa puede entrar al juego.\n\n"
                f"Si algo va mal, usa «Restaurar una copia»: la partida anterior está "
                f"guardada en:\n{copia}")
            self.refrescar_partidas()

        self.lanzar(trabajo, hecho=hecho)

    def cargar_archivo(self):
        dlg = QMessageBox(self)
        dlg.setWindowTitle("¿Qué te has bajado?")
        dlg.setText("¿La partida es un archivo comprimido o una carpeta?")
        b_zip = dlg.addButton("Archivo .zip", QMessageBox.AcceptRole)
        b_dir = dlg.addButton("Carpeta", QMessageBox.AcceptRole)
        dlg.addButton(QMessageBox.Cancel)
        dlg.exec()
        inicio = next((str(d) for d in (Path.home() / "Descargas", Path.home() / "Downloads")
                       if d.exists()), str(Path.home()))
        if dlg.clickedButton() == b_zip:
            ruta, _ = QFileDialog.getOpenFileName(self, "Elige el .zip de la partida",
                                                  inicio, "Comprimidos (*.zip)")
        elif dlg.clickedButton() == b_dir:
            ruta = QFileDialog.getExistingDirectory(self, "Elige la carpeta de la partida", inicio)
        else:
            return
        if not ruta:
            return
        temp = tempfile.mkdtemp(prefix="partidasps5_")
        limpiar = lambda: shutil.rmtree(temp, ignore_errors=True)
        try:
            if ruta.lower().endswith(".zip"):
                with zipfile.ZipFile(ruta) as z:
                    for m in z.namelist():
                        if m.startswith("/") or ".." in Path(m).parts:
                            raise ps5.ErrorPS5("El zip tiene rutas raras; no lo abro.")
                    z.extractall(Path(temp) / "zip")
                base = Path(temp) / "zip"
            else:
                base = Path(ruta)
            tipo, datos = ps5.detectar_origen(base)
        except Exception as e:
            limpiar()
            self.fallo(e)
            return

        nombre = Path(ruta).name
        if tipo == "descifrada":
            self._cargar_carpeta(datos, nombre, limpiar)
            return
        # cifrada: hay que abrirla primero en la PS5
        uid, tid = self.uid(), self.juego()
        destino = Path(temp) / "descifrada"
        explicacion = ("partida de PS4 cifrada" if tipo == "ps4_cifrada"
                       else "imagen de partida de PS5 cifrada")
        self.avisar(f"Es una {explicacion}; la abro en la PS5 para sacar los archivos…")
        self.lanzar(lambda a: self.ps.descifrar_importada(uid, tid, tipo, datos, destino, a),
                    hecho=lambda _: self._cargar_carpeta(
                        ps5.detectar_origen(destino)[1], f"{nombre} ({explicacion})", limpiar),
                    error=lambda e: (limpiar(), self.fallo(e)))

    def traer_de_usuario(self):
        tid = self.juego()
        otros = [(u, self.alias(u)) for u, _, _ in self.usuarios if u != self.uid()]
        dlg = QDialog(self)
        dlg.setWindowTitle("Traer partida de otro usuario")
        v = QVBoxLayout(dlg)
        v.addWidget(QLabel(f"¿De qué usuario copio la partida de {self.nombre_juego()}?"))
        c_u = QComboBox()
        for u, a in otros:
            c_u.addItem(a, u)
        v.addWidget(c_u)
        v.addWidget(QLabel("Partida:"))
        l_p = QListWidget()
        v.addWidget(l_p)
        bb = QDialogButtonBox(QDialogButtonBox.Ok | QDialogButtonBox.Cancel)
        bb.accepted.connect(dlg.accept)
        bb.rejected.connect(dlg.reject)
        v.addWidget(bb)
        dlg.resize(420, 360)

        def cargar_lista(*_):
            l_p.clear()
            u = c_u.currentData()
            try:
                ps_ = self.ps.m.partidas(u, tid)
            except Exception as e:
                l_p.addItem(f"Error: {e}")
                return
            if not ps_:
                l_p.addItem("(este usuario no tiene partidas de este juego)")
            for p in ps_:
                it = QListWidgetItem(" — ".join(x for x in (p["dir"], p["subtitulo"], p["detalle"]) if x))
                it.setData(Qt.UserRole, p["dir"])
                l_p.addItem(it)
            l_p.setCurrentRow(0)

        c_u.currentIndexChanged.connect(cargar_lista)
        cargar_lista()
        if dlg.exec() != QDialog.Accepted or not l_p.currentItem() or \
                not l_p.currentItem().data(Qt.UserRole):
            return
        origen_uid, origen_part = c_u.currentData(), l_p.currentItem().data(Qt.UserRole)
        temp = tempfile.mkdtemp(prefix="partidasps5_")
        limpiar = lambda: shutil.rmtree(temp, ignore_errors=True)
        self.lanzar(lambda a: self.ps.descargar_partida(origen_uid, tid, origen_part,
                                                        Path(temp) / "p", a),
                    hecho=lambda _: self._cargar_carpeta(
                        Path(temp) / "p", f"la partida «{origen_part}» de {self.alias(origen_uid)}",
                        limpiar),
                    error=lambda e: (limpiar(), self.fallo(e)))

    def hacer_copia(self):
        uid, tid, part = self.uid(), self.juego(), self.partida()

        def hecho(dest):
            self.avisar(f"Copia guardada en {dest}")
            QMessageBox.information(self, "Copia hecha", f"Copia guardada en:\n{dest}")

        self.lanzar(lambda a: self.ps.copia_seguridad(uid, self.alias(uid), tid,
                                                      self.nombre_juego(tid), part, COPIAS,
                                                      "copia", a), hecho=hecho)

    def restaurar(self):
        carpeta = (COPIAS / ps5.nombre_seguro(self.alias()) /
                   ps5.nombre_seguro(f"{self.nombre_juego()} [{self.juego()}]"))
        copias = sorted(carpeta.glob("*/*/info.json"), reverse=True) if carpeta.exists() else []
        if not copias:
            ruta = QFileDialog.getExistingDirectory(
                self, "No hay copias de este juego; elige una carpeta de copia",
                str(COPIAS if COPIAS.exists() else Path.home()))
            if ruta:
                self._cargar_carpeta(ps5.detectar_origen(ruta)[1], ruta)
            return
        etiquetas = []
        for c in copias:
            info = json.loads(c.read_text())
            etiquetas.append(f"{info['fecha'].replace('_', ' ')} — partida {info['partida']} "
                             f"({info['motivo']})")
        el, ok = QInputDialog.getItem(self, "Restaurar copia", "¿Qué copia restauro?",
                                      etiquetas, 0, False)
        if ok:
            c = copias[etiquetas.index(el)].parent
            self._cargar_carpeta(c / "partida", f"la copia del {el}")

    def abrir_copias(self):
        COPIAS.mkdir(parents=True, exist_ok=True)
        if sys.platform == "win32":
            os.startfile(str(COPIAS))
        else:
            subprocess.Popen(["xdg-open", str(COPIAS)])

    def closeEvent(self, e):
        if self.ocupado:
            if QMessageBox.question(self, "Hay una operación en marcha",
                                    "Se está copiando una partida. ¿Seguro que quieres "
                                    "cerrar? Puede quedar a medias.") != QMessageBox.Yes:
                e.ignore()
                return
        if self.ps:
            try:
                self.ps.cerrar()
            except Exception:
                pass
        e.accept()


def activar_registro():
    """Errores y cierres inesperados a registro.txt (en el .exe no hay consola)."""
    import faulthandler
    try:
        CONFIG.parent.mkdir(parents=True, exist_ok=True)
        f = open(CONFIG.parent / "registro.txt", "a", buffering=1, encoding="utf-8")
    except OSError:
        return
    f.write(f"\n=== {datetime.now():%Y-%m-%d %H:%M:%S} Partidas PS5 ({sys.platform}) ===\n")
    faulthandler.enable(f, all_threads=True)
    if sys.stderr is None or getattr(sys, "frozen", False):
        sys.stderr = f
        sys.stdout = f
    activar_registro.f = f  # que no se cierre


def main():
    activar_registro()
    app = QApplication(sys.argv)
    app.setApplicationName("Partidas PS5")
    app.setDesktopFileName("partidas-ps5")
    v = Ventana()
    v.show()
    sys.exit(app.exec())


if __name__ == "__main__":
    main()
