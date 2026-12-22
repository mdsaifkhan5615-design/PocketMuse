package com.pocketmuse.agent

import android.app.Application
import com.pocketmuse.agent.core.AgentEngine
import com.pocketmuse.agent.core.TaskScheduler
import com.pocketmuse.agent.data.AppPrefs
import com.pocketmuse.agent.data.MemoryStore
import com.pocketmuse.agent.services.AgentForegroundService

class PocketMuseApp : Application() {

    lateinit var prefs: AppPrefs
        private set
    lateinit var memoryStore: MemoryStore
        private set
    lateinit var taskScheduler: TaskScheduler
        private set
    lateinit var agentEngine: AgentEngine
        private set

    override fun onCreate() {
        super.onCreate()
        prefs = AppPrefs(this)
        memoryStore = MemoryStore(this)
        taskScheduler = TaskScheduler(this)
        agentEngine = AgentEngine(this, prefs, memoryStore, taskScheduler)
        AgentForegroundService.ensureChannels(this)
        taskScheduler.rescheduleAll(memoryStore)
    }
}
