package com.vivotomirpay.stub;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Ловушка необработанных исключений: сохраняет полный стек падения в файл
 * <внешний каталог>/crash_last.txt — причина видна прямо в журнале на вкладке
 * «Главное» (красным, нажатие — скрыть). После записи вызывается прежний
 * обработчик, то есть завершение процесса происходит как обычно.
 */
public final class CrashReporter {

    private CrashReporter() {
    }

    /** Вызывать в onCreate каждой точки входа. */
    public static void install(Context context) {
        final Context app = context.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                String trace = stackTrace(throwable);
                File dir = app.getExternalFilesDir(null);
                if (dir != null) {
                    PrintWriter pw = new PrintWriter(new File(dir, "crash_last.txt"));
                    pw.print(trace);
                    pw.close();
                }
            } catch (Throwable ignored) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable);
            }
        });
    }

    private static String stackTrace(Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        return new SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault())
                .format(new Date()) + "\n" + sw;
    }

    /** Последний стек падения или пустая строка. */
    public static String lastTrace(Context context) {
        try {
            File dir = context.getExternalFilesDir(null);
            if (dir == null) return "";
            File f = new File(dir, "crash_last.txt");
            if (!f.exists() || f.length() == 0) return "";
            BufferedReader r = new BufferedReader(new FileReader(f));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null && sb.length() < 6000) {
                sb.append(line).append('\n');
            }
            r.close();
            return sb.toString().trim();
        } catch (Throwable t) {
            return "";
        }
    }

    /** Скрыть последнее падение (по нажатию на блок в журнале). */
    public static void clear(Context context) {
        try {
            File dir = context.getExternalFilesDir(null);
            if (dir == null) return;
            File f = new File(dir, "crash_last.txt");
            if (f.exists()) f.delete();
        } catch (Throwable ignored) {
        }
    }

    /** Нелетальная ошибка (сбой построения части UI): дописать в crash_last.txt. */
    public static synchronized void append(Context context, String tag, Throwable t) {
        try {
            File dir = context.getExternalFilesDir(null);
            if (dir == null) return;
            PrintWriter pw = new PrintWriter(new java.io.FileWriter(
                    new File(dir, "crash_last.txt"), true));
            pw.print("— " + tag + " @ " + new SimpleDateFormat(
                    "dd.MM HH:mm:ss", Locale.getDefault()).format(new Date()) + "\n");
            pw.print(stackTrace(t));
            pw.print("\n");
            pw.close();
        } catch (Throwable ignored) {
        }
    }
}
