package com.markcraft.core.batch.desktop

import android.content.Context
import com.markcraft.core.common.model.ExecutionTarget
import com.markcraft.core.common.model.WatermarkFontStyle
import com.markcraft.core.common.model.WatermarkGridPosition
import com.markcraft.core.common.model.WatermarkPreset
import com.markcraft.core.common.model.WatermarkTextAlignment
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONObject
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Per-job payload registered when a batch job is routed to [DesktopRemoteBatchRunner].
 */
data class DesktopRemoteJobPayload(
    val globalConfigJson: String? = null,
    val perItemConfigJson: Map<Int, String> = emptyMap(),
    val perItemMaskPngProvider: Map<Int, suspend (width: Int, height: Int) -> ByteArray?> = emptyMap(),
    val saveBackupOnServer: Boolean = true,
    val stripGpsMetadata: Boolean = true,
)

/**
 * Persisted job manifest stored on disk (`filesDir/batch_manifests/<jobId>.json`)
 * so Process Death never silently falls back to default watermark presets (H-3).
 */
data class PersistedBatchJobManifest(
    val jobId: String,
    val executionTarget: ExecutionTarget,
    val remoteJobId: String? = null,
    val globalConfigJson: String? = null,
    val perItemConfigJson: Map<Int, String> = emptyMap(),
    val saveBackupOnServer: Boolean = true,
    val stripGpsMetadata: Boolean = true,
)

/**
 * Disk-backed manifest store surviving Process Death (H-3).
 */
@Singleton
class BatchJobManifestStore internal constructor(
    private val manifestDir: File?,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        manifestDir = File(context.filesDir, MANIFEST_DIR_NAME),
    )

    private val memoryCache = object : LinkedHashMap<String, PersistedBatchJobManifest>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PersistedBatchJobManifest>?): Boolean =
            size > MAX_MEMORY_ENTRIES
    }

    @Synchronized
    fun save(manifest: PersistedBatchJobManifest) {
        memoryCache[manifest.jobId] = manifest
        val dir = manifestDir ?: return
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "${sanitizeFileName(manifest.jobId)}.json")
            file.writeText(serialize(manifest), Charsets.UTF_8)
        }
    }

    @Synchronized
    fun load(jobId: String): PersistedBatchJobManifest? {
        memoryCache[jobId]?.let { return it }
        val dir = manifestDir ?: return null
        val file = File(dir, "${sanitizeFileName(jobId)}.json")
        if (!file.exists()) return null
        return runCatching {
            deserialize(file.readText(Charsets.UTF_8)).also { memoryCache[jobId] = it }
        }.getOrNull()
    }

    @Synchronized
    fun updateRemoteJobId(jobId: String, remoteJobId: String) {
        val current = load(jobId) ?: return
        save(current.copy(remoteJobId = remoteJobId))
    }

    @Synchronized
    fun delete(jobId: String) {
        memoryCache.remove(jobId)
        val dir = manifestDir ?: return
        runCatching { File(dir, "${sanitizeFileName(jobId)}.json").delete() }
    }

    /**
     * Deletes all persisted manifest files whose `jobId` is not in [activeJobIds] (R2-M3).
     */
    @Synchronized
    fun deleteOrphaned(activeJobIds: Set<String>) {
        val activeSafeNames = activeJobIds.map { "${sanitizeFileName(it)}.json" }.toSet()
        memoryCache.keys.retainAll(activeJobIds)
        val dir = manifestDir ?: return
        runCatching {
            dir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.endsWith(".json") && file.name !in activeSafeNames) {
                    file.delete()
                }
            }
        }
    }

    private fun sanitizeFileName(jobId: String): String =
        jobId.replace(Regex("[^a-zA-Z0-9._-]"), "_")

    private fun serialize(m: PersistedBatchJobManifest): String {
        val overridesObj = JSONObject()
        m.perItemConfigJson.forEach { (idx, json) -> overridesObj.put(idx.toString(), json) }
        return JSONObject()
            .put("job_id", m.jobId)
            .put("execution_target", m.executionTarget.name)
            .put("remote_job_id", m.remoteJobId ?: JSONObject.NULL)
            .put("global_config_json", m.globalConfigJson ?: JSONObject.NULL)
            .put("per_item_config_json", overridesObj)
            .put("save_backup_on_server", m.saveBackupOnServer)
            .put("strip_gps_metadata", m.stripGpsMetadata)
            .toString()
    }

    private fun deserialize(raw: String): PersistedBatchJobManifest {
        val obj = JSONObject(raw)
        val overridesObj = obj.optJSONObject("per_item_config_json") ?: JSONObject()
        val overrides = linkedMapOf<Int, String>()
        val keys = overridesObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            k.toIntOrNull()?.let { idx -> overrides[idx] = overridesObj.optString(k) }
        }
        return PersistedBatchJobManifest(
            jobId = obj.getString("job_id"),
            executionTarget = runCatching {
                ExecutionTarget.valueOf(obj.getString("execution_target"))
            }.getOrDefault(ExecutionTarget.LOCAL_FALLBACK),
            remoteJobId = obj.optString("remote_job_id").takeIf { it.isNotBlank() && it != "null" },
            globalConfigJson = obj.optString("global_config_json").takeIf { it.isNotBlank() && it != "null" },
            perItemConfigJson = overrides,
            saveBackupOnServer = obj.optBoolean("save_backup_on_server", true),
            stripGpsMetadata = obj.optBoolean("strip_gps_metadata", true),
        )
    }

    companion object {
        private const val MANIFEST_DIR_NAME = "batch_manifests"
        private const val MAX_MEMORY_ENTRIES = 32
    }
}

/**
 * Bounded in-memory store holding remote job payloads (including non-serializable mask providers)
 * between UI submission and [com.markcraft.core.batch.BatchExecutionEngine] execution.
 */
@Singleton
class DesktopRemoteJobStore @Inject constructor() {
    private val payloads = object : LinkedHashMap<String, DesktopRemoteJobPayload>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DesktopRemoteJobPayload>?): Boolean =
            size > MAX_CAPACITY
    }

    @Synchronized
    fun register(jobId: String, payload: DesktopRemoteJobPayload) {
        payloads[jobId] = payload
    }

    @Synchronized
    fun get(jobId: String): DesktopRemoteJobPayload? = payloads[jobId]

    @Synchronized
    fun clear(jobId: String) {
        payloads.remove(jobId)
    }

    companion object {
        const val MAX_CAPACITY: Int = 16
    }
}

/**
 * Serializes & deserializes [WatermarkPreset] for Desktop API v1 (`/v1/jobs`, `/v1/jobs/{job_id}/items`)
 * and disk-backed [BatchJobManifestStore] persistence (H-3).
 */
object DesktopPresetJsonSerializer {
    fun toJson(preset: WatermarkPreset): String = JSONObject()
        .put("name", preset.name)
        .put("text_content", preset.textContent)
        .put("font_style", preset.fontStyle.name)
        .put("line_spacing_multiplier", preset.lineSpacingMultiplier.toDouble())
        .put("text_alignment", preset.textAlignment.name)
        .put("text_color_argb", preset.textColorArgb)
        .put("opacity", preset.opacity.toDouble())
        .put("grid_position", preset.gridPosition.name)
        .put("short_edge_scale_ratio", preset.shortEdgeScaleRatio.toDouble())
        .put("margin_ratio", preset.marginRatio.toDouble())
        .put("rotation_degrees", preset.rotationDegrees.toDouble())
        .put("shadow_enabled", preset.shadowEnabled)
        .put("shadow_color_argb", preset.shadowColorArgb)
        .put("shadow_radius_ratio", preset.shadowRadiusRatio.toDouble())
        .put("stroke_enabled", preset.strokeEnabled)
        .put("stroke_color_argb", preset.strokeColorArgb)
        .put("stroke_width_ratio", preset.strokeWidthRatio.toDouble())
        .toString()

    fun fromJson(rawJson: String): WatermarkPreset? = runCatching {
        val obj = JSONObject(rawJson)
        val text = obj.optString("text_content")
        if (text.isBlank()) return@runCatching null
        WatermarkPreset(
            name = obj.optString("name", "Persisted"),
            textContent = text,
            fontStyle = runCatching { WatermarkFontStyle.valueOf(obj.optString("font_style")) }
                .getOrDefault(WatermarkFontStyle.SANS_NORMAL),
            lineSpacingMultiplier = obj.optDouble("line_spacing_multiplier", 1.2).toFloat(),
            textAlignment = runCatching { WatermarkTextAlignment.valueOf(obj.optString("text_alignment")) }
                .getOrDefault(WatermarkTextAlignment.CENTER),
            textColorArgb = obj.optInt("text_color_argb", 0xFFFFFFFF.toInt()),
            opacity = obj.optDouble("opacity", 0.65).toFloat(),
            gridPosition = runCatching { WatermarkGridPosition.valueOf(obj.optString("grid_position")) }
                .getOrDefault(WatermarkGridPosition.BOTTOM_RIGHT),
            shortEdgeScaleRatio = obj.optDouble("short_edge_scale_ratio", 0.045).toFloat(),
            marginRatio = obj.optDouble("margin_ratio", 0.04).toFloat(),
            rotationDegrees = obj.optDouble("rotation_degrees", 0.0).toFloat(),
            shadowEnabled = obj.optBoolean("shadow_enabled", true),
            shadowColorArgb = obj.optInt("shadow_color_argb", 0x80000000.toInt()),
            shadowRadiusRatio = obj.optDouble("shadow_radius_ratio", 0.08).toFloat(),
            strokeEnabled = obj.optBoolean("stroke_enabled", false),
            strokeColorArgb = obj.optInt("stroke_color_argb", 0xFF000000.toInt()),
            strokeWidthRatio = obj.optDouble("stroke_width_ratio", 0.06).toFloat(),
        )
    }.getOrNull()
}
