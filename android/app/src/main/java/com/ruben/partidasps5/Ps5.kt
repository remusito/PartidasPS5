package com.ruben.partidasps5

// Comunicación con la PS5: payload mounter.elf (puerto 9090) + FTP (2121).
// Es la misma lógica que ps5.py de la versión de escritorio.

import android.database.sqlite.SQLiteDatabase
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPClientConfig
import org.apache.commons.net.ftp.FTPReply
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

const val PUERTO_MOUNTER = 9090
const val PUERTO_ELFLDR = 9021
const val PUERTO_FTP = 2121
const val PLDMGR_DIR = "/data/pldmgr/payloads/local/SaveMounter"
const val TMP_IMPORT = "PPS5TMPIMPORT"

open class ErrorPS5(msg: String) : Exception(msg)
class NecesitaLanzar(val hayFtp: Boolean) : ErrorPS5("El Save Mounter no está en marcha en la PS5")

typealias Aviso = (String) -> Unit

data class Usuario(val uid: Int, val nombre: String?, val activo: Boolean)
data class Partida(val dir: String, val titulo: String, val subtitulo: String,
                   val detalle: String, val fecha: Long)

fun hex(uid: Int): String = Integer.toHexString(uid)

fun puertoAbierto(ip: String, puerto: Int, ms: Int = 1500): Boolean = try {
    Socket().use { it.connect(InetSocketAddress(ip, puerto), ms) }
    true
} catch (e: IOException) {
    false
}

// ── Payload ─────────────────────────────────────────────────

class Mounter(private val ip: String) {
    private var s: Socket? = null
    private lateinit var entrada: DataInputStream
    private lateinit var salida: OutputStream

    fun conectar(intentos: Int = 10) {
        var ultimo: Exception? = null
        repeat(intentos) {
            try {
                val sock = Socket()
                sock.connect(InetSocketAddress(ip, PUERTO_MOUNTER), 5000)
                sock.soTimeout = 60000
                s = sock
                entrada = DataInputStream(BufferedInputStream(sock.getInputStream()))
                salida = sock.getOutputStream()
                return
            } catch (e: IOException) {
                ultimo = e
                Thread.sleep(500)
            }
        }
        throw ErrorPS5("No se pudo conectar con el Save Mounter: ${ultimo?.message}")
    }

    // No mandamos EXIT: así el payload sigue vivo. Al desconectar, desmonta solo.
    fun cerrar() {
        try { s?.close() } catch (_: IOException) {}
        s = null
    }

    private fun enviar(cmd: String) {
        if (s == null) throw ErrorPS5("No conectado")
        salida.write("$cmd\n".toByteArray())
        salida.flush()
    }

    private fun linea(): String {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = entrada.read()
            if (c < 0) throw ErrorPS5("La PS5 cerró la conexión")
            if (c == '\n'.code) break
            if (c != '\r'.code) b.write(c)
        }
        return b.toString("UTF-8")
    }

    private fun ok(): String {
        val l = linea()
        return when {
            l.startsWith("ERR ") -> throw ErrorPS5(l.substring(4))
            l == "OK" -> ""
            l.startsWith("OK ") -> l.substring(3)
            else -> throw ErrorPS5("Respuesta inesperada: $l")
        }
    }

    @Synchronized fun firmware(): String { enviar("GET_FW"); return ok() }

    @Synchronized fun usuariosActivos(): List<Pair<Int, String>> {
        enviar("GET_USERS")
        val n = ok().toInt()
        return (0 until n).mapNotNull {
            val l = linea()
            val i = l.indexOf(' ')
            if (i < 0) null else java.lang.Long.parseLong(l.substring(0, i), 16).toInt() to l.substring(i + 1)
        }
    }

    @Synchronized fun juegos(uid: Int): List<String> {
        enviar("LIST_SAVES ${hex(uid)}")
        val n = ok().toInt()
        return (0 until n).map { linea() }.toSortedSet().toList()
    }

    @Synchronized fun partidas(uid: Int, tid: String): List<Partida> {
        enviar("SEARCH ${hex(uid)} $tid")
        val n = ok().toInt()
        return (0 until n).map {
            val p = linea().split("\t") + List(5) { "" }
            Partida(p[0], p[1], p[2], p[3], p[4].toLongOrNull() ?: 0L)
        }
    }

    @Synchronized fun montar(uid: Int, tid: String, nombre: String): String {
        enviar("MOUNT ${hex(uid)} $tid $nombre"); return ok()
    }

    @Synchronized fun desmontar() { enviar("UMOUNT"); ok() }

    @Synchronized fun leer(ruta: String, maximo: Int = 64 * 1024 * 1024): ByteArray {
        enviar("READ_FILE $ruta")
        val n = ok().toInt()
        if (n > maximo) throw ErrorPS5("Archivo demasiado grande")
        val datos = ByteArray(n)
        entrada.readFully(datos)
        return datos
    }
}

// ── FTP ─────────────────────────────────────────────────────

class Ftp(ip: String) : Closeable {
    private val f = FTPClient()

    init {
        f.configure(FTPClientConfig(FTPClientConfig.SYST_UNIX))
        f.controlEncoding = "UTF-8"
        f.connectTimeout = 10000
        f.setDefaultTimeout(30000)
        try {
            f.connect(ip, PUERTO_FTP)
            f.soTimeout = 30000
            if (!FTPReply.isPositiveCompletion(f.replyCode)) throw IOException(f.replyString)
            f.login("anonymous", "")
            f.enterLocalPassiveMode()
            f.setFileType(FTP.BINARY_FILE_TYPE)
        } catch (e: IOException) {
            close()
            throw ErrorPS5("No se pudo conectar al FTP de la PS5 (puerto $PUERTO_FTP): ${e.message}")
        }
    }

    override fun close() {
        try { if (f.isConnected) { f.logout(); f.disconnect() } } catch (_: IOException) {}
    }

    private fun comprobar(ok: Boolean, que: String) {
        if (!ok) throw ErrorPS5("FTP: $que (${f.replyString?.trim()})")
    }

    data class Entrada(val nombre: String, val esDir: Boolean)

    fun listar(ruta: String): List<Entrada> {
        comprobar(f.changeWorkingDirectory(ruta), "no puedo entrar en $ruta")
        return f.listFiles().filterNotNull()
            .filter { it.name != "." && it.name != ".." }
            .map { Entrada(it.name, it.isDirectory) }
    }

    fun existeDir(ruta: String) = f.changeWorkingDirectory(ruta)

    fun mkdir(ruta: String) { f.makeDirectory(ruta) }

    fun subir(local: File, remoto: String) =
        local.inputStream().use { comprobar(f.storeFile(remoto, it), "no se pudo escribir $remoto") }

    fun subirBytes(datos: ByteArray, remoto: String) =
        comprobar(f.storeFile(remoto, ByteArrayInputStream(datos)), "no se pudo escribir $remoto")

    fun bajar(remoto: String, local: File) =
        local.outputStream().use { comprobar(f.retrieveFile(remoto, it), "no se pudo leer $remoto") }

    fun borrar(ruta: String) = comprobar(f.deleteFile(ruta), "no se pudo borrar $ruta")

    fun bajarArbol(remoto: String, local: File, aviso: Aviso?): Int {
        local.mkdirs()
        var n = 0
        for (e in listar(remoto)) {
            val r = "${remoto.trimEnd('/')}/${e.nombre}"
            val l = File(local, e.nombre)
            if (e.esDir) n += bajarArbol(r, l, aviso)
            else { aviso?.invoke("Bajando ${e.nombre}"); bajar(r, l); n++ }
        }
        return n
    }

    fun borrarArbol(remoto: String, quitarRaiz: Boolean = true, excepto: Set<String> = emptySet()) {
        for (e in listar(remoto)) {
            if (e.nombre in excepto) continue
            val r = "${remoto.trimEnd('/')}/${e.nombre}"
            if (e.esDir) borrarArbol(r) else borrar(r)
        }
        if (quitarRaiz) {
            f.changeWorkingDirectory("/")
            comprobar(f.removeDirectory(remoto), "no se pudo borrar la carpeta $remoto")
        }
    }

    fun subirArbol(local: File, remoto: String, excepto: Set<String> = emptySet(), aviso: Aviso?): Int {
        var n = 0
        for (h in (local.listFiles() ?: emptyArray()).sortedBy { it.name }) {
            if (h.name in excepto) continue
            val r = "${remoto.trimEnd('/')}/${h.name}"
            if (h.isDirectory) { mkdir(r); n += subirArbol(h, r, aviso = aviso) }
            else { aviso?.invoke("Subiendo ${h.name}"); subir(h, r); n++ }
        }
        return n
    }
}

// ── Utilidades locales ──────────────────────────────────────

fun nombreSeguro(s: String): String {
    val r = s.map { if (it.isLetterOrDigit() || it in " -_.()[]") it else '_' }
        .joinToString("").trim().trimEnd('.')
    return r.ifEmpty { "sin_nombre" }
}

sealed class Origen {
    data class Descifrada(val raiz: File) : Origen()
    data class Ps4Cifrada(val imagen: File, val bin: File) : Origen()
    data class Ps5Cifrada(val imagen: File) : Origen()
}

/** Analiza lo que ha elegido el usuario (ya copiado a una carpeta local). */
fun detectarOrigen(ruta: File): Origen {
    val todos = ruta.walkTopDown().toList()
    // 1) PS4 cifrada: <nombre>.bin de 96 bytes + <nombre> o sdimg_<nombre>
    for (f in todos) {
        if (f.isFile && f.name.endsWith(".bin") && f.length() == 96L) {
            val base = f.name.dropLast(4)
            for (cand in listOf(base, "sdimg_$base")) {
                val img = File(f.parentFile, cand)
                if (img.isFile) return Origen.Ps4Cifrada(img, f)
            }
        }
    }
    // 2) carpeta que contiene sce_sys (la menos profunda)
    todos.filter { it.isDirectory && it.name == "sce_sys" }
        .minByOrNull { it.path.count { c -> c == File.separatorChar } }
        ?.let { return Origen.Descifrada(it.parentFile!!) }
    // 3) imagen sdimg_ suelta (PS5 cifrada)
    todos.firstOrNull { it.isFile && it.name.startsWith("sdimg_") }?.let { return Origen.Ps5Cifrada(it) }
    // 4) sin sce_sys: bajar por carpetas "envoltorio"
    var raiz = ruta
    while (true) {
        val hijos = raiz.listFiles()?.filter { !it.name.startsWith(".") } ?: break
        if (hijos.size == 1 && hijos[0].isDirectory) raiz = hijos[0] else break
    }
    return Origen.Descifrada(raiz)
}

data class Resumen(val archivos: List<String>, val total: Long)

fun resumen(carpeta: File): Resumen {
    val archivos = carpeta.walkTopDown()
        .onEnter { it == carpeta || it.name != "sce_sys" }
        .filter { it.isFile }
        .toList()
    return Resumen(archivos.map { it.relativeTo(carpeta).path }.sorted(), archivos.sumOf { it.length() })
}

// ── Lógica de alto nivel ────────────────────────────────────

class Ps5(val ip: String, private val elf: () -> ByteArray, private val cache: File) {
    var m: Mounter? = null
        private set
    private var montada: String? = null

    fun conectar(aviso: Aviso): String {
        if (!puertoAbierto(ip, PUERTO_MOUNTER)) {
            if (puertoAbierto(ip, PUERTO_ELFLDR)) {
                aviso("Enviando el Save Mounter a la PS5…")
                Socket().use {
                    it.connect(InetSocketAddress(ip, PUERTO_ELFLDR), 10000)
                    it.getOutputStream().write(elf())
                }
                Thread.sleep(1500)
            } else {
                throw NecesitaLanzar(puertoAbierto(ip, PUERTO_FTP))
            }
        }
        aviso("Conectando…")
        val mm = Mounter(ip)
        mm.conectar()
        val fw = mm.firmware()
        if (!puertoAbierto(ip, PUERTO_FTP)) {
            mm.cerrar()
            throw ErrorPS5("Conectado al Save Mounter, pero el FTP de la PS5 no responde " +
                    "(puerto $PUERTO_FTP). Cárgalo y vuelve a conectar.")
        }
        m = mm
        return fw
    }

    fun esperarPayload(segundos: Int, cancelado: () -> Boolean): Boolean {
        val fin = System.currentTimeMillis() + segundos * 1000L
        while (System.currentTimeMillis() < fin && !cancelado()) {
            if (puertoAbierto(ip, PUERTO_MOUNTER, 1000)) return true
            Thread.sleep(1000)
        }
        return false
    }

    fun instalarEnPldmgr() {
        Ftp(ip).use { f ->
            if (!f.existeDir("/data/pldmgr/payloads/local"))
                throw ErrorPS5("No encuentro pldmgr en la PS5 (/data/pldmgr/payloads/local).")
            f.mkdir(PLDMGR_DIR)
            f.subirBytes(elf(), "$PLDMGR_DIR/SaveMounter.elf")
            val meta = JSONObject()
                .put("schema", 2).put("kind", "local").put("filename", "SaveMounter.elf")
                .put("installed_at", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(Date()))
                .put("origin", "ftp").put("origin_detail", "PartidasPS5")
            f.subirBytes(meta.toString(2).toByteArray(), "$PLDMGR_DIR/meta.json")
        }
    }

    fun cerrar() {
        m?.let {
            if (montada != null) try { it.desmontar() } catch (_: Exception) {}
            montada = null
            it.cerrar()
        }
        m = null
    }

    private fun mm() = m ?: throw ErrorPS5("No conectado")

    fun usuarios(): List<Usuario> {
        val activos = mm().usuariosActivos().toMap()
        val todos = LinkedHashMap<Int, String?>(activos)
        try {
            Ftp(ip).use { f ->
                for (e in f.listar("/user/home")) {
                    if (e.esDir && e.nombre.length == 8) {
                        e.nombre.toLongOrNull(16)?.let { todos.putIfAbsent(it.toInt(), null) }
                    }
                }
            }
        } catch (_: Exception) {}
        return todos.map { (uid, n) -> Usuario(uid, n, uid in activos) }
    }

    fun nombresJuegos(): Map<String, String> {
        val datos = try { mm().leer("/system_data/priv/mms/app.db") } catch (_: Exception) { return emptyMap() }
        val t = File.createTempFile("app", ".db", cache)
        return try {
            t.writeBytes(datos)
            SQLiteDatabase.openDatabase(t.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT titleId, titleName FROM tbl_contentinfo WHERE titleName IS NOT NULL", null).use { c ->
                    buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) }
                }
            }
        } catch (_: Exception) {
            emptyMap()
        } finally {
            t.delete()
        }
    }

    fun icono(tid: String): ByteArray? =
        try { mm().leer("/user/appmeta/$tid/icon0.png", 4 * 1024 * 1024) } catch (_: Exception) { null }

    private fun montar(uid: Int, tid: String, nombre: String): String =
        mm().montar(uid, tid, nombre).also { montada = it }

    private fun desmontar() {
        if (montada != null) { mm().desmontar(); montada = null }
    }

    fun descargarPartida(uid: Int, tid: String, nombre: String, destino: File, aviso: Aviso): Int {
        aviso("Abriendo la partida en la PS5…")
        val mp = montar(uid, tid, nombre)
        val n = try {
            Ftp(ip).use { it.bajarArbol(mp, destino, aviso) }
        } finally {
            desmontar()
        }
        if (n == 0) throw ErrorPS5("La partida estaba vacía o no se pudo leer.")
        return n
    }

    fun copiaSeguridad(uid: Int, alias: String, tid: String, juego: String, partida: String,
                       copias: File, motivo: String, aviso: Aviso): File {
        val sello = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val dest = File(copias, "${nombreSeguro(alias)}/${nombreSeguro("$juego [$tid]")}/" +
                "${nombreSeguro(partida)}/$sello $motivo")
        try {
            descargarPartida(uid, tid, partida, File(dest, "partida"), aviso)
        } catch (e: Exception) {
            dest.deleteRecursively()
            throw e
        }
        File(dest, "info.json").writeText(JSONObject()
            .put("usuario", alias).put("uid", hex(uid)).put("juego", juego).put("title_id", tid)
            .put("partida", partida).put("fecha", sello).put("motivo", motivo).toString(2))
        return dest
    }

    fun descifrarImportada(uid: Int, tid: String, origen: Origen, destino: File, aviso: Aviso) {
        val remotos: List<Pair<File, String>> = when (origen) {
            is Origen.Ps4Cifrada -> {
                val c = "/user/home/${hex(uid)}/savedata/$tid"
                listOf(origen.imagen to "$c/sdimg_$TMP_IMPORT", origen.bin to "$c/$TMP_IMPORT.bin")
            }
            is Origen.Ps5Cifrada ->
                listOf(origen.imagen to "/user/home/${hex(uid)}/savedata_prospero/$tid/sdimg_$TMP_IMPORT")
            else -> return
        }
        Ftp(ip).use { f ->
            f.mkdir(remotos[0].second.substringBeforeLast('/'))
            for ((l, r) in remotos) { aviso("Subiendo ${l.name} para abrirla…"); f.subir(l, r) }
        }
        try {
            try {
                descargarPartida(uid, tid, TMP_IMPORT, destino, aviso)
            } catch (e: ErrorPS5) {
                if (origen is Origen.Ps5Cifrada)
                    throw ErrorPS5("No se pudo abrir la partida cifrada de PS5 (${e.message}). " +
                            "Las partidas de PS5 cifradas suelen ir atadas a la consola donde " +
                            "se crearon: busca la versión descifrada.")
                throw ErrorPS5("No se pudo abrir la partida cifrada de PS4: ${e.message}")
            }
        } finally {
            Ftp(ip).use { f -> for ((_, r) in remotos) try { f.borrar(r) } catch (_: Exception) {} }
        }
    }

    /** Sustituye el contenido de la partida (menos sce_sys) por 'carpeta'. */
    fun cargar(uid: Int, tid: String, partida: String, carpeta: File, aviso: Aviso): Int {
        aviso("Abriendo la partida de destino…")
        val mp = montar(uid, tid, partida)
        try {
            Ftp(ip).use { f ->
                aviso("Borrando el contenido antiguo…")
                f.borrarArbol(mp, quitarRaiz = false, excepto = setOf("sce_sys"))
                return f.subirArbol(carpeta, mp, excepto = setOf("sce_sys"), aviso = aviso)
            }
        } catch (e: ErrorPS5) {
            throw ErrorPS5("${e.message}\n\nSi dice que no hay espacio, la partida descargada es " +
                    "más grande que la de la consola. Restaura la copia automática.")
        } finally {
            aviso("Guardando y cerrando la partida…")
            desmontar()
        }
    }
}
