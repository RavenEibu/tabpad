package com.tabpad.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.sidesheet.SideSheetDialog

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_BT_PERMS = 1001
    }

    private lateinit var prefs: TabPadPrefs
    private lateinit var haptics: HapticEngine
    private lateinit var usbTransport: FrameTransport
    private lateinit var btTransport: BluetoothRfcommTransport
    private lateinit var wifiTransport: WifiUdpTransport
    private lateinit var activeTransport: TouchpadTransport
    private lateinit var touchpadView: TouchpadView

    @Volatile private var lastOpenRgbMode: Int = FrameTransport.ORGB_UNAVAIL
    @Volatile private var lastOpenRgbColor: Int = Color.parseColor("#00F0FF")

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = TabPadPrefs(this)
        applyNightMode()
        if (prefs.themeMode == TabPadPrefs.THEME_SYSTEM) {
            DynamicColors.applyToActivityIfAvailable(this)
        }
        super.onCreate(savedInstanceState)

        haptics = HapticEngine(this, prefs)
        applyKeepScreenOn()

        usbTransport = FrameTransport(
            port = 6969,
            onConnectionChanged = { connected ->
                if (prefs.connectionMode == TabPadPrefs.CONN_USB && ::touchpadView.isInitialized) {
                    touchpadView.isConnected = connected
                }
            },
            onOpenRgbSync = { mode, r, g, b ->
                lastOpenRgbMode = mode
                if (r != 0 || g != 0 || b != 0) {
                    lastOpenRgbColor = Color.rgb(r, g, b)
                }
                if (::touchpadView.isInitialized) {
                    touchpadView.updateOpenRgb(mode, r, g, b)
                }
            }
        )

        btTransport = BluetoothRfcommTransport(
            context = this,
            prefs = prefs,
            onConnectionChanged = { connected, _ ->
                if (prefs.connectionMode == TabPadPrefs.CONN_BLUETOOTH && ::touchpadView.isInitialized) {
                    touchpadView.isConnected = connected
                    touchpadView.flashHud()
                }
            },
            onOpenRgbSync = { mode, r, g, b ->
                lastOpenRgbMode = mode
                if (r != 0 || g != 0 || b != 0) {
                    lastOpenRgbColor = Color.rgb(r, g, b)
                }
                if (::touchpadView.isInitialized) {
                    touchpadView.updateOpenRgb(mode, r, g, b)
                }
            }
        )

        wifiTransport = WifiUdpTransport(
            context = this,
            prefs = prefs,
            port = 6970,
            onConnectionChanged = { connected ->
                if (prefs.connectionMode == TabPadPrefs.CONN_WIFI && ::touchpadView.isInitialized) {
                    touchpadView.isConnected = connected
                    touchpadView.flashHud()
                }
            },
            onOpenRgbSync = { mode, r, g, b ->
                lastOpenRgbMode = mode
                if (r != 0 || g != 0 || b != 0) {
                    lastOpenRgbColor = Color.rgb(r, g, b)
                }
                if (::touchpadView.isInitialized) {
                    touchpadView.updateOpenRgb(mode, r, g, b)
                }
            }
        )

        activeTransport = when (prefs.connectionMode) {
            TabPadPrefs.CONN_USB -> usbTransport
            TabPadPrefs.CONN_BLUETOOTH -> btTransport
            else -> wifiTransport
        }

        touchpadView = TouchpadView(
            context = this,
            prefs = prefs,
            haptics = haptics,
            transportProvider = { activeTransport },
            onMenuClick = { showSideSheetMenu() },
            onExitTutorial = {
                prefs.tutorialMode = false
                touchpadView.flashHud()
            }
        )
        setContentView(touchpadView)
        hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        startActiveTransport()
    }

    override fun onPause() {
        activeTransport.stop()
        super.onPause()
    }

    override fun onDestroy() {
        wifiTransport.stop()
        btTransport.shutdown()
        usbTransport.stop()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::touchpadView.isInitialized) {
            touchpadView.resolveThemeColors()
            hideSystemBars()
        }
    }

    private fun hasBluetoothPerms(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun requestBluetoothPerms() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_ADVERTISE
                ),
                REQ_BT_PERMS
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BT_PERMS && hasBluetoothPerms()) {
            if (prefs.connectionMode == TabPadPrefs.CONN_BLUETOOTH) {
                btTransport.start()
                touchpadView.flashHud()
            }
        }
    }

    private fun startActiveTransport() {
        when (prefs.connectionMode) {
            TabPadPrefs.CONN_BLUETOOTH -> {
                activeTransport = btTransport
                if (!btTransport.isSupported()) {
                    Toast.makeText(this, "Bluetooth no disponible", Toast.LENGTH_SHORT).show()
                    return
                }
                if (!hasBluetoothPerms()) {
                    requestBluetoothPerms()
                    return
                }
                btTransport.start()
            }
            TabPadPrefs.CONN_USB -> {
                activeTransport = usbTransport
                usbTransport.start()
            }
            else -> {
                activeTransport = wifiTransport
                wifiTransport.start()
            }
        }
    }

    private fun showManualIpDialog() {
        val input = EditText(this).apply {
            hint = "Ej: 192.168.1.87"
            setText(prefs.lastWifiHost ?: "")
            setPadding(48, 32, 48, 24)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("IP de la PC (UDP :6970)")
            .setView(input)
            .setPositiveButton("Conectar") { _, _ ->
                val ip = input.text.toString().trim()
                if (ip.isNotEmpty()) {
                    wifiTransport.setManualHost(ip)
                    touchpadView.flashHud()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun switchConnectionMode(newMode: Int) {
        if (newMode == prefs.connectionMode) return
        activeTransport.stop()
        touchpadView.isConnected = false
        prefs.connectionMode = newMode
        startActiveTransport()
        touchpadView.flashHud()
    }

    private fun showBondedDevicesDialog() {
        if (!hasBluetoothPerms()) {
            requestBluetoothPerms()
            return
        }
        val devices = btTransport.bondedDevices()
        if (devices.isEmpty()) {
            Toast.makeText(
                this,
                "No hay PCs emparejadas. Tocá \"Emparejar PC\" y conectá desde tu computadora.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val labels = devices.map { "${it.first}\n${it.second}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Elegir PC Bluetooth")
            .setItems(labels) { _, which ->
                btTransport.connectToAddress(devices[which].second)
                touchpadView.flashHud()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun requestBtDiscoverable() {
        if (!hasBluetoothPerms()) {
            requestBluetoothPerms()
            return
        }
        try {
            val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
            }
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Activá Bluetooth en los ajustes de la tablet", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyNightMode() {
        val target = if (prefs.themeMode == TabPadPrefs.THEME_SYSTEM) {
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        } else {
            AppCompatDelegate.MODE_NIGHT_YES
        }
        if (delegate.localNightMode != target) {
            delegate.localNightMode = target
        }
    }

    private fun applyKeepScreenOn() {
        if (prefs.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun themeHintFor(mode: Int): String = when (mode) {
        TabPadPrefs.THEME_OLED -> "Negro puro #000000 con auto-ocultado y pixel-shift de 1px."
        TabPadPrefs.THEME_DARK -> "Superficie oscura con borde sutil y botón ··· visible."
        TabPadPrefs.THEME_GAMER -> "Fondo negro puro #000000 con borde RGB y ondas reactivas."
        else -> "Sigue el tema claro/oscuro y Material You de la tablet."
    }

    private fun openRgbStatusLabel(): String = when (lastOpenRgbMode) {
        FrameTransport.ORGB_RAINBOW -> "OpenRGB conectado · Modo Rainbow"
        FrameTransport.ORGB_BREATHING -> "OpenRGB conectado · Pulso #${String.format("%06X", 0xFFFFFF and lastOpenRgbColor)}"
        FrameTransport.ORGB_STATIC -> "OpenRGB conectado · Fijo #${String.format("%06X", 0xFFFFFF and lastOpenRgbColor)}"
        FrameTransport.ORGB_OFF -> "OpenRGB conectado · Perfil apagado"
        else -> "OpenRGB SDK (:6742): no detectado (iniciá openrgb --server)"
    }

    private fun showSideSheetMenu() {
        val sheet = SideSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.side_sheet_menu, null)
        sheet.setContentView(view)

        val statusDot = view.findViewById<View>(R.id.statusDot)
        val tvStatus = view.findViewById<TextView>(R.id.tvConnectionStatus)
        val btnClose = view.findViewById<MaterialButton>(R.id.btnCloseSheet)
        val btnReconnect = view.findViewById<MaterialButton>(R.id.btnReconnect)
        val toggleConn = view.findViewById<MaterialButtonToggleGroup>(R.id.toggleConnectionMode)
        val btnWifiIp = view.findViewById<MaterialButton>(R.id.btnWifiSetIp)
        val layoutBt = view.findViewById<LinearLayout>(R.id.layoutBtControls)
        val btnBtPick = view.findViewById<MaterialButton>(R.id.btnBtPickHost)
        val btnBtDiscoverable = view.findViewById<MaterialButton>(R.id.btnBtDiscoverable)
        val btnTutorial = view.findViewById<MaterialButton>(R.id.btnTutorialMode)

        val toggleTheme = view.findViewById<MaterialButtonToggleGroup>(R.id.toggleThemeMode)
        val tvThemeHint = view.findViewById<TextView>(R.id.tvThemeHint)
        val layoutRgb = view.findViewById<LinearLayout>(R.id.layoutRgbControls)
        val switchOpenRgb = view.findViewById<MaterialSwitch>(R.id.switchOpenRgbSync)
        val tvOpenRgbStatus = view.findViewById<TextView>(R.id.tvOpenRgbStatus)
        val toggleRgbEffect = view.findViewById<MaterialButtonToggleGroup>(R.id.toggleRgbEffect)
        val layoutSwatches = view.findViewById<LinearLayout>(R.id.layoutRgbSwatches)
        val toggleRgbSpeed = view.findViewById<MaterialButtonToggleGroup>(R.id.toggleRgbSpeed)
        val toggleRgbBrightness = view.findViewById<MaterialButtonToggleGroup>(R.id.toggleRgbBrightness)

        val switchPixelShift = view.findViewById<MaterialSwitch>(R.id.switchPixelShift)
        val switchTouchFeedback = view.findViewById<MaterialSwitch>(R.id.switchTouchFeedback)
        val switchKeepScreenOn = view.findViewById<MaterialSwitch>(R.id.switchKeepScreenOn)

        val switchVolumeEdge = view.findViewById<MaterialSwitch>(R.id.switchVolumeEdge)
        val toggleVolumeSide = view.findViewById<MaterialButtonToggleGroup>(R.id.toggleVolumeSide)

        val switchPalm = view.findViewById<MaterialSwitch>(R.id.switchPalmRejection)
        val togglePalmSens = view.findViewById<MaterialButtonToggleGroup>(R.id.togglePalmSensitivity)
        val toggleDeadZone = view.findViewById<MaterialButtonToggleGroup>(R.id.toggleBottomDeadZone)

        val tvNoVib = view.findViewById<TextView>(R.id.tvNoVibratorNote)
        val switchHaptics = view.findViewById<MaterialSwitch>(R.id.switchHaptics)
        val toggleStrength = view.findViewById<MaterialButtonToggleGroup>(R.id.toggleHapticStrength)
        val switchHapticTouch = view.findViewById<MaterialSwitch>(R.id.switchHapticTouch)
        val switchHapticMultitouch = view.findViewById<MaterialSwitch>(R.id.switchHapticMultitouch)

        fun refreshConnStatusUi() {
            val connected = touchpadView.isConnected
            statusDot.setBackgroundColor(if (connected) Color.parseColor("#22C55E") else Color.parseColor("#F59E0B"))
            tvStatus.text = activeTransport.statusLabel()
            layoutBt.visibility = if (prefs.connectionMode == TabPadPrefs.CONN_BLUETOOTH) View.VISIBLE else View.GONE
            btnWifiIp.visibility = if (prefs.connectionMode == TabPadPrefs.CONN_WIFI) View.VISIBLE else View.GONE
        }

        toggleConn.check(
            when (prefs.connectionMode) {
                TabPadPrefs.CONN_USB -> R.id.btnConnUsb
                TabPadPrefs.CONN_BLUETOOTH -> R.id.btnConnBluetooth
                else -> R.id.btnConnWifi
            }
        )
        refreshConnStatusUi()

        btnTutorial.text = if (prefs.tutorialMode) "Salir del modo tutorial" else "Abrir modo tutorial de gestos"
        if (!haptics.hasVibrator) tvNoVib.visibility = View.VISIBLE

        toggleTheme.check(
            when (prefs.themeMode) {
                TabPadPrefs.THEME_DARK -> R.id.btnThemeDark
                TabPadPrefs.THEME_SYSTEM -> R.id.btnThemeSystem
                TabPadPrefs.THEME_GAMER -> R.id.btnThemeGamer
                else -> R.id.btnThemeOled
            }
        )
        tvThemeHint.text = themeHintFor(prefs.themeMode)
        layoutRgb.visibility = if (prefs.themeMode == TabPadPrefs.THEME_GAMER) View.VISIBLE else View.GONE

        switchOpenRgb.isChecked = prefs.rgbSyncOpenRgb
        tvOpenRgbStatus.text = openRgbStatusLabel()
        tvOpenRgbStatus.visibility = if (prefs.rgbSyncOpenRgb) View.VISIBLE else View.GONE

        toggleRgbEffect.check(
            when (prefs.rgbEffect) {
                TabPadPrefs.RGB_BREATHING -> R.id.btnRgbBreathing
                TabPadPrefs.RGB_REACTIVE -> R.id.btnRgbReactive
                TabPadPrefs.RGB_STATIC -> R.id.btnRgbStatic
                else -> R.id.btnRgbWave
            }
        )
        toggleRgbSpeed.check(
            when (prefs.rgbSpeed) {
                0 -> R.id.btnRgbSpeedSlow
                2 -> R.id.btnRgbSpeedFast
                else -> R.id.btnRgbSpeedMed
            }
        )
        toggleRgbBrightness.check(
            when (prefs.rgbBrightness) {
                0 -> R.id.btnRgbBrightLow
                2 -> R.id.btnRgbBrightHigh
                else -> R.id.btnRgbBrightMed
            }
        )

        val d = resources.displayMetrics.density
        val swatchViews = mutableListOf<View>()
        fun refreshSwatchBorders() {
            for (i in swatchViews.indices) {
                val bg = swatchViews[i].background as? GradientDrawable ?: continue
                val selected = (i == prefs.rgbColorIndex)
                bg.setStroke(
                    ((if (selected) 3f else 1f) * d).toInt(),
                    if (selected) Color.WHITE else Color.parseColor("#475569")
                )
            }
        }
        val totalSwatches = TabPadPrefs.RGB_PALETTE.size + 1
        for (i in 0 until totalSwatches) {
            val v = View(this)
            val sz = (34f * d).toInt()
            val lp = LinearLayout.LayoutParams(sz, sz)
            if (i > 0) lp.marginStart = (10f * d).toInt()
            v.layoutParams = lp
            v.background = if (i < TabPadPrefs.RGB_PALETTE.size) {
                GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(TabPadPrefs.RGB_PALETTE[i]) }
            } else {
                GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(0xFFFF0055.toInt(), 0xFF00FF66.toInt(), 0xFF00F0FF.toInt(), 0xFFC800FF.toInt())
                ).apply { shape = GradientDrawable.OVAL }
            }
            v.setOnClickListener {
                prefs.rgbColorIndex = i
                refreshSwatchBorders()
                touchpadView.resolveThemeColors()
            }
            swatchViews.add(v)
            layoutSwatches.addView(v)
        }
        refreshSwatchBorders()

        switchPixelShift.isChecked = prefs.pixelShiftEnabled
        switchTouchFeedback.isChecked = prefs.showTouchFeedback
        switchKeepScreenOn.isChecked = prefs.keepScreenOn

        switchVolumeEdge.isChecked = prefs.volumeEdgeEnabled
        toggleVolumeSide.check(if (prefs.volumeEdgeSide == TabPadPrefs.VOL_SIDE_RIGHT) R.id.btnVolRight else R.id.btnVolLeft)
        fun setGroupEnabled(g: MaterialButtonToggleGroup, en: Boolean) {
            g.isEnabled = en
            for (i in 0 until g.childCount) g.getChildAt(i).isEnabled = en
        }
        setGroupEnabled(toggleVolumeSide, prefs.volumeEdgeEnabled)

        switchPalm.isChecked = prefs.palmRejectionEnabled
        togglePalmSens.check(
            when (prefs.palmSensitivity) {
                0 -> R.id.btnPalmLow
                2 -> R.id.btnPalmHigh
                else -> R.id.btnPalmMed
            }
        )
        setGroupEnabled(togglePalmSens, prefs.palmRejectionEnabled)
        toggleDeadZone.check(
            when (prefs.bottomDeadZone) {
                1 -> R.id.btnDeadSmall
                2 -> R.id.btnDeadLarge
                else -> R.id.btnDeadOff
            }
        )

        switchHaptics.isChecked = prefs.hapticsEnabled
        toggleStrength.check(
            when (prefs.hapticStrength) {
                0 -> R.id.btnHapticLow
                2 -> R.id.btnHapticHigh
                else -> R.id.btnHapticMedium
            }
        )
        switchHapticTouch.isChecked = prefs.hapticOnTouch
        switchHapticMultitouch.isChecked = prefs.hapticOnMultitouch
        setGroupEnabled(toggleStrength, prefs.hapticsEnabled)
        switchHapticTouch.isEnabled = prefs.hapticsEnabled
        switchHapticMultitouch.isEnabled = prefs.hapticsEnabled

        btnClose.setOnClickListener { sheet.dismiss() }
        btnReconnect.setOnClickListener {
            activeTransport.reconnect()
            touchpadView.flashHud()
            sheet.dismiss()
        }

        toggleConn.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnConnUsb -> TabPadPrefs.CONN_USB
                R.id.btnConnBluetooth -> TabPadPrefs.CONN_BLUETOOTH
                else -> TabPadPrefs.CONN_WIFI
            }
            switchConnectionMode(mode)
            refreshConnStatusUi()
        }

        btnWifiIp.setOnClickListener {
            sheet.dismiss()
            showManualIpDialog()
        }

        btnBtPick.setOnClickListener {
            sheet.dismiss()
            showBondedDevicesDialog()
        }
        btnBtDiscoverable.setOnClickListener {
            sheet.dismiss()
            requestBtDiscoverable()
        }

        btnTutorial.setOnClickListener {
            prefs.tutorialMode = !prefs.tutorialMode
            touchpadView.flashHud()
            sheet.dismiss()
        }

        toggleTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val newMode = when (checkedId) {
                R.id.btnThemeDark -> TabPadPrefs.THEME_DARK
                R.id.btnThemeSystem -> TabPadPrefs.THEME_SYSTEM
                R.id.btnThemeGamer -> TabPadPrefs.THEME_GAMER
                else -> TabPadPrefs.THEME_OLED
            }
            if (newMode != prefs.themeMode) {
                val needRecreate = (prefs.themeMode == TabPadPrefs.THEME_SYSTEM) != (newMode == TabPadPrefs.THEME_SYSTEM)
                prefs.themeMode = newMode
                tvThemeHint.text = themeHintFor(newMode)
                layoutRgb.visibility = if (newMode == TabPadPrefs.THEME_GAMER) View.VISIBLE else View.GONE
                if (needRecreate) {
                    sheet.dismiss()
                    recreate()
                } else {
                    touchpadView.resolveThemeColors()
                }
            }
        }

        switchOpenRgb.setOnCheckedChangeListener { _, isChecked ->
            prefs.rgbSyncOpenRgb = isChecked
            tvOpenRgbStatus.text = openRgbStatusLabel()
            tvOpenRgbStatus.visibility = if (isChecked) View.VISIBLE else View.GONE
            touchpadView.invalidate()
        }

        toggleRgbEffect.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.rgbEffect = when (checkedId) {
                R.id.btnRgbBreathing -> TabPadPrefs.RGB_BREATHING
                R.id.btnRgbReactive -> TabPadPrefs.RGB_REACTIVE
                R.id.btnRgbStatic -> TabPadPrefs.RGB_STATIC
                else -> TabPadPrefs.RGB_WAVE
            }
            touchpadView.invalidate()
        }

        toggleRgbSpeed.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.rgbSpeed = when (checkedId) { R.id.btnRgbSpeedSlow -> 0; R.id.btnRgbSpeedFast -> 2; else -> 1 }
            touchpadView.invalidate()
        }

        toggleRgbBrightness.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.rgbBrightness = when (checkedId) { R.id.btnRgbBrightLow -> 0; R.id.btnRgbBrightHigh -> 2; else -> 1 }
            touchpadView.invalidate()
        }

        switchPixelShift.setOnCheckedChangeListener { _, isChecked ->
            prefs.pixelShiftEnabled = isChecked
            touchpadView.resolveThemeColors()
        }
        switchTouchFeedback.setOnCheckedChangeListener { _, isChecked ->
            prefs.showTouchFeedback = isChecked
            touchpadView.invalidate()
        }
        switchKeepScreenOn.setOnCheckedChangeListener { _, isChecked ->
            prefs.keepScreenOn = isChecked
            applyKeepScreenOn()
        }

        switchVolumeEdge.setOnCheckedChangeListener { _, isChecked ->
            prefs.volumeEdgeEnabled = isChecked
            setGroupEnabled(toggleVolumeSide, isChecked)
            touchpadView.invalidate()
        }
        toggleVolumeSide.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.volumeEdgeSide = if (checkedId == R.id.btnVolRight) TabPadPrefs.VOL_SIDE_RIGHT else TabPadPrefs.VOL_SIDE_LEFT
            touchpadView.invalidate()
        }

        switchPalm.setOnCheckedChangeListener { _, isChecked ->
            prefs.palmRejectionEnabled = isChecked
            setGroupEnabled(togglePalmSens, isChecked)
        }
        togglePalmSens.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.palmSensitivity = when (checkedId) { R.id.btnPalmLow -> 0; R.id.btnPalmHigh -> 2; else -> 1 }
        }
        toggleDeadZone.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.bottomDeadZone = when (checkedId) { R.id.btnDeadSmall -> 1; R.id.btnDeadLarge -> 2; else -> 0 }
        }

        switchHaptics.setOnCheckedChangeListener { _, isChecked ->
            prefs.hapticsEnabled = isChecked
            setGroupEnabled(toggleStrength, isChecked)
            switchHapticTouch.isEnabled = isChecked
            switchHapticMultitouch.isEnabled = isChecked
            if (isChecked) haptics.preview(view)
        }
        toggleStrength.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.hapticStrength = when (checkedId) { R.id.btnHapticLow -> 0; R.id.btnHapticHigh -> 2; else -> 1 }
            if (prefs.hapticsEnabled) haptics.preview(view)
        }
        switchHapticTouch.setOnCheckedChangeListener { _, isChecked ->
            prefs.hapticOnTouch = isChecked
            if (isChecked && prefs.hapticsEnabled) haptics.preview(view)
        }
        switchHapticMultitouch.setOnCheckedChangeListener { _, isChecked ->
            prefs.hapticOnMultitouch = isChecked
            if (isChecked && prefs.hapticsEnabled) haptics.preview(view)
        }

        sheet.setOnDismissListener {
            hideSystemBars()
            touchpadView.flashHud()
        }
        sheet.show()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, touchpadView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}
