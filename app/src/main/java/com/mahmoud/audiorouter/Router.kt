package com.mahmoud.audiorouter

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.IBinder
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Routes media and calls by pinning a preferred output device on the right audio "strategy".
 * Strategy ids differ between Android versions (on this phone's Android 17 calls are 1, not 0),
 * so they are discovered from the system instead of being hard-coded.
 * Notifications, ringtones and alarms are left to Android's own "Hearing devices" setting.
 */
object Router {
    private const val ROLE_OUTPUT = 2
    private const val TYPE_EARPIECE = 1
    private const val TYPE_SPEAKER = 2

    const val K_DEFAULT = "default"
    const val K_HEARING = "hearing"
    const val K_SPEAKER = "speaker"
    const val K_EARPIECE = "earpiece"

    /** Used only if both the system and the probe fail to name a strategy (values inferred on this phone's Android 17). */
    private const val FALLBACK_MEDIA = 0
    private const val FALLBACK_CALLS = 1

    /** Android's own hearing-device settings use these two strategies (seen in dumpsys): never probe them. */
    private val SKIP_IDS = setOf(2, 3)

    enum class Category { MEDIA, CALLS }

    class Option(val key: String, val label: String)

    class Report {
        private val sb = StringBuilder()
        var ok = true
        fun line(s: String) {
            sb.appendLine(s)
        }

        fun fail(s: String) {
            ok = false
            sb.appendLine("✗ $s")
        }

        override fun toString() = sb.toString().trim()
    }

    // ---------- Shizuku state ----------

    fun binderAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun permissionGranted(): Boolean = try {
        binderAlive() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    /** Used from receivers/tiles, where the process may have just started and Shizuku has not connected yet. */
    fun awaitBinder(timeoutMs: Long): Boolean {
        if (binderAlive()) return true
        val latch = CountDownLatch(1)
        val listener = Shizuku.OnBinderReceivedListener { latch.countDown() }
        Shizuku.addBinderReceivedListener(listener)
        try {
            if (binderAlive()) return true
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            Shizuku.removeBinderReceivedListener(listener)
        }
        return binderAlive()
    }

    // ---------- Devices ----------

    fun hearingDevices(ctx: Context): List<AudioDeviceInfo> {
        val am = ctx.getSystemService(AudioManager::class.java)
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter {
            it.type == AudioDeviceInfo.TYPE_HEARING_AID || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
    }

    fun typeName(t: Int): String = when (t) {
        1 -> "سماعة الأذن"
        2 -> "مكبر الجوال"
        3, 4 -> "سماعة سلكية"
        7 -> "بلوتوث (مكالمات)"
        8 -> "بلوتوث (وسائط)"
        18 -> "هاتف"
        22 -> "USB"
        23 -> "السماعة الطبية"
        26 -> "بلوتوث LE"
        else -> "نوع $t"
    }

    private fun attrs(type: Int, address: String): Any {
        val cls = Class.forName("android.media.AudioDeviceAttributes")
        val ctor = cls.getConstructor(
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            String::class.java
        )
        return ctor.newInstance(ROLE_OUTPUT, type, address)
    }

    private fun describe(a: Any?): String {
        if (a == null) return "؟"
        return try {
            val type = a.javaClass.getMethod("getType").invoke(a) as Int
            val addr = a.javaClass.getMethod("getAddress").invoke(a) as String
            if (addr.isEmpty()) typeName(type) else "${typeName(type)} $addr"
        } catch (_: Throwable) {
            a.toString()
        }
    }

    /** The output types the system would use right now for a kind of sound. */
    fun effectiveTypes(ctx: Context, usage: Int): List<Int> = try {
        val am = ctx.getSystemService(AudioManager::class.java)
        am.getAudioDevicesForAttributes(AudioAttributes.Builder().setUsage(usage).build()).map { it.type }
    } catch (_: Throwable) {
        emptyList()
    }

    fun effectiveText(ctx: Context, usage: Int): String {
        val t = effectiveTypes(ctx, usage)
        return if (t.isEmpty()) "لا شيء" else t.joinToString { typeName(it) }
    }

    /** The dropdown entries. The first one is the recommended choice for that category. */
    fun options(ctx: Context, cat: Category): List<Option> {
        val hearingPresent = hearingDevices(ctx).isNotEmpty()
        val def = Option(K_DEFAULT, "افتراضي (يتبع النظام)")
        val hear = Option(K_HEARING, if (hearingPresent) "السماعة الطبية" else "السماعة الطبية (غير متصلة الآن)")
        val spk = Option(K_SPEAKER, "مكبر الجوال")
        val ear = Option(K_EARPIECE, "سماعة الأذن")
        val list = ArrayList<Option>()
        if (cat == Category.MEDIA) list.addAll(listOf(def, hear, spk, ear)) else list.addAll(listOf(hear, def, ear, spk))
        val am = ctx.getSystemService(AudioManager::class.java)
        for (d in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            val t = d.type
            if (t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || t == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ||
                t == AudioDeviceInfo.TYPE_TELEPHONY || t == AudioDeviceInfo.TYPE_HEARING_AID ||
                t == AudioDeviceInfo.TYPE_BLE_HEADSET
            ) continue
            list.add(Option("dev:$t:${d.address}", "${typeName(t)} ${d.productName}".trim()))
        }
        return list
    }

    // ---------- Hidden API plumbing ----------

    private fun audioService(): Any {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "audio") as IBinder
        val wrapped = ShizukuBinderWrapper(binder)
        val stub = Class.forName("android.media.IAudioService\$Stub")
        return stub.getMethod("asInterface", IBinder::class.java).invoke(null, wrapped)!!
    }

    private fun unwrap(e: Throwable): Throwable = if (e is InvocationTargetException) (e.cause ?: e) else e

    private fun setPreferred(svc: Any, id: Int, devices: List<Any>): Int {
        val iface = Class.forName("android.media.IAudioService")
        val intT = Int::class.javaPrimitiveType
        return try {
            iface.getMethod("setPreferredDevicesForStrategy", intT, List::class.java)
                .invoke(svc, id, devices) as Int
        } catch (_: NoSuchMethodException) {
            val attrCls = Class.forName("android.media.AudioDeviceAttributes")
            iface.getMethod("setPreferredDeviceForStrategy", intT, attrCls)
                .invoke(svc, id, devices.first()) as Int
        }
    }

    private fun clearPreferred(svc: Any, id: Int): Int {
        val iface = Class.forName("android.media.IAudioService")
        val intT = Int::class.javaPrimitiveType
        return try {
            iface.getMethod("removePreferredDevicesForStrategy", intT).invoke(svc, id) as Int
        } catch (_: NoSuchMethodException) {
            iface.getMethod("removePreferredDeviceForStrategy", intT).invoke(svc, id) as Int
        }
    }

    /** Runs a shell command as the shell user through Shizuku. */
    private fun runShell(cmd: String): String {
        val m = Shizuku::class.java.getDeclaredMethod(
            "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java
        )
        m.isAccessible = true
        val p = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return text
    }

    // ---------- Discovering the real strategy ids ----------

    /**
     * Finds which strategy ids serve calls and media on this phone. Takes a few seconds and briefly
     * changes the routing while probing, so call it from a background thread, never during a call.
     */
    fun discover(ctx: Context): Report {
        val r = Report()
        if (!permissionGranted()) {
            r.fail("Shizuku غير جاهز")
            return r
        }
        try {
            val svc = audioService()

            // 1) The system states its own calls strategy.
            var callsId = -1
            try {
                val dump = runShell("dumpsys audio")
                val m = Regex("mCommunicationStrategyId:\\s*(\\d+)").find(dump)
                if (m != null) callsId = m.groupValues[1].toInt()
            } catch (_: Throwable) {
            }

            // 2) Remove stale pins (including wrong ones set by older versions of this app), then probe.
            for (id in 0..15) {
                if (id in SKIP_IDS) continue
                try {
                    clearPreferred(svc, id)
                } catch (_: Throwable) {
                }
            }
            Thread.sleep(400)

            val baseMedia = effectiveTypes(ctx, AudioAttributes.USAGE_MEDIA)
            val baseCalls = effectiveTypes(ctx, AudioAttributes.USAGE_VOICE_COMMUNICATION)
            val used = baseMedia + baseCalls
            val probeType = when {
                TYPE_SPEAKER !in used -> TYPE_SPEAKER
                TYPE_EARPIECE !in used -> TYPE_EARPIECE
                else -> -1
            }

            var mediaId = -1
            var probedCalls = -1
            if (probeType < 0) {
                r.line("تعذّر الفحص التجريبي الآن")
            } else {
                for (id in 0..15) {
                    if (id in SKIP_IDS) continue
                    if (mediaId >= 0 && (callsId >= 0 || probedCalls >= 0)) break
                    val accepted = try {
                        setPreferred(svc, id, listOf(attrs(probeType, ""))) == 0
                    } catch (_: Throwable) {
                        false
                    }
                    if (accepted) {
                        Thread.sleep(350)
                        if (mediaId < 0 && probeType in effectiveTypes(ctx, AudioAttributes.USAGE_MEDIA)) mediaId = id
                        if (probedCalls < 0 && probeType in effectiveTypes(ctx, AudioAttributes.USAGE_VOICE_COMMUNICATION)) {
                            probedCalls = id
                        }
                    }
                    try {
                        clearPreferred(svc, id)
                    } catch (_: Throwable) {
                    }
                    Thread.sleep(100)
                }
                Thread.sleep(300)
            }

            val (finalCalls, callsSrc) = when {
                callsId >= 0 -> Pair(callsId, "من النظام (mCommunicationStrategyId)")
                probedCalls >= 0 -> Pair(probedCalls, "فحص تجريبي")
                else -> Pair(FALLBACK_CALLS, "تخمين من تجاربك السابقة")
            }
            val (finalMedia, mediaSrc) =
                if (mediaId >= 0) Pair(mediaId, "فحص تجريبي") else Pair(FALLBACK_MEDIA, "تخمين من تجاربك السابقة")

            Prefs.setStrategy(ctx, Category.MEDIA, finalMedia, mediaSrc)
            Prefs.setStrategy(ctx, Category.CALLS, finalCalls, callsSrc)
            r.line("اكتُشف: الوسائط ← مسار $finalMedia ($mediaSrc)")
            r.line("اكتُشف: المكالمات ← مسار $finalCalls ($callsSrc)")
            if (callsId >= 0 && probedCalls >= 0 && callsId != probedCalls) {
                r.line("تنبيه: الفحص التجريبي وجد المكالمات على المسار $probedCalls بينما ذكر النظام $callsId")
            }
        } catch (t: Throwable) {
            val u = unwrap(t)
            r.fail("${u.javaClass.simpleName}: ${u.message}")
        }
        return r
    }

    // ---------- Applying ----------

    private fun pin(svc: Any, id: Int, devices: List<Any>, label: String): String {
        val status = setPreferred(svc, id, devices)
        return if (status == 0) "✓ $label" else "✗ $label (رمز الحالة $status)"
    }

    /** Applies one dropdown choice to one strategy. The result starts with ✓, ✗ or •. */
    private fun applyKey(ctx: Context, svc: Any, id: Int, key: String): String {
        return try {
            when {
                key == K_DEFAULT -> {
                    clearPreferred(svc, id)
                    "✓ افتراضي (يتبع النظام)"
                }
                key == K_SPEAKER -> pin(svc, id, listOf(attrs(TYPE_SPEAKER, "")), "مكبر الجوال")
                key == K_EARPIECE -> pin(svc, id, listOf(attrs(TYPE_EARPIECE, "")), "سماعة الأذن")
                key == K_HEARING -> {
                    val h = hearingDevices(ctx)
                    if (h.isEmpty()) {
                        clearPreferred(svc, id)
                        "• السماعة غير ظاهرة للنظام الآن، تُرك الافتراضي"
                    } else {
                        pin(svc, id, h.map { attrs(it.type, it.address) }, "السماعة الطبية")
                    }
                }
                key.startsWith("dev:") -> {
                    val parts = key.split(":", limit = 3)
                    val type = parts.getOrNull(1)?.toIntOrNull()
                    val addr = parts.getOrNull(2) ?: ""
                    if (type == null) "✗ خيار غير مفهوم: $key"
                    else pin(svc, id, listOf(attrs(type, addr)), "${typeName(type)} $addr".trim())
                }
                else -> "✗ خيار غير معروف: $key"
            }
        } catch (t: Throwable) {
            "✗ ${unwrap(t).javaClass.simpleName}: ${unwrap(t).message}"
        }
    }

    /**
     * Applies the saved choices. Does nothing until the user has acted once, unless [force] is true.
     * Safe to call repeatedly.
     */
    fun applyAll(ctx: Context, force: Boolean = false): Report {
        if (!force && !Prefs.armed(ctx)) {
            val r = Report()
            r.line("التطبيق لا يطبّق شيئاً حتى تختار من قائمة أو تضغط «تطبيق الآن».")
            return r
        }
        val result = doApply(ctx)
        Prefs.setLastLog(ctx, result.toString())
        return result
    }

    private fun doApply(ctx: Context): Report {
        val r = Report()
        if (!binderAlive()) {
            r.fail("Shizuku غير شغّال")
            return r
        }
        if (!permissionGranted()) {
            r.fail("لم تُمنح صلاحية Shizuku لهذا التطبيق")
            return r
        }
        try {
            if (Prefs.strategyId(ctx, Category.MEDIA) < 0 || Prefs.strategyId(ctx, Category.CALLS) < 0) {
                r.line("أول تطبيق: أكتشف أرقام المسارات الحقيقية من النظام...")
                val d = discover(ctx)
                r.line(d.toString())
                if (!d.ok) r.ok = false
            }
            val svc = audioService()
            val on = Prefs.toHearing(ctx)
            r.line(if (on) "الوضع: مفعّل (اختياراتك في القائمتين)" else "الوضع: مطفأ (الوسائط من المكبر، المكالمات من سماعة الأذن)")
            for (cat in Category.values()) {
                val id = Prefs.strategyId(ctx, cat)
                val key = when (cat) {
                    Category.MEDIA -> if (on) Prefs.mediaKey(ctx) else K_SPEAKER
                    Category.CALLS -> if (on) Prefs.callsKey(ctx) else K_EARPIECE
                }
                val label = if (cat == Category.MEDIA) "الوسائط" else "المكالمات"
                val res = applyKey(ctx, svc, id, key)
                if (res.startsWith("✗")) r.fail("$label (مسار $id): ${res.removePrefix("✗ ")}")
                else r.line("$label (مسار $id): $res")
            }
            Thread.sleep(450)
            r.line(
                "المخرج الفعلي الآن: الوسائط ← ${effectiveText(ctx, AudioAttributes.USAGE_MEDIA)}" +
                    " | المكالمات ← ${effectiveText(ctx, AudioAttributes.USAGE_VOICE_COMMUNICATION)}"
            )
        } catch (t: Throwable) {
            val u = unwrap(t)
            r.fail("${u.javaClass.simpleName}: ${u.message}")
            r.line(listPreferredMethods())
        }
        return r
    }

    /** Stops the app from applying anything and removes the pins it (or older versions) may have set. */
    fun clearAll(ctx: Context): Report {
        val r = Report()
        Prefs.setArmed(ctx, false)
        if (!permissionGranted()) {
            r.fail("Shizuku غير جاهز: أُوقف التطبيق التلقائي، لكن لم أستطع مسح التثبيتات الحالية")
            return r
        }
        try {
            val svc = audioService()
            val ids = (setOf(0, 1, 4, 5) + Prefs.strategyId(ctx, Category.MEDIA) + Prefs.strategyId(ctx, Category.CALLS))
                .filter { it >= 0 }
            for (id in ids) {
                try {
                    clearPreferred(svc, id)
                } catch (_: Throwable) {
                }
            }
            r.line("✓ أُزيلت تثبيتات التطبيق وأُوقف التطبيق التلقائي. الصوت الآن بيد النظام.")
        } catch (t: Throwable) {
            r.fail("${unwrap(t).javaClass.simpleName}: ${unwrap(t).message}")
        }
        return r
    }

    private fun listPreferredMethods(): String = try {
        val iface = Class.forName("android.media.IAudioService")
        "طرق متاحة في النظام:\n" + iface.methods
            .filter { it.name.contains("Preferred") }
            .joinToString("\n") { m -> "  ${m.name}(${m.parameterTypes.joinToString { it.simpleName }})" }
    } catch (t: Throwable) {
        "تعذّر سرد الطرق: ${t.message}"
    }

    // ---------- Diagnostics ----------

    private fun systemDump(): String {
        if (!permissionGranted()) return "Shizuku غير جاهز"
        return try {
            val text = runShell("dumpsys audio")
            val re = Regex("communication|preferred|owner|speakerphone|hearing", RegexOption.IGNORE_CASE)
            val lines = text.lines()
                .filter { re.containsMatchIn(it) && !it.contains("NonDefaultForStrategy") }
            lines.take(120).joinToString("\n") { it.trim().take(220) } +
                if (lines.size > 120) "\n... (${lines.size - 120} سطراً إضافياً)" else ""
        } catch (t: Throwable) {
            "تعذّر: ${unwrap(t).javaClass.simpleName}: ${unwrap(t).message}"
        }
    }

    /** A report the user can copy and send back for debugging. */
    fun diagnostics(ctx: Context): String {
        val sb = StringBuilder()
        sb.appendLine("== Shizuku ==")
        sb.appendLine("running=${binderAlive()} granted=${permissionGranted()}")
        try {
            if (binderAlive()) sb.appendLine("version=${Shizuku.getVersion()} uid=${Shizuku.getUid()}")
        } catch (t: Throwable) {
            sb.appendLine("shizuku info error: ${t.message}")
        }
        sb.appendLine("== أجهزة الإخراج ==")
        try {
            val am = ctx.getSystemService(AudioManager::class.java)
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).forEach {
                sb.appendLine("type=${it.type} name=${it.productName} addr=${it.address}")
            }
        } catch (t: Throwable) {
            sb.appendLine("error: ${t.message}")
        }
        sb.appendLine("== إعدادات التطبيق ==")
        sb.appendLine("armed=${Prefs.armed(ctx)} المفتاح=${if (Prefs.toHearing(ctx)) "مفعّل" else "مطفأ"}")
        sb.appendLine("قائمة الوسائط=${Prefs.mediaKey(ctx)} قائمة المكالمات=${Prefs.callsKey(ctx)}")
        sb.appendLine("مسار الوسائط=${Prefs.strategyId(ctx, Category.MEDIA)} (${Prefs.strategySource(ctx, Category.MEDIA)})")
        sb.appendLine("مسار المكالمات=${Prefs.strategyId(ctx, Category.CALLS)} (${Prefs.strategySource(ctx, Category.CALLS)})")
        sb.appendLine("== آخر تطبيق ==")
        sb.appendLine(Prefs.lastLog(ctx).ifEmpty { "(لم يُطبَّق بعد)" })
        sb.appendLine("== التثبيتات الحالية في النظام (المسارات 0-12) ==")
        try {
            val svc = audioService()
            val get = Class.forName("android.media.IAudioService")
                .getMethod("getPreferredDevicesForStrategy", Int::class.javaPrimitiveType)
            var any = false
            for (id in 0..12) {
                val devs = try {
                    get.invoke(svc, id) as List<*>
                } catch (_: Throwable) {
                    emptyList<Any?>()
                }
                if (devs.isNotEmpty()) {
                    any = true
                    sb.appendLine("$id: " + devs.joinToString { describe(it) })
                }
            }
            if (!any) sb.appendLine("لا شيء")
        } catch (t: Throwable) {
            sb.appendLine("error: ${unwrap(t).javaClass.simpleName}: ${unwrap(t).message}")
        }
        sb.appendLine("== المخرج الفعلي الذي يختاره النظام ==")
        listOf(
            "وسائط" to AudioAttributes.USAGE_MEDIA,
            "مكالمات" to AudioAttributes.USAGE_VOICE_COMMUNICATION,
            "رنين" to AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
            "منبه" to AudioAttributes.USAGE_ALARM,
            "إشعار" to AudioAttributes.USAGE_NOTIFICATION
        ).forEach { (name, usage) -> sb.appendLine("$name: ${effectiveText(ctx, usage)}") }
        sb.appendLine("== حالة الصوت الآن ==")
        try {
            val am = ctx.getSystemService(AudioManager::class.java)
            sb.appendLine("mode=${am.mode} (0 عادي، 2 مكالمة هاتف، 3 مكالمة تطبيق)")
            sb.appendLine("communicationDevice=" + (am.communicationDevice?.let { "type=${it.type}" } ?: "لا شيء"))
            sb.appendLine("متاحة للمكالمات: " + am.availableCommunicationDevices.joinToString { "type=${it.type}" })
        } catch (t: Throwable) {
            sb.appendLine("error: ${t.javaClass.simpleName}: ${t.message}")
        }
        sb.appendLine("== dumpsys audio (مفلتر) ==")
        sb.appendLine(systemDump())
        sb.appendLine("== IAudioService ==")
        sb.appendLine(listPreferredMethods())
        sb.appendLine("== Android ==")
        sb.appendLine("sdk=${android.os.Build.VERSION.SDK_INT} device=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
        return sb.toString().trim()
    }
}
