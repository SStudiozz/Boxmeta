package com.google.ai.edge.gallery.ui.videogen

import com.google.gson.JsonParser

/** Turns a long video brief into short, ordered prompts for Drishya Tiny. */
data class VideoScenePrompt(val index: Int, val prompt: String, val durationSeconds: Int = 2)

data class VideoPromptPlan(
  val originalPrompt: String,
  val scenes: List<VideoScenePrompt>,
  val requestedDurationSeconds: Int,
) {
  val generatedDurationSeconds: Int get() = scenes.sumOf { it.durationSeconds }
}

/** The injected planner must use an installed local LLM and return JSON scene prompts. */
class VideoPromptDirector(
  private val maxPromptWords: Int = 32,
  private val segmentDurationSeconds: Int = 2,
  private val scenesPerPlanningCall: Int = 4,
) {
  init {
    require(maxPromptWords in 8..70)
    require(segmentDurationSeconds > 0)
    require(scenesPerPlanningCall in 1..8)
  }

  suspend fun createPlan(
    brief: String,
    durationSeconds: Int,
    localPlanner: suspend (String) -> String,
  ): VideoPromptPlan {
    val cleanBrief = brief.trim()
    require(cleanBrief.isNotEmpty()) { "Enter a video description first." }
    require(durationSeconds in 2..120) { "Duration must be between 2 and 120 seconds." }

    val sceneCount = (durationSeconds + segmentDurationSeconds - 1) / segmentDurationSeconds
    val prompts = mutableListOf<String>()
    while (prompts.size < sceneCount) {
      val batchCount = minOf(scenesPerPlanningCall, sceneCount - prompts.size)
      val instruction = buildPlannerInstruction(
        brief = cleanBrief,
        duration = durationSeconds,
        sceneCount = sceneCount,
        firstSceneIndex = prompts.size,
        batchCount = batchCount,
        previousPrompts = prompts.takeLast(3),
      )
      val response = localPlanner(instruction)
      prompts += parseScenePrompts(response, batchCount)
    }

    return VideoPromptPlan(
      originalPrompt = cleanBrief,
      scenes = prompts.mapIndexed { index, prompt ->
        VideoScenePrompt(
          index = index,
          prompt = prompt,
          durationSeconds = minOf(
            segmentDurationSeconds,
            durationSeconds - index * segmentDurationSeconds,
          ),
        )
      },
      requestedDurationSeconds = durationSeconds,
    )
  }

  private fun buildPlannerInstruction(
    brief: String,
    duration: Int,
    sceneCount: Int,
    firstSceneIndex: Int,
    batchCount: Int,
    previousPrompts: List<String>,
  ): String {
    val firstNumber = firstSceneIndex + 1
    val lastNumber = firstSceneIndex + batchCount
    val continuity = if (previousPrompts.isEmpty()) {
      "None. Establish the opening scene."
    } else {
      previousPrompts.mapIndexed { index, prompt ->
        "Scene ${firstSceneIndex - previousPrompts.size + index + 1}: $prompt"
      }.joinToString("\n")
    }
    return """
You are a video shot planner for a small local text-to-video model.
The full video has $sceneCount scenes of about $segmentDurationSeconds seconds each.
Create exactly $batchCount prompts for scenes $firstNumber through $lastNumber, in chronological order.
Each prompt must be at most $maxPromptWords words and describe visible content, movement, and camera behaviour.
Preserve the same subjects, appearance, location, lighting, time of day, and visual style throughout the full video.
Each new scene must advance the action naturally. Do not repeat previous actions or restart the story.
Previous scenes for continuity only:
$continuity
Avoid dialogue, abstract emotions, explanations, headings, numbering, and commentary.
Return ONLY valid JSON in this exact shape: {"scenes":["prompt 1","prompt 2"]}.
Do not include markdown fences.

FULL VIDEO BRIEF:
$brief

Requested total duration: $duration seconds.
""".trimIndent()
  }

  private fun parseScenePrompts(raw: String, expectedCount: Int): List<String> {
    val jsonStart = raw.indexOf('{')
    val jsonEnd = raw.lastIndexOf('}')
    require(jsonStart >= 0 && jsonEnd > jsonStart) {
      "The local planner did not return a JSON scene plan. Try again."
    }
    val root = try {
      JsonParser.parseString(raw.substring(jsonStart, jsonEnd + 1)).asJsonObject
    } catch (error: Exception) {
      throw IllegalArgumentException("The local planner returned invalid JSON.", error)
    }
    val scenes = root.getAsJsonArray("scenes")
      ?: throw IllegalArgumentException("The local planner response is missing the scenes array.")
    require(scenes.size() == expectedCount) {
      "The local planner returned ${scenes.size()} scenes; expected $expectedCount. Try again."
    }
    return scenes.mapIndexed { index, element ->
      require(element.isJsonPrimitive && element.asJsonPrimitive.isString) {
        "Scene ${index + 1} is not a text prompt."
      }
      val prompt = element.asString.trim().replace(Regex("\\s+"), " ")
      require(prompt.isNotEmpty()) { "Scene ${index + 1} is empty." }
      require(prompt.split(' ').size <= maxPromptWords) {
        "Scene ${index + 1} is too long. Each scene must be at most $maxPromptWords words."
      }
      prompt
    }
  }
}
