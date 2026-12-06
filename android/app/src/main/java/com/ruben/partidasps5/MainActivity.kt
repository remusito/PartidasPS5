package com.ruben.partidasps5

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val vm: Vm by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val oscuro = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (oscuro) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { App(vm) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(vm: Vm) {
    // Que no se apague la pantalla (y la wifi) en mitad de una copia
    LocalView.current.keepScreenOn = vm.ocupado

    val pedirZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.cargarUri(uri, esZip = true)
    }
    val pedirCarpeta = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.cargarUri(uri, esZip = false)
    }

    BackHandler(enabled = vm.juego != null && !vm.ocupado) { vm.elegirJuego(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (vm.juego == null) "Partidas PS5" else vm.nombreJuego(vm.juego)) },
                navigationIcon = {
                    if (vm.juego != null) IconButton(onClick = { vm.elegirJuego(null) }, enabled = !vm.ocupado) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Volver")
                    }
                })
        },
        bottomBar = { Estado(vm) }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (vm.juego == null) PantallaJuegos(vm) else PantallaPartidas(vm)
        }
    }

    Dialogos(vm, onZip = { pedirZip.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) },
        onCarpeta = { pedirCarpeta.launch(null) })
}

@Composable
fun Estado(vm: Vm) {
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).navigationBarsPadding()) {
        if (vm.ocupado) LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(vm.aviso, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun PantallaJuegos(vm: Vm) {
    val conectado = vm.ps != null
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(vm.ip, { vm.ip = it }, Modifier.weight(1f), label = { Text("IP de la PS5") },
                singleLine = true, enabled = !conectado && !vm.ocupado,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            Spacer(Modifier.width(8.dp))
            Button(onClick = { vm.conectar() }, enabled = !vm.ocupado && vm.ip.isNotBlank()) {
                Text(if (conectado) "Desconectar" else "Conectar")
            }
        }
        if (conectado) {
            if (vm.fw.isNotEmpty()) Text("Firmware ${vm.fw}", style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(8.dp))
            SelectorUsuario(vm)
        }
    }
    if (conectado) {
        Text("Elige el juego", Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            style = MaterialTheme.typography.titleSmall)
        LazyColumn(Modifier.fillMaxSize()) {
            items(vm.juegos) { t ->
                Row(Modifier.fillMaxWidth().clickable(enabled = !vm.ocupado) { vm.elegirJuego(t) }
                    .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val ic = vm.iconos[t]
                    Box(Modifier.size(56.dp).clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.secondaryContainer)) {
                        if (ic != null) Image(ic, null, Modifier.fillMaxSize())
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(vm.nombreJuego(t), fontWeight = FontWeight.SemiBold)
                        Text(t, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
fun SelectorUsuario(vm: Vm) {
    var abierto by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Usuario:", Modifier.padding(end = 8.dp))
        Box(Modifier.weight(1f)) {
            OutlinedButton(onClick = { abierto = true }, enabled = !vm.ocupado, modifier = Modifier.fillMaxWidth()) {
                val u = vm.usuarios.firstOrNull { it.uid == vm.uid }
                Text(if (u == null) "—" else vm.aliasDe(u.uid) + if (u.activo) "" else "  (sin sesión)")
            }
            DropdownMenu(abierto, { abierto = false }) {
                vm.usuarios.forEach { u ->
                    DropdownMenuItem(text = { Text(vm.aliasDe(u.uid) + if (u.activo) "" else "  (sin sesión)") },
                        onClick = { abierto = false; vm.elegirUsuario(u.uid) })
                }
            }
        }
        TextButton(onClick = { vm.uid?.let { vm.dialogo = Dialogo.Alias(it, vm.aliasDe(it)) } },
            enabled = !vm.ocupado && vm.uid != null) { Text("Nombre") }
    }
}

@Composable
fun PantallaPartidas(vm: Vm) {
    val hay = vm.partida != null && !vm.ocupado
    Column(Modifier.fillMaxSize()) {
        Text("Partidas de ${vm.uid?.let { vm.aliasDe(it) } ?: ""}", Modifier.padding(16.dp, 8.dp),
            style = MaterialTheme.typography.titleSmall)
        LazyColumn(Modifier.weight(1f)) {
            items(vm.partidas) { p ->
                val sel = p == vm.partida
                Row(Modifier.fillMaxWidth().clickable(enabled = !vm.ocupado) { vm.partida = p }
                    .background(if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(sel, { vm.partida = p }, enabled = !vm.ocupado)
                    Column {
                        Text(p.subtitulo.ifEmpty { p.titulo.ifEmpty { p.dir } }, fontWeight = FontWeight.SemiBold)
                        if (p.detalle.isNotEmpty()) Text(p.detalle, style = MaterialTheme.typography.bodySmall)
                        val f = if (p.fecha > 0) SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
                            .format(Date(p.fecha * 1000)) else ""
                        Text("${p.dir}   $f", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        Column(Modifier.padding(16.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.dialogo = Dialogo.ZipOCarpeta }, enabled = hay, modifier = Modifier.fillMaxWidth()) {
                Text("📥  Cargar partida desde archivo")
            }
            OutlinedButton(onClick = { vm.abrirTraer() }, enabled = hay && vm.usuarios.size > 1,
                modifier = Modifier.fillMaxWidth()) { Text("👥  Traer de otro usuario") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.hacerCopia() }, enabled = hay, modifier = Modifier.weight(1f)) {
                    Text("💾  Copia")
                }
                OutlinedButton(onClick = { vm.abrirRestaurar() }, enabled = hay, modifier = Modifier.weight(1f)) {
                    Text("⏪  Restaurar")
                }
            }
        }
    }
}

@Composable
fun Dialogos(vm: Vm, onZip: () -> Unit, onCarpeta: () -> Unit) {
    when (val d = vm.dialogo) {
        null -> {}
        is Dialogo.Error -> AlertDialog({ vm.dialogo = null },
            confirmButton = { TextButton({ vm.dialogo = null }) { Text("Vale") } },
            title = { Text("Algo ha fallado") }, text = { Texto(d.msg) })
        is Dialogo.Info -> AlertDialog({ vm.dialogo = null },
            confirmButton = { TextButton({ vm.dialogo = null }) { Text("Vale") } },
            title = { Text(d.titulo) }, text = { Texto(d.msg) })
        is Dialogo.Confirmar -> AlertDialog({ vm.dialogo = null; d.no() },
            confirmButton = { TextButton({ vm.dialogo = null; d.si() }) { Text("Sí") } },
            dismissButton = { TextButton({ vm.dialogo = null; d.no() }) { Text("No") } },
            title = { Text(d.titulo) }, text = { Texto(d.msg) })
        is Dialogo.Alias -> {
            var nombre by remember(d) { mutableStateOf(d.actual) }
            AlertDialog({ vm.dialogo = null },
                confirmButton = { TextButton({ vm.dialogo = null; vm.ponerAlias(d.uid, nombre) }) { Text("Guardar") } },
                dismissButton = { TextButton({ vm.dialogo = null }) { Text("Cancelar") } },
                title = { Text("Nombre del usuario") },
                text = { OutlinedTextField(nombre, { nombre = it }, singleLine = true) })
        }
        Dialogo.ZipOCarpeta -> AlertDialog({ vm.dialogo = null },
            confirmButton = { TextButton({ vm.dialogo = null; onZip() }) { Text("Archivo .zip") } },
            dismissButton = { TextButton({ vm.dialogo = null; onCarpeta() }) { Text("Carpeta") } },
            title = { Text("¿Qué te has bajado?") },
            text = { Text("¿La partida es un archivo comprimido (.zip) o una carpeta?") })
        Dialogo.EsperandoPldmgr -> AlertDialog({},
            confirmButton = { TextButton({ vm.cancelarPldmgr() }) { Text("Cancelar") } },
            title = { Text("Lánzalo en la PS5") },
            text = { Text("Instalado. Ahora en la PS5 abre pldmgr y lanza «SaveMounter».\n\n" +
                    "La app lo detecta sola en cuanto arranque.") })
        is Dialogo.Traer -> DialogoTraer(vm, d)
        is Dialogo.Restaurar -> AlertDialog({ vm.dialogo = null },
            confirmButton = {}, dismissButton = { TextButton({ vm.dialogo = null }) { Text("Cancelar") } },
            title = { Text("¿Qué copia restauro?") },
            text = {
                LazyColumn {
                    items(d.copias) { (c, etiqueta) ->
                        Text(etiqueta, Modifier.fillMaxWidth().clickable {
                            vm.dialogo = null; vm.restaurar(c, etiqueta)
                        }.padding(vertical = 12.dp))
                        HorizontalDivider()
                    }
                }
            })
    }
}

@Composable
private fun Texto(s: String) = Text(s, Modifier.verticalScroll(rememberScrollState()))

@Composable
fun DialogoTraer(vm: Vm, d: Dialogo.Traer) {
    var origen by remember { mutableStateOf(d.otros.firstOrNull()?.first) }
    var lista by remember { mutableStateOf<List<Partida>?>(null) }
    var elegida by remember { mutableStateOf<Partida?>(null) }
    var abierto by remember { mutableStateOf(false) }
    LaunchedEffect(origen) {
        lista = null; elegida = null
        origen?.let { u -> vm.partidasDe(u) { lista = it; elegida = it.firstOrNull() } }
    }
    AlertDialog({ vm.dialogo = null },
        confirmButton = {
            TextButton({ val o = origen; val e = elegida; vm.dialogo = null; if (o != null && e != null) vm.traer(o, e.dir) },
                enabled = elegida != null) { Text("Traer") }
        },
        dismissButton = { TextButton({ vm.dialogo = null }) { Text("Cancelar") } },
        title = { Text("Traer partida de otro usuario") },
        text = {
            Column {
                Text("¿De qué usuario copio la partida de ${vm.nombreJuego(vm.juego)}?")
                Box {
                    OutlinedButton({ abierto = true }, Modifier.fillMaxWidth()) {
                        Text(d.otros.firstOrNull { it.first == origen }?.second ?: "—")
                    }
                    DropdownMenu(abierto, { abierto = false }) {
                        d.otros.forEach { (u, n) -> DropdownMenuItem({ Text(n) }, { abierto = false; origen = u }) }
                    }
                }
                Spacer(Modifier.height(8.dp))
                when {
                    lista == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    lista!!.isEmpty() -> Text("(este usuario no tiene partidas de este juego)")
                    else -> LazyColumn(Modifier.heightIn(max = 260.dp)) {
                        items(lista!!) { p ->
                            Row(Modifier.fillMaxWidth().clickable { elegida = p }, verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(p == elegida, { elegida = p })
                                Text(listOf(p.dir, p.subtitulo, p.detalle).filter { it.isNotEmpty() }.joinToString(" — "))
                            }
                        }
                    }
                }
            }
        })
}
