// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.inknotes.recognize

import android.content.Context
import android.util.Log
import com.bookedos.inknotes.ink.Stroke

/** What the UI is allowed to say about recognition. Every state has something a person can do. */
sealed class ModelState {
    object Unknown : ModelState()
    data class Ready(val languageTag: String) : ModelState()
    /** Something is wrong that trying again will not fix. [reason] is shown to the user. */
    data class Unavailable(val reason: String) : ModelState()
}

data class RecognizedLine(
    val text: String,
    val strokeIds: List<Long>,
    val paragraphBreakAfter: Boolean,
    /** The pre-context this line was read with (the tail of the text before it). */
    val preContext: String = "",
    /** [Recognizer.signature] of the line's ink, so a later pass can tell the same ink again. */
    val signature: String = "",
)

/**
 * Lines a page already had read, looked up by their ink and the context they were read with.
 *
 * Returns the recogniser's own text for that exact ink and context, or null to have the line read.
 */
fun interface KnownLines { fun textFor(signature: String, preContext: String): String? }

/** Something that reads one line of ink. [OcrEngine] on the device; a stand-in in the tests. */
internal interface LineReader : AutoCloseable {
    fun readLine(strokes: List<Stroke>): String
}

/**
 * Handwriting to text.
 *
 * Runs entirely on this device with open-source parts only (2026-11-14: "replace ML Kit
 * with open source"): [OcrEngine], PaddlePaddle's PP-OCRv6 recogniser (Apache-2.0) run by ONNX
 * Runtime (MIT). The model is inside this APK, so there is nothing to download, no network, no
 * usage metrics (ONNX Runtime's own are taken out in the manifest and switched off in App), and every Latin-script language (English, French, German, Spanish, ...) is read
 * by the same model. Notes are never uploaded.
 *
 * Recognition is per LINE, not per page: the model reads a picture of one line. [LineSegmenter]
 * recovers the lines. Each line's pre-context is still recorded, because the stored page index
 * keys a line by its ink and the text before it.
 */
class Recognizer(private val context: Context, val languageTag: String = "en-US") {

    private var engine: LineReader? = null

    @Volatile var state: ModelState = ModelState.Unknown
        private set

    /** Is the model in this app? Answers without loading it. */
    suspend fun refreshState(): ModelState {
        state = try {
            context.assets.open(OcrEngine.MODEL).close()
            context.assets.open(OcrEngine.DICT).close()
            ModelState.Ready(languageTag)
        } catch (e: Exception) {
            ModelState.Unavailable("The handwriting model is missing from this copy of Notes. Reinstall it.")
        }
        return state
    }

    /** Recognitions in flight, and whether a close came while one was running (see [close]). */
    private var busy = 0
    private var closeWhenIdle = false

    @Synchronized private fun client(): LineReader? {
        engine?.let { return it }
        return startEngine()?.also { engine = it }
    }

    /**
     * Starts the engine (loads the model, about a second). The tests put a stand-in here;
     * everything around it (when it is started, when it is let go) is this class's own.
     */
    internal var startEngine: () -> LineReader? = {
        try {
            OcrEngine(context)
        } catch (e: Throwable) {
            Log.w(TAG, "recogniser could not start", e)
            state = ModelState.Unavailable("The handwriting recogniser could not start: ${e.message}")
            null
        }
    }

    /** Recognitions in flight right now, for the tests. */
    internal val inFlight: Int @Synchronized get() = busy

    /**
     * Read [strokes] as lines of text.
     *
     * [writingWidth] and [writingHeight] are the size of the page the writing was done on. The
     * model scales each line to its own height, so they are not needed to read it; they stay in
     * the call so callers pass the page, not the stroke bounds.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun recognize(
        strokes: Collection<Stroke>,
        writingWidth: Float,
        writingHeight: Float,
        /**
         * Lines read on an earlier pass (2026-09-26). Leaving a page used to send every line on it
         * through the model again; a line whose ink and pre-context are both unchanged gets the
         * same answer, so that answer is reused and only new or changed lines are read. Null reads
         * every line, as a convert does.
         */
        known: KnownLines? = null,
    ): List<RecognizedLine> {
        // Counted as running before anything else, the engine included (follow-up, 2026-09-26):
        // a close landing between the engine starting and the pass being counted let the model go
        // at once, and the next line started a fresh one that nothing ever closed. Counted first,
        // any close during a pass waits for it to end, and so does every engine it started.
        enter()
        try {
            // Without an earlier pass every line is read, so an engine that cannot start ends it
            // here. With one, the engine is only started if some line needs it.
            if (known == null && client() == null) return emptyList()
            val lines = LineSegmenter.segment(strokes)
            if (lines.isEmpty()) return emptyList()
            return readLines(lines, known) { i, line, _ ->
                val c = client() ?: return@readLines null
                try {
                    c.readLine(line.strokes)
                } catch (e: Exception) {
                    Log.w(TAG, "line $i failed to recognise", e); ""
                }
            }
        } finally { leave() }
    }

    @Synchronized private fun enter() { busy++ }
    @Synchronized private fun leave() {
        busy--
        // the deferred close is honoured once; without clearing it, every later pass on this instance
        // would drop the model as it went idle and load it again on the next convert (integration, 2026-09-26)
        if (busy == 0 && closeWhenIdle) { closeWhenIdle = false; engine?.close(); engine = null }
    }

    /**
     * Let the model go. If a recognition is still running (a convert carried on after its screen
     * was left), the model is let go the moment it ends instead of under it: closing it mid-page
     * failed every remaining line to "", and the page's index was then saved blank.
     */
    @Synchronized fun close() {
        if (busy > 0) closeWhenIdle = true
        else { closeWhenIdle = false; engine?.close(); engine = null }
    }

    companion object {
        private const val TAG = "InkNotes/recognize"
        /** How much of the text before a line is kept as its pre-context. */
        private const val PRE_CONTEXT_CHARS = 20

        /**
         * The reading loop, apart from the engine so it can be tested without one. Each line is
         * handed the tail of the text before it as pre-context; a line [known] recognises is taken
         * from it, anything else goes to [read]. A null from [read] means there is no engine, and
         * nothing is returned, as when the engine cannot start.
         */
        internal suspend fun readLines(
            lines: List<LineSegmenter.Line>,
            known: KnownLines?,
            read: suspend (index: Int, line: LineSegmenter.Line, preContext: String) -> String?,
        ): List<RecognizedLine> {
            val gap = LineSegmenter.typicalGap(lines)
            val out = ArrayList<RecognizedLine>(lines.size)
            var preContext = ""
            for ((i, line) in lines.withIndex()) {
                val pre = preContext.takeLast(PRE_CONTEXT_CHARS)
                val sig = signature(line.strokes)
                val text = known?.textFor(sig, pre) ?: read(i, line, pre) ?: return emptyList()
                val breakAfter = i + 1 < lines.size && LineSegmenter.isParagraphBreak(line, lines[i + 1], gap)
                out.add(RecognizedLine(text, line.strokes.map { it.id }, breakAfter, pre, sig))
                if (text.isNotBlank()) preContext = (preContext + " " + text).trim()
            }
            return out
        }

        /**
         * A fingerprint of a line's ink: every stroke's id and every point's position, pressure and
         * time, in reading order. Everything the recogniser is given about the line goes into it, so
         * two lines with the same fingerprint are the same input. Moving or resizing a line keeps
         * its stroke ids but changes its points, and so its fingerprint.
         */
        fun signature(strokes: List<Stroke>): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val buf = java.nio.ByteBuffer.allocate(8)
            for (s in strokes) {
                buf.clear(); buf.putLong(s.id); digest.update(buf.array(), 0, 8)
                val pts = s.packed()
                for (v in pts) { buf.clear(); buf.putInt(java.lang.Float.floatToIntBits(v)); digest.update(buf.array(), 0, 4) }
                buf.clear(); buf.putInt(-1); digest.update(buf.array(), 0, 4)     // where one stroke ends
            }
            return digest.digest().joinToString("") { "%02x".format(it) }.take(32)
        }
    }
}

/** Lines joined back into text, with the blank line where a paragraph ended. */
fun List<RecognizedLine>.asText(): String = buildString {
    for (l in this@asText) {
        if (l.text.isNotBlank()) append(l.text)
        append('\n')
        if (l.paragraphBreakAfter) append('\n')
    }
}.trim()
