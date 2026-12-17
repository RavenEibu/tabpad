#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
AUTO_YES=0
for arg in "$@"; do
  case "$arg" in
    -y|--yes) AUTO_YES=1 ;;
    -h|--help)
      echo "Uso: ./install.sh [-y|--yes]"
      echo "  Compila e instala tabpad-server, configura uinput, systemd y firewall."
      exit 0
      ;;
  esac
done

ask_yes() {
  local prompt="$1"
  if [ "$AUTO_YES" -eq 1 ]; then
    return 0
  fi
  if [ ! -t 0 ]; then
    return 1
  fi
  local ans
  read -r -p "$prompt [S/n] " ans
  case "$ans" in
    ""|[SsYy]*) return 0 ;;
    *) return 1 ;;
  esac
}

has_sdbus_header() {
  [ -f /usr/include/systemd/sd-bus.h ] || \
    pkg-config --exists libsystemd 2>/dev/null
}

echo "==> Verificando dependencias de compilación..."
MISSING_BUILD=0
command -v gcc >/dev/null 2>&1 || MISSING_BUILD=1
command -v make >/dev/null 2>&1 || MISSING_BUILD=1
has_sdbus_header || MISSING_BUILD=1

if [ "$MISSING_BUILD" -eq 1 ]; then
  echo "Faltan dependencias para compilar (gcc, make, headers de libsystemd)."
  if command -v apt-get >/dev/null 2>&1; then
    if ask_yes "¿Instalar dependencias automáticamente con apt (requiere sudo)?"; then
      sudo apt-get update && sudo apt-get install -y gcc make libsystemd-dev adb
    else
      echo "Instalalas manualmente: sudo apt install gcc make libsystemd-dev adb"
      exit 1
    fi
  elif command -v dnf >/dev/null 2>&1; then
    if ask_yes "¿Instalar dependencias automáticamente con dnf (requiere sudo)?"; then
      sudo dnf install -y gcc make systemd-devel android-tools
    else
      echo "Instalalas manualmente: sudo dnf install gcc make systemd-devel android-tools"
      exit 1
    fi
  elif command -v pacman >/dev/null 2>&1; then
    if ask_yes "¿Instalar dependencias automáticamente con pacman (requiere sudo)?"; then
      sudo pacman -S --needed --noconfirm gcc make systemd-libs android-tools
    else
      echo "Instalalas manualmente: sudo pacman -S --needed gcc make systemd-libs android-tools"
      exit 1
    fi
  elif command -v zypper >/dev/null 2>&1; then
    if ask_yes "¿Instalar dependencias automáticamente con zypper (requiere sudo)?"; then
      sudo zypper install -y gcc make systemd-devel android-tools
    else
      echo "Instalalas manualmente: sudo zypper install gcc make systemd-devel android-tools"
      exit 1
    fi
  else
    echo "No se detectó gestor de paquetes compatible. Instalá gcc, make y libsystemd-dev."
    exit 1
  fi
fi

echo "==> Compilando tabpad-server..."
make -C "$ROOT_DIR/server"

echo "==> Instalando binario en ~/.local/bin/tabpad-server..."
mkdir -p "$HOME/.local/bin" "$HOME/.config/systemd/user"
install -m 755 "$ROOT_DIR/server/tabpad-server" "$HOME/.local/bin/tabpad-server"

NEED_UINPUT_SETUP=0
if [ ! -e /dev/uinput ] || [ ! -r /dev/uinput ] || [ ! -w /dev/uinput ] || \
   [ ! -f /etc/udev/rules.d/50-uinput.rules ] || [ ! -f /etc/modules-load.d/uinput.conf ]; then
  NEED_UINPUT_SETUP=1
fi

if [ "$NEED_UINPUT_SETUP" -eq 1 ]; then
  echo ""
  echo "==> Configurando /dev/uinput (permisos plug & play y módulo del kernel)..."
  if ask_yes "¿Configurar /dev/uinput automáticamente con sudo (recomendado)?"; then
    sudo modprobe uinput || true
    echo "uinput" | sudo tee /etc/modules-load.d/uinput.conf >/dev/null
    echo 'KERNEL=="uinput", TAG+="uaccess"' | sudo tee /etc/udev/rules.d/50-uinput.rules >/dev/null
    sudo udevadm control --reload-rules
    sudo udevadm trigger --name-match=uinput || sudo udevadm trigger
  else
    echo "AVISO: Si /dev/uinput no tiene permisos RW, ejecutá una vez como root:"
    echo "  sudo modprobe uinput"
    echo "  echo 'uinput' | sudo tee /etc/modules-load.d/uinput.conf"
    echo "  echo 'KERNEL==\"uinput\", TAG+=\"uaccess\"' | sudo tee /etc/udev/rules.d/50-uinput.rules"
    echo "  sudo udevadm control --reload-rules && sudo udevadm trigger --name-match=uinput"
  fi
fi

echo "==> Configurando servicio systemd de usuario (plug & play)..."
cat > "$HOME/.config/systemd/user/tabpad.service" <<SERVICE
[Unit]
Description=TabPad Multitouch Touchpad Server
After=graphical-session.target
StartLimitIntervalSec=0

[Service]
ExecStart=$HOME/.local/bin/tabpad-server
Restart=always
RestartSec=2
TimeoutStopSec=3

[Install]
WantedBy=default.target
SERVICE

systemctl --user daemon-reload
systemctl --user reset-failed tabpad.service 2>/dev/null || true
systemctl --user enable --now tabpad.service
systemctl --user restart tabpad.service

# Firewall automático para Wi-Fi UDP (:6970) en redes locales
if command -v ufw >/dev/null 2>&1 && systemctl is-active --quiet ufw 2>/dev/null; then
  echo ""
  echo "==> Firewall UFW activo detectado."
  if ask_yes "¿Abrir puerto 6970/udp para redes locales (Wi-Fi TabPad) con sudo?"; then
    for net in 192.168.0.0/16 10.0.0.0/8 172.16.0.0/12; do
      sudo ufw allow from "$net" to any port 6970 proto udp comment 'TabPad Wi-Fi UDP' >/dev/null || true
    done
    echo "Reglas UFW agregadas para 6970/udp."
  fi
elif command -v firewall-cmd >/dev/null 2>&1 && systemctl is-active --quiet firewalld 2>/dev/null; then
  echo ""
  echo "==> Firewall firewalld activo detectado."
  if ask_yes "¿Abrir puerto 6970/udp en firewalld para Wi-Fi TabPad con sudo?"; then
    sudo firewall-cmd --add-port=6970/udp --permanent >/dev/null
    sudo firewall-cmd --reload >/dev/null
    echo "Regla firewalld agregada para 6970/udp."
  fi
fi

APK_PATH="$ROOT_DIR/android/app/build/outputs/apk/debug/app-debug.apk"
if command -v adb >/dev/null 2>&1 && [ -f "$APK_PATH" ]; then
  if adb get-state >/dev/null 2>&1; then
    echo "==> Tablet detectada por ADB, instalando APK..."
    adb install -r "$APK_PATH"
  fi
fi

echo ""
echo "==> Listo. Estado del servicio:"
systemctl --user is-active tabpad.service || true
