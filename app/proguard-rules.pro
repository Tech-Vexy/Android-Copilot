# Keep ADK tool annotations
-keep @com.google.adk.tools.Tool class * { *; }
-keepclassmembers class * {
    @com.google.adk.tools.Tool *;
}

# Keep ML Kit GenAI
-keep class com.google.mlkit.genai.** { *; }

# Keep Firebase AI Logic
-keep class com.google.firebase.ai.** { *; }

# Keep ONNX Runtime
-keep class ai.onnxruntime.** { *; }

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
