package com.mahmoud.audiorouter

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku

class MainActivity : Activity() {

    private class Picker(
        val cat: Router.Category,
        val spinner: Spinner,
        val info: TextView,
        val result: TextView
    ) {
        var options: List<Router.Option> = emptyList()
        var selected = -1
        lateinit var card: View
    }

    private lateinit var statusText: TextView
    private lateinit var hearingText: TextView
    private lateinit var routeSwitch: Switch
    private lateinit var routeSub: TextView
    private lateinit var mediaPicker: Picker
    private lateinit var callsPicker: Picker
    private lateinit var mediaIdEdit: EditText
    private lateinit var callsIdEdit: EditText
    private lateinit var logText: TextView
    private lateinit var volLabel: TextView
    private lateinit var volSeek: SeekBar
    private lateinit var updateStatus: TextView
    private lateinit var installBtn: Button
    private var pendingRelease: Updater.ReleaseInfo? = null
    private var suppressSwitch = false

    private val binderListener = Shizuku.OnBinderReceivedListener { runOnUiThread { refresh() } }
    private val deadListener = Shizuku.OnBinderDeadListener { runOnUiThread { refresh() } }
    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ -> runOnUiThread { refresh() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scroll = ScrollView(this).apply { setBackgroundColor(0xFFF7F8FC.toInt()) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            val h = Ui.dp(this@MainActivity, 16)
            setPadding(h, Ui.dp(this@MainActivity, 44), h, Ui.dp(this@MainActivity, 28))
        }
        scroll.addView(root)
        setContentView(scroll)

        root.addView(Ui.text(this, "موجّه الصوت", 28f, true))
        root.addView(
            Ui.text(
                this,
                "اختر مخرج الوسائط ومخرج المكالمات. الإشعارات والرنين والمنبهات من إعدادات أندرويد ← الأجهزة السمعية.",
                14f, color = Ui.MUTED
            )
        )

        // --- status ---
        statusText = Ui.text(this, "", 16f, true)
        hearingText = Ui.text(this, "", 14f, color = Ui.MUTED)
        root.addView(
            Ui.card(
                this,
                statusText,
                hearingText,
                Ui.gap(this),
                Ui.button(this, "منح صلاحية Shizuku") { requestShizukuPermission() },
                Ui.button(this, "دليل التشغيل بعد إعادة تشغيل الجوال") {
                    startActivity(Intent(this, GuideActivity::class.java))
                }
            )
        )

        // --- master switch ---
        routeSwitch = Switch(this).apply {
            text = "تفعيل التوجيه حسب القائمتين"
            textSize = 17f
            isChecked = Prefs.armed(this@MainActivity) && Prefs.toHearing(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                if (suppressSwitch) return@setOnCheckedChangeListener
                Prefs.setToHearing(this@MainActivity, checked)
                Prefs.setArmed(this@MainActivity, true)
                updateLabels()
                applyAsync()
            }
        }
        routeSub = Ui.text(this, "", 13f, color = Ui.MUTED)
        root.addView(Ui.card(this, routeSwitch, routeSub))

        // --- the two dropdowns ---
        mediaPicker = makePicker(
            Router.Category.MEDIA,
            "الوسائط (موسيقى، فيديو، بث)",
            "الموصى به: افتراضي. النظام يوجّه الوسائط إلى السماعة الطبية من نفسه."
        )
        callsPicker = makePicker(
            Router.Category.CALLS,
            "المكالمات (صوت وفيديو، واتساب وغيره)",
            "الموصى به: السماعة الطبية (تثبيت). واتساب يبدأ الفيديو بمكبر الجوال والتثبيت يتجاوزه."
        )
        root.addView(mediaPicker.card)
        root.addView(callsPicker.card)

        // --- actions + log ---
        logText = Ui.text(this, "لم يُطبَّق شيء بعد.", 13f, color = Ui.MUTED).apply {
            setTextIsSelectable(true)
        }
        root.addView(
            Ui.card(
                this,
                Ui.button(this, "تطبيق الآن") { applyAsync() },
                Ui.button(this, "تشخيص ونسخ التقرير") { diagnose() },
                Ui.button(this, "إيقاف التطبيق وإرجاع الصوت للنظام") { resetAll() },
                Ui.gap(this),
                logText
            )
        )

        // --- advanced: strategy ids ---
        mediaIdEdit = EditText(this).apply {
            hint = "رقم مسار الوسائط"
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine()
        }
        callsIdEdit = EditText(this).apply {
            hint = "رقم مسار المكالمات"
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine()
        }
        root.addView(
            Ui.card(
                this,
                Ui.text(this, "متقدم: أرقام المسارات", 16f, true),
                Ui.text(
                    this,
                    "يكتشفها التطبيق من النظام. غيّرها يدوياً فقط إن ثبت أن الاكتشاف أخطأ.",
                    13f, color = Ui.MUTED
                ),
                mediaIdEdit,
                callsIdEdit,
                Ui.button(this, "حفظ الأرقام وتطبيقها") { saveIds() },
                Ui.button(this, "إعادة اكتشاف المسارات") { rediscover() }
            )
        )

        // --- starting volume ---
        val volEnabled = Switch(this).apply {
            text = "ضبط مستوى الصوت عند اتصال السماعة"
            textSize = 16f
            isChecked = Prefs.volumeEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked -> Prefs.setVolumeEnabled(this@MainActivity, checked) }
        }
        volLabel = Ui.text(this, "", 14f, color = Ui.MUTED)
        volSeek = SeekBar(this).apply {
            max = 100
            progress = Prefs.startVolume(this@MainActivity)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) Prefs.setStartVolume(this@MainActivity, p)
                    updateVolLabel()
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        root.addView(
            Ui.card(
                this,
                volEnabled,
                volLabel,
                volSeek,
                Ui.gap(this),
                Ui.button(this, "تطبيق هذا المستوى الآن") {
                    Volume.applyStart(this)
                    Toast.makeText(this, "ضُبط مستوى الصوت", Toast.LENGTH_SHORT).show()
                },
                Ui.button(this, "حفظ مستوى الصوت الحالي كمستوى بدء") {
                    val p = Volume.currentMusicPercent(this)
                    Prefs.setStartVolume(this, p)
                    volSeek.progress = p
                    updateVolLabel()
                }
            )
        )
        updateVolLabel()

        // --- updates ---
        updateStatus = Ui.text(this, "الإصدار الحالي: ${currentVersion()}", 14f, color = Ui.MUTED)
        installBtn = Ui.button(this, "تنزيل وتثبيت التحديث") { downloadAndInstall() }.apply {
            visibility = View.GONE
        }
        root.addView(
            Ui.card(
                this,
                Ui.text(this, "التحديثات", 16f, true),
                updateStatus,
                Ui.gap(this),
                Ui.button(this, "تحقق من التحديثات") { checkUpdates() },
                installBtn,
                Ui.button(this, "إعداد رمز GitHub (مرة واحدة)") { tokenDialog() }
            )
        )

        root.addView(
            Ui.text(this, "موجّه الصوت · الإصدار ${currentVersion()}", 12f, color = Ui.MUTED).apply {
                setPadding(0, Ui.dp(this@MainActivity, 16), 0, 0)
            }
        )

        Shizuku.addBinderReceivedListenerSticky(binderListener)
        Shizuku.addBinderDeadListener(deadListener)
        Shizuku.addRequestPermissionResultListener(permListener)

        requestPermissions(
            arrayOf(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.BLUETOOTH_CONNECT), 1
        )
    }

    override fun onResume() {
        super.onResume()
        refresh()
        fillPicker(mediaPicker)
        fillPicker(callsPicker)
        refreshIdFields()
        setSwitch(Prefs.armed(this) && Prefs.toHearing(this))
        updateLabels()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderListener)
        Shizuku.removeBinderDeadListener(deadListener)
        Shizuku.removeRequestPermissionResultListener(permListener)
        super.onDestroy()
    }

    // ---------- dropdowns ----------

    private fun makePicker(cat: Router.Category, title: String, hint: String): Picker {
        val spinner = Spinner(this)
        val info = Ui.text(this, "", 12f, color = Ui.MUTED)
        val result = Ui.text(this, "", 13f, color = Ui.BLUE)
        val p = Picker(cat, spinner, info, result)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position == p.selected || position !in p.options.indices) return
                p.selected = position
                onPicked(p, p.options[position])
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        p.card = Ui.card(
            this,
            Ui.text(this, title, 16f, true),
            Ui.text(this, hint, 12f, color = Ui.MUTED),
            spinner,
            info,
            result
        )
        return p
    }

    private fun fillPicker(p: Picker) {
        p.options = Router.options(this, p.cat)
        val key = if (p.cat == Router.Category.MEDIA) Prefs.mediaKey(this) else Prefs.callsKey(this)
        val found = p.options.indexOfFirst { it.key == key }
        val idx = if (found < 0) 0 else found
        p.selected = idx
        p.spinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, p.options.map { it.label }
        )
        p.spinner.setSelection(idx, false)
        refreshInfo(p)
    }

    private fun refreshInfo(p: Picker) {
        val id = Prefs.strategyId(this, p.cat)
        val usage = if (p.cat == Router.Category.MEDIA) AudioAttributes.USAGE_MEDIA
        else AudioAttributes.USAGE_VOICE_COMMUNICATION
        val path = if (id < 0) "المسار: لم يُكتشف بعد (يُكتشف عند أول تطبيق)"
        else "المسار المستخدم: $id (${Prefs.strategySource(this, p.cat)})"
        p.info.text = "$path\nالمخرج الفعلي الآن: ${Router.effectiveText(this, usage)}"
    }

    private fun refreshAllInfo() {
        refreshInfo(mediaPicker)
        refreshInfo(callsPicker)
        refreshIdFields()
    }

    private fun onPicked(p: Picker, o: Router.Option) {
        if (p.cat == Router.Category.MEDIA) Prefs.setMediaKey(this, o.key) else Prefs.setCallsKey(this, o.key)
        Prefs.setArmed(this, true)
        Prefs.setToHearing(this, true)
        setSwitch(true)
        updateLabels()
        p.result.text = "جارٍ التطبيق..."
        p.result.setTextColor(Ui.MUTED)
        val app = applicationContext
        Thread {
            val r = Router.applyAll(app, true)
            runOnUiThread {
                logText.text = r.toString()
                p.result.text = if (r.ok) "✓ طُبّق: ${o.label}" else "✗ فشل، راجع السجل أسفل الشاشة"
                p.result.setTextColor(if (r.ok) Ui.GREEN else Ui.RED)
                refresh()
                refreshAllInfo()
            }
        }.start()
    }

    // ---------- state ----------

    private fun setSwitch(v: Boolean) {
        suppressSwitch = true
        routeSwitch.isChecked = v
        suppressSwitch = false
    }

    private fun updateLabels() {
        routeSub.text = when {
            !Prefs.armed(this) -> "متوقف: التطبيق لا يتحكم بشيء والنظام يوجّه الصوت. اختر من قائمة أو فعّل المفتاح للبدء."
            Prefs.toHearing(this) -> "مفعّل: تُطبَّق اختياراتك في القائمتين."
            else -> "مطفأ: الوسائط من مكبر الجوال والمكالمات من سماعة الأذن."
        }
    }

    private fun refreshIdFields() {
        val m = Prefs.strategyId(this, Router.Category.MEDIA)
        val c = Prefs.strategyId(this, Router.Category.CALLS)
        mediaIdEdit.setText(if (m >= 0) m.toString() else "")
        callsIdEdit.setText(if (c >= 0) c.toString() else "")
    }

    private fun shizukuInstalled(): Boolean = try {
        packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun refresh() {
        val running = Router.binderAlive()
        val granted = Router.permissionGranted()
        when {
            !shizukuInstalled() -> {
                statusText.text = "Shizuku غير مثبّت"
                statusText.setTextColor(Ui.RED)
            }
            !running -> {
                statusText.text = "Shizuku متوقف، اتبع دليل التشغيل"
                statusText.setTextColor(Ui.RED)
            }
            !granted -> {
                statusText.text = "Shizuku يعمل، لكن لم تُمنح الصلاحية بعد"
                statusText.setTextColor(Ui.RED)
            }
            else -> {
                statusText.text = "Shizuku جاهز ✓"
                statusText.setTextColor(Ui.GREEN)
            }
        }
        val n = try {
            Router.hearingDevices(this).size
        } catch (_: Throwable) {
            0
        }
        hearingText.text = if (n > 0) "السماعة الطبية ظاهرة للنظام كمخرج صوت ($n)" else "لا تظهر سماعة طبية كمخرج صوت الآن"
    }

    private fun requestShizukuPermission() {
        try {
            if (!Router.binderAlive()) {
                Toast.makeText(this, "شغّل Shizuku أولاً (الدليل)", Toast.LENGTH_SHORT).show()
                return
            }
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                Toast.makeText(this, "فعّل الإذن من داخل تطبيق Shizuku ← التطبيقات المصرّح لها", Toast.LENGTH_LONG).show()
                return
            }
            Shizuku.requestPermission(100)
        } catch (t: Throwable) {
            Toast.makeText(this, "تعذّر: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ---------- actions ----------

    private fun applyAsync() {
        val app = applicationContext
        Prefs.setArmed(app, true)
        updateLabels()
        logText.text = "جارٍ التطبيق... (أول مرة قد يستغرق عشر ثوانٍ لاكتشاف المسارات)"
        Thread {
            val r = Router.applyAll(app, true)
            runOnUiThread {
                logText.text = r.toString()
                refresh()
                refreshAllInfo()
            }
        }.start()
    }

    private fun saveIds() {
        val m = mediaIdEdit.text.toString().trim().toIntOrNull()
        val c = callsIdEdit.text.toString().trim().toIntOrNull()
        if (m == null || c == null || m < 0 || c < 0) {
            Toast.makeText(this, "اكتب رقمين صحيحين", Toast.LENGTH_SHORT).show()
            return
        }
        Prefs.setStrategy(this, Router.Category.MEDIA, m, "يدوي")
        Prefs.setStrategy(this, Router.Category.CALLS, c, "يدوي")
        refreshAllInfo()
        applyAsync()
    }

    private fun rediscover() {
        logText.text = "جارٍ الاكتشاف... (حتى عشر ثوانٍ، لا تكن في مكالمة)"
        val app = applicationContext
        Thread {
            val r = Router.discover(app)
            runOnUiThread {
                logText.text = r.toString()
                refreshAllInfo()
            }
        }.start()
    }

    private fun resetAll() {
        val app = applicationContext
        Thread {
            val r = Router.clearAll(app)
            runOnUiThread {
                logText.text = r.toString()
                setSwitch(false)
                updateLabels()
                refreshAllInfo()
            }
        }.start()
    }

    private fun diagnose() {
        logText.text = "جارٍ إعداد التقرير..."
        Thread {
            val d = Router.diagnostics(applicationContext)
            runOnUiThread {
                logText.text = d
                val cm = getSystemService(ClipboardManager::class.java)
                cm.setPrimaryClip(ClipData.newPlainText("report", d))
                Toast.makeText(this, "نُسخ التقرير، الصقه في المحادثة", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    // ---------- volume ----------

    private fun updateVolLabel() {
        volLabel.text = "مستوى البدء: ${Prefs.startVolume(this)}٪ (يُضبط تلقائياً كلما اتصلت السماعة)"
    }

    // ---------- updates ----------

    private fun currentVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (_: Throwable) {
        ""
    }

    private fun tokenDialog() {
        val input = EditText(this).apply {
            hint = "الصق الرمز هنا (github_pat_...)"
            setSingleLine()
            setText(Prefs.token(this@MainActivity))
        }
        AlertDialog.Builder(this)
            .setTitle("رمز الوصول لمستودع GitHub")
            .setMessage(
                "المستودع خاص، فيحتاج التطبيق رمزاً للقراءة فقط.\n\n" +
                    "أنشئه من صفحة «فتح صفحة إنشاء الرمز»: اختر المستودع hearing-aid-audio-router فقط، " +
                    "ومن الصلاحيات: Contents ← Read-only. ثم الصق الرمز هنا."
            )
            .setView(input)
            .setPositiveButton("حفظ") { _, _ ->
                Prefs.setToken(this, input.text.toString())
                Toast.makeText(this, "حُفظ الرمز", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("فتح صفحة إنشاء الرمز") { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/settings/personal-access-tokens/new")))
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun checkUpdates() {
        val token = Prefs.token(this)
        if (token.isBlank()) {
            tokenDialog()
            return
        }
        updateStatus.text = "جارٍ التحقق..."
        Thread {
            try {
                val info = Updater.fetchLatest(token)
                val local = currentVersion()
                runOnUiThread {
                    if (Updater.isNewer(info.tag, local)) {
                        pendingRelease = info
                        updateStatus.text = "يتوفر تحديث ${info.tag}\n" + info.notes.take(400)
                        installBtn.visibility = View.VISIBLE
                    } else {
                        pendingRelease = null
                        installBtn.visibility = View.GONE
                        updateStatus.text = "أنت على أحدث إصدار ($local)"
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread { updateStatus.text = "تعذّر التحقق: ${t.message}" }
            }
        }.start()
    }

    private fun downloadAndInstall() {
        val info = pendingRelease ?: return
        if (!packageManager.canRequestPackageInstalls()) {
            Toast.makeText(this, "اسمح بتثبيت التطبيقات من موجّه الصوت، ثم ارجع واضغط مرة أخرى", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        val app = applicationContext
        val token = Prefs.token(this)
        installBtn.isEnabled = false
        Thread {
            try {
                val file = Updater.download(app, token, info) { p ->
                    runOnUiThread { updateStatus.text = "جارٍ التنزيل... $p٪" }
                }
                runOnUiThread { updateStatus.text = "جارٍ التثبيت، أكّد الطلب الذي سيظهر" }
                Updater.install(app, file)
            } catch (t: Throwable) {
                runOnUiThread { updateStatus.text = "فشل التحديث: ${t.message}" }
            } finally {
                runOnUiThread { installBtn.isEnabled = true }
            }
        }.start()
    }
}
