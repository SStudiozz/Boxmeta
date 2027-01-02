package com.google.ai.edge.gallery.ui.videogen

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.runtime.Composable
import com.google.ai.edge.gallery.customtasks.common.CustomTask
import com.google.ai.edge.gallery.customtasks.common.CustomTaskData
import com.google.ai.edge.gallery.data.Category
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
    models = mutableListOf(),
    newFeature = true,
  )

  override fun initializeModelFn(
    context: Context,
    coroutineScope: CoroutineScope,
    model: com.google.ai.edge.gallery.data.Model,
    onDone: (String) -> Unit,
  ) {
    onDone("")
  }

  override fun cleanUpModelFn(
    context: Context,
    coroutineScope: CoroutineScope,
    model: com.google.ai.edge.gallery.data.Model,
    onDone: () -> Unit,
  ) {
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
