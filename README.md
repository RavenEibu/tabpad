# tabpad

Android tablet as a native Linux multitouch trackpad over USB (`adb reverse`).

- `server/`: C daemon creating a Linux `uinput` Multitouch Protocol B touchpad (`ID_INPUT_TOUCHPAD=1`) so `libinput` / GNOME handle all 1-5 finger gestures natively.
- `android/`: Fullscreen immersive Kotlin app streaming raw `MotionEvent` multitouch frames over TCP.
