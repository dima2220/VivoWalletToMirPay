package com.vivotomirpay.stub;

import android.app.PendingIntent;
import android.content.Intent;
import android.content.Context;
import android.content.pm.LauncherApps;
import android.content.pm.ShortcutInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.Process;
import android.os.RemoteException;
import android.os.UserHandle;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.util.ArrayList;
import java.util.List;

/**
 * Стаб ярлыкового сервиса, выполняющийся ВНУТРИ процесса Shizuku (uid 2000,
 * привилегии shell) — Shizuku загружает класс из нашего APK через
 * bindUserService и создаёт экземпляр конструктором (Context).
 *
 * ПАТТЕРН DUOPRESS (2.5.6, снят точь-в-точь с DuoPress 2.5.5 — разбор их dex):
 * в UserService создаётся КОНТЕКСТ ПАКЕТА SHELL —
 *   context.createPackageContext("com.android.shell",
 *           CONTEXT_INCLUDE_CODE | CONTEXT_IGNORE_SECURITY),
 * и LauncherApps берётся ИЗ НЕГО. Тогда публичные методы LauncherApps
 * (getShortcuts / getShortcutIntent / startShortcut) подставляют
 * callingPackage = "com.android.shell", а вызов идёт от uid 2000:
 * LauncherAppsService.verifyCallingPackage() сравнивает uid пакета shell (2000)
 * с uid вызова (2000) — совпадает, и ensureShortcutPermission() проходит,
 * потому что у shell есть ACCESS_SHORTCUTS (privapp-permissions). Больше
 * НИКАКИХ сырых транзакций не требуется: система возвращает ярлык ЦЕЛИКОМ —
 * PendingIntent собран из ShortcutInfo с оригинальными act/dat/флагами и
 * extra (то же, что при нажатии ярлыка на рабочем столе).
 *
 * История: в 2.4.x публичный LauncherApps из обычного контекста UserService
 * падал с SecurityException «Calling package name mismatch» (имя нашего пакета
 * принадлежит uid приложения, а не 2000), из-за чего мы перешли на сырые
 * транзакции ILauncherApps и am-реконструкцию. Паттерн shell-контекста делает
 * публичный API легальным — сырой binder оставлен только как запасной путь.
 */
public class ShortcutUserService extends Binder implements IShortcutUserService {

    /** Пакет uid shell — от его имени Shizuku-сервер (uid 2000 / root) ходит в систему. */
    private static final String SHELL_PKG = "com.android.shell";

    /**
     * Время ожидания верхней активности после заявленного запуска.
     * 2.8 с — первый способ (холодный старт Сбер/СберПэй бывает долог),
     * 1.5 с — остальные. Окна сознательно короче, чем в 2.5.6: каскад
     * запускает ярлык НЕСКОЛЬКО раз (следующий способ после неподтверждённого
     * «успеха»), и OriginOS/AMS троттлят серию частых стартов активности
     * одним uid — длинные окна верификации увеличивали и число повторных
     * запусков, и шанс «заявлено, но не подтвердилось» из-за медленного
     * холодного старта. Без верификации любая заявка «успеха» могла
     * быть ложной: startShortcut возвращает true и тогда, когда активность
     * стартует и мгновенно закрывается приложением, pi.send()/startActivity
     * вообще не бросают исключений при тихом отказе — это и давало
     * «ошибок нет, ярлык не запускается».
     */
    static final long VERIFY_FIRST_MS = 2800L;
    static final long VERIFY_NEXT_MS = 1500L;

    /** ПОЧЕМУ последний startShortcut не сработал — для журнала вызова (транзакция 6). */
    private volatile String lastStartError = "startShortcut ещё не вызывался";

    /** LauncherApps из shell-контекста (паттерн DuoPress) — ленивая инициализация. */
    private volatile LauncherApps shellLauncherApps;

    private final Context context;

    public ShortcutUserService(Context context) {
        attachInterface(this, IShortcutUserService.DESCRIPTOR);
        this.context = context;
    }

    @Override
    public IBinder asBinder() {
        return this;
    }

    /** Профиль пользователя нашего приложения (запросы LauncherApps — по нему). */
    private UserHandle userHandle() {
        return UserHandle.getUserHandleForUid(context.getApplicationInfo().uid);
    }

    /**
     * LauncherApps из КОНТЕКСТА ПАКЕТА SHELL — точь-в-точь как в DuoPress.
     *
     * ПАТТЕРН DUOPRESS (проверен разбором DuoPress 2.5.5): внутри UserService
     * создаётся контекст системного пакета shell —
     * context.createPackageContext("com.android.shell",
     * CONTEXT_INCLUDE_CODE | CONTEXT_IGNORE_SECURITY) — и LauncherApps берётся
     * ИЗ НЕГО. Тогда LauncherApps подставляет callingPackage = "com.android.shell",
     * а вызов идёт от uid 2000: LauncherAppsService.verifyCallingPackage()
     * сравнивает uid пакета (2000) с uid вызова (2000) — совпадает;
     * ensureShortcutPermission() проходит, потому что у shell есть
     * ACCESS_SHORTCUTS (privapp-permissions). Обычный контекст UserService не
     * годится: его пакет принадлежит uid приложения, и всё падает с
     * SecurityException «Calling package name mismatch» — именно поэтому 2.4.x
     * молча уходил в сырые транзакции и am-реконструкцию.
     *
     * Проверки — как в DuoPress: myUid == 2000 (иначе «Shizuku must run as ADB
     * shell») и hasShortcutHostPermission() (иначе «Shell has no shortcut host
     * permission») — вторая сразу показывает, что shell-контекст принят системой.
     */
    private LauncherApps shellLauncherApps() throws Throwable {
        LauncherApps la = shellLauncherApps;
        if (la != null) return la;
        synchronized (this) {
            la = shellLauncherApps;
            if (la != null) return la;
            if (Process.myUid() != 2000) {
                throw new IllegalStateException("Shizuku must run as ADB shell (uid 2000)"
                        + ", сейчас uid=" + Process.myUid());
            }
            Context shell = context.createPackageContext(SHELL_PKG,
                    Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
            Object svc = shell.getSystemService(Context.LAUNCHER_APPS_SERVICE);
            if (!(svc instanceof LauncherApps)) {
                throw new IllegalStateException("Android shell package is not available");
            }
            la = (LauncherApps) svc;
            if (!la.hasShortcutHostPermission()) {
                throw new IllegalStateException("Shell has no shortcut host permission");
            }
            shellLauncherApps = la;
            return la;
        }
    }

    /** Обычный контекст UserService (имя нашего пакета) — ТОЛЬКО запасной путь. */
    private LauncherApps launcherApps() {
        return (LauncherApps) context.getSystemService(Context.LAUNCHER_APPS_SERVICE);
    }

    // ------------------------------------------------------------------
    // Сырой binder ILauncherApps (callingPackage = com.android.shell)
    // ------------------------------------------------------------------

    /** ILauncherApps binder-объект сервиса "launcherapps" через asInterface. */
    private Object rawLauncherApps() throws Throwable {
        // Снимаем скрытность с классов ILauncherApps/ServiceManager: в некоторых
        // окружениях reflection на asInterface без exemptions бросает
        // AccessDeniedException, даже внутри процесса сервера.
        try {
            HiddenApiBypass.setHiddenApiExemptions(
                    "Landroid/os/ServiceManager",
                    "Landroid/content/pm/ILauncherApps",
                    "Landroid/content/pm/ILauncherApps$Stub",
                    "Landroid/content/pm/ShortcutQueryWrapper",
                    "Landroid/content/pm/ParceledListSlice");
        } catch (Throwable ignored) {
        }
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder binder = (IBinder) HiddenApiBypass.invoke(sm, null, "getService", "launcherapps");
        if (binder == null) {
            throw new IllegalStateException("binder launcherapps не найден");
        }
        Class<?> stub = Class.forName("android.content.pm.ILauncherApps$Stub");
        return stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    /**
     * Вызов сырого binder-метода ILauncherApps от имени shell с ПОЛНЫМ
     * перебором вариантов: все перегрузки метода × два расклада String-слотов.
     * Порядок callingPackage→packageName→featureId→id (часть версий AOSP) и
     * callingPackage→featureId→packageName→id (другие версии/прошивки)
     * различается; раньше packageName всегда клали во второй слот — на части
     * прошивок он уходил в featureId, система получала packageName=null и
     * вызов падал за 0 мс или возвращал false. Теперь опробуется каждый
     * вариант, а при полном провале бросается IllegalStateException со
     * списком всех проверенных сигнатур и причин (видно в отчёте диагностики).
     */
    private Object invokeRawLauncherApps(String method, String pkg, String shortcutId)
            throws Throwable {
        Class<?> iLa = Class.forName("android.content.pm.ILauncherApps");
        Object la = rawLauncherApps();
        UserHandle user = userHandle();
        StringBuilder tried = new StringBuilder();
        for (java.lang.reflect.Method m : iLa.getDeclaredMethods()) {
            if (!method.equals(m.getName())) continue;
            Class<?>[] types = m.getParameterTypes();
            boolean shellFirst = types.length >= 2 && types[0] == String.class;
            // HyperOS/Android 15+: startShortcut(IBinder token, String, …, int) —
            // 8 параметров с IBinder-токеном первым. Раньше такие сигнатуры
            // отбрасывались (types[0] != String.class) — резервный путь был мёртв;
            // теперь пробуем их с безымянным Binder()-токеном.
            boolean tokenFirst = types.length >= 2 && types[0] == android.os.IBinder.class;
            if (!shellFirst && !tokenFirst) continue;
            int lastString = -1;
            int firstString = -1;
            int secondString = -1;
            for (int i = 1; i < types.length; i++) {
                if (types[i] == String.class) {
                    if (firstString < 0) firstString = i;
                    else if (secondString < 0) secondString = i;
                    lastString = i;
                }
            }
            if (lastString < 0) continue;
            for (int variant = 0; variant < 2; variant++) {
                if (variant == 1 && (secondString < 0 || secondString == lastString)) break;
                Object[] args = new Object[types.length];
                boolean userDone = false;
                for (int i = 0; i < types.length; i++) {
                    Class<?> t = types[i];
                    if (i == 0) {
                        // String-первый: callingPackage обязан принадлежать uid,
                        // от которого работаем (shell → com.android.shell);
                        // IBinder-первый: безымянный токен прошивки.
                        args[i] = shellFirst ? SHELL_PKG : new Binder();
                    } else if (t == String.class) {
                        if (i == lastString) {
                            args[i] = shortcutId;
                        } else if (variant == 0) {
                            args[i] = (i == firstString) ? pkg : null;
                        } else {
                            args[i] = (i == secondString) ? pkg : null;
                        }
                    } else if (t == UserHandle.class && !userDone) {
                        args[i] = user;
                        userDone = true;
                    } else if (t == int.class && !userDone) {
                        args[i] = 0;
                        userDone = true;
                    } else if (t == int.class) {
                        args[i] = 0;
                    } else {
                        args[i] = null;
                    }
                }
                try {
                    // rawLauncherApps() уже снял скрытность ILauncherApps —
                    // прямой invoke легален.
                    Object res = m.invoke(la, args);
                    if (Boolean.FALSE.equals(res)) {
                        tried.append(method).append('/').append(types.length)
                                .append("[слот ").append(variant + 1).append("]=false; ");
                        continue;
                    }
                    return res;
                } catch (Throwable t2) {
                    tried.append(method).append('/').append(types.length)
                            .append("[слот ").append(variant + 1).append("]=")
                            .append(ActionRunner.safeMsg(t2)).append("; ");
                }
            }
        }
        throw new IllegalStateException(method
                + ": все варианты сигнатуры отклонены системой. Проверено: "
                + (tried.length() == 0 ? "нет подходящих методов" : tried));
    }

    /** Системный PendingIntent ярлыка — getShortcutIntent от имени shell (Android 12+). */
    private PendingIntent rawGetShortcutIntent(String pkg, String shortcutId) throws Throwable {
        return (PendingIntent) invokeRawLauncherApps("getShortcutIntent", pkg, shortcutId);
    }

    /** Системный startShortcut от имени shell — работает на всех версиях (26+). */
    private void rawStartShortcut(String pkg, String shortcutId) throws Throwable {
        Object res = invokeRawLauncherApps("startShortcut", pkg, shortcutId);
        // Часть прошивок возвращает boolean, часть — void.
        if (Boolean.FALSE.equals(res)) {
            throw new IllegalStateException("startShortcut вернул false");
        }
    }

    /** Список ShortcutInfo пакета через getShortcuts от имени shell. */
    @SuppressWarnings("unchecked")
    private List<ShortcutInfo> rawGetShortcuts(String pkg) throws Throwable {
        LauncherApps.ShortcutQuery q = new LauncherApps.ShortcutQuery();
        q.setPackage(pkg);
        // 1|2|4|8|1024 — динамические + закреплённые + манифестные +
        // закреплённые любым лаунчером (тот же набор, что в проверенном паттерне).
        q.setQueryFlags(1035);
        Class<?> iLa = Class.forName("android.content.pm.ILauncherApps");
        Object la = rawLauncherApps();
        Class<?> wrapperClass = Class.forName("android.content.pm.ShortcutQueryWrapper");
        Object wrapper = wrapperClass
                .getConstructor(LauncherApps.ShortcutQuery.class)
                .newInstance(q);
        Object slice = HiddenApiBypass.invoke(iLa, la, "getShortcuts",
                SHELL_PKG, wrapper, userHandle());
        if (slice == null) return new ArrayList<>();
        return (List<ShortcutInfo>) slice.getClass().getMethod("getList").invoke(slice);
    }

    /** Иконка ярлыка через getShortcutIconFd от имени shell → Bitmap (или null). */
    private Bitmap rawGetShortcutIcon(ShortcutInfo si, int sizePx) throws Throwable {
        if (si == null || si.getPackage() == null || si.getId() == null) return null;
        Class<?> iLa = Class.forName("android.content.pm.ILauncherApps");
        Object la = rawLauncherApps();
        Object fdObj = HiddenApiBypass.invoke(iLa, la, "getShortcutIconFd",
                SHELL_PKG, si.getPackage(), si.getId(), 0);
        if (!(fdObj instanceof ParcelFileDescriptor)) return null;
        ParcelFileDescriptor pfd = (ParcelFileDescriptor) fdObj;
        try {
            Bitmap bmp = BitmapFactory.decodeFileDescriptor(pfd.getFileDescriptor());
            return scaleBitmap(bmp, sizePx);
        } finally {
            try {
                pfd.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private Bitmap scaleBitmap(Bitmap src, int sizePx) {
        if (src == null || src.getWidth() <= 0 || src.getHeight() <= 0) return null;
        double scale = Math.max(0.001, (double) sizePx / Math.max(src.getWidth(), src.getHeight()));
        int w = Math.max(1, Math.min(sizePx, (int) (src.getWidth() * scale)));
        int h = Math.max(1, Math.min(sizePx, (int) (src.getHeight() * scale)));
        return Bitmap.createScaledBitmap(src, w, h, true);
    }

    // ------------------------------------------------------------------
    // Верификация реального запуска: верхняя активность через dumpsys
    // ------------------------------------------------------------------

    /** Вывод короткой shell-команды из процесса UserService (uid 2000). */
    private static String execDump(String cmd) {
        java.lang.Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/sh", "-c", cmd).start();
            java.io.InputStream is = p.getInputStream();
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[8192];
            long deadline = android.os.SystemClock.elapsedRealtime() + 2500L;
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                int avail = is.available();
                if (avail > 0) {
                    int n = is.read(b, 0, Math.min(avail, b.length));
                    if (n > 0) buf.write(b, 0, n);
                } else if (!isAlive(p)) {
                    int tail = is.read(b);
                    if (tail > 0) buf.write(b, 0, tail);
                    break;
                }
                Thread.sleep(20);
            }
            p.destroy();
            return buf.toString("UTF-8");
        } catch (Throwable t) {
            if (p != null) p.destroy();
            return "";
        }
    }

    private static boolean isAlive(java.lang.Process p) {
        try {
            p.exitValue();
            return false;
        } catch (IllegalThreadStateException running) {
            return true;
        }
    }

    /**
     * Верхняя (resumed) активность сейчас: «pkg/cls» или null, если определить
     * не удалось. Источники: dumpsys activity activities (topResumedActivity /
     * mResumedActivity), затем dumpsys window (mCurrentFocus) — набор строк
     * различается между версиями Android и прошивками (Vivo OriginOS).
     */
    private String topActivityNow() {
        String top = ShortcutAction.parseTopActivity(execDump("dumpsys activity activities"));
        if (top != null) return top;
        String out = execDump("dumpsys window windows");
        if (out.isEmpty()) out = execDump("dumpsys window");
        top = ShortcutAction.parseTopActivity(out);
        if (top != null) return top;
        // Третий источник (Vivo/OriginOS пишут top-activity в другом месте):
        // «dumpsys activity top» печатает строки «ACTIVITY pkg/cls …» для
        // верхней активности каждой задачи — первая строка и есть текущая.
        return ShortcutAction.parseActivityTop(execDump("dumpsys activity top"));
    }

    /**
     * Ждём, пока сверху не окажется ожидаемая активность (до timeoutMs).
     * Результат: "OK:<верх>" — запуск подтверждён; иначе причина: что было
     * сверху. Разница «заявлено, но не подтвердилось» — главное оружие против
     * тихих ложных «успехов» (pi.send()/startActivity/startShortcut не
     * информируют о реальном запуске).
     */
    @Override
    public String verifyTop(String expectedPkg, String expectedCmp, long timeoutMs) {
        long deadline = android.os.SystemClock.elapsedRealtime() + Math.max(500L, timeoutMs);
        String top = null;
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            top = topActivityNow();
            if (top != null && ShortcutAction.launchVerified(expectedPkg, expectedCmp, top)) {
                return "OK:" + top;
            }
            try {
                Thread.sleep(350L);
            } catch (InterruptedException e) {
                break;
            }
        }
        return "активность не появилась; сверху: "
                + (top != null ? top : "определить не удалось");
    }

    /**
     * Заявленный запуск + верификация. Заявка: raw binder → публичный API.
     * Результат: "OK:<верх>" или причина (заявка не удалась / не подтвердилась).
     */
    private String launchAndVerify(String pkg, Runnable launch, String launchErrPrefix,
                                   String expectedCmp, long verifyMs) {
        try {
            launch.run();
        } catch (Throwable t) {
            lastStartError = launchErrPrefix + ActionRunner.safeMsg(t);
            return lastStartError;
        }
        String verdict = verifyTop(pkg, expectedCmp, verifyMs);
        if (verdict.startsWith("OK:")) return verdict;
        lastStartError = launchErrPrefix + "заявил успех, но " + verdict;
        return lastStartError;
    }

    // ------------------------------------------------------------------
    // Бизнес-методы: сначала публичный API из shell-контекста (DuoPress),
    // запасной путь — сырой binder и обычный контекст
    // ------------------------------------------------------------------

    @Override
    public List<ShortcutInfo> getShortcuts(String packageName) {
        List<ShortcutInfo> out = new ArrayList<>();
        boolean shellEmpty = false;
        // 1) Публичный LauncherApps из shell-контекста (точь-в-точь DuoPress:
        //    флаги 1035 = динамические + закреплённые + манифестные).
        //    ВАЖНО: если shell-контекст вернул ПУСТОЙ список, НЕ возвращаем его
        //    как окончательный — часть прошивок отдаёт пусто из публичного API
        //    и живой список из сырого binder'а; в 2.5.6 пустой список
        //    обрывал перечисление, и пикер/запуск не видели динамические
        //    ярлыки вовсе.
        try {
            LauncherApps.ShortcutQuery q = new LauncherApps.ShortcutQuery();
            q.setPackage(packageName);
            q.setQueryFlags(1035);
            List<ShortcutInfo> raw = shellLauncherApps().getShortcuts(q, userHandle());
            if (raw != null) {
                for (ShortcutInfo si : raw) {
                    if (si.isEnabled()) out.add(si);
                }
                if (!out.isEmpty()) return out;
                shellEmpty = true;
            }
        } catch (Throwable ignored) {
        }
        // 2) Сырой binder ILauncherApps с callingPackage=com.android.shell —
        //    выполняется и когда shell-контекст недоступен, и когда он вернул пусто.
        try {
            List<ShortcutInfo> viaRaw = new ArrayList<>();
            for (ShortcutInfo si : rawGetShortcuts(packageName)) {
                if (si.isEnabled()) viaRaw.add(si);
            }
            if (!viaRaw.isEmpty()) return viaRaw;
            if (!shellEmpty) out.addAll(viaRaw);
        } catch (Throwable ignored) {
        }
        if (shellEmpty) return out;
        // 3) Обычный контекст UserService — может отказать по uid пакета.
        try {
            LauncherApps.ShortcutQuery q = new LauncherApps.ShortcutQuery();
            q.setPackage(packageName);
            q.setQueryFlags(1035);
            List<ShortcutInfo> raw = launcherApps().getShortcuts(q, userHandle());
            if (raw != null) {
                for (ShortcutInfo si : raw) {
                    if (si.isEnabled() && !containsId(out, si.getId())) out.add(si);
                }
            }
        } catch (Throwable ignored2) {
        }
        return out;
    }

    /** Есть ли в списке ярлык с данным id (без equals по объекту). */
    private static boolean containsId(List<ShortcutInfo> list, String id) {
        if (id == null) return false;
        for (ShortcutInfo si : list) {
            if (id.equals(si.getId())) return true;
        }
        return false;
    }

    @Override
    public PendingIntent getShortcutIntent(String packageName, String shortcutId) {
        if (Build.VERSION.SDK_INT < 31) return null;
        // 1) Публичный LauncherApps.getShortcutIntent из shell-контекста.
        try {
            PendingIntent pi = shellLauncherApps()
                    .getShortcutIntent(packageName, shortcutId, null, userHandle());
            if (pi != null) return pi;
        } catch (Throwable ignored) {
        }
        // 2) Сырой binder ILauncherApps.
        try {
            PendingIntent pi = rawGetShortcutIntent(packageName, shortcutId);
            if (pi != null) return pi;
        } catch (Throwable ignored) {
        }
        // 3) Обычный контекст UserService (может отказать по uid пакета).
        try {
            return launcherApps().getShortcutIntent(packageName, shortcutId, null, userHandle());
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Прямой системный запуск ярлыка (используется на Android 11 и ниже —
     * точь-в-точь DuoPress: на 12+ запуск идёт через getShortcutIntent).
     * Сначала публичный API из shell-контекста, затем сырой binder.
     * Возвращает true ТОЛЬКО если система реально приняла запуск.
     * Причина последней неудачи сохраняется в lastStartError — её читает
     * getStartShortcutError() (транзакция 6).
     */
    @Override
    public boolean startShortcut(String packageName, String shortcutId) {
        lastStartError = null;
        // 1) Публичный LauncherApps.startShortcut из shell-контекста.
        try {
            shellLauncherApps().startShortcut(packageName, shortcutId, null, null, userHandle());
            return true;
        } catch (Throwable pubError) {
            // 2) Сырой binder ILauncherApps.
            try {
                rawStartShortcut(packageName, shortcutId);
                return true;
            } catch (Throwable rawError) {
                lastStartError = "публичный API: " + ActionRunner.safeMsg(pubError)
                        + "; raw binder: " + ActionRunner.safeMsg(rawError);
                return false;
            }
        }
    }

    @Override
    public String getStartShortcutError() {
        return lastStartError;
    }

    /**
     * Системный PendingIntent ярлыка, отправленный ВНУТРИ UserService (uid 2000)
     * с ВЕРИФИКАЦИЕЙ появления активности. Этот PendingIntent создан
     * system_server (LauncherAppsService создаёт его с clearCallingIdentity),
     * поэтому фоновые ограничения Android 12+ на send() НЕ действуют.
     * ВЕРИФИКАЦИЯ ОБЯЗАТЕЛЬНА: pi.send() не бросает исключений при тихом
     * отказе прошивки — раньше это давало «успех» без запуска.
     * Результат: "OK:<верх>" или причина отказа.
     */
    @Override
    public String sendShortcutIntentResult(String packageName, String shortcutId,
                                           String expectedComponent) {
        lastStartError = null;
        if (Build.VERSION.SDK_INT < 31) {
            lastStartError = "sendShortcutIntent требует Android 12+";
            return lastStartError;
        }
        try {
            // 1) Публичный LauncherApps.getShortcutIntent из shell-контекста (DuoPress).
            PendingIntent pi = null;
            Throwable pubErr = null;
            try {
                pi = shellLauncherApps()
                        .getShortcutIntent(packageName, shortcutId, null, userHandle());
            } catch (Throwable t) {
                pubErr = t;
            }
            // 2) Сырой binder ILauncherApps.
            if (pi == null) {
                try {
                    pi = rawGetShortcutIntent(packageName, shortcutId);
                } catch (Throwable ignored) {
                }
            }
            // 3) Обычный контекст UserService.
            if (pi == null) {
                try {
                    pi = launcherApps()
                            .getShortcutIntent(packageName, shortcutId, null, userHandle());
                } catch (Throwable t) {
                    if (pubErr != null) {
                        lastStartError = "getShortcutIntent: публичный " + ActionRunner.safeMsg(t)
                                + "; сырой: " + ActionRunner.safeMsg(pubErr);
                    }
                }
            }
            if (pi == null) {
                if (lastStartError == null) {
                    lastStartError = "getShortcutIntent вернул null (ярлык не найден или отключён)";
                }
                return lastStartError;
            }
            final PendingIntent piToSend = pi;
            return launchAndVerify(packageName, () -> {
                try {
                    piToSend.send(this.context, 0, null);
                } catch (Throwable t) {
                    throw new RuntimeException(t.getMessage() != null
                            ? t.getMessage() : t.getClass().getSimpleName(), t);
                }
            }, "sendShortcutIntent: ", expectedComponent, VERIFY_NEXT_MS);
        } catch (Throwable t) {
            lastStartError = "sendShortcutIntent: " + ActionRunner.safeMsg(t);
            return lastStartError;
        }
    }

    /**
     * Пересобранный РЕАЛЬНЫЙ интент ярлыка, запущенный startActivity из процесса
     * shell (uid 2000) с ВЕРИФИКАЦИЕЙ появления активности. Это путь, который
     * чинит СберПэй: у него в extra лежит вложенный
     * ru.sberbank.mobile.core.deeplink.DEEP_LINK_EXTRAS =
     * PersistableBundle[{from_app_shortcuts=true}] — am start вложенный Bundle
     * передать не умеет, поэтому при am-реконструкции Сбер открывал ссылку не
     * как ярлык приложения и показывал ошибку маршрута. Здесь же ShortcutAction
     * .buildIntentFromParts собирает настоящий Intent (действие/данные/флаги/
     * extra С ТИПАМИ, вложенные PersistableBundle — рекурсивно), и мы стартуем
     * его из uid 2000 — как am start у adb, без проверки прав ShortcutService.
     * ВЕРИФИКАЦИЯ ОБЯЗАТЕЛЬНА: startActivity не бросает исключений, даже если
     * приложение молча закрывает активность — раньше это давало ложный «успех».
     * Результат: "OK:<верх>" или причина отказа.
     */
    @Override
    public String startRebuiltIntentResult(String act, String dat, String cmp, String typ,
                                           String flg, String extras, String expectedPkg) {
        lastStartError = null;
        try {
            Intent i = ShortcutAction.buildIntentFromParts(act, dat, cmp, typ, flg, extras);
            if (i == null) {
                lastStartError = "в ярлыке нет ни действия, ни компонента — перевыберите ярлык";
                return lastStartError;
            }
            final Intent intent = i;
            return launchAndVerify(expectedPkg != null ? expectedPkg : (cmp != null
                            && cmp.contains("/") ? cmp.substring(0, cmp.indexOf('/')) : null),
                    () -> this.context.startActivity(intent), "startRebuiltIntent: ",
                    cmp, VERIFY_NEXT_MS);
        } catch (Throwable t) {
            lastStartError = "startRebuiltIntent: " + ActionRunner.safeMsg(t);
            return lastStartError;
        }
    }

    /**
     * Системный startShortcut с ВЕРИФИКАЦИЕЙ появления активности.
     * Публичный LauncherApps.startShortcut из shell-контекста (DuoPress), затем
     * сырой binder. Возвращает true и тогда, когда активность стартует и
     * мгновенно закрывается приложением (код результата
     * startActivitiesAsPackage «успешен»), поэтому без верификации цепочка
     * останавливалась на заявленном «успехе» — то самое «ошибок нет, ярлык
     * не запускается». Результат: "OK:<верх>" или причина отказа.
     */
    @Override
    public String startShortcutVerified(String packageName, String shortcutId,
                                        String expectedComponent) {
        // 1) Публичный LauncherApps.startShortcut из shell-контекста (DuoPress).
        Throwable pubError = null;
        try {
            shellLauncherApps().startShortcut(packageName, shortcutId, null, null, userHandle());
            return verifyTop(packageName, expectedComponent, VERIFY_FIRST_MS);
        } catch (Throwable t) {
            pubError = t;
        }
        // 2) Сырой binder ILauncherApps.
        try {
            rawStartShortcut(packageName, shortcutId);
            return verifyTop(packageName, expectedComponent, VERIFY_FIRST_MS);
        } catch (Throwable rawError) {
            lastStartError = "публичный API: " + ActionRunner.safeMsg(pubError)
                    + "; raw binder: " + ActionRunner.safeMsg(rawError);
            return lastStartError;
        }
    }

    @Override
    public Bitmap getIcon(ShortcutInfo info, int densityDpi, int sizePx) {
        if (info == null || info.getPackage() == null || info.getId() == null) return null;
        // 1) Публичный LauncherApps.getShortcutIconDrawable из shell-контекста.
        try {
            Drawable d = shellLauncherApps().getShortcutIconDrawable(info, densityDpi);
            if (d == null) return null;
            int w = d.getIntrinsicWidth();
            int h = d.getIntrinsicHeight();
            double scale = Math.max(0.001, (double) sizePx / Math.max(w, h));
            int bw = Math.max(1, Math.min(sizePx, (int) (w * scale)));
            int bh = Math.max(1, Math.min(sizePx, (int) (h * scale)));
            Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, bw, bh);
            d.draw(new Canvas(bmp));
            return bmp;
        } catch (Throwable ignored) {
        }
        // 2) Сырой binder — иконка ярлыка приходит целиком, без проверки пакета.
        try {
            Bitmap viaFd = rawGetShortcutIcon(info, sizePx);
            if (viaFd != null) return viaFd;
        } catch (Throwable ignored) {
        }
        // 3) Обычный контекст UserService — может отказать по uid пакета.
        try {
            Drawable d = launcherApps().getShortcutIconDrawable(info, densityDpi);
            if (d == null) return null;
            int w = d.getIntrinsicWidth();
            int h = d.getIntrinsicHeight();
            double scale = Math.max(0.001, (double) sizePx / Math.max(w, h));
            int bw = Math.max(1, Math.min(sizePx, (int) (w * scale)));
            int bh = Math.max(1, Math.min(sizePx, (int) (h * scale)));
            Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, bw, bh);
            d.draw(new Canvas(bmp));
            return bmp;
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        // ВАЖНО: проверку uid НЕЛЬЗЯ ставить в шапке onTransact — сервер Shizuku
        // (uid 2000) сам ходит в binder служебными транзакциями
        // (INTERFACE_TRANSACTION — запрос дескриптора), и SecurityException на
        // них ломает привязку. Как и в проверенном паттерне DuoPress, uid
        // проверяем только внутри бизнес-методов.
        if (code >= 1 && code <= 0xffffff) {
            data.enforceInterface(IShortcutUserService.DESCRIPTOR);
        }
        switch (code) {
            case 2: {
                checkCaller();
                List<ShortcutInfo> list = getShortcuts(data.readString());
                reply.writeNoException();
                reply.writeTypedList(list);
                return true;
            }
            case 3: {
                checkCaller();
                PendingIntent pi = getShortcutIntent(data.readString(), data.readString());
                reply.writeNoException();
                // Один nullable-маркер: writeTypedObject сам пишет 0/1 перед
                // объектом (сверено с клиентским readTypedObject). Прежний код
                // писал двойную метку — клиент разбирал PendingIntent со
                // смещением 4 байта, и launch уходил в fallback am start
                // («Сбер запускается, но ведёт не туда»).
                reply.writeTypedObject(pi, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                return true;
            }
            case 4: {
                checkCaller();
                boolean ok = startShortcut(data.readString(), data.readString());
                reply.writeNoException();
                reply.writeInt(ok ? 1 : 0);
                return true;
            }
            case 5: {
                checkCaller();
                ShortcutInfo si = Build.VERSION.SDK_INT >= 33
                        ? data.readTypedObject(ShortcutInfo.CREATOR)
                        : data.readParcelable(ShortcutInfo.class.getClassLoader());
                int density = data.readInt();
                int size = data.readInt();
                Bitmap bmp = si != null ? getIcon(si, density, size) : null;
                reply.writeNoException();
                if (bmp != null) {
                    reply.writeInt(1);
                    bmp.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                } else {
                    reply.writeInt(0);
                }
                return true;
            }
            case 6: {
                checkCaller();
                String err = getStartShortcutError();
                reply.writeNoException();
                reply.writeString(err);
                return true;
            }
            case 7: {
                checkCaller();
                String piResult = sendShortcutIntentResult(data.readString(), data.readString(),
                        data.readString());
                reply.writeNoException();
                reply.writeString(piResult);
                return true;
            }
            case 8: {
                checkCaller();
                String rebuiltResult = startRebuiltIntentResult(data.readString(),
                        data.readString(), data.readString(), data.readString(),
                        data.readString(), data.readString(), data.readString());
                reply.writeNoException();
                reply.writeString(rebuiltResult);
                return true;
            }
            case 9: {
                checkCaller();
                String verified = startShortcutVerified(data.readString(), data.readString(),
                        data.readString());
                reply.writeNoException();
                reply.writeString(verified);
                return true;
            }
            case 10: {
                checkCaller();
                String top = verifyTop(data.readString(), data.readString(), data.readLong());
                reply.writeNoException();
                reply.writeString(top);
                return true;
            }
            case IBinder.INTERFACE_TRANSACTION: {
                reply.writeString(IShortcutUserService.DESCRIPTOR);
                return true;
            }
            default:
                return super.onTransact(code, data, reply, flags);
        }
    }

    /** Вызовы принимаем только от uid нашего приложения. */
    private void checkCaller() {
        if (Binder.getCallingUid() != context.getApplicationInfo().uid
                && Binder.getCallingUid() != Process.myUid()) {
            throw new SecurityException("ShortcutUserService принимает вызовы только от своего приложения");
        }
    }
}
