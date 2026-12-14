# Keep Room
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-keep @androidx.room.Dao class *

# Keep Hilt generated code
-keep class dagger.hilt.** { *; }
-keep class hilt_aggregated_deps.** { *; }

# Keep serializable data classes for workflow JSON
-keepclassmembers class com.copilot.android.agent.workflow.WorkflowAgent$WorkflowStep { *; }
-keepclassmembers class com.copilot.android.agent.workflow.WorkflowAgent$WorkflowPlan { *; }
-keepclassmembers class com.copilot.android.agent.memory.MemoryAgent$DistilledFact { *; }

# Keep Timber
-keep class timber.log.Timber { *; }
