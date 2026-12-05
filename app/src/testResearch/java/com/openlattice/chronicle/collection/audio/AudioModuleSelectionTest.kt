package com.openlattice.chronicle.collection.audio

import com.openlattice.chronicle.collection.AndroidCollectionSource
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioModuleSelectionTest {
    @Test
    fun audioContentRemainsCollectableWhenAudioActivityIsOff() {
        val modules = audioModulesToCapture { module -> module == AndroidCollectionSource.AUDIO_CONTENT }

        assertEquals(setOf(AndroidCollectionSource.AUDIO_CONTENT), modules)
    }

    @Test
    fun independentlyAcceptedAudioModulesAreSelectedExactly() {
        val accepted = setOf(AndroidCollectionSource.AUDIO_ACTIVITY, AndroidCollectionSource.AUDIO_CONTENT)

        assertEquals(accepted, audioModulesToCapture(accepted::contains))
        assertEquals(emptySet<AndroidCollectionSource>(), audioModulesToCapture { false })
    }
}
