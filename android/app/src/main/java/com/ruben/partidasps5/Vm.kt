package com.ruben.partidasps5

import android.app.Application
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipInputStream

sealed class Dialogo {
    data class Error(val msg: String) : Dialogo()
    data class Info(val titulo: String, val msg: String) : Dialogo()
    data class Confirmar(val titulo: String, val msg: String, val si: () -> Unit, val no: () -> Unit = {}) : Dialogo()
    data class Alias(val uid: Int, val actual: String) : Dialogo()
    object ZipOCarpeta : Dialogo()
    object EsperandoPldmgr : Dialogo()
    data class Traer(val otros: List<Pair<Int, String>>) : Dialogo()
    data class Restaurar(val copias: List<Pair<File, String>>) : Dialogo()
}

data class Copia(val carpeta: File, val etiqueta: String)

class Vm(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("config", Context.MODE_PRIVATE)
    val copiasDir: File = File(app.getExternalFilesDir(null) ?: app.filesDir, "Copias")

    var ip by mutableStateOf(prefs.getString("ip", "") ?: "")
    var ps: Ps5? by mutableStateOf(null)
    var fw by mutableStateOf("")
    var usuarios by mutableStateOf(listOf<Usuario>())
    var uid: Int? by mutableStateOf(null)
    var nombres by mutableStateOf(mapOf<String, String>())
    val iconos = mutableStateMapOf<String, ImageBitmap?>()
    var juegos by mutableStateOf(listOf<String>())
    var juego: String? by mutableStateOf(null)
    var partidas by mutableStateOf(listOf<Partida>())
    var partida: Partida? by mutableStateOf(null)
    var ocupado by mutableStateOf(false)
    var aviso by mutableStateOf("Enciende la PS5, activa el jailbreak y carga el FTP. Después pulsa Conectar.")
    var dialogo: Dialogo? by mutableStateOf(null)
    @Volatile private var cancelarEspera = false

    private val elf: () -> ByteArray = { app.assets.open("mounter.elf").use { it.readBytes() } }

    // ── utilidades ──
    private fun alias(u: Int?): String {
        if (u == null) return ""
        prefs.getString("alias_${hex(u)}", null)?.let { return it }
        return usuarios.firstOrNull { it.uid == u }?.nombre ?: "Usuario ${hex(u)}"
    }
    fun aliasDe(u: Int) = alias(u)
    fun nombreJuego(t: String?) = t?.let { nombres[it] ?: it } ?: ""

    private fun <T> lanzar(trabajo: (Aviso) -> T, hecho: (T) -> Unit = {}, error: ((Exception) -> Unit)? = null) {
        ocupado = true
        viewModelScope.launch {
            try {
                val r = withContext(Dispatchers.IO) {
                    trabajo { m -> viewModelScope.launch { aviso = m } }
                }
                ocupado = false
                hecho(r)
            } catch (e: Exception) {
                ocupado = false
                if (error != null) error(e) else fallo(e)
            }
        }
    }

    private fun fallo(e: Exception) {
        val msg = e.message ?: e.javaClass.simpleName
        aviso = "Error: $msg"
        dialogo = Dialogo.Error(msg)
    }

    // ── conexión ──
    fun conectar() {
        ps?.let { viejo ->
            ps = null
            lanzar({ viejo.cerrar() }, { desconectado() })
            return
        }
        prefs.edit().putString("ip", ip.trim()).apply()
        val nuevo = Ps5(ip.trim(), elf, getApplication<Application>().cacheDir)
        lanzar({ a ->
            val f = nuevo.conectar(a)
            a("Leyendo usuarios y juegos…")
            Triple(f, nuevo.usuarios(), nuevo.nombresJuegos())
        }, { (f, us, ns) ->
            ps = nuevo; fw = f; nombres = ns
            usuarios = us.sortedWith(compareBy({ !it.activo }, { it.uid }))
            val pref = prefs.getString("usuario", null)
            elegirUsuario(usuarios.firstOrNull { hex(it.uid) == pref }?.uid ?: usuarios.firstOrNull()?.uid)
        }, { e ->
            if (e is NecesitaLanzar) sinPayload(nuevo, e.hayFtp) else fallo(e)
        })
    }

    private fun sinPayload(p: Ps5, hayFtp: Boolean) {
        if (!hayFtp) {
            fallo(ErrorPS5("No encuentro la PS5 en esa IP.\n\nComprueba que está encendida, con el " +
                    "jailbreak activo, con el FTP cargado (puerto 2121) y que el móvil está en la misma wifi."))
            return
        }
        dialogo = Dialogo.Confirmar("Falta el Save Mounter",
            "La PS5 responde, pero el Save Mounter no está en marcha y no hay cargador de payloads " +
                    "en el puerto 9021.\n\n¿Lo instalo en tu pldmgr? Solo se hace una vez; luego basta " +
                    "con lanzarlo desde pldmgr.", si = {
                lanzar({ p.instalarEnPldmgr() }, {
                    cancelarEspera = false
                    dialogo = Dialogo.EsperandoPldmgr
                    lanzar({ p.esperarPayload(180) { cancelarEspera } }, { ok ->
                        if (dialogo == Dialogo.EsperandoPldmgr) dialogo = null
                        if (ok) conectar()
                        else if (!cancelarEspera) fallo(ErrorPS5("No he visto arrancar el Save Mounter."))
                    })
                })
            })
    }

    fun cancelarPldmgr() { cancelarEspera = true; dialogo = null }

    private fun desconectado() {
        fw = ""; usuarios = emptyList(); uid = null; juegos = emptyList(); juego = null
        partidas = emptyList(); partida = null
        aviso = "Desconectado."
    }

    // ── usuarios, juegos, partidas ──
    fun elegirUsuario(u: Int?) {
        uid = u; juegos = emptyList(); juego = null; partidas = emptyList(); partida = null
        val p = ps ?: return
        if (u == null) return
        prefs.edit().putString("usuario", hex(u)).apply()
        lanzar({ a ->
            a("Buscando juegos de ${alias(u)}…")
            val ts = p.m!!.juegos(u)
            for (t in ts) if (!iconos.containsKey(t)) {
                val b = p.icono(t)
                iconos[t] = b?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
            }
            ts
        }, { ts ->
            if (uid != u) return@lanzar
            juegos = ts.sortedBy { nombreJuego(it).lowercase() }
            aviso = if (ts.isEmpty()) "${alias(u)} no tiene partidas guardadas."
                    else "${ts.size} juegos con partidas de ${alias(u)}."
        })
    }

    fun ponerAlias(u: Int, nombre: String) {
        if (nombre.isNotBlank()) prefs.edit().putString("alias_${hex(u)}", nombre.trim()).apply()
        usuarios = usuarios.toList() // refrescar
    }

    fun elegirJuego(t: String?) {
        juego = t; partidas = emptyList(); partida = null
        val p = ps ?: return
        val u = uid ?: return
        if (t == null) return
        refrescarPartidas(p, u, t)
    }

    private fun refrescarPartidas(p: Ps5, u: Int, t: String) {
        lanzar({ p.m!!.partidas(u, t) }, { ps_ ->
            if (juego != t || uid != u) return@lanzar
            partidas = ps_.sortedByDescending { it.fecha }
            partida = partidas.firstOrNull()
            aviso = if (ps_.isEmpty()) "Este juego no tiene partidas. Entra al juego con este usuario y " +
                    "guarda una vez; luego vuelve aquí." else "Elige la partida y lo que quieres hacer."
        })
    }

    // ── acciones ──
    private fun tempDir(): File =
        File(getApplication<Application>().cacheDir, "tmp_${System.currentTimeMillis()}").apply { mkdirs() }

    /** Pide confirmación, hace copia automática y carga 'carpeta' en la partida elegida. */
    private fun cargarCarpeta(carpeta: File, origenTxt: String, limpiar: () -> Unit = {}) {
        val p = ps ?: return limpiar()
        val u = uid ?: return limpiar()
        val t = juego ?: return limpiar()
        val part = partida?.dir ?: return limpiar()
        val r = resumen(carpeta)
        if (r.archivos.isEmpty()) {
            limpiar(); fallo(ErrorPS5("No he encontrado archivos de partida en lo que has elegido.")); return
        }
        val lista = r.archivos.take(12).joinToString("\n") +
                if (r.archivos.size > 12) "\n… y ${r.archivos.size - 12} más" else ""
        val al = alias(u); val jn = nombreJuego(t)
        dialogo = Dialogo.Confirmar("Confirmar",
            "Vas a sustituir la partida «$part» de $al en $jn por:\n$origenTxt\n\n" +
                    "${r.archivos.size} archivos (${r.total / 1024} KB):\n$lista\n\n" +
                    "Antes se hará una copia de seguridad automática de la partida actual.\n¿Seguimos?",
            si = {
                lanzar({ a ->
                    try {
                        val copia = p.copiaSeguridad(u, al, t, jn, part, copiasDir, "antes de cargar", a)
                        p.cargar(u, t, part, carpeta, a) to copia
                    } finally { limpiar() }
                }, { (n, _) ->
                    aviso = "¡Listo! Partida cargada ($n archivos)."
                    dialogo = Dialogo.Info("Partida cargada",
                        "Partida cargada en $al ✔\n\nYa puede entrar al juego.\n\nSi algo va mal, usa " +
                                "«Restaurar una copia»: la partida anterior está guardada.")
                    refrescarPartidas(p, u, t)
                })
            }, no = limpiar)
    }

    /** Lo elegido con el selector de Android (zip o carpeta). */
    fun cargarUri(uri: Uri, esZip: Boolean) {
        val ctx = getApplication<Application>()
        val p = ps ?: return
        val u = uid ?: return
        val t = juego ?: return
        val temp = tempDir()
        val limpiar = { temp.deleteRecursively(); Unit }
        lanzar({ a ->
            a("Leyendo lo que has elegido…")
            val base = File(temp, "origen")
            if (esZip) extraerZip(ctx, uri, base) else copiarArbol(ctx, uri, base)
            val o = detectarOrigen(base)
            if (o is Origen.Descifrada) o.raiz to ""
            else {
                val txt = if (o is Origen.Ps4Cifrada) "partida de PS4 cifrada" else "imagen de partida de PS5 cifrada"
                a("Es una $txt; la abro en la PS5 para sacar los archivos…")
                val dest = File(temp, "descifrada")
                p.descifrarImportada(u, t, o, dest, a)
                (detectarOrigen(dest) as Origen.Descifrada).raiz to " ($txt)"
            }
        }, { (carpeta, extra) ->
            val nombre = DocumentFile.fromSingleUri(ctx, uri)?.name ?: if (esZip) "el zip" else "la carpeta"
            cargarCarpeta(carpeta, nombre + extra, limpiar)
        }, { e -> limpiar(); fallo(e) })
    }

    fun abrirTraer() {
        val otros = usuarios.filter { it.uid != uid }.map { it.uid to alias(it.uid) }
        dialogo = Dialogo.Traer(otros)
    }

    fun partidasDe(u: Int, cb: (List<Partida>) -> Unit) {
        val p = ps ?: return
        val t = juego ?: return
        lanzar({ p.m!!.partidas(u, t) }, cb, { cb(emptyList()) })
    }

    fun traer(origenUid: Int, origenPart: String) {
        val p = ps ?: return
        val t = juego ?: return
        val temp = tempDir()
        val limpiar = { temp.deleteRecursively(); Unit }
        lanzar({ a -> p.descargarPartida(origenUid, t, origenPart, File(temp, "p"), a) },
            { cargarCarpeta(File(temp, "p"), "la partida «$origenPart» de ${alias(origenUid)}", limpiar) },
            { e -> limpiar(); fallo(e) })
    }

    fun hacerCopia() {
        val p = ps ?: return
        val u = uid ?: return
        val t = juego ?: return
        val part = partida?.dir ?: return
        lanzar({ a -> p.copiaSeguridad(u, alias(u), t, nombreJuego(t), part, copiasDir, "copia", a) }, {
            aviso = "Copia guardada."
            dialogo = Dialogo.Info("Copia hecha", "Copia guardada en el móvil.\n\n${it.path}")
        })
    }

    fun abrirRestaurar() {
        val u = uid ?: return
        val t = juego ?: return
        val carpeta = File(copiasDir, "${nombreSeguro(alias(u))}/${nombreSeguro("${nombreJuego(t)} [$t]")}")
        val copias = carpeta.listFiles().orEmpty().flatMap { it.listFiles().orEmpty().toList() }
            .filter { File(it, "info.json").isFile }
            .sortedByDescending { it.name }
            .map { c ->
                val info = JSONObject(File(c, "info.json").readText())
                c to "${info.getString("fecha").replace('_', ' ')} — partida ${info.getString("partida")} " +
                        "(${info.getString("motivo")})"
            }
        if (copias.isEmpty()) {
            dialogo = Dialogo.Info("Sin copias", "Todavía no hay copias de este juego para ${alias(u)} en este móvil.")
            return
        }
        dialogo = Dialogo.Restaurar(copias)
    }

    fun restaurar(c: File, etiqueta: String) = cargarCarpeta(File(c, "partida"), "la copia del $etiqueta")

    override fun onCleared() {
        val p = ps
        if (p != null) Thread { try { p.cerrar() } catch (_: Exception) {} }.start()
    }
}

// ── copiar lo elegido con el selector de Android ──

private fun extraerZip(ctx: Context, uri: Uri, destino: File) {
    destino.mkdirs()
    val raiz = destino.canonicalPath + File.separator
    val entrada = ctx.contentResolver.openInputStream(uri) ?: throw ErrorPS5("No se pudo abrir el zip")
    ZipInputStream(entrada).use { z ->
        var n = 0
        while (true) {
            val e = z.nextEntry ?: break
            val f = File(destino, e.name)
            if (!f.canonicalPath.startsWith(raiz)) throw ErrorPS5("El zip tiene rutas raras; no lo abro.")
            if (e.isDirectory) f.mkdirs()
            else { f.parentFile?.mkdirs(); f.outputStream().use { z.copyTo(it) }; n++ }
        }
        if (n == 0) throw ErrorPS5("El zip está vacío o no es un zip válido.")
    }
}

private fun copiarArbol(ctx: Context, uri: Uri, destino: File) {
    val raiz = DocumentFile.fromTreeUri(ctx, uri) ?: throw ErrorPS5("No se pudo abrir la carpeta")
    fun copiar(d: DocumentFile, dest: File) {
        dest.mkdirs()
        for (h in d.listFiles()) {
            val nombre = h.name ?: continue
            if (h.isDirectory) copiar(h, File(dest, nombre))
            else ctx.contentResolver.openInputStream(h.uri)?.use { i ->
                File(dest, nombre).outputStream().use { i.copyTo(it) }
            }
        }
    }
    copiar(raiz, destino)
}
