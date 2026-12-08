package com.markcraft.core.database

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.geometry.AspectRatioBucket
import com.markcraft.core.common.model.BatchItemStatus
import com.markcraft.core.common.model.BatchJob
import com.markcraft.core.common.model.BatchJobItem
import com.markcraft.core.common.model.BatchJobStatus
import com.markcraft.core.common.model.BatchJobType
import com.markcraft.core.common.model.HabitFeatureType
import com.markcraft.core.common.model.WatermarkHabitRule
import com.markcraft.core.common.model.WatermarkPreset
import com.markcraft.core.common.model.WatermarkPresetValidator
import com.markcraft.core.common.result.AppResult
import com.markcraft.core.database.repository.RoomBatchHistoryRepository
import com.markcraft.core.database.repository.RoomHabitRepository
import com.markcraft.core.database.repository.RoomPresetRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MarkCraftDatabaseTest {

    private lateinit var database: MarkCraftDatabase
    private lateinit var habitRepository: RoomHabitRepository
    private lateinit var presetRepository: RoomPresetRepository
    private lateinit var batchHistoryRepository: RoomBatchHistoryRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, MarkCraftDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(PresetSeedCallback(clock = { 1_000L }))
            .build()

        habitRepository = RoomHabitRepository(database.watermarkHabitRuleDao())
        presetRepository = RoomPresetRepository(database.watermarkPresetDao())
        batchHistoryRepository = RoomBatchHistoryRepository(database.batchJobDao())
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `first database creation seeds built-in watermark presets`() = runTest {
        val presets = presetRepository.observePresets().first()
        val expectedCount = WatermarkPresetValidator.builtInPresets(1_000L).size
        assertEquals(expectedCount, presets.size)
        assertEquals(1, database.watermarkPresetDao().countDefaults())
        val defaultPreset = presetRepository.getDefaultPreset()
        assertNotNull(defaultPreset)
        assertTrue(defaultPreset!!.isDefault)
    }

    @Test
    fun `saving default preset maintains single is_default invariant`() = runTest {
        val newDefault = WatermarkPreset(
            name = "New Default",
            textContent = "Default Text",
            isDefault = true,
            updatedAt = 5_000L,
        )
        val savedId = presetRepository.savePreset(newDefault).getOrNull()!!
        assertEquals(1, database.watermarkPresetDao().countDefaults())
        assertEquals(savedId, presetRepository.getDefaultPreset()?.presetId)
    }

    @Test
    fun `deleting default preset automatically promotes latest remaining preset`() = runTest {
        val latestNonDefault = WatermarkPreset(
            name = "Latest Candidate",
            textContent = "Candidate",
            isDefault = false,
            updatedAt = 8_000L,
        )
        val candidateId = presetRepository.savePreset(latestNonDefault).getOrNull()!!
        val currentDefaultId = presetRepository.getDefaultPreset()!!.presetId

        val deleteResult = presetRepository.deletePreset(currentDefaultId, nowMillis = 9_000L)
        assertTrue(deleteResult.isSuccess)
        assertEquals(1, database.watermarkPresetDao().countDefaults())
        assertEquals(candidateId, presetRepository.getDefaultPreset()?.presetId)
    }

    @Test
    fun `preset repository validates before saving and supports CRUD`() = runTest {
        val invalid = WatermarkPreset(
            name = "Invalid Opacity",
            textContent = "Test",
            opacity = 0.0f,
        )
        assertTrue(presetRepository.savePreset(invalid) is AppResult.Failure)

        val valid = WatermarkPreset(
            name = "Custom Stamp",
            textContent = "Line 1\nLine 2",
            lineSpacingMultiplier = 1.5f,
            opacity = 0.8f,
            updatedAt = 2_000L,
        )
        val savedResult = presetRepository.savePreset(valid)
        assertTrue(savedResult is AppResult.Success)
        val savedId = savedResult.getOrNull()!!

        val fetched = presetRepository.getPresetById(savedId)
        assertNotNull(fetched)
        assertEquals("Custom Stamp", fetched!!.name)
        assertEquals(1.5f, fetched.lineSpacingMultiplier, 1e-5f)

        assertTrue(presetRepository.setDefaultPreset(savedId, updatedAt = 3_000L).isSuccess)
        assertEquals(savedId, presetRepository.getDefaultPreset()?.presetId)

        assertTrue(presetRepository.deletePreset(savedId, nowMillis = 4_000L).isSuccess)
        assertNull(presetRepository.getPresetById(savedId))
    }

    @Test
    fun `habit repository updates in-place preserving rule_id and created_at`() = runTest {
        val initial = WatermarkHabitRule(
            positionBucket = "R4_C4",
            aspectRatioBucket = AspectRatioBucket.WIDE_BANNER,
            featureType = HabitFeatureType.TEXT,
            normCenterX = 0.85f,
            normCenterY = 0.90f,
            normWidth = 0.20f,
            normHeight = 0.06f,
            confirmCount = 2,
            rejectCount = 0,
            lastTriggeredAt = 1_000L,
            createdAt = 1_000L,
        )
        val firstId = habitRepository.upsertRule(initial)

        val updated = initial.copy(
            ruleId = 0L,
            normCenterX = 0.86f,
            confirmCount = 3,
            rejectCount = 1,
            lastTriggeredAt = 2_000L,
            createdAt = 9_999L,
        )
        val secondId = habitRepository.upsertRule(updated)

        assertEquals(firstId, secondId)
        val all = habitRepository.getAllRules()
        assertEquals(1, all.size)
        assertEquals(firstId, all.first().ruleId)
        assertEquals(1_000L, all.first().createdAt)
        assertEquals(3, all.first().confirmCount)
        assertEquals(1, all.first().rejectCount)

        habitRepository.resetAllRules()
        assertTrue(habitRepository.getAllRules().isEmpty())
    }

    @Test
    fun `createJob rejects IDLE status and duplicate job_id aborts without wiping items`() = runTest {
        try {
            batchHistoryRepository.createJob(
                job = BatchJob(
                    jobId = "idle-job",
                    jobType = BatchJobType.ADD,
                    status = BatchJobStatus.IDLE,
                    totalCount = 0,
                    completedCount = 0,
                    failedCount = 0,
                    createdAt = 1_000L,
                ),
                items = emptyList(),
            )
            fail("Expected IllegalArgumentException for BatchJobStatus.IDLE")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        val job = BatchJob(
            jobId = "dup-job",
            jobType = BatchJobType.REMOVE,
            status = BatchJobStatus.QUEUED,
            totalCount = 1,
            completedCount = 0,
            failedCount = 0,
            createdAt = 1_000L,
        )
        val item = BatchJobItem(
            jobId = "dup-job",
            sourceUri = "content://media/1",
            displayName = "img_1.jpg",
            status = BatchItemStatus.WAITING,
            sequenceIndex = 0,
        )
        batchHistoryRepository.createJob(job, listOf(item))

        try {
            batchHistoryRepository.createJob(job, emptyList())
            fail("Expected SQLiteConstraintException on duplicate job_id")
        } catch (_: SQLiteConstraintException) {
            // Expected ABORT strategy
        }

        // Existing child items must remain intact
        assertEquals(1, database.batchJobDao().countItemsForJob("dup-job"))
    }

    @Test
    fun `finishJobAndPrune keeps at most MAX_HISTORY_RECORDS and cascades item deletion`() = runTest {
        val totalJobsToCreate = BatchConstants.MAX_HISTORY_RECORDS + 3
        for (i in 1..totalJobsToCreate) {
            val jobId = "job-$i"
            batchHistoryRepository.createJob(
                job = BatchJob(
                    jobId = jobId,
                    jobType = BatchJobType.ADD,
                    status = BatchJobStatus.RUNNING,
                    totalCount = 1,
                    completedCount = 0,
                    failedCount = 0,
                    createdAt = i * 1_000L,
                ),
                items = listOf(
                    BatchJobItem(
                        jobId = jobId,
                        sourceUri = "content://media/$i",
                        displayName = "img_$i.jpg",
                        status = BatchItemStatus.PROCESSING,
                        sequenceIndex = 0,
                    ),
                ),
            )
            batchHistoryRepository.finishJobAndPrune(
                jobId = jobId,
                terminalStatus = BatchJobStatus.COMPLETED_ALL,
                completedCount = 1,
                failedCount = 0,
                finishedAt = i * 1_000L + 500L,
            )
        }

        val retained = batchHistoryRepository.observeRecentFinishedJobs(limit = 50).first()
        assertEquals(BatchConstants.MAX_HISTORY_RECORDS, retained.size)
        assertEquals("job-$totalJobsToCreate", retained.first().jobId)

        assertNull(batchHistoryRepository.getJobById("job-1"))
        assertEquals(0, database.batchJobDao().countItemsForJob("job-1"))
    }

    @Test
    fun `clearFinishedHistory removes finished jobs but preserves active job`() = runTest {
        batchHistoryRepository.createJob(
            job = BatchJob(
                jobId = "finished-1",
                jobType = BatchJobType.REMOVE,
                status = BatchJobStatus.COMPLETED_ALL,
                totalCount = 1,
                completedCount = 1,
                failedCount = 0,
                createdAt = 1_000L,
                finishedAt = 2_000L,
            ),
            items = emptyList(),
        )
        batchHistoryRepository.createJob(
            job = BatchJob(
                jobId = "active-1",
                jobType = BatchJobType.ADD,
                status = BatchJobStatus.RUNNING,
                totalCount = 5,
                completedCount = 2,
                failedCount = 0,
                createdAt = 3_000L,
            ),
            items = emptyList(),
        )

        val deleted = batchHistoryRepository.clearFinishedHistory()
        assertEquals(1, deleted)
        assertNull(batchHistoryRepository.getJobById("finished-1"))
        assertEquals("active-1", batchHistoryRepository.observeActiveJob().first()?.jobId)
    }

    @Test
    fun `recoverInterruptedJobs only transitions targeted pre-startup zombie jobs and items`() = runTest {
        val zombieJobId = "zombie-1"
        val postStartupJobId = "post-startup-1"

        batchHistoryRepository.createJob(
            job = BatchJob(
                jobId = zombieJobId,
                jobType = BatchJobType.REMOVE,
                status = BatchJobStatus.RUNNING,
                totalCount = 3,
                completedCount = 1,
                failedCount = 0,
                createdAt = 1_000L,
            ),
            items = listOf(
                BatchJobItem(
                    jobId = zombieJobId,
                    sourceUri = "content://media/1",
                    outputUri = "content://media/out/1",
                    displayName = "1.jpg",
                    status = BatchItemStatus.COMPLETED,
                    sequenceIndex = 0,
                ),
                BatchJobItem(
                    jobId = zombieJobId,
                    sourceUri = "content://media/2",
                    displayName = "2.jpg",
                    status = BatchItemStatus.PROCESSING,
                    sequenceIndex = 1,
                ),
                BatchJobItem(
                    jobId = zombieJobId,
                    sourceUri = "content://media/3",
                    displayName = "3.jpg",
                    status = BatchItemStatus.WAITING,
                    sequenceIndex = 2,
                ),
            ),
        )

        batchHistoryRepository.createJob(
            job = BatchJob(
                jobId = postStartupJobId,
                jobType = BatchJobType.ADD,
                status = BatchJobStatus.QUEUED,
                totalCount = 1,
                completedCount = 0,
                failedCount = 0,
                createdAt = 10_000L,
            ),
            items = emptyList(),
        )

        val residualsBeforeStartup = batchHistoryRepository.getResidualUnfinishedJobs(createdBeforeMillis = 5_000L)
        assertEquals(listOf(zombieJobId), residualsBeforeStartup.map { it.jobId })

        val recoveredCount = batchHistoryRepository.recoverInterruptedJobs(
            jobIds = residualsBeforeStartup.map { it.jobId },
            nowMillis = 5_000L,
        )
        assertEquals(1, recoveredCount)

        val recoveredJob = batchHistoryRepository.getJobById(zombieJobId)!!
        assertEquals(BatchJobStatus.INTERRUPTED, recoveredJob.status)
        assertEquals(5_000L, recoveredJob.finishedAt)

        val items = batchHistoryRepository.getJobItems(zombieJobId)
        assertEquals(BatchItemStatus.COMPLETED, items[0].status)
        assertEquals(BatchItemStatus.INTERRUPTED, items[1].status)
        assertEquals(BatchItemStatus.INTERRUPTED, items[2].status)

        // Post-startup job must remain untouched
        assertEquals(BatchJobStatus.QUEUED, batchHistoryRepository.getJobById(postStartupJobId)?.status)
    }
}
