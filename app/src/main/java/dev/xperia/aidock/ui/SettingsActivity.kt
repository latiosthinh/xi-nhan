package dev.xperia.aidock.ui

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import dev.xperia.aidock.R
import dev.xperia.aidock.data.ApiClient
import dev.xperia.aidock.data.Settings
import dev.xperia.aidock.kiosk.ChargingKeepAlive
import dev.xperia.aidock.kiosk.LockTaskController

/**
 * Settings screen (PIN-gated via the hidden exit): server address / port /
 * token, sound, night-dim window, lock-task exit. Persists to SharedPreferences
 * (MODE_PRIVATE). Immersive like Home.
 */
class SettingsActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var api: ApiClient

    private lateinit var addressInput: EditText
    private lateinit var portInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var soundCheck: CheckBox
    private lateinit var flashCheck: CheckBox
    private lateinit var faceDownCheck: CheckBox
    private lateinit var lightDimCheck: CheckBox
    private lateinit var nightCheck: CheckBox
    private lateinit var nightStart: EditText
    private lateinit var nightEnd: EditText
    private lateinit var nightLevel: SeekBar
    private lateinit var nightLevelLabel: TextView
    private lateinit var keepAlive: ChargingKeepAlive

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        LockTaskController.applyImmersive(this)
        keepAlive = ChargingKeepAlive(this).also { it.attach() }

        val scroll = ScrollView(this).apply { setBackgroundColor(Theme.BG) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(32))
        }
        scroll.addView(root)
        setContentView(scroll)

        root.addView(TextView(this).apply {
            text = "‹ Settings"
            textSize = 20f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(Theme.TEXT)
            setPadding(0, 0, 0, dp(16))
            isClickable = true
            setOnClickListener { finish() }
        })

        // --- server
        root.addView(label("Server address (LAN host, empty = USB only)"))
        addressInput = input(settings.serverAddress, "192.168.1.10")
        root.addView(addressInput)

        root.addView(label("Port"))
        portInput = input(settings.serverPort.toString(), "8765").apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        root.addView(portInput)

        root.addView(label("Bearer token"))
        tokenInput = input(settings.token, "token").apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(tokenInput)

        // --- behavior
        soundCheck = check("Notification sound", settings.soundOn)
        root.addView(soundCheck)
        flashCheck = check("Blink camera flash when an agent needs you", settings.flashOnNeedsYou)
        root.addView(flashCheck)
        root.addView(hint("Not during the night dim window. Any touch stops it."))
        faceDownCheck = check("Face down = quiet (no sound, flash or wake)", settings.faceDownSnooze)
        root.addView(faceDownCheck)

        // --- night dim
        nightCheck = check("Night dim window", settings.nightDimEnabled)
        root.addView(nightCheck)
        lightDimCheck = check("Also dim when the room is dark (light sensor)", settings.lightDimEnabled)
        root.addView(lightDimCheck)
        root.addView(label("Night dim start (HH:mm)"))
        nightStart = input(settings.nightDimStart, "23:00")
        root.addView(nightStart)
        root.addView(label("Night dim end (HH:mm)"))
        nightEnd = input(settings.nightDimEnd, "07:00")
        root.addView(nightEnd)
        nightLevelLabel = label("Night dim level")
        root.addView(nightLevelLabel)
        nightLevel = SeekBar(this).apply {
            max = 95 // 5..100 %
            progress = ((settings.nightDimLevel * 100).toInt() - 5).coerceIn(0, 95)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, prog: Int, fromUser: Boolean) {
                    nightLevelLabel.text = "Night dim level (${prog + 5}%)"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        nightLevelLabel.text = "Night dim level (${nightLevel.progress + 5}%)"
        root.addView(nightLevel)

        api = ApiClient.get(this, settings)

        root.addView(Button(this).apply {
            text = "SAVE"
            setOnClickListener { save() }
        })

        // Lock-task stop (owner): leave kiosk, open system Settings; Home
        // returns to the dock via the persistent preferred activity.
        root.addView(Button(this).apply {
            text = getString(R.string.kiosk_open_system_settings)
            setOnClickListener { LockTaskController.exitLockTask(this@SettingsActivity) }
        })
    }

    override fun onResume() {
        super.onResume()
        Theme.applyNightDim(window, settings)
        LockTaskController.applyImmersive(this)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) LockTaskController.applyImmersive(this)
    }

    override fun onDestroy() {
        keepAlive.detach()
        super.onDestroy()
    }

    private fun save() {
        settings.serverAddress = addressInput.text.toString()
        settings.serverPort = portInput.text.toString().toIntOrNull() ?: settings.serverPort
        settings.token = tokenInput.text.toString()
        settings.soundOn = soundCheck.isChecked
        settings.flashOnNeedsYou = flashCheck.isChecked
        settings.faceDownSnooze = faceDownCheck.isChecked
        settings.lightDimEnabled = lightDimCheck.isChecked
        settings.nightDimEnabled = nightCheck.isChecked
        settings.nightDimStart = nightStart.text.toString()
        settings.nightDimEnd = nightEnd.text.toString()
        settings.nightDimLevel = (nightLevel.progress + 5) / 100f

        Theme.applyNightDim(window, settings)
        api.refresh()
        Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun label(s: String): TextView = TextView(this).apply {
        text = s
        textSize = 13f
        setTextColor(Theme.TEXT_DIM)
        setPadding(0, dp(12), 0, dp(4))
    }

    private fun hint(s: String): TextView = TextView(this).apply {
        text = s
        textSize = 12f
        setTextColor(Theme.TEXT_DIM)
        setPadding(dp(32), 0, 0, dp(4))
    }

    private fun input(value: String, hint: String): EditText = EditText(this).apply {
        setText(value)
        setHint(hint)
        setTextColor(Theme.TEXT)
        setHintTextColor(Theme.IDLE)
        textSize = 15f
    }

    private fun check(s: String, on: Boolean): CheckBox = CheckBox(this).apply {
        text = s
        isChecked = on
        setTextColor(Theme.TEXT)
        textSize = 15f
        setPadding(0, dp(8), 0, 0)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
}
