package com.markcraft.core.database

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.markcraft.core.common.model.WatermarkPresetValidator
import com.markcraft.core.database.entity.WatermarkPresetTable

/**
 * Seeds built-in starter watermark presets from WatermarkPresetValidator (SSOT)
 * when the Room database is created for the first time.
 */
class PresetSeedCallback(
    private val clock: () -> Long = System::currentTimeMillis,
) : RoomDatabase.Callback() {

    override fun onCreate(db: SupportSQLiteDatabase) {
        super.onCreate(db)
        val now = clock()
        val builtIns = WatermarkPresetValidator.builtInPresets(nowMillis = now)
        db.beginTransaction()
        try {
            builtIns.forEach { preset ->
                val values = ContentValues().apply {
                    put(WatermarkPresetTable.COL_NAME, preset.name)
                    put(WatermarkPresetTable.COL_TEXT_CONTENT, preset.textContent)
                    put(WatermarkPresetTable.COL_FONT_STYLE, preset.fontStyle.name)
                    put(WatermarkPresetTable.COL_LINE_SPACING_MULTIPLIER, preset.lineSpacingMultiplier)
                    put(WatermarkPresetTable.COL_TEXT_ALIGNMENT, preset.textAlignment.name)
                    put(WatermarkPresetTable.COL_TEXT_COLOR_ARGB, preset.textColorArgb)
                    put(WatermarkPresetTable.COL_OPACITY, preset.opacity)
                    put(WatermarkPresetTable.COL_GRID_POSITION, preset.gridPosition.name)
                    put(WatermarkPresetTable.COL_SHORT_EDGE_SCALE_RATIO, preset.shortEdgeScaleRatio)
                    put(WatermarkPresetTable.COL_MARGIN_RATIO, preset.marginRatio)
                    put(WatermarkPresetTable.COL_ROTATION_DEGREES, preset.rotationDegrees)
                    put(WatermarkPresetTable.COL_SHADOW_ENABLED, if (preset.shadowEnabled) 1 else 0)
                    put(WatermarkPresetTable.COL_SHADOW_COLOR_ARGB, preset.shadowColorArgb)
                    put(WatermarkPresetTable.COL_SHADOW_RADIUS_RATIO, preset.shadowRadiusRatio)
                    put(WatermarkPresetTable.COL_STROKE_ENABLED, if (preset.strokeEnabled) 1 else 0)
                    put(WatermarkPresetTable.COL_STROKE_COLOR_ARGB, preset.strokeColorArgb)
                    put(WatermarkPresetTable.COL_STROKE_WIDTH_RATIO, preset.strokeWidthRatio)
                    put(WatermarkPresetTable.COL_IS_DEFAULT, if (preset.isDefault) 1 else 0)
                    put(WatermarkPresetTable.COL_UPDATED_AT, preset.updatedAt)
                }
                db.insert(WatermarkPresetTable.TABLE_NAME, SQLiteDatabase.CONFLICT_REPLACE, values)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
