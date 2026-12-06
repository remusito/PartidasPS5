#!/bin/bash
# Instala Partidas PS5 en Linux: entorno de Python + acceso en el menú.
set -e
cd "$(dirname "$0")"
python3 -m venv venv || { python3 -m venv --without-pip venv && curl -sS https://bootstrap.pypa.io/get-pip.py | venv/bin/python; }
venv/bin/pip install -q -r requirements.txt
if ! ldconfig -p | grep -q libxcb-cursor.so.0; then
  echo "Falta libxcb-cursor0. Instálala con: sudo apt install libxcb-cursor0"
fi
mkdir -p ~/.local/share/applications
cat > ~/.local/share/applications/partidas-ps5.desktop <<DESK
[Desktop Entry]
Name=Partidas PS5
Comment=Cargar, copiar y restaurar partidas guardadas de la PS5 por usuario
Exec=$PWD/lanzar.sh
Path=$PWD
Icon=applications-games
Terminal=false
Type=Application
Categories=Game;Utility;
DESK
echo "Listo. Abre «Partidas PS5» desde el menú o con ./lanzar.sh"
