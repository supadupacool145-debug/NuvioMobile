package com.nuvio.app

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.app.features.player.cast.CastAudioTranscoder
import com.nuvio.app.features.player.cast.convert.ByteSource
import com.nuvio.app.features.player.cast.convert.HlsConverter
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Converts a clip in each common sound format; the build then measures the results with ffmpeg. */
@RunWith(AndroidJUnit4::class)
class CastConversionTest {
    @Test
    fun convertsEverySoundFormat() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val assets = instrumentation.context.assets
        val output = File(app.getExternalFilesDir(null), "cast").apply { deleteRecursively(); mkdirs() }
        assets.list("cast")!!.filter { it.endsWith(".mkv") }.forEach { name ->
            val clip = File(app.cacheDir, name)
            assets.open("cast/$name").use { input -> clip.outputStream().use(input::copyTo) }
            val source = object : ByteSource {
                override val length = clip.length()
                override fun open(position: Long): InputStream =
                    FileInputStream(clip).also { it.channel.position(position) }
            }
            HlsConverter(source, File(app.cacheDir, "segments"), emptyList(), CastAudioTranscoder::create).use { converter ->
                Log.i("NuvioCast", "$name ${converter.description}")
                assertTrue("$name: ${converter.description}", "converted" in converter.description)
                val count = converter.mediaPlaylist("ts").lines().count { it.endsWith(".ts") }
                assertTrue(count > 1)
                File(output, name.replace(".mkv", ".ts")).outputStream().use { file ->
                    repeat(count) { file.write(converter.segment(it, "ts").readBytes()) }
                }
                // As after jumping into the film.
                File(output, name.replace(".mkv", ".jump.ts")).writeBytes(converter.segment(1, "ts").readBytes())
            }
        }
    }
}
