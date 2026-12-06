# Partidas PS5

App sencilla para **Android, Windows y Linux** que **carga, copia y restaura partidas guardadas de la PS5 por usuario**, sin tener que montar nada a mano ni pelearse con el FTP.

Pensada sobre todo para meter en el usuario de otra persona (por ejemplo, un hijo) una partida descargada al 100 %, sin tocar las partidas de los demás usuarios.

## Qué hace

- **📥 Cargar partida desde archivo**: eliges un `.zip` o una carpeta y la app la mete en la partida elegida.
- **👥 Traer de otro usuario**: copia la partida de un usuario de la consola a otro.
- **💾 Copia de seguridad** y **⏪ Restaurar**: las copias se guardan en `~/PartidasPS5/Copias`.

Para no estropear nada:

- Antes de cargar, **siempre hace una copia automática** de la partida que había.
- **Nunca sustituye `sce_sys`** de la partida de destino (ahí va lo que la ata a la cuenta), así que la partida cargada queda como del usuario de destino.
- Reconoce partidas **descifradas** (lo normal), partidas de **PS4 cifradas** (archivo + `.bin`) y, si son de la misma consola, imágenes `sdimg_` de PS5.

## Requisitos

- PS5 con jailbreak, con el **FTP** cargado (puerto 2121).
- Para lanzar el Save Mounter: un cargador de payloads en el puerto 9021 (elfldr) **o** pldmgr. Si no hay cargador, la app ofrece instalarlo en pldmgr y después solo hay que lanzarlo desde allí.
- El usuario de destino tiene que haber **guardado al menos una vez** en ese juego: la app sustituye una partida que ya existe, no crea una desde cero.
- **Android 7 o superior** (en la misma wifi que la PS5), **Windows 10/11**, o **Linux** con Python 3.10 o superior (en Ubuntu/Debian también hace falta `libxcb-cursor0`).

## Instalación

### Android

Descarga **`PartidasPS5.apk`** de la [última versión](https://github.com/remusito/PartidasPS5/releases/latest) y ábrelo en el móvil (tendrás que permitir instalar apps de esa fuente).

Las copias de seguridad se guardan en el propio móvil (`Android/data/com.ruben.partidasps5/files/Copias`). Para cargar una partida descargada, elige el `.zip` o la carpeta desde el selector de archivos de Android.

### Windows

Descarga **`PartidasPS5.exe`** de la [última versión](https://github.com/remusito/PartidasPS5/releases/latest) y ábrelo. No necesita instalación.

Si Windows SmartScreen avisa, pulsa «Más información» → «Ejecutar de todas formas» (el programa no está firmado). La primera vez, si el cortafuegos pregunta, permite el acceso a la red privada.

Las copias de seguridad se guardan en `C:\Users\<tu usuario>\PartidasPS5\Copias`.

### Linux

```bash
git clone https://github.com/remusito/PartidasPS5
cd PartidasPS5
./instalar.sh
```

Abre «Partidas PS5» desde el menú, o con `./lanzar.sh`.

## Uso

1. En la PS5: jailbreak + FTP.
2. En la app: escribe la IP de la PS5 y pulsa **Conectar**.
3. Elige el **usuario**. Los usuarios sin sesión iniciada salen como «(sin sesión)»; con **Ponerle nombre** les pones uno.
4. Elige el **juego**, la **partida** y la acción.

## Cómo funciona

Usa el payload `mounter.elf` de [PS5 Save Mounter](https://github.com/n0llptr/Playstation-5-Save-Mounter) (v2.0.1), que monta las partidas en la consola, y el FTP para copiar los archivos. Firmwares soportados: los del Save Mounter (hasta 13.60).

- `ps5.py`: comunicación con la consola (protocolo del payload en el puerto 9090 + FTP).
- `partidas_ps5.py`: la ventana (PySide6).
- `android/`: la app de Android (Kotlin + Jetpack Compose), con la misma lógica en `Ps5.kt`.
- `pruebas/ps5_falsa.py`: PS5 simulada para probar sin consola (`pip install pyftpdlib`).

## Créditos

- **n0llptr**: [PS5 Save Mounter](https://github.com/n0llptr/Playstation-5-Save-Mounter), autor del payload `mounter.elf` incluido aquí.
- **cow**: investigación del montaje de partidas con las funciones `sceFs*`.
- **earthonion**: [garlic-savemgr](https://git.etawen.dev/earthonion/garlic-savemgr).

## Aviso

Úsalo bajo tu responsabilidad. Antes de cargar nada, la app guarda una copia, pero conviene tener tus propias copias de las partidas importantes.

## Licencia

GPL-3.0, igual que PS5 Save Mounter, del que se incluye el payload.

