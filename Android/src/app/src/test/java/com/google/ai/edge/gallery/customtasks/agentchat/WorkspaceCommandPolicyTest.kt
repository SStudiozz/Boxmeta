package com.google.ai.edge.gallery.customtasks.agentchat

import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceCommandPolicyTest {
  @Test
  fun acceptsSimpleWorkspaceCleanupCommands() {
    assertTrue(isAllowedWorkspaceCleanupCommand("rm build"))
    assertTrue(isAllowedWorkspaceCleanupCommand("rm -rf projects/old-build"))
    assertTrue(isAllowedWorkspaceCleanupCommand("rm -f /workspace/tmp/output.log"))
    assertTrue(isAllowedWorkspaceCleanupCommand("rm -r -- notes/archive"))
  }

  @Test
  fun rejectsCommandsThatCouldExecuteOtherShellOperations() {
    assertFalse(isAllowedWorkspaceCleanupCommand("rm -rf build; touch marker"))
    assertFalse(isAllowedWorkspaceCleanupCommand("rm -rf build && echo done"))
    assertFalse(isAllowedWorkspaceCleanupCommand("rm -rf \$(whoami)"))
    assertFalse(isAllowedWorkspaceCleanupCommand("cat README.md"))
    assertFalse(isAllowedWorkspaceCleanupCommand("rm -rf *.tmp"))
    assertFalse(isAllowedWorkspaceCleanupCommand("rm -rf " + 96.toChar() + "id" + 96.toChar()))
  }

  @Test
  fun rejectsPathsOutsideWorkspaceAndTraversal() {
    assertFalse(isAllowedWorkspaceCleanupCommand("rm -rf /"))
    assertFalse(isAllowedWorkspaceCleanupCommand("rm -rf /etc/passwd"))
    assertFalse(isAllowedWorkspaceCleanupCommand("rm -rf /workspace-safe/file"))
    assertFalse(isAllowedWorkspaceCleanupCommand("rm -rf /workspace/../outside"))
    assertFalse(isAllowedWorkspaceCleanupCommand("rm -rf ../outside"))
    assertFalse(isAllowedWorkspaceCleanupCommand("rm -rf ."))
    assertFalse(isAllowedWorkspaceCleanupCommand("rm"))
  }

  @Test
  fun rejectsSymlinkComponentsThatPointOutsideWorkspace() {
    val temp = Files.createTempDirectory("boxmeta-cleanup-policy")
    val root = Files.createDirectory(temp.resolve("workspace"))
    val outside = Files.createDirectory(temp.resolve("outside"))
    try {
      Files.createSymbolicLink(root.resolve("link"), outside)
      assertFalse(isSafeWorkspaceCleanupTarget(root, "link/victim.txt"))
      assertTrue(isSafeWorkspaceCleanupTarget(root, "build/output.bin"))
    } finally {
      Files.deleteIfExists(root.resolve("link"))
      Files.deleteIfExists(root)
      Files.deleteIfExists(outside)
      Files.deleteIfExists(temp)
    }
  }
}
