# TabPad

Convierte una tablet Android en un **trackpad multitouch nativo de Linux por USB** (plug & play), reconocido directamente por `libinput` y GNOME como `ID_INPUT_TOUCHPAD=1`.

## Características

- **Multitouch nativo (Protocol B / `uinput`)**: hasta 10 dedos simultáneos, aceleración nativa de GNOME, tap-to-click, scroll 2 dedos, pinch-to-zoom y gestos de 3–4 dedos.
- **Baja latencia extremo a extremo**: `requestUnbufferedDispatch` en Android (sin buffering VSYNC), transporte sin allocaciones con coalescing de `MOVE`, `TCP_NODELAY` + `TCP_QUICKACK` y escritura `uinput` en un solo syscall por frame.
- **Plug & Play real**: servicio `systemd --user` con watcher `adb wait-for-device` + heartbeat bidireccional (`ping`/`pong`) que detecta desconexiones y reconecta solo en ~1 s sin tocar la pantalla.
- **Control de volumen y Mute en el borde**: deslizar arriba/abajo por el borde izquierdo (o derecho) controla el volumen de GNOME mediante un dispositivo virtual separado (`TabPad Media Keys`), y doble tap en la franja hace **Mute**.
- **Rechazo de palma (Palm Rejection)**: filtra `TOOL_TYPE_PALM`, área de contacto grande (`touchMajor`) y margen inferior configurable de apoyo de muñeca.
- **UI Material Design 3 + Anti Burn-in OLED**:
  - Modos: **OLED** (`#000000` puro), **Oscuro**, **Sistema (Material You)** y **Gamer RGB** (borde RGB animado + ondas reactivas sobre negro puro `#000000`).
  - **Sincronización en vivo con OpenRGB** (puerto SDK `6742`).
  - **Pixel-shift imperceptible de 1px** cada 35 s + indicador LED minimalista arriba a la izquierda.
  - **Respuesta háptica configurable** y **Modo tutorial interactivo**.
  - Ícono adaptativo vectorial con soporte **Material You Themed Icons**.

## Instalación rápida (Linux + tablet Android)

1. Activá **Depuración USB** en tu tablet Android y conectala por cable USB.
2. Ejecutá:
   ```bash
   ./install.sh
   ```
3. (Opcional, para sync con OpenRGB) Iniciá OpenRGB con `--server` (`127.0.0.1:6742`).

## Compilar el APK Android

```bash
cd android
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Protocolo binario (TCP `127.0.0.1:6969` vía `adb reverse`)

- **Frame táctil (Android → PC)**: `[0x54, 0x01, count, flags]` + `count × (int32_le id, uint16_le x, uint16_le y)`
- **Media / Volumen (Android → PC)**: `[0x54, 0x01, 0xFE, action]` (`1=VOL_UP`, `2=VOL_DOWN`, `3=MUTE`)
- **Heartbeat (Android → PC → Android)**: `[0x54, 0x01, 0xFF, 0x00]` → `[0x54]`
- **OpenRGB Sync (PC → Android)**: `[0x55, 0x01, mode, r, g, b]` (`0=Off`, `1=Static`, `2=Breathing`, `3=Rainbow`, `0xFF=Unavailable`)
