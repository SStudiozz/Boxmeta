package com.google.ai.edge.gallery.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MobileMoEEngineTest {
    @Test
    fun mapsNativeGenerationStatuses() {
        assertEquals(MobileMoEGenerationOutcome.COMPLETED, mobileMoEOutcomeForStatus(0))
        assertEquals(MobileMoEGenerationOutcome.STOPPED, mobileMoEOutcomeForStatus(1))
        assertEquals(MobileMoEGenerationOutcome.TOKEN_LIMIT_REACHED, mobileMoEOutcomeForStatus(2))
    }

    @Test
    fun rejectsUnknownNativeGenerationStatuses() {
        assertThrows(IllegalStateException::class.java) {
            mobileMoEOutcomeForStatus(3)
        }
        assertThrows(IllegalStateException::class.java) {
            mobileMoEOutcomeForStatus(-1)
        }
    }
}
