package com.copilot.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.copilot.android.core.context.DeviceContextProvider
import com.copilot.android.core.inference.InferenceEngine
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import javax.inject.Inject

/**
 * Hilt dependency-graph smoke test.
 * Verifies the whole @HiltAndroidApp graph builds and key singletons inject.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class HiltInjectionTest {

    @get:Rule
    val hiltRule = HiltAndroidRule(this)

    @Inject
    lateinit var inferenceEngine: InferenceEngine

    @Inject
    lateinit var contextProvider: DeviceContextProvider

    @Before
    fun setUp() {
        hiltRule.inject()
    }

    @Test
    fun packageNameIsCorrect() {
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.copilot.android", appContext.packageName)
    }

    @Test
    fun inferenceEngineIsInjectable() {
        assertNotNull(inferenceEngine)
    }

    @Test
    fun deviceContextProviderIsInjectable() {
        assertNotNull(contextProvider)
    }
}
