package com.google.ai.edge.gallery.customtasks.agentchat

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
}
