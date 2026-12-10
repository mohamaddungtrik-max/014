/*
 * Copyright (c) 2026 Banjarmadu. All rights reserved.
 */

package com.dbx.poc

import android.media.AudioDeviceInfo
import android.media.AudioManager

/**
 * Aturan perangkat untuk jalur Master Rec / Master Monitor.
 * Dipakai bersama oleh UI (proses app) dan service (proses Shizuku).
 */
internal object Hw {
    const val MIC_HEADSET = 0
    const val MIC_PHONE = 1

    // perangkat KELUAR yang dianggap "headset terpasang"
    private val OUT_HEADSET = intArrayOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        26 // TYPE_BLE_HEADSET (API 31)
    )

    // perangkat MASUK milik headset (mic headset)
    private val IN_HEADSET = intArrayOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        26 // TYPE_BLE_HEADSET (API 31)
    )

    /** Headset (keluaran) yang terpasang, atau null. Kabel/USB didahulukan dari bluetooth. */
    fun outHeadset(am: AudioManager): AudioDeviceInfo? =
        am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type in OUT_HEADSET }
            .sortedBy { if (it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) 1 else 0 }
            .firstOrNull()

    fun inHeadset(am: AudioManager): AudioDeviceInfo? =
        am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.type in IN_HEADSET }
            .sortedBy { if (it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) 1 else 0 }
            .firstOrNull()

    /** Semua mic bawaan HP (HP stereo punya dua atau lebih), urut menurut id. */
    fun builtinMics(am: AudioManager): List<AudioDeviceInfo> =
        am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            .sortedBy { it.id }

    fun alamat(d: AudioDeviceInfo): String =
        runCatching { d.address }.getOrDefault("") ?: ""

    /**
     * Mic bawaan HP. idx 0 = otomatis (utamakan mic yang alamatnya "bottom", bila tidak ada
     * yang bertanda begitu: yang pertama); idx 1.. = mic ke-n dari builtinMics().
     */
    fun inPhone(am: AudioManager, idx: Int = 0): AudioDeviceInfo? {
        val l = builtinMics(am)
        if (l.isEmpty()) return null
        if (idx in 1..l.size) return l[idx - 1]
        return l.firstOrNull { alamat(it).contains("bottom", ignoreCase = true) } ?: l.first()
    }

    /**
     * Perangkat mic yang BOLEH dipakai Master Rec, atau null = MUTE.
     * Aturan: tanpa headset terpasang, mic apa pun di-mute (mencegah umpan balik).
     * Mode headset tetapi headset tidak punya mic (mis. headphone biasa): mic HP mengambil alih.
     */
    fun micTarget(am: AudioManager, mode: Int, idx: Int = 0): AudioDeviceInfo? {
        if (outHeadset(am) == null) return null
        return if (mode == MIC_PHONE) inPhone(am, idx) else inHeadset(am) ?: inPhone(am, idx)
    }

    // Android 12 ke bawah: pilihan preset rekam aplikasi live (0 = otomatis)
    val PRESET_NILAI = intArrayOf(0, 1, 5, 6, 7, 9, -1)
    val PRESET_NAMA = arrayOf(
        "Otomatis (deteksi / cadangan)", "MIC", "CAMCORDER",
        "VOICE_RECOGNITION", "VOICE_COMMUNICATION", "UNPROCESSED",
        "SEMUA preset (paksa; kecuali VOICE_PERFORMANCE)"
    )

    fun namaSumber(s: Int): String = when (s) {
        0 -> "DEFAULT"
        1 -> "MIC"
        5 -> "CAMCORDER"
        6 -> "VOICE_RECOGNITION"
        7 -> "VOICE_COMMUNICATION"
        9 -> "UNPROCESSED"
        10 -> "VOICE_PERFORMANCE"
        else -> "sumber $s"
    }

    fun nama(t: Int): String = when (t) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "mic HP"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "headset kabel"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "headphone kabel"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bluetooth A2DP"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth SCO"
        26 -> "BLE headset"
        else -> "tipe $t"
    }
}
