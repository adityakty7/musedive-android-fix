package gg.neighbor.musedive.bridge

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class NovaTest {
    private fun signal(scale: Double) = ShortArray(38400) {
        val frame = it / 320
        if (frame in 15..64) (scale * sin(2*PI*it*(250+(frame-15)/10*350)/16000)).toInt().toShort()
        else 0.toShort()
    }
    @Test fun templatesAndStreaming() {
        val a = Nova.extract(signal(4000.0))
        val b = Nova.extract(signal(2000.0))
        assertTrue(Nova.similarity(a,b) > .85)
        val file = java.io.File.createTempFile("nova","dat")
        try {
            Nova.save(file,listOf(a,b,a))
            val matcher = Nova.Matcher(Nova.load(file))
            fun feed(x: ShortArray) = x.indices.step(1280).mapNotNull {
                matcher.feed(x.copyOfRange(it,it+1280))
            }
            assertTrue(feed(ShortArray(38400)).isEmpty())
            assertTrue(feed(signal(3000.0)).single() > .8f)
            assertTrue(feed(signal(3000.0).reversedArray()).none { it >= .54f })
            feed(signal(3000.0).copyOf(12800))
            matcher.reset()
            assertTrue(feed(ShortArray(38400)).isEmpty())
        } finally { file.delete() }
    }
    @Test fun rejectSilence() {
        assertTrue(runCatching { Nova.extract(ShortArray(38400)) }.isFailure)
    }
}
