package com.vivotomirpay.stub;

import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import java.io.File;

/**
 * «Circle to Search (скриншот → Lens)» — вариация CTS без сессии ассистента,
 * работает через Shizuku (права shell):
 *
 *   1) shell снимает экран сразу в наш внешний приватный каталог
 *      /sdcard/Android/data/<pkg>/files/cts_shot.png (screencap пишет туда как
 *      в /sdcard; если FUSE запретил — через /data/local/tmp + cp);
 *   2) картинка отдаётся получателю через ShotProvider (content:// uri с
 *      FLAG_GRANT_READ_URI_PERMISSION) — никаких разрешений на накопитель;
 *   3) ACTION_SEND → LensShareEntryPointActivity приложения Google,
 *      fallback — BardEntryPointActivity приложения Gemini;
 *      запасной путь — am start от имени shell (обход запуска из фона);
 *   4) через 30 секунд shell удаляет файл.
 *
 * Полезно на прошивках, где VIS-вызов (вариация 1) и `cmd voiceinteraction`
 * (вариация 2) заблокированы: поиск по экрану открывается напрямую в Lens.
 *
 * ПАРАМЕТР context И СИНХРОННОСТЬ: вызывается СИНХРОННО с контекстом живой
 * АКТИВНОСТИ (прозрачный перехватчик SwipeEntryActivity или видимая
 * MenuActivity — обе держат себя на экране до завершения действия), из её
 * фонового потока. startActivity с контекста активности разрешен даже «из
 * фона» (само окно невидимо — прозрачная тема). Раньше действие шло с
 * application-контекста после закрытия окна — система молча блокировала старт
 * Lens («из фона не срабатывает»). Если прямые запуски всё же не прошли
 * (агрессивный OriginOS) — выполняется am start от имени shell: у shell есть
 * START_ANY_ACTIVITY, а снимок отдаётся exported-провайдером ShotProvider
 * только пакетам Google (см. ShotProvider).
 */
public final class LensShotAction {

    private static final String SHOT_NAME = "cts_shot.png";
    private static final String GSA = "com.google.android.googlequicksearchbox";
    private static final String BARD = "com.google.android.apps.bard";

    private LensShotAction() {
    }

    /**
     * Выполняет действие. Shell-операции блокирующие — вызывается синхронно
     * из фонового потока действия; контекст остаётся контекстом живой
     * активности до конца метода (см. комментарий класса).
     */
    public static String run(Context context, String selfPkg) {
        final Context app = context.getApplicationContext();

        File extDir = app.getExternalFilesDir(null);
        if (extDir == null) {
            return app.getString(R.string.log_lens_fail, "нет каталога приложения");
        }
        String dir = extDir.getAbsolutePath();
        String target = dir + "/" + SHOT_NAME;

        // 1) Снимок экрана в наш каталог силами shell.
        ShizukuHelper.runShell("mkdir -p '" + dir + "' && rm -f '" + target + "'");
        ShizukuHelper.ShellResult shot = ShizukuHelper.runShell("screencap -p '" + target + "'");
        boolean haveShot = shot.ok() && fileReady(target);
        if (!haveShot) {
            // FUSE запретил прямую запись — через /data/local/tmp + cp.
            ShizukuHelper.runShell("screencap -p /data/local/tmp/dpk_shot.png && "
                    + "cp /data/local/tmp/dpk_shot.png '" + target + "' && "
                    + "rm -f /data/local/tmp/dpk_shot.png");
            haveShot = fileReady(target);
        }
        if (!haveShot) {
            return app.getString(R.string.log_lens_fail, "screencap не создал файл");
        }

        // 2) Отправка через нашего провайдера (content uri + grant). Стартуем
        //    с контекста активности (см. шапку) — это ключ к запуску «из фона».
        Uri uri = ShotProvider.shotUri(app);
        String lensCmp = "com.google.android.apps.search.lens.LensShareEntryPointActivity";
        String bardCmp = "com.google.android.apps.bard.shellapp.BardEntryPointActivity";
        String err1 = sendTo(context, uri, GSA, lensCmp);
        String err2 = null;
        if (err1 != null) {
            err2 = sendTo(context, uri, BARD, bardCmp);
        }
        boolean sent = err1 == null || err2 == null;
        // 1 — открылся Lens (приложение Google), 2 — открылся Gemini.
        int sentTarget = err1 == null ? 1 : err2 == null ? 2 : 0;

        // 3) Прямые запуски не прошли (OriginOS блокирует даже видимое
        //    приложение, окно скрыто и т.п.) — am start от имени shell:
        //    у shell есть START_ANY_ACTIVITY, ограничение старта из фона на
        //    shell не действует. Провайдер отдаёт файл только Google-пакетам.
        String amDetail = null;
        if (!sent) {
            amDetail = sendViaShell(app, uri, GSA, lensCmp);
            if (amDetail == null) {
                sent = true;
                sentTarget = 1;
            } else {
                amDetail = sendViaShell(app, uri, BARD, bardCmp);
                if (amDetail == null) {
                    sent = true;
                    sentTarget = 2;
                }
            }
        }

        // 4) Отложенная уборка (получатель мог ещё не дочитать файл).
        new Handler(Looper.getMainLooper()).postDelayed(
                () -> ShizukuHelper.runShell("rm -f '" + target + "'"), 30_000L);

        if (sent) {
            return sentTarget == 2
                    ? app.getString(R.string.log_lens_ok_bard)
                    : app.getString(R.string.log_lens_ok);
        }
        return app.getString(R.string.log_lens_no_target,
                (err1 == null ? "" : err1)
                        + (err2 == null ? "" : "; " + err2)
                        + (amDetail == null ? "" : "; am: " + amDetail));
    }

    /** Файл реально создан и не пуст — проверяем shell-ом (shell его и создавал). */
    private static boolean fileReady(String path) {
        ShizukuHelper.ShellResult r = ShizukuHelper.runShell(
                "[ -s '" + path + "' ] && echo OK");
        return r.ok() && r.stdOut.contains("OK");
    }

    /**
     * Прямой запуск с контекста активности. Возвращает null при успехе,
     * иначе — краткую причину для журнала.
     */
    private static String sendTo(Context context, Uri uri, String pkg, String cls) {
        try {
            if (!isInstalled(context, pkg)) {
                return "приложение не установлено: " + pkg;
            }
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("image/png");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.setClipData(ClipData.newRawUri("image", uri));
            send.setComponent(new ComponentName(pkg, cls));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(send);
            return null;
        } catch (Throwable t) {
            return ActionRunner.safeMsg(t);
        }
    }

    /**
     * Запуск через am start от имени shell (Shizuku) — обход блокировки
     * старта активностей из фона. URI снимка передаётся extra-ом STREAM
     * (--eu), grant на чтение задаётся флагом; читает провайдер ShotProvider,
     * который пускает только пакеты Google. null — успех, иначе причина.
     */
    private static String sendViaShell(Context app, Uri uri, String pkg, String cls) {
        try {
            if (!isInstalled(app, pkg)) {
                return "приложение не установлено: " + pkg;
            }
            // FLAG_GRANT_READ_URI_PERMISSION = 0x1000000; --grant-read-uri-permission
            // поддерживается am start (Intent.parseCommandArgs) — задаём обоими
            // способами на всякий случай.
            String cmd = "am start --user 0"
                    + " -a android.intent.action.SEND"
                    + " -t image/png"
                    + " -n '" + pkg + "/" + cls + "'"
                    + " --eu android.intent.extra.STREAM '" + uri + "'"
                    + " --grant-read-uri-permission"
                    + " -f 0x1000000"
                    + " -W";
            ShizukuHelper.ShellResult r = ShizukuHelper.runShell(cmd);
            if (r.ok() && (r.stdOut.contains("Status: ok") || r.stdOut.contains("Starting"))) {
                return null;
            }
            String why = r.errorText();
            return why.isEmpty() ? "exit=" + r.exitCode : why;
        } catch (Throwable t) {
            return ActionRunner.safeMsg(t);
        }
    }

    private static boolean isInstalled(Context context, String pkg) {
        try {
            context.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
