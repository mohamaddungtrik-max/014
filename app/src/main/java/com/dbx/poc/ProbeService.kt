/*
 * Copyright (c) 2026 Banjarmadu. All rights reserved.
 */

package com.dbx.poc

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.os.Binder
import android.os.Build
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import java.lang.reflect.InvocationTargetException

private const val SR = 48000
private const val FRAMES = 480 // 10 ms per putaran
private const val POLL = 25    // cek headset tiap 25 putaran (~250 ms)

private fun clip16(x: Float): Short =
    (if (x > 32767f) 32767f else if (x < -32768f) -32768f else x).toInt().toShort()

private fun unwrap(e: Throwable): Throwable =
    (e as? InvocationTargetException)?.targetException ?: e

/** Rekaman stereo 48 kHz dari sink AudioPolicy; dibaca penuh satu blok per putaran. */
private class SinkCap(private val rec: AudioRecord) {
    val buf = ShortArray(FRAMES * 2)

    /** @return false bila baca gagal (blok diisi senyap) */
    fun fetch(): Boolean {
        val n = FRAMES * 2
        var off = 0
        while (off < n) {
            val r = rec.read(buf, off, n - off)
            if (r <= 0) {
                java.util.Arrays.fill(buf, off, n, 0.toShort())
                return false
            }
            off += r
        }
        return true
    }

    fun close() {
        runCatching { rec.stop() }
        runCatching { rec.release() }
    }
}

/**
 * Pintu mic untuk Master Rec. Hanya dua pilihan (mic headset / mic HP).
 * Tidak ada headset terpasang -> MUTE (apa pun pilihannya).
 * Dipakai hanya dari satu thread (thread Master Rec).
 */
private class MicGate(private val am: AudioManager, private val cands: IntArray) {
    private var rec: AudioRecord? = null
    private var devId = -1
    private var broken = false
    private var lastTry = 0L
    private var srcUsed = -1
    private var pk = 0
    private var blk = 0

    @Volatile var state = "MUTE"
        private set

    /** Puncak sampel mic selama ~1 detik terakhir (0..32767). */
    @Volatile var peak = 0
        private set

    /** Sistem Android membisukan rekaman mic kita (mis. aplikasi lain sedang merekam). */
    @Volatile var silenced = false
        private set

    fun update(mode: Int, idx: Int) {
        val dev = Hw.micTarget(am, mode, idx)
        val want = dev?.id ?: -1
        if (broken || want != devId) {
            close()
            devId = want
            broken = false
            lastTry = 0L
        }
        if (dev == null) {
            state = when {
                Hw.outHeadset(am) == null -> "MUTE (headset tidak terpasang)"
                mode == Hw.MIC_PHONE -> "MUTE (mic HP tidak ditemukan)"
                else -> "MUTE (headset tanpa mic dan mic HP tidak ditemukan)"
            }
            return
        }
        if (rec == null) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastTry < 2000) return
            lastTry = now
            try {
                rec = open(dev)
                val cadangan = if (mode == Hw.MIC_HEADSET && dev.type == AudioDeviceInfo.TYPE_BUILTIN_MIC)
                    " (headset tanpa mic -> mic HP)" else ""
                state = "AKTIF: ${dev.productName} [${Hw.nama(dev.type)}] id ${dev.id}, alamat ${Hw.alamat(dev).ifEmpty { "-" }}, " +
                    "sumber ${Hw.namaSumber(srcUsed)}$cadangan"
            } catch (e: Throwable) {
                state = "MUTE (gagal buka mic: ${unwrap(e)})"
            }
        }
    }

    /** Coba tiap sumber kandidat sampai satu berhasil; kegagalan semuanya dilaporkan. */
    private fun open(dev: AudioDeviceInfo): AudioRecord {
        val gagal = StringBuilder()
        for (s in cands) {
            try {
                val r = openWith(dev, s)
                srcUsed = s
                return r
            } catch (e: Throwable) {
                gagal.append("${Hw.namaSumber(s)}: ${unwrap(e).message}; ")
            }
        }
        throw IllegalStateException(if (gagal.isEmpty()) "tidak ada sumber mic" else gagal.toString())
    }

    private fun openWith(dev: AudioDeviceInfo, src: Int): AudioRecord {
        // `src` dipilih service supaya TIDAK termasuk preset yang kita alihkan sendiri
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SR)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(
            SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val r = AudioRecord.Builder()
            .setAudioSource(src)
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(maxOf(minBuf, FRAMES * 2 * 4))
            .build()
        try {
            if (r.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("AudioRecord tidak terinisialisasi")
            }
            // tegas: bila perangkat yang dipilih tidak bisa dikunci, mic di-MUTE (bukan jatuh ke mic lain)
            if (!r.setPreferredDevice(dev)) {
                throw IllegalStateException("tidak bisa mengunci ke ${dev.productName}")
            }
            r.startRecording()
            if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("startRecording tidak berjalan")
            }
        } catch (e: Throwable) {
            runCatching { r.release() }
            throw e
        }
        return r
    }

    fun read(out: ShortArray, n: Int) {
        val r0 = rec
        if (r0 == null) {
            java.util.Arrays.fill(out, 0, n, 0.toShort())
            peak = 0
            return
        }
        var off = 0
        while (off < n) {
            val r = r0.read(out, off, n - off)
            if (r <= 0) {
                java.util.Arrays.fill(out, off, n, 0.toShort())
                broken = true // perangkat hilang/rusak -> dibuka ulang oleh update()
                state = "MUTE (baca mic gagal, kode $r; dibuka ulang)"
                return
            }
            off += r
        }
        for (i in 0 until n) {
            val a = Math.abs(out[i].toInt())
            if (a > pk) pk = a
        }
        if (++blk >= 100) { // ~1 detik
            peak = pk
            pk = 0
            blk = 0
            if (Build.VERSION.SDK_INT >= 29) {
                silenced = runCatching { r0.activeRecordingConfiguration?.isClientSilenced == true }
                    .getOrDefault(false)
            }
        }
    }

    fun close() {
        val r = rec ?: return
        rec = null
        runCatching { r.stop() }
        runCatching { r.release() }
    }
}

/**
 * Umpan Master Monitor dari isi Master Rec: audio internal + mic, realtime.
 *  - Ada headset : (internal + mic) x volume monitor -> headset. Yang terdengar = yang dikirim ke Master Rec.
 *  - Tanpa headset: internal saja ke speaker (jalur normal), mic TIDAK ikut (cegah umpan balik).
 * Audio internal ditangkap dengan LOOP_BACK (tidak lagi keluar lewat jalur normal),
 * jadi semua yang terdengar dari internal lewat kelas ini.
 * Tulis non-blocking supaya thread Master Rec tidak tersendat. Dipakai hanya dari thread Master Rec.
 */
private class MonitorFeed(private val am: AudioManager) {
    private var track: AudioTrack? = null
    private var devId = Int.MIN_VALUE
    private var lastTry = 0L

    var hasHeadset = false
        private set

    @Volatile var state = "-"
        private set

    fun update() {
        val dev = Hw.outHeadset(am)
        hasHeadset = dev != null
        val want = dev?.id ?: -1
        if (want != devId) {
            close()
            devId = want
            lastTry = 0L
        }
        if (track == null) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastTry < 2000) return
            lastTry = now
            val r = runCatching { build(dev) }
            track = r.getOrNull()
            state = when {
                r.isFailure -> "GAGAL: ${r.exceptionOrNull()?.let { unwrap(it) }}"
                dev != null -> "AKTIF -> ${dev.productName} [${Hw.nama(dev.type)}]"
                else -> "SPEAKER (tanpa headset): internal saja"
            }
        }
    }

    private fun build(dev: AudioDeviceInfo?): AudioTrack {
        // USAGE_UNKNOWN: tidak cocok dengan aturan internal (MEDIA/GAME) -> tidak jadi loop
        val attr = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_UNKNOWN)
            .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
            .build()
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SR)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        val minBuf = AudioTrack.getMinBufferSize(
            SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        val t = AudioTrack.Builder()
            .setAudioAttributes(attr)
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(maxOf(minBuf, FRAMES * 4 * 3))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        try {
            if (t.state != AudioTrack.STATE_INITIALIZED) {
                throw IllegalStateException("AudioTrack umpan monitor tidak terinisialisasi")
            }
            // tegas: suara mic hanya ke headset; bila tidak bisa dikunci, jangan diputar
            if (dev != null && !t.setPreferredDevice(dev)) {
                throw IllegalStateException("tidak bisa mengunci ke ${dev.productName}")
            }
            // bantalan 10 ms supaya tidak langsung underrun
            t.write(ShortArray(FRAMES * 2), 0, FRAMES * 2)
            t.play()
        } catch (e: Throwable) {
            runCatching { t.release() }
            throw e
        }
        return t
    }

    fun write(buf: ShortArray) {
        val t = track ?: return
        if (t.write(buf, 0, buf.size, AudioTrack.WRITE_NON_BLOCKING) < 0) {
            close()
            devId = Int.MIN_VALUE // bangun ulang pada update() berikutnya
            state = "terputus, membuka ulang"
        }
    }

    fun close() {
        val t = track ?: return
        track = null
        runCatching { t.stop() }
        runCatching { t.release() }
    }
}

/** AudioAttributes berisi preset rekam (untuk aturan AudioMix tipe perekam, Android 12 ke bawah). */
private fun presetAttr(src: Int): AudioAttributes {
    val bc = AudioAttributes.Builder::class.java
    val intT = Int::class.javaPrimitiveType
    val b = AudioAttributes.Builder()
    val m = runCatching { bc.getMethod("setCapturePreset", intT) }.getOrNull()
        ?: bc.getMethod("setInternalCapturePreset", intT)
    m.invoke(b, src)
    return b.build()
}

/**
 * Berjalan di proses Shizuku (root / shell), BUKAN di proses app.
 *
 * Dua master:
 *  - MASTER REC     -> disuntikkan sebagai "mic" HANYA ke aplikasi live (cocok per UID).
 *                      = internal (semua aplikasi KECUALI aplikasi live) + mic (headset / HP)
 *  - MASTER MONITOR -> ke headset: output aplikasi live + salinan realtime isi Master Rec
 *                      (audio internal + mic), supaya penyanyi mendengar vokal dan musiknya sendiri.
 *
 * code 1 = cek
 * code 2 = mulai; data = 5 int (+1 opsional): modeMic (0 headset, 1 HP), uidLive, volInternal%, volMic%, volMonitor%,
 *            presetRekam (hanya Android 12 ke bawah; 0 = otomatis)
 *
 * Android 13+  : Master Rec disuntik per-UID (MIX_ROLE_INJECTOR) -> hanya aplikasi live.
 * Android 10-12: peran injektor belum ada; Master Rec disuntik per PRESET rekam
 *                (MIC / CAMCORDER / ...), dipersempit ke preset yang dipakai aplikasi live.
 * code 3 = stop
 * code 4 = ubah saat berjalan; data = 4 int: volInternal%, volMic%, volMonitor%, modeMic
 * code 5 = status
 */
class ProbeService(private val ctx: Context?) : Binder() {

    constructor() : this(null)

    private var policy: Any? = null
    private var recMix: Any? = null
    private var capMix: Any? = null
    private var monMix: Any? = null
    private var recTrack: AudioTrack? = null
    private var recThread: Thread? = null
    private var monThread: Thread? = null
    @Volatile private var playing = false
    @Volatile private var volInt = 1.0f
    @Volatile private var volMic = 1.0f
    @Volatile private var volMon = 1.0f
    @Volatile private var micMode = Hw.MIC_HEADSET
    @Volatile private var micState = "-"
    @Volatile private var monState = "-"
    @Volatile private var feedState = "-"
    @Volatile private var liveUid = -1
    @Volatile private var micCands = intArrayOf(10, 6, 5, 1, 9)
    @Volatile private var micPeak = 0
    @Volatile private var micIdx = 0
    @Volatile private var micSilenced = false
    @Volatile private var presetAktif = IntArray(0)

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code in 1..5) {
            // anggap pemanggil = proses Shizuku sendiri, bukan app (cek izin MODIFY_AUDIO_ROUTING)
            val token = Binder.clearCallingIdentity()
            val hasil = try {
                when (code) {
                    1 -> probe()
                    2 -> startMix(data)
                    4 -> setLive(data)
                    5 -> status()
                    else -> stopMix()
                }
            } catch (e: Throwable) {
                "error: $e"
            } finally {
                Binder.restoreCallingIdentity(token)
            }
            reply?.writeNoException()
            reply?.writeString(hasil)
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun sh(cmd: String): String {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            val out = p.inputStream.bufferedReader().readText()
            val err = p.errorStream.bufferedReader().readText()
            p.waitFor()
            (out + err).trim().ifEmpty { "(kosong)" }
        } catch (e: Throwable) {
            "gagal: $e"
        }
    }

    private fun probe(): String {
        val sb = StringBuilder()
        sb.appendLine("uid proses = ${Process.myUid()}  (2000 = shell, 0 = root)")
        sb.appendLine("Android SDK = ${Build.VERSION.SDK_INT}  (13+: per-UID; 10-12: per-preset rekam)")
        sb.appendLine("HP = ${Build.MANUFACTURER} ${Build.MODEL}")
        sb.appendLine("Context dari Shizuku = ${if (ctx != null) "ada" else "TIDAK ADA"}")
        sb.appendLine()
        sb.appendLine("== id ==")
        sb.appendLine(sh("id"))
        return sb.toString()
    }

    private fun setLive(data: Parcel): String {
        if (data.dataAvail() >= 16) {
            volInt = data.readInt().coerceIn(0, 400) / 100f
            volMic = data.readInt().coerceIn(0, 400) / 100f
            volMon = data.readInt().coerceIn(0, 400) / 100f
            micMode = if (data.readInt() == Hw.MIC_PHONE) Hw.MIC_PHONE else Hw.MIC_HEADSET
            if (data.dataAvail() >= 4) micIdx = data.readInt().coerceAtLeast(0)
        }
        return "ok"
    }

    private fun status(): String {
        val c = ctx
        val am = c?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val hs = am?.let { Hw.outHeadset(it) }
        return buildString {
            appendLine(if (playing) "BERJALAN (uid aplikasi live = $liveUid)" else "Tidak berjalan")
            appendLine("Headset: ${if (hs != null) "${hs.productName} [${Hw.nama(hs.type)}]" else "TIDAK terpasang"}")
            if (Build.VERSION.SDK_INT >= 33) {
                appendLine("Master Rec -> hanya aplikasi live (uid $liveUid)")
            } else {
                val pa = presetAktif
                appendLine("Master Rec -> semua perekam berpreset: " +
                    (if (pa.isEmpty()) "-" else pa.joinToString(", ") { Hw.namaSumber(it) }) +
                    " (Android 12: tidak bisa per-UID)")
                val al = am?.let { deteksiPreset(it, liveUid) }
                if (playing && al != null) {
                    appendLine("  Aplikasi live merekam dgn preset ${Hw.namaSumber(al)}" +
                        if (al in pa) " (cocok)" else " (BEDA -> Stop lalu Mulai, atau pilih preset manual)")
                }
            }
            appendLine("  Input 1 internal: semua aplikasi kecuali aplikasi live")
            appendLine("  Input 2 mic     : $micState")
            appendLine("  Level mic (puncak 1 dtk): $micPeak / 32767" +
                if (micSilenced) "  <- DIBISUKAN SISTEM (aplikasi lain merekam?)" else "")
            if (am != null) {
                appendLine("Rekaman aktif (semua aplikasi):")
                val ar = runCatching { am.activeRecordingConfigurations }.getOrNull().orEmpty()
                if (ar.isEmpty()) appendLine("  (tidak ada)")
                for (rc in ar) {
                    val u = runCatching { rc.javaClass.getMethod("getClientUid").invoke(rc) as Int }.getOrNull()
                    val sil = if (Build.VERSION.SDK_INT >= 29) runCatching { rc.isClientSilenced }.getOrDefault(false) else false
                    appendLine("  uid=${u ?: "?"}${if (u != null && u == liveUid) " (aplikasi live)" else ""} " +
                        "sumber=${Hw.namaSumber(rc.clientAudioSource)} dibisukan=$sil " +
                        "perangkat=${rc.audioDevice?.productName ?: "-"}")
                }
                if (playing) {
                    val live = ar.firstOrNull { rc ->
                        liveUid >= 10000 &&
                            runCatching { rc.javaClass.getMethod("getClientUid").invoke(rc) as Int }.getOrNull() == liveUid
                    }
                    when {
                        live == null ->
                            appendLine("  => aplikasi live belum merekam (atau uid-nya tak terbaca). Mulai sesi live lalu cek lagi.")
                        live.audioDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_MIC ->
                            appendLine("  => aplikasi live MEMEGANG MIC ASLI (preset ${Hw.namaSumber(live.clientAudioSource)} " +
                                "tidak dialihkan ke Master Rec). Kemungkinan itu yang membisukan mic kita.")
                        else ->
                            appendLine("  => rekaman aplikasi live dialihkan (perangkat: ${live.audioDevice?.productName ?: "-"})")
                    }
                }
                appendLine("Perangkat terdeteksi:")
                for (d in am.getDevices(AudioManager.GET_DEVICES_ALL)) {
                    appendLine("  ${if (d.isSource) "MASUK " else "KELUAR"} id=${d.id} tipe=${d.type} ${d.productName} [${Hw.nama(d.type)}] alamat=${Hw.alamat(d).ifEmpty { "-" }}")
                }
            }
            appendLine("Master Monitor:")
            appendLine("  suara aplikasi live  : $monState")
            appendLine("  internal + mic (realtime, = isi Master Rec): $feedState")
        }
    }

    private fun startMix(data: Parcel): String {
        val log = StringBuilder()
        log.appendLine("uid=${Process.myUid()} sdk=${Build.VERSION.SDK_INT} ${Build.MANUFACTURER} ${Build.MODEL}")
        if (playing) {
            return "Sudah berjalan. Tekan Stop dulu."
        }
        if (data.dataAvail() < 20) {
            return "Parameter tidak lengkap (butuh 5 angka)."
        }
        val mode = if (data.readInt() == Hw.MIC_PHONE) Hw.MIC_PHONE else Hw.MIC_HEADSET
        val uid = data.readInt()
        val pInt = data.readInt()
        val pMic = data.readInt()
        val pMon = data.readInt()
        val pPreset = if (data.dataAvail() >= 4) data.readInt() else 0
        micIdx = if (data.dataAvail() >= 4) data.readInt().coerceAtLeast(0) else 0
        micMode = mode
        volInt = pInt.coerceIn(0, 400) / 100f
        volMic = pMic.coerceIn(0, 400) / 100f
        volMon = pMon.coerceIn(0, 400) / 100f

        val selfUid = Process.myUid()
        if (uid < 10000) {
            return "Aplikasi live belum dipilih / uid tidak valid ($uid)."
        }
        if (uid == selfUid) {
            return "Aplikasi live tidak boleh sama dengan proses Shizuku (uid $uid)."
        }
        if (Build.VERSION.SDK_INT < 29) {
            return "Butuh Android 10 ke atas (AudioPolicy). HP ini API ${Build.VERSION.SDK_INT}."
        }
        val api33 = Build.VERSION.SDK_INT >= 33
        liveUid = uid

        fun step(name: String, block: () -> Unit): Boolean {
            return try {
                block()
                log.appendLine("OK     $name")
                true
            } catch (e: Throwable) {
                log.appendLine("GAGAL  $name -> ${unwrap(e)}")
                false
            }
        }

        val c = ctx
        if (c == null) {
            log.appendLine("GAGAL  context -> Shizuku tidak memberi Context ke service")
            return log.toString()
        }
        val audio = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val ruleBuilderCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
        val mixBuilderCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val polCls = Class.forName("android.media.audiopolicy.AudioPolicy")
        val polBuilderCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val intT = Int::class.javaPrimitiveType
        val anyT = Any::class.java

        val matchUid = ruleCls.getField("RULE_MATCH_UID").getInt(null)
        val roleInjector = if (api33) ruleCls.getField("MIX_ROLE_INJECTOR").getInt(null) else -1
        val rolePlayers = if (api33) ruleCls.getField("MIX_ROLE_PLAYERS").getInt(null) else -1
        val loopBack = mixCls.getField("ROUTE_FLAG_LOOP_BACK").getInt(null)
        val setRole = if (api33) ruleBuilderCls.getMethod("setTargetMixRole", intT) else null
        val addMixRule = ruleBuilderCls.getMethod("addMixRule", intT, anyT)
        val excludeMixRule = ruleBuilderCls.getMethod("excludeMixRule", intT, anyT)

        fun makeMix(rule: Any?, fmt: AudioFormat, flag: Int): Any? {
            val mb = mixBuilderCls.getConstructor(ruleCls).newInstance(rule)
            mixBuilderCls.getMethod("setFormat", AudioFormat::class.java).invoke(mb, fmt)
            mixBuilderCls.getMethod("setRouteFlags", intT).invoke(mb, flag)
            return mixBuilderCls.getMethod("build").invoke(mb)
        }

        // ---- MASTER REC: injektor ke "mic" ----
        // Android 13+ : cocok HANYA untuk uid aplikasi live (tanpa aturan preset: di native
        //               kriteria perekam bersifat ATAU, preset akan membuka ke semua aplikasi).
        // Android 10-12: peran injektor belum ada dan aturan UID hanya berlaku untuk pemutar,
        //               jadi satu-satunya kunci yang tersedia adalah preset rekam.
        // Uji tiap preset sendiri-sendiri: daftar gabungan pernah ditolak sistem (register kode -1),
        // jadi hanya preset yang DITERIMA sistem yang dipasang. null = diterima, selain itu = alasan.
        fun probePreset(pr: Int): String? {
            var pol: Any? = null
            var terdaftar = false
            return try {
                val rb = ruleBuilderCls.getConstructor().newInstance()
                val presetRule = ruleCls.getField("RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET").getInt(null)
                ruleBuilderCls.getMethod("addRule", AudioAttributes::class.java, intT)
                    .invoke(rb, presetAttr(pr), presetRule)
                val rule = ruleBuilderCls.getMethod("build").invoke(rb)
                val fmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SR)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()
                val mix = makeMix(rule, fmt, loopBack)
                val pb = polBuilderCls.getConstructor(Context::class.java).newInstance(c)
                polBuilderCls.getMethod("addMix", mixCls).invoke(pb, mix)
                pol = polBuilderCls.getMethod("build").invoke(pb)
                val rc = AudioManager::class.java.getMethod("registerAudioPolicy", polCls).invoke(audio, pol) as Int
                if (rc == 0) terdaftar = true
                if (rc != 0) "kode $rc" else null
            } catch (e: Throwable) {
                unwrap(e).message ?: "error"
            } finally {
                if (terdaftar && pol != null) {
                    runCatching {
                        AudioManager::class.java.getMethod("unregisterAudioPolicy", polCls).invoke(audio, pol)
                    }
                }
            }
        }

        val diminta: IntArray = if (api33) IntArray(0) else pilihPreset(audio, uid, pPreset, log)
        val presetList: IntArray = if (api33 || diminta.size <= 1) diminta else {
            val ok = ArrayList<Int>()
            for (pr in diminta) {
                val alasan = probePreset(pr)
                if (alasan == null) {
                    ok.add(pr)
                } else {
                    log.appendLine("       uji preset ${Hw.namaSumber(pr)}: DITOLAK sistem ($alasan) -> dilewati")
                }
            }
            log.appendLine("       uji preset: diterima = ${ok.joinToString(", ") { Hw.namaSumber(it) }.ifEmpty { "(tidak ada)" }}")
            if (ok.isEmpty()) diminta else ok.toIntArray()
        }
        presetAktif = presetList
        micCands = intArrayOf(10, 6, 5, 1, 9).filter { it !in presetList }.toIntArray()
        val judul1 = if (api33) "1. Master Rec: suntik ke input HANYA aplikasi live (uid $uid)"
        else "1. Master Rec: suntik ke input berpreset ${presetList.joinToString(", ") { Hw.namaSumber(it) }}"
        if (!step(judul1) {
                val rb = ruleBuilderCls.getConstructor().newInstance()
                if (api33) {
                    setRole!!.invoke(rb, roleInjector)
                    addMixRule.invoke(rb, matchUid, uid)
                } else {
                    val presetRule = ruleCls.getField("RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET").getInt(null)
                    val addRule = ruleBuilderCls.getMethod("addRule", AudioAttributes::class.java, intT)
                    for (pr in presetList) addRule.invoke(rb, presetAttr(pr), presetRule)
                    log.appendLine("       Android ${Build.VERSION.RELEASE}: aplikasi lain yang merekam dgn preset sama " +
                        "ikut menerima Master Rec selama berjalan.")
                    log.appendLine("       mic internal service dipindah ke ${Hw.namaSumber(micCands.first())} (cadangan: ${micCands.drop(1).joinToString(", ") { Hw.namaSumber(it) }}) supaya tidak masuk loop.")
                }
                val rule = ruleBuilderCls.getMethod("build").invoke(rb)
                val fmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SR)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()
                recMix = makeMix(rule, fmt, loopBack)
            }) return log.toString()

        // ---- Input 1 Master Rec: audio internal, KECUALI aplikasi live dan service ini ----
        // (diputar ulang ke headset lewat MonitorFeed di thread Master Rec)
        step("2. Input 1 internal (MEDIA, GAME) tanpa aplikasi live") {
            val rb = ruleBuilderCls.getConstructor().newInstance()
            val addRule = ruleBuilderCls.getMethod("addRule", AudioAttributes::class.java, intT)
            val usageRule = ruleCls.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
            for (u in intArrayOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME)) {
                addRule.invoke(rb, AudioAttributes.Builder().setUsage(u).build(), usageRule)
            }
            excludeMixRule.invoke(rb, matchUid, uid)     // suara aplikasi live TIDAK masuk Master Rec
            excludeMixRule.invoke(rb, matchUid, selfUid) // suara monitor kita sendiri TIDAK masuk lagi
            val rule = ruleBuilderCls.getMethod("build").invoke(rb)
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SR)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            // LOOP_BACK biasa (bukan RENDER): internal dicuri dari jalur normal lalu diputar ulang
            // lewat Master Monitor bersama mic, jadi tidak terdengar dobel dan monitor = isi Master Rec
            log.appendLine("       flag rute = $loopBack (LOOP_BACK: internal terdengar lewat Master Monitor)")
            capMix = makeMix(rule, fmt, loopBack)
        }

        // ---- MASTER MONITOR (bagian 1): output aplikasi live, dicuri dari jalur normal (LOOP_BACK); internal + mic menyusul lewat MonitorFeed ----
        step("3. Master Monitor: tangkap output aplikasi live (uid $uid)") {
            val rb = ruleBuilderCls.getConstructor().newInstance()
            setRole?.invoke(rb, rolePlayers)
            addMixRule.invoke(rb, matchUid, uid)
            val rule = ruleBuilderCls.getMethod("build").invoke(rb)
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SR)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            // sengaja LOOP_BACK biasa (bukan RENDER): suaranya TIDAK keluar dua kali, hanya lewat monitor
            monMix = makeMix(rule, fmt, loopBack)
        }

        if (!step("4. buat AudioPolicy") {
                val pb = polBuilderCls.getConstructor(Context::class.java).newInstance(c)
                val addMix = polBuilderCls.getMethod("addMix", mixCls)
                addMix.invoke(pb, recMix)
                if (capMix != null) addMix.invoke(pb, capMix)
                if (monMix != null) addMix.invoke(pb, monMix)
                policy = polBuilderCls.getMethod("build").invoke(pb)
            }) return log.toString()

        if (!step("5. registerAudioPolicy (butuh MODIFY_AUDIO_ROUTING)") {
                val reg = AudioManager::class.java.getMethod("registerAudioPolicy", polCls)
                val rc = reg.invoke(audio, policy) as Int
                log.appendLine("       hasil register = $rc (0 = sukses)")
                if (rc != 0) throw IllegalStateException("register gagal, kode $rc")
            }) return log.toString()

        if (!step("6. AudioTrack Master Rec (suntik ke aplikasi live)") {
                val t = polCls.getMethod("createAudioTrackSource", mixCls).invoke(policy, recMix) as? AudioTrack
                    ?: throw IllegalStateException("createAudioTrackSource mengembalikan null")
                recTrack = t
                t.play()
            }) {
            runCatching { unregister(audio) }
            return log.toString()
        }

        fun sink(mix: Any?, nama: String): SinkCap? {
            if (mix == null) return null
            var out: SinkCap? = null
            step(nama) {
                val rec = polCls.getMethod("createAudioRecordSink", mixCls).invoke(policy, mix) as? AudioRecord
                    ?: throw IllegalStateException("createAudioRecordSink mengembalikan null")
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    runCatching { rec.release() }
                    throw IllegalStateException("startRecording sink tidak berjalan")
                }
                out = SinkCap(rec)
            }
            return out
        }

        val capF = sink(capMix, "7a. sink internal")
        val monF = sink(monMix, "7b. sink monitor")
        val tRec = recTrack!!

        playing = true
        micState = "-"
        monState = if (monF == null) "TIDAK AKTIF (mix gagal)" else "menunggu headset"
        feedState = "menunggu headset"

        // ---- thread Master Rec: internal + mic -> aplikasi live; salinan yang sama -> Master Monitor ----
        val gateSrc = micCands
        recThread = Thread {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val gate = MicGate(audio, gateSrc)
            val feed = MonitorFeed(audio)
            val bm = ShortArray(FRAMES)
            val buf = ShortArray(FRAMES * 2)
            val mon = ShortArray(FRAMES * 2)
            var gi = volInt
            var gm = volMic
            var gv = volMon
            var n = 0
            try {
                while (playing) {
                    if (n++ % POLL == 0) {
                        gate.update(micMode, micIdx)
                        micState = gate.state
                        feed.update()
                        feedState = feed.state
                    }
                    val ok = capF?.fetch() ?: true
                    gate.read(bm, FRAMES)
                    if (n % POLL == 0) {
                        micState = gate.state
                        micPeak = gate.peak
                        micSilenced = gate.silenced
                    }
                    val ib = capF?.buf
                    val hs = feed.hasHeadset
                    // volume berubah halus sepanjang blok supaya tidak berderak
                    val di = (volInt - gi) / FRAMES
                    val dm = (volMic - gm) / FRAMES
                    val dv = (volMon - gv) / FRAMES
                    for (i in 0 until FRAMES) {
                        gi += di
                        gm += dm
                        gv += dv
                        val m = bm[i] * gm
                        val l = (if (ib != null) ib[2 * i] * gi else 0f) + m
                        val r = (if (ib != null) ib[2 * i + 1] * gi else 0f) + m
                        buf[2 * i] = clip16(l)
                        buf[2 * i + 1] = clip16(r)
                        if (hs) {
                            // monitor headset: persis isi Master Rec x volume monitor
                            mon[2 * i] = clip16(l * gv)
                            mon[2 * i + 1] = clip16(r * gv)
                        } else if (ib != null) {
                            // tanpa headset: internal saja ke speaker, tanpa mic
                            mon[2 * i] = ib[2 * i]
                            mon[2 * i + 1] = ib[2 * i + 1]
                        } else {
                            mon[2 * i] = 0
                            mon[2 * i + 1] = 0
                        }
                    }
                    if (ok) feed.write(mon)
                    val w = tRec.write(buf, 0, buf.size)
                    if (w < 0) break
                    if (!ok) Thread.sleep(5) // cegah putaran liar bila sink gagal baca
                }
            } finally {
                gate.close()
                feed.close()
                capF?.close()
                micState = "-"
                micPeak = 0
                micSilenced = false
                feedState = "-"
            }
        }.also { it.start() }

        // ---- thread Master Monitor: output aplikasi live -> headset (tidak ada sumber lain) ----
        if (monF != null) {
            monThread = Thread {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                var track: AudioTrack? = null
                var trackDev = -1
                var gv = volMon
                var n = 0
                fun drop() {
                    val t = track ?: return
                    track = null
                    runCatching { t.stop() }
                    runCatching { t.release() }
                }
                try {
                    while (playing) {
                        if (n++ % POLL == 0) {
                            val dev = Hw.outHeadset(audio)
                            val want = dev?.id ?: -1
                            if (want != trackDev || (dev != null && track == null)) {
                                drop()
                                trackDev = want
                                if (dev == null) {
                                    monState = "SENYAP (headset tidak terpasang)"
                                } else {
                                    try {
                                        track = makeMonTrack(dev)
                                        monState = "AKTIF -> ${dev.productName} [${Hw.nama(dev.type)}]"
                                    } catch (e: Throwable) {
                                        trackDev = -1 // coba lagi di pengecekan berikutnya
                                        monState = "GAGAL buka headset: ${unwrap(e)}"
                                    }
                                }
                            }
                        }
                        val ok = monF.fetch()
                        val t = track
                        if (!ok) {
                            Thread.sleep(5)
                        } else if (t != null) {
                            val buf = monF.buf
                            val dv = (volMon - gv) / FRAMES
                            for (i in 0 until FRAMES) {
                                gv += dv
                                buf[2 * i] = clip16(buf[2 * i] * gv)
                                buf[2 * i + 1] = clip16(buf[2 * i + 1] * gv)
                            }
                            if (t.write(buf, 0, buf.size) < 0) {
                                drop()
                                trackDev = -1 // headset lepas / track rusak -> bangun ulang
                            }
                        }
                        // tanpa headset: blok tetap dibaca (dikuras) lalu dibuang = senyap
                    }
                } finally {
                    drop()
                    monF.close()
                }
            }.also { it.start() }
        }

        log.appendLine("OK     8. Berjalan")
        log.appendLine("       Master Rec  -> " +
            (if (api33) "hanya uid $uid" else "preset ${presetList.joinToString("+") { Hw.namaSumber(it) }}") +
            ": internal ${pInt}% + mic ${pMic}% " +
            "(${if (mode == Hw.MIC_PHONE) "mic HP" else "mic headset"}, mute bila headset lepas)")
        log.appendLine("       Master Monitor -> headset ${pMon}%: suara aplikasi live + internal + mic (realtime, = isi Master Rec)")
        log.appendLine()
        log.appendLine("Buka / restart sesi live di aplikasi terpilih supaya input barunya terpakai.")
        return log.toString()
    }

    /** Preset rekam yang sedang dipakai aplikasi [uid] (bila sedang merekam), atau null. */
    private fun deteksiPreset(am: AudioManager, uid: Int): Int? {
        if (uid < 10000) return null
        val valid = intArrayOf(0, 1, 5, 6, 7, 9, 10)
        val daftar = runCatching { am.activeRecordingConfigurations }.getOrNull() ?: return null
        for (c in daftar) {
            val cu = runCatching { c.javaClass.getMethod("getClientUid").invoke(c) as Int }.getOrNull() ?: continue
            if (cu == uid) {
                val s = runCatching { c.clientAudioSource }.getOrNull() ?: continue
                if (s in valid) return s
            }
        }
        return null
    }

    /** Android 12 ke bawah: tentukan preset rekam yang akan dialihkan ke Master Rec. */
    private fun pilihPreset(am: AudioManager, uid: Int, pilihan: Int, log: StringBuilder): IntArray {
        if (pilihan == -1) {
            log.appendLine("       preset PAKSA: semua (DEFAULT, MIC, CAMCORDER, VOICE_RECOGNITION, VOICE_COMMUNICATION, UNPROCESSED)")
            log.appendLine("       aplikasi apa pun yang merekam mic dgn preset itu ikut menerima Master Rec selama berjalan.")
            return intArrayOf(0, 1, 5, 6, 7, 9)
        }
        if (pilihan != 0) {
            log.appendLine("       preset manual: ${Hw.namaSumber(pilihan)}")
            return intArrayOf(pilihan)
        }
        val d = deteksiPreset(am, uid)
        if (d != null) {
            log.appendLine("       preset terdeteksi dari aplikasi live: ${Hw.namaSumber(d)}")
            return intArrayOf(d)
        }
        log.appendLine("       preset aplikasi live belum terdeteksi (belum merekam) -> cadangan: MIC, CAMCORDER, VOICE_RECOGNITION, DEFAULT")
        log.appendLine("       TIP: bila live tidak mendengar mic, pilih preset manual (mis. VOICE_COMMUNICATION).")
        return intArrayOf(1, 5, 6, 0)
    }

    private fun makeMonTrack(dev: AudioDeviceInfo): AudioTrack {
        // USAGE_UNKNOWN: tidak cocok dengan aturan internal (MEDIA/GAME) -> tidak bisa jadi loop
        val attr = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_UNKNOWN)
            .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
            .build()
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SR)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        val minBuf = AudioTrack.getMinBufferSize(
            SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        val t = AudioTrack.Builder()
            .setAudioAttributes(attr)
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(maxOf(minBuf, FRAMES * 4 * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        try {
            if (t.state != AudioTrack.STATE_INITIALIZED) {
                throw IllegalStateException("AudioTrack monitor tidak terinisialisasi")
            }
            // tegas: monitor hanya ke headset; bila tidak bisa dikunci, jangan diputar
            if (!t.setPreferredDevice(dev)) {
                throw IllegalStateException("tidak bisa mengunci ke ${dev.productName}")
            }
            t.play()
        } catch (e: Throwable) {
            runCatching { t.release() }
            throw e
        }
        return t
    }

    private fun unregister(am: AudioManager?) {
        val p = policy ?: return
        val polCls = Class.forName("android.media.audiopolicy.AudioPolicy")
        val a = am ?: ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        AudioManager::class.java.getMethod("unregisterAudioPolicy", polCls).invoke(a, p)
    }

    private fun stopMix(): String {
        playing = false
        runCatching { recThread?.join(1000) }
        runCatching { monThread?.join(1000) }
        runCatching { recTrack?.stop() }
        runCatching { recTrack?.release() }
        val r = runCatching { unregister(null) }
        recTrack = null
        recThread = null
        monThread = null
        val res = if (r.isSuccess) "policy dilepas." else "unregister gagal: ${r.exceptionOrNull()?.let { unwrap(it) }}"
        policy = null
        recMix = null
        capMix = null
        monMix = null
        liveUid = -1
        presetAktif = IntArray(0)
        micState = "-"
        monState = "-"
        feedState = "-"
        return "Berhenti, $res"
    }
}
