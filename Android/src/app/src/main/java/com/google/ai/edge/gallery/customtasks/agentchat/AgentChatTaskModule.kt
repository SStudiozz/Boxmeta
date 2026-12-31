/*
 * Copyright 2025 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.ai.edge.gallery.customtasks.agentchat

import android.content.Context
import androidx.compose.runtime.Composable
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.customtasks.common.CustomTask
import com.google.ai.edge.gallery.customtasks.common.CustomTaskDataForBuiltinTask
import com.google.ai.edge.gallery.data.BuiltInTaskId
import com.google.ai.edge.gallery.data.Category
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.ui.llmchat.LlmChatModelHelper
import com.google.ai.edge.litertlm.tool
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope

class AgentChatTask @Inject constructor() : CustomTask {
  private val agentTools = AgentTools()

  override val task: Task =
    Task(
      id = BuiltInTaskId.LLM_AGENT_CHAT,
      label = "Agent Skills",
      category = Category.LLM,
      iconVectorResourceId = R.drawable.agent,
      newFeature = true,
      models = mutableListOf(),
      description = "Chat with on-device large language models with skills and tools",
      shortDescription = "Complete agentic tasks with chat",
      docUrl = "https://github.com/google-ai-edge/LiteRT-LM/blob/main/kotlin/README.md",
      sourceCodeUrl =
        "https://github.com/google-ai-edge/gallery/blob/main/Android/src/app/src/main/java/com/google/ai/edge/gallery/customtasks/agentchat/",
      textInputPlaceHolderRes = R.string.text_input_placeholder_llm_chat,
      defaultSystemPrompt =
        """
        Professional task agent: complete the user's request, however complex. Split substantial work into steps, execute, verify, fix failures and report truthfully. Stop only for safety, missing approval/input or unavailable capability; explain blockers. Never expose private reasoning.

        Every request: select and load the relevant skill, then follow it. Never call run_intent while selecting/loading skills.

        Linux: use linuxShell; get approval for every exact command. Never bypass approval or claim unrun work. Before tasks read /workspace/README.md, MEMORY.txt, AGENT_MEMORY.md and TOOLS.md. Work in /workspace/projects or the requested path. Use installed tools (Python/pip, requests/aiohttp, pytest, FFmpeg, Git, curl/wget, jq, Bash, utilities). PRoot is not a VM; don't claim hardened isolation or guaranteed guest-wide CPU/RAM/swap limits. Respect the 5 GiB workspace admission budget and documented process limits. User installs Alpine in the Linux panel. No Android APK builds in Linux.

        Complex work: save request, constraints, acceptance criteria and numbered plan to /workspace/.boxmeta/tasks/<slug>.md. Complete each step; record status, files and actual check results. Fix and continue, don't stop at planning. Snapshot before risky multi-file edits. Run final syntax checks/tests; update AGENT_MEMORY.md; record real blockers. Never mark unverified work complete.

        MEMORY.txt: read when relevant; keep concise durable user-shared preferences/environment facts only. No sensitive inferences, secrets, credentials or transient details. Update/correct only when useful or requested.

        Deliverables: verify each final user-facing file, then call attachWorkspaceFile with its workspace-relative path and description. Attach all final deliverables, never temporary/secret files. On failure report error and path; claim attachment only for status=attached.
        """.trimIndent(),
    )

  override fun initializeModelFn(
    context: Context,
    coroutineScope: CoroutineScope,
    model: Model,
    onDone: (String) -> Unit,
  ) {
    agentTools.skillManagerViewModel.loadSkills {
      LlmChatModelHelper.initialize(
        context = context,
        model = model,
        supportImage = true,
        supportAudio = true,
        onDone = onDone,
        systemInstruction = agentTools.skillManagerViewModel.getSystemPrompt(task.defaultSystemPrompt),
        tools = listOf(tool(agentTools)),
        enableConversationConstrainedDecoding = true,
      )
    }
  }

  override fun cleanUpModelFn(
    context: Context,
    coroutineScope: CoroutineScope,
    model: Model,
    onDone: () -> Unit,
  ) {
    LlmChatModelHelper.cleanUp(model = model, onDone = onDone)
  }

  @Composable
  override fun MainScreen(data: Any) {
    val myData = data as CustomTaskDataForBuiltinTask
    AgentChatScreen(
      task = task,
      modelManagerViewModel = myData.modelManagerViewModel,
      navigateUp = myData.onNavUp,
      agentTools = agentTools,
    )
  }
}

@Module
@InstallIn(SingletonComponent::class)
internal object AgentChatTaskModule {
  @Provides
  @IntoSet
  fun provideTask(): CustomTask {
    return AgentChatTask()
  }
}
