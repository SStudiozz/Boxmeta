package com.google.ai.edge.gallery.ui.common.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamingResponseBufferTest {
  @Test
  fun escapedNewlineSplitAcrossChunksIsConverted() {
    val buffer = StreamingResponseBuffer()
    assertEquals("first", buffer.append("first\\"))
    assertEquals("first\nsecond", buffer.append("nsecond", final = true))
  }

  @Test
  fun ordinaryChunksAppendWithoutReprocessingEarlierText() {
    val buffer = StreamingResponseBuffer()
    assertEquals("abc", buffer.append("abc"))
    assertEquals("abcdef", buffer.append("def", final = true))
  }

  @Test
  fun finalTrailingBackslashIsPreserved() {
    val buffer = StreamingResponseBuffer()
    assertEquals("tail", buffer.append("tail\\"))
    assertEquals("tail\\", buffer.append("", final = true))
  }
}
