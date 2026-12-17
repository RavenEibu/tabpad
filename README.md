<p align="center">
  <a href="https://raveneibu.github.io/#project-tabpad">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset=".github/banner-dark.png">
      <source media="(prefers-color-scheme: light)" srcset=".github/banner-light.png">
      <img src=".github/banner-dark.png" width="100%" alt="TabPad: turn an Android tablet into a native Linux multitouch trackpad">
    </picture>
  </a>
</p>

<p align="center">
  <a href="https://raveneibu.github.io/"><img src="https://img.shields.io/badge/SYS--01-Linux_%26_Hardware-FF9830?style=flat-square&labelColor=0A0604" alt="SYS-01"></a>
  <img src="https://img.shields.io/badge/platform-Android_%2B_Linux-3B2318?style=flat-square&labelColor=0A0604" alt="Platform">
  <img src="https://img.shields.io/badge/stack-Kotlin_%C2%B7_C-3B2318?style=flat-square&labelColor=0A0604" alt="Stack">
  <img src="https://img.shields.io/github/license/RavenEibu/tabpad?style=flat-square&labelColor=0A0604&color=3B2318" alt="License">
</p>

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

1. Ejecutá el instalador automático (instala dependencias faltantes, configura `/dev/uinput`, el servicio `systemd --user` y el firewall si tenés `ufw` o `firewalld`):
   ```bash
   ./install.sh
   ```
   *(Podés pasar `./install.sh -y` para aceptar todo automáticamente).*
2. Si preferís abrir el firewall manualmente en `ufw` para Wi-Fi UDP:
   ```bash
   sudo ufw allow from 192.168.0.0/16 to any port 6970 proto udp comment 'TabPad Wi-Fi UDP'
   ```
3. (Opcional, para sync con OpenRGB) Iniciá OpenRGB con `--server` (`127.0.0.1:6742`).

## Compilar el APK Android

```bash
cd android
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

<p align="center">
  <a href="https://ko-fi.com/raveneibu"><img src="https://img.shields.io/badge/Ko--fi-Support_in_USD-FF9830?style=for-the-badge&logo=ko-fi&logoColor=FFF0DD&labelColor=0A0604" alt="Support on Ko-fi (USD)"></a>
  &nbsp;
  <a href="https://cafecito.app/raveneibu"><img src="https://img.shields.io/badge/Cafecito-Argentina_(ARS)-50FF60?style=for-the-badge&logo=buymeacoffee&logoColor=FFF0DD&labelColor=0A0604" alt="Apoyar en Cafecito (ARS)"></a>
</p>

<p align="center">
  Built by <strong>Agustín Arce Martínez</strong> (<code>@RavenEibu</code>) &nbsp;·&nbsp; <a href="https://raveneibu.github.io/"><strong>Portfolio &amp; CV</strong></a>
</p>
