package com.example.chesslens
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import java.io.File
import java.io.Writer

/**
 * Stockfish по UCI, два лучших варианта (MultiPV 2).
 * Бинарник: jniLibs/arm64-v8a/libstockfish.so
 * Эта версия показывает НАСТОЯЩУЮ причину, если движок не подключился.
 */
class Engine(private val ctx: Context, private val cb: (Int?, Int?, String?, String?) -> Unit) {
    private var proc: Process? = null
    private var w: Writer? = null
    private var gen = 0
    private var activeGen = 0
    private var sign = 1
    private val pv = arrayOfNulls<String>(2)
    private var cpV: Int? = null
    private var mateV: Int? = null
    private val h = Handler(Looper.getMainLooper())
    @Volatile private var ready = false
    @Volatile private var destroyed = false
    private val head = StringBuilder()

    private fun fail(msg: String) {
        Log.e("ChessLens", msg)
        h.post { Toast.makeText(ctx, "Stockfish: $msg", Toast.LENGTH_LONG).show() }
    }

    /** false — только если файла движка нет в APK. Остальные ошибки показываются сообщением. */
    fun start(): Boolean {
        if (!Build.SUPPORTED_ABIS.contains("arm64-v8a")) {
            fail("устройство не arm64 (${Build.SUPPORTED_ABIS.joinToString()}), а движок собран под arm64")
            return true
        }
        val f = File(ctx.applicationInfo.nativeLibraryDir, "libstockfish.so")
        if (!f.exists()) return false
        try { f.setExecutable(true) } catch (_: Exception) {}
        val p = try {
            ProcessBuilder(f.absolutePath).redirectErrorStream(true).start()
        } catch (e: Exception) {
            fail("не удалось запустить файл: ${e.message}")
            return true
        }
        proc = p
        w = p.outputStream.bufferedWriter()
        Thread {
            try {
                p.inputStream.bufferedReader().forEachLine {
                    if (!ready && head.length < 400) head.append(it).append('\n')
                    if (it == "uciok" && !ready) {
                        ready = true
                        h.post { Toast.makeText(ctx, "Stockfish подключён ✓", Toast.LENGTH_SHORT).show() }
                    }
                    line(it)
                }
            } catch (_: Exception) {}
            if (!destroyed) {
                val code = try { p.waitFor() } catch (_: Exception) { -1 }
                fail("движок завершился (код $code). Вывод: ${head.toString().trim().take(300)}")
            }
        }.start()
        send("uci"); send("setoption name Hash value 64"); send("setoption name MultiPV value 2"); send("isready")
        h.postDelayed({
            if (!ready && !destroyed) fail("нет ответа на команду uci за 6 с. Вывод: ${head.toString().trim().take(300)}")
        }, 6000)
        return true
    }

    @Synchronized private fun send(s: String) { try { w?.write(s + "\n"); w?.flush() } catch (_: Exception) {} }

    fun analyze(fen: String, whiteToMove: Boolean) {
        synchronized(this) {
            gen++
            activeGen = gen
        }
        sign = if (whiteToMove) 1 else -1
        pv[0] = null; pv[1] = null; cpV = null; mateV = null
        send("stop")
        send("position fen $fen")
        send("go depth 18")
    }

    private fun line(l: String) {
        if (l.startsWith("bestmove")) return
        if (!l.startsWith("info") || !l.contains(" score ") || !l.contains(" pv ")) return
        val myGen: Int
        synchronized(this) { myGen = activeGen }
        val depth = Regex(" depth (\\d+)").find(l)?.groupValues?.get(1)?.toInt() ?: 0
        val mpv = Regex(" multipv (\\d+)").find(l)?.groupValues?.get(1)?.toInt() ?: 1
        val sc = Regex("score (cp|mate) (-?\\d+)").find(l) ?: return
        val mv = Regex(" pv (\\S+)").find(l)?.groupValues?.get(1) ?: return
        if (mpv in 1..2) pv[mpv - 1] = mv
        if (mpv == 1) {
            val v = sc.groupValues[2].toInt() * sign
            if (sc.groupValues[1] == "cp") { cpV = v; mateV = null } else { mateV = v; cpV = null }
        }
        if (depth < 5) return
        val a = pv[0]; val b = pv[1]; val cp = cpV; val m = mateV
        // только актуальный поиск
        synchronized(this) { if (myGen != activeGen) return }
        h.post { cb(cp, m, a, b) }
    }

    fun destroy() { destroyed = true; send("quit"); try { proc?.destroy() } catch (_: Exception) {} }
}
