# TabPad

Convierte una tablet Android en un **trackpad multitouch nativo de Linux** (plug & play), reconocido directamente por `libinput` y GNOME como `ID_INPUT_TOUCHPAD=1`.

## Modos de conexión

1. **Wi-Fi UDP (`:6970`) — Recomendado (inalámbrico)**
   - Latencia típica **`~1–2 ms`** un sentido (`WIFI_MODE_FULL_LOW_LATENCY` + UDP sin head-of-line blocking).
   - Auto-descubrimiento en LAN por broadcast (sin escribir IP).
2. **USB (`adb reverse :6969`) — Recomendado (cableado)**
   - Latencia **`< 1 ms`** y carga la tablet mientras la usás.
3. **Bluetooth RFCOMM (BlueZ Profile1) — Respaldo**
   - Funciona sin Wi-Fi compartida ni cable USB (con pacing de 83 Hz y anti-Sniff).

## Características

- **Multitouch nativo (Protocol B / `uinput`)**: hasta 10 dedos simultáneos, aceleración nativa de GNOME, tap-to-click, scroll 2 dedos, pinch-to-zoom y gestos de 3–4 dedos.
- **Baja latencia extremo a extremo**: `requestUnbufferedDispatch` en Android, transporte sin allocaciones con coalescing de `MOVE`, anti-burst drain en `tabpad-server`, `TCP_NODELAY` + `TCP_QUICKACK` y escritura `uinput` por lotes.
- **Plug & Play**: servicio `systemd --user` con watcher `adb`, listener Wi-Fi UDP y BlueZ Profile1 + heartbeat bidireccional (`ping`/`pong`) con reconexión automática.
- **Volumen y Mute en el borde**: deslizar arriba/abajo en la franja izquierda o derecha controla el volumen de GNOME (`TabPad Media Keys`), y doble tap hace **Mute**.
- **Rechazo de palma (Palm Rejection)**: filtra palma (`TOOL_TYPE_PALM` + `touchMajor`) y margen inferior configurable.
- **UI Material Design 3 + Anti Burn-in OLED**:
  - Modos **OLED** (`#000000` puro), **Oscuro**, **Sistema (Material You)** y **Gamer RGB** (borde RGB + ondas reactivas sobre negro puro `#000000` + **sync en vivo con OpenRGB `:6742`**).
  - **Pixel-shift imperceptible de 1px** cada 35 s + LED de estado tocable (muestra transporte, PC y RTT en ms).
  - **Respuesta háptica configurable** y **Modo tutorial interactivo**.
  - Ícono adaptativo vectorial con soporte **Material You Themed Icons**.

## Instalación rápida (Linux + tablet Android)

1. Instalá dependencias de compilación en Linux: `gcc`, `make`, `libsystemd` (headers `sd-bus.h`), `adb` (opcional para USB).
2. Ejecutá:
   ```bash
   ./install.sh
   ```
3. Si usás firewall (`ufw`) para Wi-Fi UDP en tu red local:
   ```bash
   sudo ufw allow from 192.168.1.0/24 to any port 6970 proto udp comment 'TabPad Wi-Fi UDP'
   ```
4. (Opcional, para sync con OpenRGB) Iniciá OpenRGB con `--server` (`127.0.0.1:6742`).

## Compilar el APK Android

```bash
cd android
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
