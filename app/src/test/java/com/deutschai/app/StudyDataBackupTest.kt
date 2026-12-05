package com.deutschai.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudyDataBackupTest {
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
