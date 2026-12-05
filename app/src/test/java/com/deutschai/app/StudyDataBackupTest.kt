package com.deutschai.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StudyDataBackupTest {
    @Test
    fun emptyFreshInstallSnapshotHasNoStoredLearningEntries() {
        val emptyPayload = StudyDataBackupPayload(
            createdAt = "2000-01-01T00:00:00Z",
            preferences = studyBackupPreferenceNames.associateWith { emptyMap() }
        )

        assertEquals(0, emptyPayload.storedValueCount)
    }

    @Test
    fun populatedSnapshotReportsLearningEntries() {
        val populated = StudyDataBackupPayload(
            createdAt = "2000-01-01T00:00:00Z",
            preferences = studyBackupPreferenceNames.associateWith { name ->
                if (name == "deutschai_progress") mapOf("completed_lessons" to 3) else emptyMap()
            }
        )

        assertEquals(1, populated.storedValueCount)
    }

    @Test
    fun cloudBackupChunkingPreservesAllBytesAndUsesBoundedChunks() {
        val source = ByteArray(11) { it.toByte() }

        val chunks = splitCloudBackupPayload(source, chunkSize = 4)

        assertEquals(3, chunks.size)
        assertArrayEquals(source, chunks.flatMap { it.toList() }.toByteArray())
        assertTrue(chunks.all { it.size <= 4 })
        assertEquals(3, chunks.last().size)
    }

    @Test
    fun cloudBackupChunkingHandlesEmptyPayloadAndRejectsInvalidChunkSize() {
        assertTrue(splitCloudBackupPayload(byteArrayOf(), chunkSize = 4).isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            splitCloudBackupPayload(byteArrayOf(1), chunkSize = 0)
        }
    }

    @Test
    fun cloudBackupSha256IsStableAndProducesHexDigest() {
        val first = cloudBackupSha256("learning".toByteArray())
        val second = cloudBackupSha256("learning".toByteArray())

        assertEquals(first, second)
        assertEquals(64, first.length)
        assertTrue(first.matches(Regex("[a-f0-9]{64}")))
    }

    @Test
    fun backupMetadataOnlyAcceptsThisAppAndCurrentSchema() {
        assertTrue(isSupportedStudyBackupMetadata("com.deutschai.app", 1))
        assertFalse(isSupportedStudyBackupMetadata("another.app", 1))
        assertFalse(isSupportedStudyBackupMetadata("com.deutschai.app", 2))
        assertFalse(isSupportedStudyBackupMetadata("", 1))
    }

    @Test
    fun backupRequiresEveryKnownLearningStoreAndRejectsOtherPreferences() {
        assertTrue(hasCompleteStudyBackupPreferenceSet(studyBackupPreferenceNames))
        assertFalse(hasCompleteStudyBackupPreferenceSet(studyBackupPreferenceNames - "deutschai_course_results"))
        assertFalse(hasCompleteStudyBackupPreferenceSet(studyBackupPreferenceNames + "deutschai_onboarding"))
        assertFalse(hasCompleteStudyBackupPreferenceSet(studyBackupPreferenceNames + "deutschai_migration"))
    }

    @Test
    fun backupContainsTheExpectedLearningStoresWithoutOnboardingOrMigrationState() {
        assertTrue("deutschai_progress" in studyBackupPreferenceNames)
        assertTrue("deutschai_course_results" in studyBackupPreferenceNames)
        assertTrue("deutschai_placement_assessment" in studyBackupPreferenceNames)
        assertTrue("deutschai_long_term_memory" in studyBackupPreferenceNames)
        assertTrue("deutschai_personal_vocabulary_v1" in studyBackupPreferenceNames)
        assertTrue("deutschai_smart_phrase_review" in studyBackupPreferenceNames)
        assertFalse("deutschai_onboarding" in studyBackupPreferenceNames)
        assertFalse("deutschai_migration" in studyBackupPreferenceNames)
    }
}
