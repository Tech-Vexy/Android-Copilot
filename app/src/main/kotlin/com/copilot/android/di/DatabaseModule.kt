package com.copilot.android.di

import android.content.Context
import com.copilot.android.data.db.AuditLogDao
import com.copilot.android.data.db.CopilotDatabase
import com.copilot.android.data.db.MemoryDao
import com.copilot.android.data.db.WorkflowDao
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
}
