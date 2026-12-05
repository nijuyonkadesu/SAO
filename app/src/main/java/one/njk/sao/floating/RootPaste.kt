package one.njk.sao.floating

import android.content.Context

internal object RootPaste {
    fun paste(context: Context, pkg: String): Boolean {
        if (!pkg.matches(Regex("[A-Za-z0-9._]+"))) return false
        val uid = try {
            context.packageManager.getPackageUid(pkg, 0)
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) { return false }
        val script = """
            i=0
            while [ ${'$'}i -lt 50 ]; do
              focus=${'$'}(dumpsys window displays 2>/dev/null | grep -m1 mCurrentFocus)
              [ -n "${'$'}focus" ] || focus=${'$'}(dumpsys window 2>/dev/null | grep -m1 mCurrentFocus)
              case "${'$'}focus" in *"$pkg/"*) break ;; esac
              sleep 0.1
              i=${'$'}((i+1))
            done
            [ ${'$'}i -lt 50 ] || exit 1
            j=0
            while [ ${'$'}j -lt 30 ]; do
              state=${'$'}(dumpsys input_method 2>/dev/null | grep -E 'mCurClient=|mServedInputConnection(Wrapper)?=')
              ready=0
              case "${'$'}state" in *mServedInputConnectionWrapper=*) case "${'$'}state" in *mServedInputConnectionWrapper=null*) ;; *) ready=1 ;; esac ;; esac
              case "${'$'}state" in *mServedInputConnection=*) case "${'$'}state" in *mServedInputConnection=null*) ;; *) ready=1 ;; esac ;; esac
              if [ "${'$'}ready" = 1 ]; then
                case "${'$'}state" in *"mUid=$uid "*|*"uid=$uid "*) input keyevent KEYCODE_PASTE; exit 0 ;; esac
              fi
              case "${'$'}state" in
                *mServedInputConnectionWrapper=*|*mServedInputConnection=*) ;;
                *) sleep 0.4; input keyevent KEYCODE_PASTE; exit 0 ;;
              esac
              sleep 0.05
              j=${'$'}((j+1))
            done
            sleep 0.2
            input keyevent KEYCODE_PASTE
        """.trimIndent()
        val process = try {
            ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
        } catch (error: Exception) {
            if (one.njk.sao.BuildConfig.DEBUG) android.util.Log.d("SAO_PASTE", "root launch ${error.message}")
            return false
        }
        val done = try { process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS) } catch (_: InterruptedException) { false }
        if (!done) { process.destroyForcibly(); return false }
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        if (one.njk.sao.BuildConfig.DEBUG) android.util.Log.d("SAO_PASTE", "root exit=${process.exitValue()} output=$output")
        return process.exitValue() == 0
    }
}
