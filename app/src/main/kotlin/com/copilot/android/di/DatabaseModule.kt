package com.copilot.android.di

import android.content.Context
import com.copilot.android.data.db.AuditLogDao
import com.copilot.android.data.db.ChatMessageDao
import com.copilot.android.data.db.ChatSessionDao
import com.copilot.android.data.db.CopilotDatabase
import com.copilot.android.data.db.MemoryDao
import com.copilot.android.data.db.ToolStatDao
import com.copilot.android.data.db.WorkflowDao
import com.copilot.android.data.db.WorkflowRunDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): CopilotDatabase =
        CopilotDatabase.getDatabase(context)

    @Provides
    fun provideWorkflowDao(db: CopilotDatabase): WorkflowDao = db.workflowDao()

    @Provides
    fun provideMemoryDao(db: CopilotDatabase): MemoryDao = db.memoryDao()

    @Provides
    fun provideAuditLogDao(db: CopilotDatabase): AuditLogDao = db.auditLogDao()

    @Provides
    fun provideChatSessionDao(db: CopilotDatabase): ChatSessionDao = db.chatSessionDao()

    @Provides
    fun provideChatMessageDao(db: CopilotDatabase): ChatMessageDao = db.chatMessageDao()

    @Provides
    fun provideWorkflowRunDao(db: CopilotDatabase): WorkflowRunDao = db.workflowRunDao()

    @Provides
    fun provideToolStatDao(db: CopilotDatabase): ToolStatDao = db.toolStatDao()
}
