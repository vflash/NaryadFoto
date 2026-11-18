package ru.zavod.naryadfoto

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Date

/**
 * Сбойные стеки: без adb Java-исключение, уронившее приложение, теряется —
 * экран перезапускается, а причину не восстановить. Пишем стек в файл;
 * «Скопировать журнал движка» добавит его к журналу (см. AiEngine.engineLog).
 */
object CrashLog {

    fun fileFor(ctx: Context) = File(ctx.filesDir, "crash.txt")

    fun install(ctx: Context) {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val w = StringWriter()
                e.printStackTrace(PrintWriter(w))
                fileFor(ctx).appendText("\n=== сбой ${Date()} поток «${t.name}» ===\n$w")
            }
            prev?.uncaughtException(t, e)
        }
    }
}
