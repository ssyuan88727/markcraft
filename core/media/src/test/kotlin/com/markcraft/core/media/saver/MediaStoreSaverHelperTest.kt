package com.markcraft.core.media.saver

import android.content.Context
import android.graphics.Bitmap
import android.system.ErrnoException
import android.system.OsConstants
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.media.util.isDiskFullError
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.io.IOException
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaStoreSaverHelperTest {

    @Test
    fun `resolveUniqueName applies clean and wm suffixes and increments on collision`() {
        assertEquals(
            "vacation_clean.jpg",
            OutputFileNameResolver.resolveUniqueName(
                originalDisplayName = "vacation.jpg",
                jobType = BatchJobType.REMOVE,
                extension = "jpg",
                existingNames = emptySet(),
            ),
        )
        assertEquals(
            "vacation_clean_2.jpg",
            OutputFileNameResolver.resolveUniqueName(
                originalDisplayName = "vacation.JPG",
                jobType = BatchJobType.REMOVE,
                extension = "jpg",
                existingNames = setOf("vacation_clean.jpg", "VACATION_CLEAN_1.JPG"),
            ),
        )
        assertEquals(
            "portrait_wm_1.png",
            OutputFileNameResolver.resolveUniqueName(
                originalDisplayName = "portrait.png",
                jobType = BatchJobType.ADD,
                extension = "png",
                existingNames = setOf("portrait_wm.png"),
            ),
        )
    }

    @Test
    fun `OutputImageFormat preserves jpeg png webp and degrades heic to jpeg`() {
        assertEquals("image/png", OutputImageFormat.resolve("image/png").mimeType)
        assertEquals("png", OutputImageFormat.resolve("image/png").extension)

        assertEquals("image/webp", OutputImageFormat.resolve("image/webp").mimeType)
        assertEquals("webp", OutputImageFormat.resolve("image/webp").extension)

        assertEquals("image/jpeg", OutputImageFormat.resolve("image/heic").mimeType)
        assertEquals("jpg", OutputImageFormat.resolve("image/heic").extension)

        assertEquals("image/jpeg", OutputImageFormat.resolve(null).mimeType)
    }

    @Test
    fun `applyExifToFile normalizes orientation, keeps non-sensitive tags, and strips GPS by default`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val saver = DefaultMediaStoreSaver(context, StandardTestDispatcher(TestScope().testScheduler))

        val sourceFile = File(context.cacheDir, "exif_src.jpg")
        val targetFile = File(context.cacheDir, "exif_dst.jpg")
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        FileOutputStream(sourceFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        FileOutputStream(targetFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()

        ExifInterface(sourceFile).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            setAttribute(ExifInterface.TAG_MODEL, "Pixel Test")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE, "25/1,2/1,0/1")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
            saveAttributes()
        }

        saver.applyExifToFile(targetFile = targetFile, sourceExifFile = sourceFile, stripGps = true)
        val stripped = ExifInterface(targetFile)
        assertEquals(
            ExifInterface.ORIENTATION_NORMAL,
            stripped.getAttributeInt(ExifInterface.TAG_ORIENTATION, -1),
        )
        assertEquals("Pixel Test", stripped.getAttribute(ExifInterface.TAG_MODEL))
        assertNull(stripped.getAttribute(ExifInterface.TAG_GPS_LATITUDE))

        // When stripGps = false, GPS tags are preserved
        saver.applyExifToFile(targetFile = targetFile, sourceExifFile = sourceFile, stripGps = false)
        val preserved = ExifInterface(targetFile)
        assertEquals("25/1,2/1,0/1", preserved.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
    }

    @Test
    fun `isDiskFullError detects nested ErrnoException ENOSPC and message keywords`() {
        val nestedEnospc = IOException(
            "write failed",
            ErrnoException("write", OsConstants.ENOSPC),
        )
        assertTrue(nestedEnospc.isDiskFullError())
        assertTrue(IOException("No space left on device").isDiskFullError())
        assertFalse(IOException("Permission denied").isDiskFullError())
    }
}
