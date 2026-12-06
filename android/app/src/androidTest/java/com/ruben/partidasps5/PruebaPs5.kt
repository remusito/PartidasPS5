package com.ruben.partidasps5

// Pruebas en el móvil contra la PS5 simulada (pruebas/ps5_falsa.py) en el ordenador.
// Preparación: arrancar ps5_falsa.py y reenviar los puertos al móvil:
//   for p in 9090 2121 $(seq 60000 60010); do adb reverse tcp:$p tcp:$p; done
// Ejecutar: ./gradlew connectedAndroidTest

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class PruebaPs5 {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val padre = 0x10000001
    private val hijo = 0x10000002

    private fun leerArbol(p: Ps5, uid: Int, tid: String, dir: String): Map<String, String> {
        val d = File(ctx.cacheDir, "lectura_${System.nanoTime()}")
        p.descargarPartida(uid, tid, dir, d) {}
        return d.walkTopDown().filter { it.isFile }.associate { it.relativeTo(d).path to it.readText() }
            .also { d.deleteRecursively() }
    }

    @Test fun a_logica() {
        val elf = { ctx.assets.open("mounter.elf").use { it.readBytes() } }
        val p = Ps5("127.0.0.1", elf, ctx.cacheDir)
        assertEquals("4.03", p.conectar {})
        val us = p.usuarios()
        assertEquals(setOf(padre, hijo), us.map { it.uid }.toSet())
        assertTrue(us.first { it.uid == padre }.activo)
        assertEquals("Juego de Prueba PS5", p.nombresJuegos()["PPSA01234"])
        assertEquals(listOf("CUSA11111", "PPSA01234"), p.m!!.juegos(hijo))
        assertNotNullIcono(p)
        assertEquals("SAVEDATA00", p.m!!.partidas(hijo, "PPSA01234").single().dir)

        // copia de seguridad
        val copias = File(ctx.cacheDir, "copias").apply { deleteRecursively() }
        val c = p.copiaSeguridad(hijo, "Hijo", "PPSA01234", "Juego", "SAVEDATA00", copias, "copia") {}
        assertTrue(File(c, "partida/sce_sys/param.sfo").isFile && File(c, "info.json").isFile)

        // cargar una descargada (con carpeta envoltorio y sce_sys ajeno)
        val dl = File(ctx.cacheDir, "descarga").apply { deleteRecursively() }
        File(dl, "Juego 100%/SAVEDATA00/sce_sys").mkdirs()
        File(dl, "Juego 100%/SAVEDATA00/sce_sys/param.sfo").writeText("SFO-AJENO")
        File(dl, "Juego 100%/SAVEDATA00/partida.dat").writeText("progreso 100%")
        val o = detectarOrigen(dl) as Origen.Descifrada
        assertEquals(1, p.cargar(hijo, "PPSA01234", "SAVEDATA00", o.raiz) {})
        val h = leerArbol(p, hijo, "PPSA01234", "SAVEDATA00")
        assertEquals(mapOf("partida.dat" to "progreso 100%", "sce_sys/param.sfo" to "SFO-de-10000002"), h)
        assertEquals("progreso 3% de 10000001", leerArbol(p, padre, "PPSA01234", "SAVEDATA00")["partida.dat"])

        // PS4 cifrada (en la simulación la imagen es un zip)
        val enc = File(ctx.cacheDir, "ps4enc/CUSA11111").apply { parentFile!!.deleteRecursively(); mkdirs() }
        ZipOutputStream(File(enc, "SAVE0").outputStream()).use { z ->
            z.putNextEntry(ZipEntry("sce_sys/param.sfo")); z.write("ajeno".toByteArray())
            z.putNextEntry(ZipEntry("data.bin")); z.write("ps4 100%".toByteArray())
        }
        File(enc, "SAVE0.bin").writeBytes(ByteArray(96) { 1 })
        val oe = detectarOrigen(enc.parentFile!!)
        assertTrue(oe is Origen.Ps4Cifrada)
        val dec = File(ctx.cacheDir, "ps4dec").apply { deleteRecursively() }
        p.descifrarImportada(hijo, "CUSA11111", oe, dec) {}
        p.cargar(hijo, "CUSA11111", "SAVE0", (detectarOrigen(dec) as Origen.Descifrada).raiz) {}
        val h4 = leerArbol(p, hijo, "CUSA11111", "SAVE0")
        assertEquals(mapOf("data.bin" to "ps4 100%", "sce_sys/param.sfo" to "SFO-hijo-ps4"), h4)
        p.cerrar()
    }

    private fun assertNotNullIcono(p: Ps5) {
        // la simulación no tiene iconos: debe devolver null sin romper la conexión
        assertEquals(null, p.icono("PPSA01234"))
        assertEquals("4.03", p.m!!.firmware())
    }
}

@RunWith(AndroidJUnit4::class)
class PruebaPantalla {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun pantalla() {
        compose.onNode(hasSetTextAction()).performTextReplacement("127.0.0.1")
        compose.onNodeWithText("Conectar").performClick()
        compose.waitUntil(20000) { compose.onAllNodesWithText("Juego de Prueba PS5").fetchSemanticsNodes().isNotEmpty() }
        captura("1_juegos")
        compose.onNodeWithText("Juego de Prueba PS5").performClick()
        compose.waitUntil(20000) { compose.onAllNodesWithText("SAVEDATA00", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        Thread.sleep(800)
        captura("2_partidas")
        compose.onNodeWithText("Cargar partida desde archivo", substring = true).assertIsEnabled().performClick()
        compose.onNodeWithText("¿Qué te has bajado?").assertExists()
        captura("3_dialogo")
        compose.onNodeWithText("Archivo .zip").assertExists()
    }

    private fun captura(nombre: String) {
        Thread.sleep(500)
        val bmp = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val dir = File(ctx.getExternalFilesDir(null), "capturas").apply { mkdirs() }
        File(dir, "$nombre.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }
}
