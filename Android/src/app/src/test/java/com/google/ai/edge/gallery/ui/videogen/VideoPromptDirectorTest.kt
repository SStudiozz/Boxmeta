package com.google.ai.edge.gallery.ui.videogen

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VideoPromptDirectorTest {
  @Test
  fun createsOrderedTwoSecondSegmentsAndShortFinalSegment() = runBlocking {
    val director = VideoPromptDirector()
    val plan = director.createPlan("A cyclist rides through a city as rain begins.", 5) {
      """{"scenes":["A cyclist rides along a quiet city street.","Rain begins as the cyclist continues past storefronts.","The cyclist reaches a covered bridge in the rain."]}"""
    }

    assertEquals(3, plan.scenes.size)
    assertEquals(listOf(2, 2, 1), plan.scenes.map { it.durationSeconds })
    assertEquals(listOf(0, 1, 2), plan.scenes.map { it.index })
    assertEquals(5, plan.generatedDurationSeconds)
  }

  @Test
  fun rejectsWrongSceneCount() = runBlocking {
    val director = VideoPromptDirector()
    assertThrows(IllegalArgumentException::class.java) {
      runBlocking {
        director.createPlan("A train crosses a valley.", 6) {
          """{"scenes":["A train enters a valley."]}"""
        }
      }
    }
  }

  @Test
  fun rejectsOverlongScenePrompt() = runBlocking {
    val director = VideoPromptDirector(maxPromptWords = 8)
    assertThrows(IllegalArgumentException::class.java) {
      runBlocking {
        director.createPlan("A camera follows a person through a forest.", 2) {
          """{"scenes":["A very long prompt that clearly exceeds the allowed eight word limit for this scene."]}"""
        }
      }
    }
  }

  @Test
  fun rejectsEmptyBriefBeforeCallingPlanner() = runBlocking {
    val director = VideoPromptDirector()
    assertThrows(IllegalArgumentException::class.java) {
      runBlocking { director.createPlan("  ", 4) { error("Planner must not run") } }
    }
  }
}
