package com.google.ai.edge.gallery.ui.videogen

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VideoPromptDirectorTest {
  @Test
  fun createsOrderedTwoSecondSegmentsAndShortFinalSegment() = runBlocking {
    val plan = VideoPromptDirector().createPlan("A cyclist rides through a city as rain begins.", 5) {
      """{"scenes":["A cyclist rides along a quiet city street.","Rain begins as the cyclist continues past storefronts.","The cyclist reaches a covered bridge in the rain."]}"""
    }
    assertEquals(3, plan.scenes.size)
    assertEquals(listOf(2, 2, 1), plan.scenes.map { it.durationSeconds })
    assertEquals(listOf(0, 1, 2), plan.scenes.map { it.index })
    assertEquals(5, plan.generatedDurationSeconds)
  }

  @Test
  fun splitsLongPlansIntoSmallLocalModelCalls() = runBlocking {
    var calls = 0
    var secondCallContainsPreviousScene = false
    val plan = VideoPromptDirector(scenesPerPlanningCall = 2).createPlan(
      "A train crosses a valley, enters a tunnel, and emerges beside a lake.",
      10,
    ) { instruction ->
      calls++
      if (calls == 2) secondCallContainsPreviousScene =
        instruction.contains("Scene 2: The train enters a mountain tunnel.")
      when (calls) {
        1 -> """{"scenes":["A train approaches a green mountain valley.","The train enters a mountain tunnel."]}"""
        2 -> """{"scenes":["The train emerges beside a blue lake.","The train follows the lakeside railway."]}"""
        else -> """{"scenes":["The train disappears into the distant hills."]}"""
      }
    }
    assertEquals(3, calls)
    assertEquals(5, plan.scenes.size)
    assertEquals(true, secondCallContainsPreviousScene)
    assertEquals(10, plan.generatedDurationSeconds)
  }

  @Test
  fun rejectsWrongSceneCount() = runBlocking {
    assertThrows(IllegalArgumentException::class.java) {
      runBlocking {
        VideoPromptDirector().createPlan("A train crosses a valley.", 6) {
          """{"scenes":["A train enters a valley."]}"""
        }
      }
    }
  }

  @Test
  fun rejectsOverlongScenePrompt() = runBlocking {
    assertThrows(IllegalArgumentException::class.java) {
      runBlocking {
        VideoPromptDirector(maxPromptWords = 8).createPlan("A person walks through a forest.", 2) {
          """{"scenes":["A very long prompt that clearly exceeds the allowed eight word limit for this scene."]}"""
        }
      }
    }
  }
}
