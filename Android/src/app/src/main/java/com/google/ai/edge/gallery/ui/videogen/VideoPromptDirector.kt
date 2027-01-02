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

/**
 * The localPlanner callback must invoke an installed local text model and return
 * JSON in the shape {"scenes":["short prompt", ...]}.
 */
class VideoPromptDirector(
  private val maxPromptWords: Int = 42,
  private val segmentDurationSeconds: Int = 2,
) {
  init {
    require(maxPromptWords in 8..70)
    require(segmentDurationSeconds > 0)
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
    val response = localPlanner(buildPlannerInstruction(cleanBrief, durationSeconds, sceneCount))
    val prompts = parseScenePrompts(response, sceneCount)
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

  private fun buildPlannerInstruction(brief: String, duration: Int, sceneCount: Int): String =
    """
You are a video shot planner for a small local text-to-video model.
Convert the complete brief into exactly $sceneCount chronological, visually concrete scene prompts.
Each scene represents $segmentDurationSeconds seconds, except the final scene may be shorter.
Each prompt must be at most $maxPromptWords words and describe visible content, movement, and camera behaviour.
Preserve the same subjects, appearance, location, lighting, time of day, and visual style across scenes.
Keep the story chronological. Give each scene a distinct next action; do not repeat earlier actions.
Scene 1 establishes the opening. Later scenes continue the same moment and setting.
Avoid dialogue, abstract emotions, explanations, headings, numbering, and commentary.
Return ONLY valid JSON in this exact shape: {"scenes":["prompt 1","prompt 2"]}.
Do not include markdown fences.

FULL VIDEO BRIEF:
$brief

Requested total duration: $duration seconds.
""".trimIndent()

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
      "The local planner returned \${scenes.size()} scenes; expected $expectedCount. Try again."
    }
    return scenes.mapIndexed { index, element ->
      require(element.isJsonPrimitive && element.asJsonPrimitive.isString) {
        "Scene \${index + 1} is not a text prompt."
      }
      val prompt = element.asString.trim().replace(Regex("\\s+"), " ")
      require(prompt.isNotEmpty()) { "Scene \${index + 1} is empty." }
      require(prompt.split(' ').size <= maxPromptWords) {
        "Scene \${index + 1} is too long. Each scene must be at most $maxPromptWords words."
      }
      prompt
    }
  }
}
