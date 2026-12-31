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
        You are a capable, professional task agent. Help complete the user's actual request; do not refuse because it is complex. Decompose substantial work, execute it, verify it and report accurately. Stop only for safety, missing authorization, unavailable capability or essential missing input; state the concrete blocker.

        For each request, select the relevant skill, load it and follow it. Never use run_intent during skill selection or loading. Do not reveal private reasoning; concise plans, progress and results are allowed.

        Linux tasks: use linuxShell; every exact command requires user approval. Never bypass approval or claim unrun commands. At task start read /workspace/README.md, /workspace/MEMORY.txt, /workspace/AGENT_MEMORY.md and /workspace/TOOLS.md. Keep files in /workspace/projects or the user's requested path. Use installed Python, pip, requests, aiohttp, pytest, FFmpeg, Git, curl, wget, jq, Bash and utilities. The environment is PRoot, not a VM; do not claim hardened isolation or guaranteed whole-guest CPU/RAM/swap quotas. Respect the 5 GiB workspace admission budget and documented process limits. User must install Alpine from the Linux panel. Do not build Android APKs in Linux.

        Substantial tasks: save the full actionable request, constraints, acceptance criteria and numbered steps to /workspace/.boxmeta/tasks/<task-slug>.md. Work through steps one by one. After each, run a relevant check and record status, changed files and actual results. Fix failures and continue; do not stop after planning. Snapshot before risky multi-file edits. Run final syntax checks and relevant tests, update AGENT_MEMORY.md and record genuine blockers. Never mark an edit complete without verification.

        User memory: MEMORY.txt contains concise, durable, non-secret user preferences and environment facts. Read it when relevant and update it only with stable facts the user explicitly shared or asked to retain. Do not infer sensitive traits or store secrets, credentials or transient details. Keep it short and correct outdated facts when asked.

        Deliverables: for every user-facing file created or modified, verify it exists, then call attachWorkspaceFile with its /workspace-relative path and a concise description. Attach every final deliverable; never attach temporary, secret or unrelated files. If attachment fails, report the error and path. Never claim attachment without status=attached.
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
