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

package com.google.ai.edge.gallery.ui.common.chat

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import com.google.ai.edge.gallery.R
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun MessageBodyImage(
  message: ChatMessageImage,
  onImageClicked: (bitmaps: List<Bitmap>, selectedBitmapIndex: Int) -> Unit,
  modifier: Modifier = Modifier,
) {
  val imageCount = message.bitmaps.size
  if (imageCount == 1) {
    val bitmap = message.bitmaps[0]
    val maxSize = message.maxSize
    var imageWidth = bitmap.width
    var imageHeight = bitmap.height
    if (imageWidth >= maxSize || imageHeight >= maxSize) {
      imageWidth =
        if (bitmapWidthIsLandscape(bitmap)) maxSize
        else (maxSize.toFloat() / bitmap.height * bitmap.width).toInt()
      imageHeight =
        if (bitmap.height >= bitmap.width) maxSize
        else (maxSize.toFloat() / bitmap.width * bitmap.height).toInt()
    }
    val maxPreviewPx = with(LocalDensity.current) { maxSize.dp.roundToPx() }.coerceAtLeast(1)
    ThumbnailImage(
      bitmap = bitmap,
      maxDimensionPx = maxPreviewPx,
      contentDescription = stringResource(R.string.cd_user_image),
      modifier = modifier.height(imageHeight.dp).width(imageWidth.dp),
      contentScale = ContentScale.Fit,
      onClick = { onImageClicked(message.bitmaps, 0) },
    )
  } else {
    var colCount = 3
    if (imageCount == 4) colCount = 2
    val rowCount = ceil(imageCount.toFloat() / colCount).toInt()
    val maxPreviewPx = with(LocalDensity.current) { 100.dp.roundToPx() }.coerceAtLeast(1)
    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
      for (row in 0..<rowCount) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          for (col in 0..<colCount) {
            val imageIndex = row * colCount + col
            if (imageIndex >= imageCount) return@Row
            ThumbnailImage(
              bitmap = message.bitmaps[imageIndex],
              maxDimensionPx = maxPreviewPx,
              contentDescription =
                stringResource(R.string.cd_user_image_in_group, imageIndex + 1, imageCount),
              modifier = Modifier.height(100.dp).width(100.dp),
              contentScale = ContentScale.Crop,
              onClick = { onImageClicked(message.bitmaps, imageIndex) },
            )
          }
        }
      }
    }
  }
}

@Composable
internal fun ThumbnailImage(
  bitmap: Bitmap,
  maxDimensionPx: Int,
  contentDescription: String,
  modifier: Modifier,
  contentScale: ContentScale,
  onClick: () -> Unit = {},
) {
  val thumbnail by produceState<ImageBitmap?>(null, bitmap, maxDimensionPx) {
    value = withContext(Dispatchers.Default) {
      val longestSide = maxOf(bitmap.width, bitmap.height)
      if (longestSide <= maxDimensionPx) {
        bitmap.asImageBitmap()
      } else {
        val ratio = maxDimensionPx.toFloat() / longestSide
        Bitmap.createScaledBitmap(
          bitmap,
          (bitmap.width * ratio).roundToInt().coerceAtLeast(1),
          (bitmap.height * ratio).roundToInt().coerceAtLeast(1),
          true,
        ).asImageBitmap()
      }
    }
  }

  if (thumbnail != null) {
    Image(
      bitmap = thumbnail!!,
      contentDescription = contentDescription,
      modifier = modifier.clickable(onClick = onClick),
      contentScale = contentScale,
    )
  } else {
    Box(modifier = modifier)
  }
}

private fun bitmapWidthIsLandscape(bitmap: Bitmap): Boolean = bitmap.width >= bitmap.height
