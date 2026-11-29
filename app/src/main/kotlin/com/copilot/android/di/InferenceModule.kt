package com.copilot.android.di

import com.copilot.android.core.inference.HybridInferenceEngine
import com.copilot.android.core.inference.InferenceEngine
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class InferenceModule {

    @Binds
    @Singleton
    abstract fun bindInferenceEngine(impl: HybridInferenceEngine): InferenceEngine
}
