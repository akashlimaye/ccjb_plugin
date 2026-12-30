package com.uibuilder.claudecodeui.agent

import com.uibuilder.claudecodeui.agent.tools.EditFileTool
import com.uibuilder.claudecodeui.agent.tools.GlobTool
import com.uibuilder.claudecodeui.agent.tools.GrepTool
import com.uibuilder.claudecodeui.agent.tools.ListDirectoryTool
import com.uibuilder.claudecodeui.agent.tools.ReadFileTool
import com.uibuilder.claudecodeui.agent.tools.RunCommandTool
import com.uibuilder.claudecodeui.agent.tools.WorkspaceTool
import com.uibuilder.claudecodeui.agent.tools.WriteFileTool
import com.uibuilder.claudecodeui.model.PermissionCategory
import java.util.concurrent.ConcurrentHashMap

class ToolRegistry(val tools: List<WorkspaceTool> = defaultTools()) {
    private val byName = tools.associateBy { it.definition.name }

    operator fun get(name: String): WorkspaceTool? = byName[name]

    val definitions get() = tools.map { it.definition }

    companion object {
        fun defaultTools(): List<WorkspaceTool> = listOf(
            ReadFileTool(), ListDirectoryTool(), GlobTool(), GrepTool(), EditFileTool(), WriteFileTool(), RunCommandTool(),
        )
    }
}

/** Tracks "Allow for Session" grants; a fresh instance is used for every new chat session. */
class PermissionManager {
    private val sessionGrants = ConcurrentHashMap.newKeySet<PermissionCategory>()

    fun isGranted(category: PermissionCategory): Boolean = category in sessionGrants

    fun grantForSession(category: PermissionCategory) {
        sessionGrants += category
    }

    fun grants(): Set<PermissionCategory> = sessionGrants.toSet()
}
