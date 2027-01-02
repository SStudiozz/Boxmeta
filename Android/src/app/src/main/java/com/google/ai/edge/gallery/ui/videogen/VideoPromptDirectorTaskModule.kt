package com.google.ai.edge.gallery.ui.videogen

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.runtime.Composable
import com.google.ai.edge.gallery.customtasks.common.CustomTask
import com.google.ai.edge.gallery.customtasks.common.CustomTaskData
import com.google.ai.edge.gallery.data.Category
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.Task
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope

class VideoPromptDirectorTask @Inject constructor() : CustomTask {
  override val task = Task(
    id = "video_prompt_director",
    label = "Video Prompt Director",
    category = Category.EXPERIMENTAL,
    icon = Icons.Outlined.AutoAwesome,
    description = "Plan longer video ideas as short, ordered prompts using an on-device text model.",
    shortDescription = "Local video scene planning",
    models = mutableListOf(
      Model(
        name = "Video Prompt Director Entry",
        displayName = "Open Video Prompt Director",
        info = "No model download is needed here. The director uses a separately installed local text model.",
        downloadFileName = "video-prompt-director.stub",
        localModelFilePathOverride = "/dev/null",
        bestForTaskIds = listOf("video_prompt_director"),
        showBenchmarkButton = false,
        showRunAgainButton = false,
      ),
    ),
    newFeature = true,
    experimental = true,
  )

  override fun initializeModelFn(
    context: Context,
    coroutineScope: CoroutineScope,
    model: Model,
    onDone: (String) -> Unit,
  ) {
    model.instance = Unit
    onDone("")
  }

  override fun cleanUpModelFn(
    context: Context,
    coroutineScope: CoroutineScope,
    model: com.google.ai.edge.gallery.data.Model,
    onDone: () -> Unit,
  ) {
    model.instance = null
    onDone()
  }

  @Composable
  override fun MainScreen(data: Any) {
    val taskData = data as CustomTaskData
    VideoPromptDirectorScreen(modelManagerViewModel = taskData.modelManagerViewModel)
  }
}

@Module
@InstallIn(SingletonComponent::class)
internal object VideoPromptDirectorTaskModule {
  @Provides
  @IntoSet
  fun provideTask(): CustomTask = VideoPromptDirectorTask()
}
