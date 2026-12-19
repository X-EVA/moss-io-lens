// VoiceDiag — temporary structured tracing for the "识别→DSH→气泡" closed loop.
// All lines share the logcat tag "VoiceDiag" so a single `adb logcat -s VoiceDiag`
// shows the whole path. Never log full user utterances or the API key: `snippet`
// is capped and `keyLen` reports only the length.
internal object VoiceDiag {
    private const val TAG = "VoiceDiag"
    /** Optional sink so lines also land in the App's in-memory log ring (readable via /v1/logs),
     *  immune to logcat being flooded by other processes. */
    @Volatile private var sink: ((String) -> Unit)? = null
    fun setSink(sink: ((String) -> Unit)?) { this.sink = sink }

    fun log(message: String) {
        val line = "[${System.currentTimeMillis() % 1_000_000}] $message"
        android.util.Log.i(TAG, line)
        runCatching { sink?.invoke(line) }
    }

    /** First N chars only, for locating a turn without dumping the full sentence. */
    fun snippet(text: String, n: Int = 16): String =
        if (text.length <= n) text else text.take(n) + "…(${text.length}字)"
}
