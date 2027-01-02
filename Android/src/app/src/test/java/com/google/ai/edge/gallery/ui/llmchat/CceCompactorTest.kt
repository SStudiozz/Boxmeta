package com.google.ai.edge.gallery.ui.llmchat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CceCompactorTest {
  @Test
  fun skipsCompactionWhenConservativeByteBoundFits() {
    assertTrue(
      canSkipCompaction(
        historyUtf8Bytes = 900,
        queryUtf8Bytes = 120,
        messageCount = 3,
        budget = 4096,
      )
    )
  }

  @Test
  fun doesNotSkipWhenInputMayExceedBudget() {
    assertFalse(
      canSkipCompaction(
        historyUtf8Bytes = 4000,
        queryUtf8Bytes = 200,
        messageCount = 3,
        budget = 4096,
      )
    )
  }

  @Test
  fun rejectsInvalidMeasurements() {
    assertFalse(canSkipCompaction(-1, 10, 1, 4096))
    assertFalse(canSkipCompaction(10, 10, -1, 4096))
    assertFalse(canSkipCompaction(10, 10, 1, 127))
  }
}
