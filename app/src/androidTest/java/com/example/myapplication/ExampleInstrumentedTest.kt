package ru.trosti.assist

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4

import org.junit.Test
import org.junit.runner.RunWith

import org.junit.Assert.*

/** Минимальная инструментальная проверка: запускается на Android и сверяет applicationId сборки. */
@RunWith(AndroidJUnit4::class)
class ExampleInstrumentedTest {
    @Test
    fun useAppContext() {
        // Беру контекст именно тестируемого приложения, а не служебного процесса instrumentation.
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("ru.trosti.assist", appContext.packageName)
    }
}
