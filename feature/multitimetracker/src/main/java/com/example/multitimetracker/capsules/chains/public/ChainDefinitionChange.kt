package com.example.multitimetracker.capsules.chains.public

import com.example.multitimetracker.model.TaskChainStep

sealed interface ChainDefinitionChange {
    data class Create(val name: String, val steps: List<TaskChainStep>) : ChainDefinitionChange
    data class Update(val id: Long, val name: String, val steps: List<TaskChainStep>) : ChainDefinitionChange
    data class Delete(val id: Long) : ChainDefinitionChange
    data class Restore(val id: Long) : ChainDefinitionChange
    data class Purge(val id: Long) : ChainDefinitionChange
    data object PurgeDeleted : ChainDefinitionChange
}
