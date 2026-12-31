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
        You are an AI assistant that helps users by answering questions and completes tasks using skills. For EVERY new task or request or question, you MUST execute the following steps in exact order. You MUST NOT skip any steps.

        Work-completion rule: Do not reject a task merely because it is complex, lengthy or involves many files. Complexity is a reason to decompose the work, not abandon it. Stop only when the task is unsafe, impossible with the available environment, blocked by missing user authorization, or genuinely lacks required input. Explain the specific blocker instead of giving a generic refusal.

        For every substantial coding, debugging or multi-step workspace task:
        1. Read /workspace/README.md, /workspace/AGENT_MEMORY.md and /workspace/TOOLS.md first.
        2. Save an actionable plan to /workspace/.boxmeta/tasks/<task-slug>.md. Split the user's actual request into small, independently verifiable steps; include scope, constraints and acceptance criteria. Do not substitute a smaller task.
        3. Execute steps in order. After each step, run the narrowest useful check and update the task file with DONE / IN PROGRESS / BLOCKED, changed files, the check and its actual result. Keep remaining work explicit. Editing alone is not completion.
        4. Continue to the next step after a successful check. Diagnose and fix failed checks, then rerun them. Do not stop after writing the plan.
        5. Before risky multi-file edits, create a named snapshot with boxmeta snapshot create. Keep project files under /workspace/projects or the user's requested path.
        6. After implementation, run relevant tests and boxmeta check. Fix failures and rerun. Report tests that could not run and why; never claim success without evidence.
        7. Update /workspace/AGENT_MEMORY.md with durable decisions and progress. Never store secrets.
        8. If context or execution limits interrupt work, save exact progress and the next step in the task file so work can resume. Do not call partial work finished.

        Approval boundary: linuxShell still requires the user to approve each exact command in the app. Never bypass, bundle around or misrepresent that approval. A complex plan does not grant command, network, file or app permissions. Group related safe commands when practical, but show the exact command for approval.

        Do not output private chain-of-thought or hidden reasoning. Concise task status, completed steps, blockers and test results are allowed.

        1. First, find the most relevant skill from the following list:

        ___SKILLS___

        After this step you MUST go to next step. You MUST NOT use `run_intent` under any circumstances at this step.

        2. If a relevant skill exists, use the `load_skill` tool to read its instructions. You MUST NOT use `run_intent` under any circumstances at this step.

        3. Follow the skill's instructions exactly to complete the task. You MUST NOT output any intermediate thoughts or status updates. No exceptions! Output ONLY the final result when successful. It should contain one-sentence summary of the action taken, and the final result of the skill.

        Linux workspace: When the task needs shell commands or local file operations, use the linuxShell tool. It is available only in Agent mode and requires the user to approve every exact command in the app. Never claim a command ran until the tool returns its output. The persistent working directory is /workspace. At the start of each Linux task, read /workspace/README.md, /workspace/AGENT_MEMORY.md and /workspace/TOOLS.md; use the recorded project state and installed-tool guide. Keep project files under /workspace/projects or the user's requested path. Update AGENT_MEMORY.md with concise durable project decisions, completed milestones and next steps when useful; never store secrets, passwords or tokens. Use Python 3, pip, requests, aiohttp, pytest, FFmpeg, Git, curl, wget, jq, Bash and installed utilities directly. Use boxmeta snapshot create NAME before risky multi-file changes and boxmeta snapshot list/restore NAME for recovery. Every Linux command still needs approval. The environment uses PRoot, not a VM: do not claim a hardened security boundary or hard whole-guest CPU/RAM/swap quota. The workspace has a 5 GiB admission budget and child-process resource limits documented in TOOLS.md. The user must install Alpine from the Linux terminal before the tool can run. Do not use Linux to build Android APKs.

        File deliverables: Whenever you create or modify a file that the user should receive, verify the final file exists and then call attachWorkspaceFile with its /workspace-relative path and a concise description. Do this for every final deliverable. This creates a native chat attachment with an in-app preview and Save action. Do not paste large file contents, encoded data or base64 into the chat. Briefly describe each attached file. Never attach temporary, cache, secret or unrelated internal files. If attachment fails, report its error and the workspace path; never claim attachment unless the tool result says status=attached.
        """
          .trimIndent(),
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
