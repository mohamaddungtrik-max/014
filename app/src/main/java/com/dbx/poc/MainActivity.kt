/*
 * Copyright (c) 2026 Banjarmadu. All rights reserved.
 */

package com.dbx.poc

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import java.util.concurrent.Executors
import rikka.shizuku.Shizuku

class MainActivity : Activity() {

    private data class AppItem(val label: String, val pkg: String, val uid: Int)

    private lateinit var tv: TextView
    private lateinit var tvStatus: TextView
    private lateinit var spApp: Spinner
    private lateinit var spPreset: Spinner
    private lateinit var spMic: Spinner
    private lateinit var rgMic: RadioGroup
    private lateinit var rbHeadset: RadioButton
    private lateinit var rbPhone: RadioButton
    private lateinit var sbInt: SeekBar
    private lateinit var sbMic: SeekBar
    private lateinit var sbMon: SeekBar
    private lateinit var tvInt: TextView
    private lateinit var tvMic: TextView
    private lateinit var tvMon: TextView
    private lateinit var audio: AudioManager
    private val reqCode = 100
    private var remote: IBinder? = null
    private var pending: Int? = null
    private val liveExec = Executors.newSingleThreadExecutor()

    // daftar aplikasi live; indeks 0 = belum dipilih
    private var apps: List<AppItem> = emptyList()

    // dikirim ke service saat code 2: modeMic, uidLive, vol internal, vol mic, vol monitor, preset rekam (Android 12-)
    @Volatile private var cfg = intArrayOf(0, -1, 100, 100, 100, 0, 0)

    private val devCb = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = segarStatus()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = segarStatus()
    }

    private val permListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == reqCode) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    say("Izin Shizuku diberikan.")
                    bind()
                } else {
                    say("Izin Shizuku ditolak.")
                }
            }
        }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) {
                say("Binder tidak valid.")
                return
            }
            remote = binder
            val p = pending
            pending = null
            if (p != null) panggil(p)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            remote = null
            say("Service terputus.")
        }
    }

    private fun modeMic(): Int =
        if (rbPhone.isChecked) Hw.MIC_PHONE else Hw.MIC_HEADSET

    /** Aplikasi yang bisa dibuka dari launcher, kecuali app ini sendiri. */
    private fun muatApp(pilihPkg: String?) {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val daftar = packageManager.queryIntentActivities(i, 0)
            .map {
                AppItem(
                    it.loadLabel(packageManager).toString(),
                    it.activityInfo.packageName,
                    it.activityInfo.applicationInfo.uid
                )
            }
            .filter { it.pkg != packageName }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }
        apps = listOf(AppItem("— pilih aplikasi live —", "", -1)) + daftar
        val adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            apps.map { if (it.uid < 0) it.label else "${it.label}  (${it.pkg})" }
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spApp.adapter = adapter
        val idx = apps.indexOfFirst { it.pkg == pilihPkg }
        spApp.setSelection(if (idx >= 0) idx else 0)
    }

    private fun pasangVolume(sb: SeekBar, tvLabel: TextView, nama: String) {
        sb.max = 200
        sb.progress = 100
        tvLabel.text = "$nama: 100%"
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                tvLabel.text = "$nama: $progress%"
                kirimLive()
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        val prefs = getSharedPreferences("dbx", MODE_PRIVATE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 64, 32, 32)
        }
        fun tombol(teks: String, aksi: () -> Unit) = Button(this).apply {
            text = teks
            setOnClickListener { aksi() }
        }
        fun label(teks: String, tebal: Boolean = false) = TextView(this).apply {
            text = teks
            if (tebal) setTypeface(typeface, Typeface.BOLD)
        }

        spApp = Spinner(this)
        spPreset = Spinner(this)
        spMic = Spinner(this)
        val daftarMic = mutableListOf("Otomatis (utamakan mic bawah)")
        Hw.builtinMics(audio).forEachIndexed { i, d ->
            daftarMic.add("Mic ${i + 1}  (id ${d.id}, alamat: ${Hw.alamat(d).ifEmpty { "-" }})")
        }
        spMic.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, daftarMic)
        spMic.setSelection(prefs.getInt("micIdx", 0).coerceIn(0, daftarMic.size - 1))
        spMic.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
                prefs.edit().putInt("micIdx", pos).apply()
                segarStatus()
                kirimLive()
            }

            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }
        spPreset.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, Hw.PRESET_NAMA
        )
        spPreset.setSelection(prefs.getInt("preset", 0).coerceIn(0, Hw.PRESET_NAMA.size - 1))
        spPreset.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
                prefs.edit().putInt("preset", pos).apply()
            }

            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }
        rgMic = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        rbHeadset = RadioButton(this).apply { text = "Mic headset"; id = 1001 }
        rbPhone = RadioButton(this).apply { text = "Mic HP"; id = 1002 }
        rgMic.addView(rbHeadset)
        rgMic.addView(rbPhone)
        sbInt = SeekBar(this)
        sbMic = SeekBar(this)
        sbMon = SeekBar(this)
        tvInt = TextView(this)
        tvMic = TextView(this)
        tvMon = TextView(this)
        tvStatus = TextView(this).apply { textSize = 13f }

        muatApp(prefs.getString("livePkg", null))
        if (prefs.getInt("micMode", Hw.MIC_HEADSET) == Hw.MIC_PHONE) rbPhone.isChecked = true
        else rbHeadset.isChecked = true
        pasangVolume(sbInt, tvInt, "Volume internal")
        pasangVolume(sbMic, tvMic, "Volume mic")
        pasangVolume(sbMon, tvMon, "Volume monitor")

        rgMic.setOnCheckedChangeListener { _, _ ->
            prefs.edit().putInt("micMode", modeMic()).apply()
            segarStatus()
            kirimLive()
        }
        spApp.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
                prefs.edit().putString("livePkg", apps.getOrNull(pos)?.pkg ?: "").apply()
            }

            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }

        tv = TextView(this).apply {
            setTextIsSelectable(true)
            textSize = 13f
            text = "Pilih aplikasi live, atur input, pastikan Shizuku berjalan, lalu mulai."
        }

        root.addView(label("DBX PoC v0.12  © 2026 Banjarmadu"))

        root.addView(label("APLIKASI LIVE BROADCAST (wajib dipilih)", true))
        root.addView(label("Hanya aplikasi ini yang menerima Master Rec sebagai input. Suaranya tidak pernah masuk Master Rec; hanya masuk Master Monitor."))
        root.addView(spApp)

        if (Build.VERSION.SDK_INT < 33) {
            root.addView(label("PRESET REKAM APLIKASI LIVE (Android 12 ke bawah)", true))
            root.addView(label(
                "Android 12 tidak bisa mengunci Master Rec per aplikasi, hanya per preset rekam. " +
                    "Otomatis: buka dulu mic di aplikasi live agar terdeteksi, lalu tekan Mulai dan restart sesi live. " +
                    "Aplikasi lain berpreset sama ikut menerima Master Rec selama berjalan."
            ))
            root.addView(spPreset)
        }

        root.addView(label("MASTER REC  →  input aplikasi live", true))
        root.addView(label("Input 1: audio internal (semua aplikasi kecuali aplikasi live)", true))
        root.addView(tvInt)
        root.addView(sbInt)
        root.addView(label("Input 2: mic (pilih salah satu; mute bila headset tidak terpasang)", true))
        root.addView(rgMic)
        root.addView(label("Mic bawaan HP yang dipakai (HP dengan 2 mic: bila senyap, coba mic lain)"))
        root.addView(spMic)
        root.addView(tvMic)
        root.addView(sbMic)

        root.addView(label("MASTER MONITOR  →  headset", true))
        root.addView(label("Isi: suara keluar aplikasi live + audio internal + mic secara realtime (sama dengan isi Master Rec). Pakai headset kabel/USB agar tidak tertunda."))
        root.addView(tvMon)
        root.addView(sbMon)

        root.addView(label("STATUS PERANGKAT", true))
        root.addView(tvStatus)

        root.addView(tombol("Tahap 1: cek") { minta(1) })
        root.addView(tombol("Tahap 2: mulai") {
            val a = apps.getOrNull(spApp.selectedItemPosition)
            if (a == null || a.uid < 0) {
                say("Pilih aplikasi live broadcast dulu. Master Rec hanya boleh dikirim ke satu aplikasi itu.")
            } else {
                val pr = Hw.PRESET_NILAI[spPreset.selectedItemPosition.coerceIn(0, Hw.PRESET_NILAI.size - 1)]
                cfg = intArrayOf(modeMic(), a.uid, sbInt.progress, sbMic.progress, sbMon.progress, pr, spMic.selectedItemPosition)
                minta(2)
            }
        })
        root.addView(tombol("Status layanan") { minta(5) })
        root.addView(tombol("Stop") { minta(3) })
        root.addView(tv)

        val sv = ScrollView(this)
        sv.addView(root)
        setContentView(sv)

        audio.registerAudioDeviceCallback(devCb, null)
        segarStatus()
        Shizuku.addRequestPermissionResultListener(permListener)
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permListener)
        runCatching { audio.unregisterAudioDeviceCallback(devCb) }
        liveExec.shutdown()
        super.onDestroy()
    }

    private fun say(s: String) {
        runOnUiThread { tv.text = s }
    }

    /** Tampilkan keadaan headset / mic menurut aturan yang sama dengan service. */
    private fun segarStatus() {
        runOnUiThread {
            val hs = Hw.outHeadset(audio)
            val mic = Hw.micTarget(audio, modeMic(), spMic.selectedItemPosition)
            tvStatus.text = buildString {
                appendLine("Headset: " + if (hs != null) "terpasang (${hs.productName})" else "TIDAK terpasang")
                appendLine("Input 2 mic: " + if (mic != null) "aktif → ${mic.productName} [${Hw.nama(mic.type)}] id ${mic.id}, alamat ${Hw.alamat(mic).ifEmpty { "-" }}" else "MUTE")
                append("Master Monitor: " + if (hs != null) "→ headset (live + internal + mic)" else "senyap (tanpa headset); internal tetap ke speaker")
            }
        }
    }

    /** Ubah volume / pilihan mic saat berjalan (tanpa menimpa teks status). */
    private fun kirimLive() {
        val b = remote ?: return
        val vi = sbInt.progress
        val vm = sbMic.progress
        val vn = sbMon.progress
        val mm = modeMic()
        val mi = spMic.selectedItemPosition
        liveExec.execute {
            val d = Parcel.obtain()
            val r = Parcel.obtain()
            try {
                d.writeInt(vi)
                d.writeInt(vm)
                d.writeInt(vn)
                d.writeInt(mm)
                d.writeInt(mi)
                b.transact(4, d, r, 0)
            } catch (e: Throwable) {
                // abaikan: service mungkin belum jalan
            } finally {
                d.recycle()
                r.recycle()
            }
        }
    }

    private fun minta(code: Int) {
        if (!Shizuku.pingBinder()) {
            say("Shizuku belum berjalan. Buka app Shizuku dan start dulu.")
            return
        }
        pending = code
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            say("Meminta izin Shizuku...")
            Shizuku.requestPermission(reqCode)
            return
        }
        if (remote != null) {
            val p = pending
            pending = null
            if (p != null) panggil(p)
        } else {
            bind()
        }
    }

    private fun panggil(code: Int) {
        val b = remote ?: return
        say("Menjalankan...")
        val c = cfg
        Thread {
            val d = Parcel.obtain()
            val r = Parcel.obtain()
            try {
                if (code == 2) for (v in c) d.writeInt(v)
                b.transact(code, d, r, 0)
                r.readException()
                say(r.readString() ?: "(kosong)")
            } catch (e: Throwable) {
                say("Error transact: $e")
            } finally {
                d.recycle()
                r.recycle()
            }
        }.start()
    }

    private fun bind() {
        say("Menjalankan service di proses Shizuku...")
        val args = Shizuku.UserServiceArgs(
            ComponentName(packageName, ProbeService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("probe")
            .debuggable(false)
            .version(12)
        try {
            Shizuku.bindUserService(args, conn)
        } catch (e: Throwable) {
            say("Gagal bind: $e")
        }
    }
}
