package ai.muse.gadgeteverywhere

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.Switch
import android.widget.Toast
import org.json.JSONObject

class SettingsActivity : Activity() {
    private var irodoriStatusRef: (() -> Unit)? = null

    private fun pickIrodoriFile(request: Int) {
        val intent = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(android.content.Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, request)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK || (requestCode != REQ_MODEL && requestCode != REQ_VOICE)) return
        val dest = if (requestCode == REQ_MODEL) IrodoriVoice.modelFile(this) else IrodoriVoice.voiceFile(this)
        Toast.makeText(this, R.string.irodori_importing, Toast.LENGTH_LONG).show()
        Thread {
            val ok = try {
                dest.parentFile?.mkdirs()
                val tmp = java.io.File(dest.parentFile, dest.name + ".part")
                contentResolver.openInputStream(uri)?.use { input ->
                    tmp.outputStream().use { input.copyTo(it, 1 shl 20) }
                } ?: throw java.io.IOException("no stream")
                if (!tmp.renameTo(dest)) { tmp.copyTo(dest, overwrite = true); tmp.delete() }
                true
            } catch (_: Exception) { false }
            runOnUiThread {
                Toast.makeText(this, if (ok) R.string.irodori_imported else R.string.irodori_import_failed, Toast.LENGTH_LONG).show()
                irodoriStatusRef?.invoke()
            }
        }.start()
    }

    private companion object { const val REQ_MODEL = 4101; const val REQ_VOICE = 4102 }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val config = AppSettings.read(this)
        val (scroll, content) = Ui.screenFrame(this)
        content.addView(Ui.twoToneTitle(this, getString(R.string.settings_title), "", 28f))
        content.addView(Ui.bodyText(this).apply { text = getString(R.string.settings_help) })
        val textFields = mutableMapOf<String, EditText>()
        val toggles = mutableMapOf<String, Switch>()
        var group = content
        fun section(label: Int, help: Int) {
            val panel = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                visibility = android.view.View.GONE
                setPadding(0, 8, 0, 20)
                addView(Ui.bodyText(this@SettingsActivity, 15f).apply { text = getString(help) })
            }
            content.addView(Ui.secondaryButton(this, getString(label)).apply {
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, android.R.drawable.arrow_down_float, 0)
                setOnClickListener {
                    panel.visibility = if (panel.visibility == android.view.View.VISIBLE) android.view.View.GONE else android.view.View.VISIBLE
                    isSelected = panel.visibility == android.view.View.VISIBLE
                }
            })
            content.addView(panel)
            group = panel
        }
        fun field(key: String, label: Int, secret: Boolean = false) {
            val labelView = Ui.bodyText(this, 14f).apply { text = getString(label); setPadding(0, 20, 0, 0) }
            group.addView(labelView)
            val edit = Ui.field(this, getString(label)).apply {
                id = android.view.View.generateViewId()
                labelView.labelFor = id
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_URI
                if (key == "mqtt_port") inputType = InputType.TYPE_CLASS_NUMBER
                setText(config.optString(key))
                setTextColor(getColor(R.color.ink))
                setHintTextColor(getColor(R.color.ink_dim))
                maxLines = 1
                if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
            textFields[key] = edit
            group.addView(edit)
        }
        // This app uses a platform theme; SwitchCompat lacks required text/style attributes.
        @android.annotation.SuppressLint("UseSwitchCompatOrMaterialCode")
        fun toggle(key: String, label: Int, default: Boolean = false) {
            val control = Switch(this).apply {
                text = getString(label)
                setTextColor(getColor(R.color.ink))
                isChecked = config.optBoolean(key, default)
                setPadding(0, 18, 0, 18)
            }
            control.tag = key
            toggles[key] = control
            group.addView(control)
        }
        section(R.string.settings_home, R.string.settings_home_help)
        field("ha_url", R.string.ha_url)
        field("ha_token", R.string.ha_token, true)
        field("ha_entities", R.string.ha_entities)
        toggle("ha_events", R.string.ha_events)
        toggle("ha_actions", R.string.ha_actions)
        section(R.string.settings_mqtt, R.string.settings_mqtt_help)
        field("mqtt_host", R.string.mqtt_host)
        field("mqtt_port", R.string.mqtt_port)
        field("mqtt_prefix", R.string.mqtt_prefix)
        field("mqtt_user", R.string.mqtt_user)
        field("mqtt_password", R.string.mqtt_password, true)
        toggle("mqtt_tls", R.string.mqtt_tls)
        toggle("mqtt_publish", R.string.mqtt_publish)
        section(R.string.settings_privacy, R.string.settings_privacy_help)
        toggle("notify_muse", R.string.notify_muse)
        toggle("developer", R.string.developer_mode)
        section(R.string.settings_calls, R.string.settings_calls_help)
        toggle("call_full_duplex", R.string.call_full_duplex)
        toggle("irodori_voice", R.string.irodori_voice, default = true)
        val irodoriStatus = Ui.bodyText(this, 14f).apply { tag = "irodori_status" }
        fun showIrodoriStatus() {
            val model = IrodoriVoice.modelFile(this).length()
            val voice = IrodoriVoice.voiceFile(this).length()
            irodoriStatus.text = getString(
                if (IrodoriVoice.ready(this)) R.string.irodori_ready else R.string.irodori_missing,
                model / 1_000_000, voice / 1_000)
        }
        showIrodoriStatus()
        group.addView(irodoriStatus)
        group.addView(Ui.secondaryButton(this, getString(R.string.irodori_import_model)).apply {
            tag = "irodori_import_model"
            setOnClickListener { pickIrodoriFile(REQ_MODEL) }
        })
        group.addView(Ui.secondaryButton(this, getString(R.string.irodori_import_voice)).apply {
            tag = "irodori_import_voice"
            setOnClickListener { pickIrodoriFile(REQ_VOICE) }
        })
        irodoriStatusRef = { showIrodoriStatus() }
        val micGateLabel = Ui.bodyText(this, 14f).apply { setPadding(0, 20, 0, 0) }
        val micGate = android.widget.SeekBar(this).apply {
            tag = "mic_gate"
            max = 50
            progress = config.optInt("mic_gate", 23).coerceIn(0, 50)
        }
        fun showMicGate() {
            micGateLabel.text = if (micGate.progress <= 0) getString(R.string.mic_gate_off)
                else getString(R.string.mic_gate_value, micGate.progress - 65)
        }
        micGate.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: android.widget.SeekBar?, value: Int, fromUser: Boolean) = showMicGate()
            override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {}
        })
        showMicGate()
        group.addView(micGateLabel)
        group.addView(micGate)
        group.addView(Ui.bodyText(this, 14f).apply { text = getString(R.string.mic_gate_help) })
        section(R.string.settings_automation, R.string.settings_automation_help)
        toggle("automation_api", R.string.automation_api)
        var automationKey = config.optString("automation_key")
        val keyLabel = Ui.bodyText(this, 14f).apply { text = getString(R.string.automation_key_label); setPadding(0, 20, 0, 0) }
        val keyView = Ui.bodyText(this, 16f).apply { tag = "automation_key"; setTextIsSelectable(true); text = automationKey }
        fun showKey() { keyView.text = automationKey; keyLabel.visibility = if (automationKey.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE; keyView.visibility = keyLabel.visibility }
        showKey()
        val keyHint = Ui.bodyText(this, 14f).apply {
            tag = "automation_key_hint"; text = getString(R.string.automation_key_hint); visibility = android.view.View.GONE
        }
        fun newKey() { automationKey = Automation.newKey(); showKey(); keyHint.visibility = android.view.View.VISIBLE }
        group.addView(keyLabel); group.addView(keyView); group.addView(keyHint)
        group.addView(Ui.secondaryButton(this, getString(R.string.automation_new_key)).apply {
            tag = "automation_new_key"
            setOnClickListener { newKey() }
        })
        toggles.getValue("automation_api").setOnCheckedChangeListener { _, on ->
            if (on && automationKey.isEmpty()) newKey()
        }
        content.addView(Ui.primaryButton(this, getString(R.string.save_settings)).apply {
            setOnClickListener {
                val save = {
                    val result = JSONObject()
                    textFields.forEach { (key, view) ->
                        val value = view.text.toString().trim()
                        if (value.isNotEmpty()) result.put(key, value)
                    }
                    toggles.forEach { (key, view) -> result.put(key, view.isChecked) }
                    result.put("mic_gate", micGate.progress)
                    if (result.optBoolean("automation_api") && automationKey.isEmpty()) automationKey = Automation.newKey()
                    if (automationKey.isNotEmpty()) result.put("automation_key", automationKey)
                    val port = result.optString("mqtt_port")
                    if (port.isNotEmpty() && (port.toIntOrNull() ?: 0) !in 1..65535) {
                        Toast.makeText(this@SettingsActivity, R.string.invalid_port, Toast.LENGTH_LONG).show()
                    } else {
                        try {
                            AppSettings.write(this@SettingsActivity, result)
                            GadgetService.stop(this@SettingsActivity)
                            keyHint.visibility = android.view.View.GONE
                            Toast.makeText(this@SettingsActivity, R.string.settings_saved, Toast.LENGTH_LONG).show()
                            finish()
                        } catch (_: Exception) {
                            Toast.makeText(this@SettingsActivity, R.string.settings_save_failed, Toast.LENGTH_LONG).show()
                        }
                    }
                }
                if (toggles.getValue("developer").isChecked && !config.optBoolean("developer")) {
                    AlertDialog.Builder(this@SettingsActivity).setTitle(R.string.developer_mode)
                        .setMessage(R.string.developer_warning)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.enable_developer) { _, _ -> save() }.show()
                } else save()
            }
        })
        setContentView(scroll)
    }
}
