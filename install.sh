#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "==> Compilando tabpad-server..."
make -C "$ROOT_DIR/server"

echo "==> Instalando binario en ~/.local/bin/tabpad-server..."
mkdir -p "$HOME/.local/bin" "$HOME/.config/systemd/user"
install -m 755 "$ROOT_DIR/server/tabpad-server" "$HOME/.local/bin/tabpad-server"

echo "==> Configurando servicio systemd de usuario (plug & play)..."
cat > "$HOME/.config/systemd/user/tabpad.service" <<SERVICE
[Unit]
Description=TabPad USB Multitouch Touchpad Server
After=graphical-session.target

[Service]
ExecStart=$HOME/.local/bin/tabpad-server
Restart=always
RestartSec=1
TimeoutStopSec=2

[Install]
WantedBy=default.target
SERVICE

systemctl --user daemon-reload
systemctl --user enable --now tabpad.service

if [ ! -r /dev/uinput ] || [ ! -w /dev/uinput ]; then
  echo ""
  echo "AVISO: tu usuario no tiene permisos RW en /dev/uinput."
  echo "Ejecutá una vez como root para habilitarlo:"
  echo "  echo 'KERNEL==\"uinput\", TAG+=\"uaccess\"' | sudo tee /etc/udev/rules.d/50-uinput.rules"
  echo "  sudo udevadm control --reload-rules && sudo udevadm trigger"
fi

APK_PATH="$ROOT_DIR/android/app/build/outputs/apk/debug/app-debug.apk"
if command -v adb >/dev/null 2>&1 && [ -f "$APK_PATH" ]; then
  if adb get-state >/dev/null 2>&1; then
    echo "==> Tablet detectada por ADB, instalando APK..."
    adb install -r "$APK_PATH"
  fi
fi

echo "==> Listo. Estado del servicio:"
systemctl --user is-active tabpad.service
