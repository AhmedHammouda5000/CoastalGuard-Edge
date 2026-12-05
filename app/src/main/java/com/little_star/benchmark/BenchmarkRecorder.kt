package com.little_star.benchmark

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * CoastalGuard-Edge on-device benchmark (GREENATHON P5).
 *
 * Records, for a folder of photos: time per image, FPS, memory, battery temperature and an
 * energy estimate from the phone's own battery gauge, then writes one CSV per run.
 * The energy figure is a software estimate (no external power meter): mean battery current x voltage,
 * minus the idle power measured just before the run. Run it unplugged.
 */
data class BenchmarkRunInfo(
    val modelFile: String,
    val modelPackage: String,
    val modelSizeBytes: Long,
    val accelerator: String,
    val backend: String,
    val inferenceType: String,
    val confThreshold: Float
)

data class BenchmarkSummary(
    val info: BenchmarkRunInfo,
    val images: Int,
    val warmupSkipped: Int,
    val meanEngineMs: Double,
    val meanTotalMs: Double,
    val medianTotalMs: Double,
    val p95TotalMs: Double,
    val minTotalMs: Double,
    val maxTotalMs: Double,
    val fps: Double,
    val peakPssMb: Double,
    val peakNativeHeapMb: Double,
    val tempStartC: Double,
    val tempEndC: Double,
    val tempMaxC: Double,
    val batteryStartPct: Int,
    val batteryEndPct: Int,
    val charging: Boolean,
    val idlePowerW: Double,
    val runPowerW: Double,
    val netEnergyPerImageMj: Double,
    val grossEnergyPerImageMj: Double,
    val durationS: Double,
    val detections: Int,
    val savedTo: String
) {
    fun lines(): List<String> = listOf(
        "Model: ${info.modelFile}  (%.2f MB)".format(Locale.US, info.modelSizeBytes / 1e6),
        "Runs on: ${info.accelerator} / ${info.backend} / ${info.inferenceType}",
        "Images: $images  (first $warmupSkipped not counted)   objects found: $detections",
        "Time per image: %.1f ms mean | %.1f median | %.1f p95".format(Locale.US, meanTotalMs, medianTotalMs, p95TotalMs),
        "Model-only time: %.1f ms    FPS: %.1f".format(Locale.US, meanEngineMs, fps),
        "Memory (peak): %.0f MB app | %.0f MB native".format(Locale.US, peakPssMb, peakNativeHeapMb),
        "Temperature: %.1f -> %.1f C  (max %.1f)".format(Locale.US, tempStartC, tempEndC, tempMaxC),
        "Battery: $batteryStartPct% -> $batteryEndPct%" + if (charging) "  (PLUGGED IN: energy not valid)" else "",
        "Power: %.2f W running | %.2f W idle".format(Locale.US, runPowerW, idlePowerW),
        "Energy per image: %.0f mJ net | %.0f mJ total".format(Locale.US, netEnergyPerImageMj, grossEnergyPerImageMj),
        "Saved: $savedTo"
    )
}

class BenchmarkRecorder(private val context: Context, private val info: BenchmarkRunInfo) {

    private data class Row(
        val file: String, val engineMs: Double, val totalMs: Double, val detections: Int,
        val tempC: Double, val currentMa: Double, val voltageV: Double, val pssMb: Double
    )

    private val rows = ArrayList<Row>()
    private val idlePowers = ArrayList<Double>()
    private val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    private var startNs = 0L
    private var startTemp = 0.0
    private var startLevel = 0
    private var peakPssMb = 0.0
    private var peakNativeMb = 0.0
    private var lastPssMb = 0.0
    private var charging = false

    private fun batteryIntent(): Intent? =
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

    private fun temperatureC(i: Intent?): Double = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0

    private fun voltageV(i: Intent?): Double {
        val v = (i?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0).toDouble()
        return if (v > 1000.0) v / 1000.0 else v   // most phones report millivolts
    }

    private fun levelPct(i: Intent?): Int {
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        return if (level >= 0 && scale > 0) level * 100 / scale else -1
    }

    private fun isCharging(i: Intent?): Boolean = (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0

    /** Battery current in mA, always positive. Phones report microamps or milliamps, with either sign. */
    private fun currentMa(): Double {
        val raw = abs(batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).toDouble())
        return if (raw > 20000.0) raw / 1000.0 else raw
    }

    private fun sampleMemory() {
        val mi = Debug.MemoryInfo()
        Debug.getMemoryInfo(mi)
        lastPssMb = mi.totalPss / 1024.0
        if (lastPssMb > peakPssMb) peakPssMb = lastPssMb
        val nativeMb = Debug.getNativeHeapAllocatedSize() / 1048576.0
        if (nativeMb > peakNativeMb) peakNativeMb = nativeMb
    }

    /** Call a few times (about every 200 ms) before the run, with the app idle. */
    fun sampleIdle() {
        val i = batteryIntent()
        idlePowers.add(currentMa() / 1000.0 * voltageV(i))
    }

    fun start() {
        val i = batteryIntent()
        startTemp = temperatureC(i)
        startLevel = levelPct(i)
        charging = isCharging(i)
        sampleMemory()
        startNs = System.nanoTime()
    }

    /** Call after each image, outside the timed section. */
    fun add(file: String, engineMs: Double, totalMs: Double, detections: Int) {
        if (rows.size % 10 == 0) sampleMemory()
        val i = batteryIntent()
        if (isCharging(i)) charging = true
        rows.add(Row(file, engineMs, totalMs, detections, temperatureC(i), currentMa(), voltageV(i), lastPssMb))
    }

    fun finish(): BenchmarkSummary? {
        if (rows.isEmpty()) return null
        sampleMemory()
        val durationS = (System.nanoTime() - startNs) / 1e9
        val end = batteryIntent()
        val warm = if (rows.size > 20) 5 else 0
        val used = rows.drop(warm)
        val totals = used.map { it.totalMs }.sorted()
        fun pct(p: Double): Double = totals[((totals.size - 1) * p).toInt()]
        val meanTotal = totals.average()
        val runPower = used.map { it.currentMa / 1000.0 * it.voltageV }.average()
        val idlePower = if (idlePowers.isEmpty()) 0.0 else idlePowers.average()
        val perImageS = meanTotal / 1000.0
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "coastalguard_" + info.modelFile.removeSuffix(".tflite") + "_" + info.accelerator + "_" + stamp + ".csv"
        val summary = BenchmarkSummary(
            info = info, images = used.size, warmupSkipped = warm,
            meanEngineMs = used.map { it.engineMs }.average(), meanTotalMs = meanTotal,
            medianTotalMs = pct(0.5), p95TotalMs = pct(0.95), minTotalMs = totals.first(), maxTotalMs = totals.last(),
            fps = if (meanTotal > 0) 1000.0 / meanTotal else 0.0,
            peakPssMb = peakPssMb, peakNativeHeapMb = peakNativeMb,
            tempStartC = startTemp, tempEndC = temperatureC(end), tempMaxC = rows.maxOf { it.tempC },
            batteryStartPct = startLevel, batteryEndPct = levelPct(end), charging = charging,
            idlePowerW = idlePower, runPowerW = runPower,
            netEnergyPerImageMj = maxOf(0.0, runPower - idlePower) * perImageS * 1000.0,
            grossEnergyPerImageMj = runPower * perImageS * 1000.0,
            durationS = durationS, detections = rows.sumOf { it.detections }, savedTo = "Download/CoastalGuard/$name"
        )
        val saved = save(name, csv(summary))
        return summary.copy(savedTo = saved)
    }

    private fun csv(s: BenchmarkSummary): String {
        val sb = StringBuilder()
        fun kv(k: String, v: Any) { sb.append("# ").append(k).append(',').append(v.toString()).append('\n') }
        kv("device", Build.MANUFACTURER + " " + Build.MODEL)
        kv("soc", Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL)
        kv("android", Build.VERSION.RELEASE)
        kv("model_file", info.modelFile)
        kv("model_package", info.modelPackage)
        kv("model_size_mb", "%.3f".format(Locale.US, info.modelSizeBytes / 1e6))
        kv("accelerator", info.accelerator)
        kv("backend", info.backend)
        kv("inference_type", info.inferenceType)
        kv("conf_threshold", info.confThreshold)
        kv("images_counted", s.images)
        kv("warmup_skipped", s.warmupSkipped)
        kv("mean_total_ms", "%.2f".format(Locale.US, s.meanTotalMs))
        kv("median_total_ms", "%.2f".format(Locale.US, s.medianTotalMs))
        kv("p95_total_ms", "%.2f".format(Locale.US, s.p95TotalMs))
        kv("min_total_ms", "%.2f".format(Locale.US, s.minTotalMs))
        kv("max_total_ms", "%.2f".format(Locale.US, s.maxTotalMs))
        kv("mean_engine_ms", "%.2f".format(Locale.US, s.meanEngineMs))
        kv("fps", "%.2f".format(Locale.US, s.fps))
        kv("peak_pss_mb", "%.1f".format(Locale.US, s.peakPssMb))
        kv("peak_native_heap_mb", "%.1f".format(Locale.US, s.peakNativeHeapMb))
        kv("temp_start_c", s.tempStartC)
        kv("temp_end_c", s.tempEndC)
        kv("temp_max_c", s.tempMaxC)
        kv("battery_start_pct", s.batteryStartPct)
        kv("battery_end_pct", s.batteryEndPct)
        kv("plugged_in", s.charging)
        kv("idle_power_w", "%.3f".format(Locale.US, s.idlePowerW))
        kv("run_power_w", "%.3f".format(Locale.US, s.runPowerW))
        kv("net_energy_per_image_mj", "%.1f".format(Locale.US, s.netEnergyPerImageMj))
        kv("gross_energy_per_image_mj", "%.1f".format(Locale.US, s.grossEnergyPerImageMj))
        kv("duration_s", "%.1f".format(Locale.US, s.durationS))
        kv("detections", s.detections)
        sb.append("index,file,engine_ms,total_ms,detections,temp_c,current_ma,voltage_v,pss_mb\n")
        rows.forEachIndexed { i, r ->
            sb.append(i).append(',').append(r.file.replace(',', '_')).append(',')
                .append("%.2f".format(Locale.US, r.engineMs)).append(',')
                .append("%.2f".format(Locale.US, r.totalMs)).append(',')
                .append(r.detections).append(',').append(r.tempC).append(',')
                .append("%.0f".format(Locale.US, r.currentMa)).append(',')
                .append("%.3f".format(Locale.US, r.voltageV)).append(',')
                .append("%.1f".format(Locale.US, r.pssMb)).append('\n')
        }
        return sb.toString()
    }

    /** Writes to the public Download/CoastalGuard folder, and keeps a copy in the app's own folder. */
    private fun save(name: String, text: String): String {
        var where = "not saved"
        try {
            val dir = File(context.getExternalFilesDir(null), "benchmarks")
            dir.mkdirs()
            File(dir, name).writeText(text)
            where = "Android/data/${context.packageName}/files/benchmarks/$name"
        } catch (e: Exception) {
            // keep going: the public copy below may still work
        }
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CoastalGuard")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
                where = "Download/CoastalGuard/$name"
            }
        } catch (e: Exception) {
            // the app-folder copy is still there
        }
        return where
    }
}
