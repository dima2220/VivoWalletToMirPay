package com.vivotomirpay.stub;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.net.Uri;
import android.os.Build;
import android.os.PersistableBundle;
import android.os.Process;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Запуск ярлыков приложений через Shizuku — приложение действует как shell
 * (как лаунчер), поэтому может запустить динамический/манифестный ярлык
 * любого приложения без роли лаунчера:
 *
 *   ILauncherApps.startShortcut(pkg, shortcutId, null, null, userHandle)
 * — binder сервиса "launcherapps" через ShizukuBinderWrapper + HiddenApiBypass
 * (ILauncherApps — @hide API).
 *
 * Список ярлыков берётся shell-командой `cmd shortcut get-shortcuts` (текстовый
 * вывод ShortcutManagerParser), поэтому работает и без реверс-инжиниринга AIDL.
 *
 * Молча открывать приложение целиком вместо ярлыка нельзя. КЛЮЧЕВОЕ ПРАВИЛО
 * 2.5.5: КАЖДЫЙ шаг запуска ВЕРИФИЦИРУЕТСЯ — после заявленного запуска сервис
 * опрашивает dumpsys и ждёт, пока верхняя активность не станет целевым
 * приложением (и целевым экраном, если компонент известен). Причина: все
 * системные вызовы «заявляют успех» молча — startShortcut возвращает true,
 * даже когда активность стартует и мгновенно закрывается приложением, а
 * pi.send()/startActivity() вообще не бросают исключений при тихом отказе
 * прошивки. Раньше это давало «ошибок нет, ярлык не запускается» — цепочка
 * останавливалась на первом ложном «успехе». Теперь заявленный успех без
 * подтверждения переводит цепочку к следующему способу и попадает в журнал.
 *
 * Цепочка запуска:
 *   1) ShortcutUserService — наш код внутри процесса Shizuku (uid 2000).
 *      ПАТТЕРН DUOPRESS (2.5.6): сервис создаёт shell-контекст
 *      context.createPackageContext("com.android.shell", INCLUDE_CODE |
 *      IGNORE_SECURITY) и берёт LauncherApps из НЕГО — callingPackage =
 *      com.android.shell совпадает с uid вызова (2000), а shell имеет
 *      ACCESS_SHORTCUTS, поэтому публичные getShortcuts / getShortcutIntent /
 *      startShortcut проходят все проверки системы. Порядок — как в DuoPress:
 *      на Android 12+ системный PendingIntent ярлыка приходит в приложение и
 *      отправляется send() из ВИДИМОЙ прозрачной активности (в том числе
 *      вложенные extra СберПэй не теряются — интент собран системой); резервы
 *      — send() внутри UserService и системный startShortcut; на Android 11- —
 *      startShortcut. На каждом шаге верификация (dumpsys-поллинг верхней
 *      активности): заявленный успех без подтверждения переводит цепочку
 *      дальше;
 *   2) тот же startShortcut/getShortcutIntent через ShizukuBinderWrapper
 *      из нашего процесса (если UserService не биндится) + верификация,
 *      если UserService всё-таки жив;
 *   3) ПЕРЕСБОРКА РЕАЛЬНОГО интента ярлыка из живых данных дамп-вывода
 *      (действие, данные, флаги, extra С ТИПАМИ — включая вложенные
 *      PersistableBundle, которых у СберПэй три: URI_PARAM, IS_INTERNAL
 *      и DEEP_LINK_EXTRAS{from_app_shortcuts=true}) и startActivity
 *      ИЗ ПРОЦЕССА shell (tx 8 UserService) + верификация. У shell старт
 *      активности работает как у adb (am start), но без потерь am-реконструкции:
 *      am не умеет передавать вложенные Bundle, поэтому раньше СберПэй
 *      открывался без DEEP_LINK_EXTRAS и показывал ошибку маршрута;
 *   4) пересобранный интент через `am start` от имени shell — запасной
 *      путь, если UserService не биндится (вложенные extra в am не
 *      выражаются — записывается предупреждение; честность am-запуска
 *      подтверждается строками Status/Activity из am start -W);
 *   5) прямая активность ярлыка, если она экспортирована (без Shizuku);
 *   6) честная причина неудачи ВЕЗДЕ (сверху-активность после каждого
 *      способа) в журнал — ничего не подменяем молча.
 */
public final class ShortcutAction {

    // ------------------------------------------------------------------
    // Верификация запуска: верхняя активность из dumpsys
    // ------------------------------------------------------------------

    /**
     * Верхняя активность в выводе dumpsys: topResumedActivity / mResumedActivity
     * (разделитель «=» или «:» зависит от версии Android), затем mCurrentFocus
     * из dumpsys window. Формат записи: ActivityRecord{… u0 pkg/cls t123}.
     */
    private static final Pattern P_TOP_RESUMED = Pattern.compile(
            "[\\w.]*ResumedActivity\\s*[=:]\\s*ActivityRecord\\{[^}]*\\bu0\\s+([\\w.]+)/([^\\s}]+)");
    private static final Pattern P_TOP_FOCUS = Pattern.compile(
            "mCurrentFocus=Window\\{[^}]*\\bu0\\s+([\\w.]+)/([^\\s}]+)");

    /** «pkg/cls» верхней активности из вывода dumpsys — null, если не удалось определить. */
    static String parseTopActivity(String dumpsysOut) {
        if (dumpsysOut == null || dumpsysOut.isEmpty()) return null;
        Matcher m = P_TOP_RESUMED.matcher(dumpsysOut);
        if (m.find()) return m.group(1) + "/" + m.group(2);
        m = P_TOP_FOCUS.matcher(dumpsysOut);
        if (m.find()) return m.group(1) + "/" + m.group(2);
        return null;
    }

    /** Строка «ACTIVITY pkg/cls …» из «dumpsys activity top» — Vivo/OriginOS
     *  не всегда пишут topResumedActivity/mCurrentFocus, но верхняя активность
     *  каждой задачи всегда перечислена строкой ACTIVITY. */
    private static final Pattern P_ACTIVITY_TOP = Pattern.compile(
            "(?m)^\\s*ACTIVITY\\s+([\\w.]+)/([^\\s{]+)");

    /** «pkg/cls» первой верхней активности из «dumpsys activity top» — null, если нет. */
    static String parseActivityTop(String dumpsysOut) {
        if (dumpsysOut == null || dumpsysOut.isEmpty()) return null;
        Matcher m = P_ACTIVITY_TOP.matcher(dumpsysOut);
        if (m.find()) return m.group(1) + "/" + expandClass(m.group(1), m.group(2));
        return null;
    }

    /**
     * Разворачивает класс активности: «.Cls» и «Cls» → «пакет.Cls».
     * В дамп-выводе и ActivityRecord класс часто пишется сокращённо.
     */
    static String expandClass(String pkg, String cls) {
        if (cls == null || cls.isEmpty()) return "";
        if (cls.startsWith(".")) return pkg + cls;
        if (!cls.contains(".")) return pkg + "." + cls;
        return cls;
    }

    /**
     * Разбор «pkg/.Cls» / «pkg/pkg2.Cls» / «pkg/Cls» без android.content.
     * ComponentName (в юнит-тестах он не замокан): возвращает {пакет, класс}
     * или null. Сокращённые формы разворачиваются: «.Cls» и «Cls» → «pkg.Cls».
     */
    static String[] unflattenComponent(String flat) {
        if (flat == null) return null;
        int slash = flat.indexOf('/');
        if (slash <= 0 || slash == flat.length() - 1) return null;
        String pkg = flat.substring(0, slash);
        String cls = expandClass(pkg, flat.substring(slash + 1));
        return cls.isEmpty() ? null : new String[]{pkg, cls};
    }

    /**
     * Верификация запуска: сверху должна быть активность ожидаемого пакета,
     * а если целевой компонент известен — именно он (Сбер при deeplink-маршруте
     * сам переключает экраны, поэтому проверяется КОНЕЧНЫЙ экран; до подтверждения
     * заявленный «успех» запуска не считается — раньше из-за этого ярлык
     * «не запускался» при честно записанном в журнал «успехе»).
     */
    static boolean launchVerified(String expectedPkg, String expectedCmp, String top) {
        if (top == null || expectedPkg == null || expectedPkg.isEmpty()) return false;
        int slash = top.indexOf('/');
        if (slash <= 0) return false;
        String topPkg = top.substring(0, slash);
        if (!expectedPkg.equals(topPkg)) return false;
        if (expectedCmp == null || expectedCmp.isEmpty() || "-".equals(expectedCmp)) return true;
        String[] want = unflattenComponent(expectedCmp);
        if (want == null) return true;
        String topCls = top.substring(slash + 1);
        // Совпадение полного имени; если прошивка пишет класс сокращённо —
        // сверяем развёрнутые имена, а при их несовпадении — простые (без пакета).
        String wantFull = expandClass(topPkg, want[1]);
        String gotFull = expandClass(topPkg, topCls);
        if (wantFull.equals(gotFull)) return true;
        String wantSimple = wantFull.substring(wantFull.lastIndexOf('.') + 1);
        String gotSimple = gotFull.substring(gotFull.lastIndexOf('.') + 1);
        return wantSimple.equals(gotSimple);
    }

    /** Результат UserService «OK:<верх>» — запуск подтверждён? */
    static boolean resultOk(String serviceResult) {
        return serviceResult != null && serviceResult.startsWith("OK:");
    }

    /**
     * Верификация запуска из НАШЕГО процесса — когда UserService недоступен
     * (bindUserService не удался), а binder Shizuku жив. Те же три источника
     * dumpsys, что и в ShortcutUserService.verifyTop, только shell-команды
     * идут через ShizukuHelper.runShell из нашего процесса.
     *
     * Раньше при svc==null шаги binder-каскада считались успешными БЕЗ проверки
     * (захардкоженный «OK:») — приложение рапортовало «запущено через
     * getShortcutIntent», хотя активность не появлялась: тихий BAL-блок прошивки
     * или мгновенное закрытие активности оставались невидимыми, и в отчёте
     * диагностики был ложный успех. Теперь проверяется реальная верхняя
     * активность, и при отказе цепочка честно идёт к следующему способу.
     * Результат: "OK:<верх>" или причина.
     */
    static String verifyTopFromApp(String expectedPkg, String expectedCmp, long timeoutMs) {
        long deadline = android.os.SystemClock.elapsedRealtime()
                + Math.max(500L, Math.min(Math.max(500L, timeoutMs),
                        Math.max(500L, budgetLeftMs())));
        String top = null;
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            top = parseTopActivity(
                    ShizukuHelper.runShell("dumpsys activity activities").stdOut);
            if (top == null) {
                String win = ShizukuHelper.runShell("dumpsys window windows").stdOut;
                if (win.isEmpty()) win = ShizukuHelper.runShell("dumpsys window").stdOut;
                top = parseActivityTop(win);
            }
            if (top == null) {
                top = parseActivityTop(ShizukuHelper.runShell("dumpsys activity top").stdOut);
            }
            if (top != null && launchVerified(expectedPkg, expectedCmp, top)) {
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

    /** Верхняя активность из результата UserService «OK:<верх>», иначе null. */
    static String topFromResult(String serviceResult) {
        return resultOk(serviceResult) ? serviceResult.substring(3) : null;
    }

    private static final Pattern P_ID = Pattern.compile("id=([^,}]+)");
    private static final Pattern P_SHORT = Pattern.compile("shortLabel=([^,}]*)");
    private static final Pattern P_LONG = Pattern.compile("longLabel=([^,}]*)");
    private static final Pattern P_CMP = Pattern.compile("cmp=([^,}\\s]+)");
    private static final Pattern P_ACT = Pattern.compile("act=([^,}\\s]+)");
    private static final Pattern P_DAT = Pattern.compile("dat=([^}\\s]+)");
    private static final Pattern P_ACTIVITY = Pattern.compile("activity=([^,}\\s]+)");
    private static final Pattern P_FLG = Pattern.compile("flg=0x([0-9a-fA-F]+)");
    private static final Pattern P_TYP = Pattern.compile("typ=([^,}\\s]+)");
    /** Ярлыковые флаги из шапки блока: flags=0x205 [Man Pin] → «Man Pin». */
    private static final Pattern P_SFLAGS = Pattern.compile("flags=0x[0-9a-fA-F]+ \\[([^\\]]*)\\]");
    /** disabledReason из блока (NOT_DISABLED / причина отключения ярлыка). */
    private static final Pattern P_DIS = Pattern.compile("disabledReason=([A-Z_0-9]+)");

    /** Один ярлык из списка: id + подпись + данные интента для прямого запуска. */
    public static class Entry {
        public final String id;
        public final String label;
        /** Активность ярлыка из интента (cmp=), если видна в выводе cmd. */
        public final String component;
        /** Действие интента ярлыка (act=), если видено. */
        public final String action;
        /** Данные интента ярлыка (dat=), если видены. */
        public final String data;
        /** Extra ярлыка — содержимое extras=Bundle[{…}] из дамп-вывода, "" если нет.
         *  Система хранит extra ОТДЕЛЬНО от интента и при штатном запуске
         *  подставляет их обратно; без них приложения вида СберПэй открывают
         *  ссылку без нужных данных («по ссылке ничего не найдено»). */
        public final String extras;
        /** Флаги интента (flg=0x…), если видны в дампе. */
        public final String flags;
        /** MIME-тип интента (typ=), если виден в дампе. */
        public final String typ;
        /** Сырой текст блока ярлыка (для журнала); null у значений из выбора. */
        public String raw;
        /** Ярлыковые флаги из шапки дампа («Man Pin», «Dis Man Pin», «Pin») —
         *  для диагноза состояния ярлыка; null у значений из выбора. */
        public String sflags;
        /** disabledReason из дампа (NOT_DISABLED или причина) — null у значений из выбора. */
        public String disabledReason;

        Entry(String id, String label, String component, String action, String data,
              String flags, String typ, String extras) {
            this.id = id;
            this.label = label;
            this.component = component;
            this.action = action;
            this.data = data;
            this.flags = flags;
            this.typ = typ;
            this.extras = extras;
        }
    }

    private ShortcutAction() {
    }

    /** Итог последнего запуска ярлыка: true — ни один способ не сработал.
     *  Для всплывашки: короткая — успех, длинная — неудача с причиной. */
    private static volatile boolean sLastLaunchFailed = false;

    /** true — последний запуск ярлыка не удался ни одним способом. */
    public static boolean isLastLaunchFailed() {
        return sLastLaunchFailed;
    }

    // ------------------------------------------------------------------
    // Бюджет времени каскада и пошаговый отчёт (диагностика)
    // ------------------------------------------------------------------

    /**
     * Общий бюджет времени каскада запуска с момента вызова run().
     * Прозрачная активность держится ~11 с (SwipeEntryActivity) / 12 с (меню);
     * после её закрытия send() системного PendingIntent из нашего процесса
     * блокируется ограничением фоновых запусков Android 12+ МОЛЧА — и
     * «лишние» способы начинают срабатывать в фоне, где заведомо не сработают,
     * только увеличивая серию повторных запусков, которую троттлят прошивки.
     * Поэтому после исчерпания бюджета оставшиеся системные способы
     * пропускаются с честной записью в отчёт/журнал.
     */
    private static final long CASCADE_BUDGET_MS = 8500L;
    /** Бюджет пост-проверки dumpsys после успешного send() — только для
     *  журнала, на итог запуска НЕ влияет (как в DuoPress, где проверки нет). */
    private static final long POSTCHECK_MS = 1200L;
    private static volatile long sCascadeDeadline = 0L;

    /** Остался ли бюджет каскада (запускаться в фоне после закрытия активность бессмысленно). */
    static boolean budgetLeft() {
        long d = sCascadeDeadline;
        return d != 0L && android.os.SystemClock.elapsedRealtime() < d;
    }

    /** Оставшееся время бюджета, мс (0 — бюджет исчерпан или не начат). */
    static long budgetLeftMs() {
        long d = sCascadeDeadline;
        long now = android.os.SystemClock.elapsedRealtime();
        return d == 0L ? 0L : Math.max(0L, d - now);
    }

    /** Пошаговый отчёт последнего запуска — для экрана «Диагностика ярлыка». */
    private static volatile String sLastStepReport = "";

    /** Отчёт по шагам последнего каскада запуска (по строке на шаг). */
    public static String lastStepReport() {
        return sLastStepReport;
    }

    /**
     * Список ярлыков приложения (динамические + манифестные + pinned +
     * кэшированные: --flags 31 = 15|FLAG_MATCH_CACHED). Пустой список —
     * у приложения нет ярлыков или команда недоступна.
     * Блокирующая shell-работа — вызывать из фонового потока.
     *
     * ВАЖНО: `cmd shortcut get-shortcuts` печатает ярлык БЛОКОМ строк — шапка
     * с id=/shortLabel=..., затем «intents=0:», и только на СЛЕДУЮЩИХ строках
     * дамп Intent { act=... dat=... cmp=... }. Поэтому парсим по блокам: от
     * строки с id= до следующей такой строки, регулярки — по всему блоку.
     */
    public static List<Entry> listShortcuts(Context context, String pkg) {
        List<Entry> out = new ArrayList<>();
        // Реальный список ShortcutInfo от LauncherApps (наш код в процессе
        // shell через UserService): честные подписи и компонент из системы,
        // без разбора текстового дамп-вывода.
        if (ShizukuHelper.isUsable() && ShortcutServiceClient.bind(context)) {
            try {
                IShortcutUserService svc = ShortcutServiceClient.service();
                if (svc != null) {
                    for (ShortcutInfo si : svc.getShortcuts(pkg)) {
                        if (out.size() >= 20) break;
                        Entry e = fromShortcutInfo(si);
                        if (e != null) out.add(e);
                    }
                    if (!out.isEmpty()) return out;
                }
            } catch (Throwable ignored) {
                // фолбэк — текстовый дамп
            }
        }
        // Фолбэк: текстовый вывод `cmd shortcut get-shortcuts` — работает,
        // даже если UserService недоступен.
        ShizukuHelper.ShellResult r = ShizukuHelper.runShell(
                "cmd shortcut get-shortcuts --user 0 --flags 31 " + pkg);
        if (!r.ok() || r.stdOut.isEmpty()) {
            return out;
        }
        String[] lines = r.stdOut.split("\n");
        List<Integer> starts = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (P_ID.matcher(lines[i]).find()) starts.add(i);
        }
        starts.add(lines.length); // конец последнего блока
        for (int b = 0; b < starts.size() - 1 && out.size() < 20; b++) {
            StringBuilder block = new StringBuilder();
            for (int i = starts.get(b); i < starts.get(b + 1); i++) {
                block.append(lines[i]).append('\n');
            }
            String text = block.toString();
            Entry e = parseBlock(text);
            if (e != null && out.size() < 20) {
                out.add(e);
            }
        }
        return out;
    }

    /**
     * Разбор одного блока ярлыка из дамп-вывода в Entry; null — не распознан.
     *
     * Формат блока (ShortcutInfo.toDumpString, одно поле на строке):
     *   ShortcutInfo {id=..., flags=0x… […]
     *     packageName=…
     *     activity=ComponentInfo{пакет/.Класс}
     *     shortLabel=…, resId=…
     *     …
     *     intents=[Intent { act=… dat=… typ=… flg=0x… cmp=… }/PersistableBundle[{k=v, …}], …]
     *     extras=PersistableBundle[{…}] или null
     *     iconRes=…, bitmapPath=…, iconUri=…
     *   }
     *
     * Ключевые детали, подтверждённые исходниками AOSP:
     *   — система запускает ПОСЛЕДНИЙ интент массива (ShortcutInfo.getIntent()),
     *     поэтому берём последний блок "Intent {…}";
     *   — extra ярлыка лежат НЕ в "extras=" (короткратный PersistableBundle), а
     *     в per-intent PersistableBundle СРАЗУ ПОСЛЕ закрывающей скобки интента
     *     (ShortcutInfo.fixUpIntentExtras() вынимает extra из интента и хранит
     *     отдельно). Большинство приложений задают extra через setIntent(),
     *     поэтому "extras=…" у них null — раньше перечисление искало только
     *     "extras=", теряло extra, и приложения вида СберПэй открывали
     *     ссылку без данных («выдает ошибку»).
     */
    static Entry parseBlock(String text) {
        String id = firstGroup(P_ID.matcher(text));
        if (id.isEmpty()) return null;
        String shortL = firstGroup(P_SHORT.matcher(text));
        String longL = firstGroup(P_LONG.matcher(text));
        // Дамп печатает null-поля словом «null» — не принимаем его за подпись.
        String label = !longL.isEmpty() && !"null".equals(longL) ? longL
                : !shortL.isEmpty() && !"null".equals(shortL) ? shortL
                : id;
        if (label.isEmpty() || "null".equals(label)) label = id;

        // Данные запуска — из ПОСЛЕДНЕГО интента массива (так делает система).
        String cmp;
        String act;
        String dat;
        String typ;
        String flags;
        String extras;
        int[] intentRange = lastIntentRange(text);
        if (intentRange != null) {
            String intentText = text.substring(intentRange[0], intentRange[1]);
            act = firstGroup(P_ACT.matcher(intentText));
            dat = firstGroup(P_DAT.matcher(intentText));
            if (dat.endsWith(",")) {
                dat = dat.substring(0, dat.length() - 1);
            }
            cmp = firstGroup(P_CMP.matcher(intentText));
            typ = firstGroup(P_TYP.matcher(intentText));
            flags = firstGroup(P_FLG.matcher(intentText));
            extras = extractIntentExtras(text, intentRange[1]);
        } else {
            // Интента в дампе нет — остаёмся на старом разборе всего блока.
            act = firstGroup(P_ACT.matcher(text));
            dat = firstGroup(P_DAT.matcher(text));
            if (dat.endsWith(",")) {
                dat = dat.substring(0, dat.length() - 1);
            }
            cmp = firstGroup(P_CMP.matcher(text));
            typ = firstGroup(P_TYP.matcher(text));
            flags = firstGroup(P_FLG.matcher(text));
            extras = extractExtras(text);
        }
        if (cmp.isEmpty()) {
            // У ярлыка всегда есть активность-владелец (activity=) — годится
            // для запуска, если в дампе интента не видно cmp=.
            cmp = firstGroup(P_ACTIVITY.matcher(text));
        }
        if (cmp.startsWith("ComponentInfo{")) {
            // activity=/cmp= может печататься как ComponentInfo{пакет/.Класс} —
            // для am start -n нужен голый «пакет/класс».
            cmp = cmp.substring("ComponentInfo{".length());
        }
        // Per-intent extra важнее короткратного "extras=": именно его подставляет
        // система при штатном запуске (ShortcutInfo.getIntent()). Если per-intent
        // нет — пробуем короткратный.
        if (extras == null) {
            extras = extractExtras(text);
        }
        Entry e = new Entry(id, label, cmp, act, dat, flags, typ, extras);
        Matcher sflags = P_SFLAGS.matcher(text);
        e.sflags = sflags.find() ? sflags.group(1).trim() : null;
        Matcher dis = P_DIS.matcher(text);
        e.disabledReason = dis.find() ? dis.group(1) : null;
        return e;
    }

    /**
     * Диапазон [начало, конец) тела ПОСЛЕДНЕГО "Intent {…}" в блоке — скобки
     * считаем (внутри бывает ComponentInfo{…}). null — интентов в блоке нет.
     */
    private static int[] lastIntentRange(String text) {
        int start = -1;
        int from = 0;
        while (true) {
            int idx = text.indexOf("Intent {", from);
            if (idx < 0) break;
            start = idx;
            from = idx + 8;
        }
        if (start < 0) return null;
        int open = start + "Intent {".length() - 1; // на '{'
        int depth = 0;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) return new int[]{open + 1, i};
            }
        }
        return null;
    }

    /**
     * Per-intent extra: текст сразу после закрывающей скобки интента —
     * "/PersistableBundle[{k=v, …}]" (или "/Bundle[…]", "/null"). Скобки
     * считаем, значения с вложенными Bundle/массивами читаются целиком.
     * null — extra нет.
     */
    private static String extractIntentExtras(String text, int intentEnd) {
        int pos = intentEnd + 1; // за '}'
        if (pos >= text.length() || text.charAt(pos) != '/') return null;
        int bundleStart = pos + 1;
        int b = -1;
        int from = bundleStart;
        while (true) {
            int idx = text.indexOf("Bundle[", from);
            if (idx < 0) break;
            // Только если между '}' интента и "Bundle[" нет других полей —
            // иначе это лишний Bundle из следующих полей блока.
            String between = text.substring(bundleStart, idx);
            if (between.isEmpty() || between.matches("Persistable|")) {
                b = idx;
                break;
            }
            from = idx + 7;
        }
        if (b < 0) return null; // "/null" или другой текст — extra нет
        int open = b + "Bundle[".length() - 1;
        int depth = 0;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '[' || c == '{' || c == '(') {
                depth++;
            } else if (c == ']' || c == '}' || c == ')') {
                depth--;
                if (depth == 0) return text.substring(open + 1, i);
            }
        }
        return null;
    }

    /** Entry из настоящего ShortcutInfo (список приходит от LauncherApps
     *  в ShortcutUserService) — без разбора текста дамп-вывода. */
    private static Entry fromShortcutInfo(ShortcutInfo si) {
        try {
            CharSequence shortL = si.getShortLabel();
            CharSequence longL = si.getLongLabel();
            String label = longL != null && longL.length() > 0 ? longL.toString()
                    : shortL != null && shortL.length() > 0 ? shortL.toString()
                    : si.getId();
            Intent intent = si.getIntent();
            // Целевой компонент — из ИНТЕНТА ярлыка (QrActivity и т.п.), а НЕ
            // activity-владелец: у Сбера владельцем динамического ярлыка является
            // сплэш/лаунчер-активность, и реконструкция am start с ней открывала
            // главный экран приложения вместо экрана ярлыка («ярлык не запускается»).
            // Система при штатном запуске берёт компонент именно из интента.
            String cmp;
            if (intent != null && intent.getComponent() != null) {
                cmp = intent.getComponent().flattenToString();
            } else if (si.getActivity() != null) {
                cmp = si.getActivity().flattenToString();
            } else {
                cmp = "";
            }
            String act = intent != null && intent.getAction() != null
                    ? intent.getAction() : "";
            String dat = intent != null && intent.getDataString() != null
                    ? intent.getDataString() : "";
            // extra лежат в PersistableBundle отдельно от интента (так же, как
            // в дамп-выводе) — в строку {k=v, …} для fallback-пути am start.
            PersistableBundle ex = si.getExtras();
            if (ex != null && ex.size() > 0) {
                StringBuilder sb = new StringBuilder("{");
                for (String key : ex.keySet()) {
                    if (sb.length() > 1) sb.append(", ");
                    Object v = ex.get(key);
                    sb.append(key).append("=").append(v != null ? String.valueOf(v) : "null");
                }
                sb.append("}");
                return new Entry(si.getId(), label, cmp, act, dat, "", "", sb.toString());
            }
            return new Entry(si.getId(), label, cmp, act, dat, "", "", null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String firstGroup(Matcher m) {        if (m.find()) {
            String g = m.group(1);
            return g == null ? "" : g.trim();
        }
        return "";
    }

    /**
     * Содержимое extras=Bundle[…] из блока ярлыка: текст между внешними
     * квадратными скобками (напр. «{key=value, flag=true}»), null если extra нет.
     * Префикс может быть «Bundle[» или «PersistableBundle[» — ищем «Bundle[».
     */
    private static String extractExtras(String text) {
        int idx = text.indexOf("extras=");
        while (idx >= 0) {
            int b = text.indexOf("Bundle[", idx);
            if (b >= 0 && b - idx <= 40) {
                int open = b + "Bundle[".length() - 1;
                int depth = 0;
                for (int i = open; i < text.length(); i++) {
                    char c = text.charAt(i);
                    if (c == '[') {
                        depth++;
                    } else if (c == ']') {
                        depth--;
                        if (depth == 0) return text.substring(open + 1, i);
                    }
                }
                return null;
            }
            idx = text.indexOf("extras=", idx + 7);
        }
        return null;
    }

    /**
     * Запуск конкретного ярлыка: parts = {pkg, shortcutId, компонент, действие,
     * данные, подпись, extra}. Возвращает человекочитаемый статус для журнала.
     * Обёртка: задаёт бюджет времени каскада и сохраняет пошаговый отчёт
     * (ShortcutAction.lastStepReport()) — экран «Диагностика ярлыка» показывает
     * его рядом с журналом, чтобы тихий отказ был виден без logcat.
     */
    public static String run(Context context, Intent sourceIntent, String id, String[] parts) {
        sCascadeDeadline = android.os.SystemClock.elapsedRealtime() + CASCADE_BUDGET_MS;
        StringBuilder steps = new StringBuilder();
        try {
            return runCascade(context, sourceIntent, id, parts, steps);
        } finally {
            sLastStepReport = steps.toString();
        }
    }

    /**
     * Тело каскада запуска. Порядок цепочки (каждый шаг — только если предыдущий не сработал):
     *   0) актуализация id: если сохранённого ярлыка в системе больше нет,
     *      но есть ярлык с той же подписью — запускаем его (Сбер перевыпускает
     *      динамические ярлыки при обновлениях);
     *   1) КАК В DUOPRESS (Android 12+): системный getShortcutIntent из
     *      UserService + send() из нашего приложения; на Android 14+ — с
     *      BAL-опцией MODE_BACKGROUND_ACTIVITY_START_ALLOWED. Основной способ:
     *      выполняется ПЕРВЫМ, пока наша прозрачная активность видима и
     *      бюджет не потрачен (на устройстве пользователя DuoPress так
     *      запускает ВСЕ ярлыки стабильно);
     *   2) системный startShortcut из UserService (единственный способ на
     *      Android 11-, страховка на 12+);
     *   3) системный getShortcutIntent + send() из ПРОЦЕССА shell (UserService,
     *      uid 2000 — у shell свой путь запуска, как у am start) — работает,
     *      даже когда наша прозрачная активность уже закрылась;
     *   4) те же startShortcut/getShortcutIntent сырым binder'ом из нашего
     *      процесса (ShizukuBinderWrapper) — если UserService не биндится,
     *      а binder Shizuku жив;
     *   5) ПЕРЕСОБРАННЫЙ интент ярлыка через startActivity из процесса shell
     *      (extra с типами, включая вложенные PersistableBundle СберПэй);
     *   6) пересобранный интент через `am start` от имени shell — запасной
     *      путь, если UserService не биндится (вложенные extra в am не
     *      выражаются — записывается предупреждение; честность am-запуска
     *      подтверждается строками Status/Activity из am start -W);
     *   7) прямая активность ярлыка, если она экспортирована (без Shizuku);
     *   8) честная причина неудачи ВЕЗДЕ (сверху-активность после каждого
     *      способа) в журнал — ничего не подменяем молча.
     *   После исчерпания бюджета (CASCADE_BUDGET_MS) системные способы
     *   пропускаются — фоновые повторные запуски бессмысленны и троттлятся.
     */
    private static String runCascade(Context context, Intent sourceIntent, String id,
                                     String[] parts, StringBuilder steps) {
        sLastLaunchFailed = false;
        if (parts == null) {
            sLastLaunchFailed = true;
            String bad = context.getString(R.string.log_shortcut_bad_id);
            PrefsHelper.saveTriggerLog(context, sourceIntent, id, bad);
            return bad;
        }
        String pkg = parts[0];
        String shortcutId = parts[1];
        String cmp = parts.length > 2 ? dashToNull(parts[2]) : null;
        String act = parts.length > 3 ? dashToNull(parts[3]) : null;
        String dat = parts.length > 4 ? dashToNull(parts[4]) : null;
        String extras = parts.length > 6 ? dashToNull(parts[6]) : null;

        if (!ShizukuHelper.isUsable()) {
            // Shizuku недоступен: прямой запуск (если активность экспортирована)
            // или честная запись в журнал — молча ничего не подменяем.
            steps.append(context.getString(R.string.diag_shizuku_off)).append('\n');
            String direct = tryDirectComponent(context, pkg, cmp);
            if (direct != null) {
                steps.append(context.getString(R.string.diag_a_direct)).append(" → OK\n");
                String msg = context.getString(R.string.log_shortcut_direct_ok, direct);
                PrefsHelper.saveTriggerLog(context, sourceIntent, id, msg);
                return msg;
            }
            sLastLaunchFailed = true;
            String msg = context.getString(R.string.log_shortcut_no_shizuku);
            PrefsHelper.saveTriggerLog(context, sourceIntent, id, msg);
            return msg;
        }
        steps.append(context.getString(R.string.diag_shizuku_on,
                safeVersion())).append('\n');

        // 0) Актуализация id ярлыка и живые данные ярлыка. Сбер публикует ярлыки
        //    СберПэй динамически (qr_launcher_shortcut_id,
        //    sber_pay_nfc_payment_shortcut_id) и после обновления может
        //    перевыпустить ярлык с другим id или отключить его: тогда система
        //    отвечает ShortcutNotFoundException на ВСЕ системные способы, и
        //    ярлык «вообще не запускается», хотя у остальных всё работает.
        //    Живые данные перечитываются ДО запуска: они нужны не только для
        //    пересборки интента, но и для верификации запуска (ожидаемый
        //    компонент экрана). Источник 1 — дамп cmd (в нём есть per-intent
        //    extra, которых нет в публичном ShortcutInfo); источник 2 —
        //    реальный ShortcutInfo от LauncherApps через UserService.
        IShortcutUserService svc = null;
        if (ShortcutServiceClient.bind(context)) {
            svc = ShortcutServiceClient.service();
        }
        steps.append(context.getString(R.string.diag_bind,
                svc != null ? "OK" : ShortcutServiceClient.lastBindError(),
                ShortcutServiceClient.lastBindMs())).append('\n');
        List<Entry> liveAll = fetchLiveEntries(pkg);
        Entry live = pickEntryById(liveAll, shortcutId);
        String idNote = null;
        if (live == null) {
            // Сохранённого id в системе больше нет — ищем перевыпущенный ярлык:
            // сначала по сохранённой подписи, затем по действию+URI, затем по
            // компоненту (Сбер при переиздании обычно сохраняет и URI, и
            // компонент, но меняет подпись или id).
            Entry alt = pickEntryByLabel(liveAll, parts.length > 5 ? parts[5] : null);
            if (alt == null) alt = pickEntryByUri(liveAll, act, dat);
            if (alt == null) alt = pickEntryByComponent(liveAll, cmp);
            if (alt == null && svc != null) {
                // Дампа нет — последний резерв: подпись из ShortcutInfo UserService.
                String byLabel = findShortcutIdByLabel(svc, pkg, shortcutId,
                        parts.length > 5 ? parts[5] : null);
                if (byLabel != null) {
                    idNote = context.getString(R.string.log_shortcut_id_changed, byLabel);
                    live = entryFromUserService(svc, pkg, byLabel);
                    if (live == null) live = new Entry(byLabel, parts.length > 5 ? parts[5] : "",
                            cmp == null ? "" : cmp, act == null ? "" : act,
                            dat == null ? "" : dat, "", "", extras);
                }
            } else if (alt != null) {
                idNote = context.getString(R.string.log_shortcut_id_changed, alt.id);
                live = alt;
            }
        }
        if (live == null && svc != null) {
            live = entryFromUserService(svc, pkg, shortcutId);
        }
        String effectiveId = live != null ? live.id : shortcutId;
        if (idNote == null && live != null && !live.id.equals(shortcutId)) {
            idNote = context.getString(R.string.log_shortcut_id_changed, live.id);
        }
        String useAct = live != null ? live.action : act;
        String useDat = live != null ? live.data : dat;
        String useCmp = live != null && !live.component.isEmpty() ? live.component : cmp;
        String useTyp = live != null ? live.typ : null;
        String useFlags = live != null ? live.flags : null;
        String useExtras = live != null ? live.extras : extras;
        String sourceNote = context.getString(live != null
                ? R.string.log_shortcut_live : R.string.log_shortcut_saved);
        // Состояние ярлыка в системе — в отчёт сразу (отключён/удалён/не опубликован):
        // это первая проверка для «ошибок нет, ярлык не запускается».
        steps.append(context.getString(R.string.diag_state,
                live != null
                        ? (live.sflags != null ? "[" + live.sflags + "]" : "")
                          + (live.disabledReason != null && !"NOT_DISABLED".equals(live.disabledReason)
                                ? " disabled=" + live.disabledReason : "")
                        : "—")).append('\n');

        // 1) + 2) + 3): наш код внутри процесса Shizuku (uid 2000) — системные
        // startShortcut и PendingIntent ярлыка, каждый шаг с ВЕРИФИКАЦИЕЙ
        // реального появления активности: заявленный «успех» без запуска
        // (startShortcut возвращает true при мгновенно закрытой активности,
        // pi.send() вообще не бросает исключений) больше не останавливает
        // цепочку — именно это давало «ошибок нет, ярлык не запускается».
        // ПОРЯДОК внутри — как в 2.5.5 (startShortcut первым, PendingIntent
        // вторым/третьим): см. runCascade-док.
        String errUserService = launchViaUserService(context, sourceIntent, id, pkg,
                effectiveId, useCmp, steps);
        if (errUserService == null) {
            return null; // журнал уже записан launchViaUserService
        }
        // 4) Те же системные вызовы сырым binder'ом из нашего процесса —
        //    запасной путь, если bindUserService не удался, а binder Shizuku жив.
        String errBinderStart;
        if (budgetLeft()) {
            long t0 = android.os.SystemClock.elapsedRealtime();
            errBinderStart = startShortcutViaBinder(pkg, effectiveId);
            if (errBinderStart == null) {
                String binderVerdict = svc != null
                        ? svc.verifyTop(pkg, useCmp, ShortcutUserService.VERIFY_NEXT_MS)
                        : verifyTopFromApp(pkg, useCmp, ShortcutUserService.VERIFY_NEXT_MS);
                steps.append(context.getString(R.string.diag_a_bstart,
                        binderVerdict.startsWith("OK:") ? "OK" : binderVerdict,
                        android.os.SystemClock.elapsedRealtime() - t0)).append('\n');
                if (binderVerdict.startsWith("OK:")) {
                    String msg = withNote(context.getString(R.string.log_shortcut_ok, effectiveId), idNote);
                    PrefsHelper.saveTriggerLog(context, sourceIntent, id, msg);
                    return msg;
                }
                errBinderStart = "startShortcut заявил успех, но " + binderVerdict;
            } else {
                steps.append(context.getString(R.string.diag_a_bstart, errBinderStart,
                        android.os.SystemClock.elapsedRealtime() - t0)).append('\n');
            }
        } else {
            errBinderStart = "бюджет исчерпан";
            steps.append(context.getString(R.string.diag_budget_skip,
                    context.getString(R.string.diag_a_bstart_short))).append('\n');
        }
        String errBinderPi;
        if (budgetLeft()) {
            long t1 = android.os.SystemClock.elapsedRealtime();
            PendingIntent piFallback = shortcutIntentViaBinder(pkg, effectiveId);
            if (piFallback != null) {
                // send() и верификация — РАЗДЕЛЬНЫЕ try: раньше падение
                // верификации (svc.verifyTop) помечалось как «send() не удался»
                // и прятало настоящий вердикт запуска.
                String sendErr = null;
                try {
                    // BAL-опции и здесь: Android 14+ блокирует и резервную
                    // отправку без MODE_BACKGROUND_ACTIVITY_START_ALLOWED.
                    sendShortcutPi(context, piFallback);
                } catch (Throwable t) {
                    sendErr = "send() не удался: " + ActionRunner.safeMsg(t);
                }
                if (sendErr == null) {
                    String piVerdict;
                    try {
                        piVerdict = svc != null
                                ? svc.verifyTop(pkg, useCmp, ShortcutUserService.VERIFY_NEXT_MS)
                                : verifyTopFromApp(pkg, useCmp, ShortcutUserService.VERIFY_NEXT_MS);
                    } catch (Throwable vt) {
                        piVerdict = "верификация не удалась: " + ActionRunner.safeMsg(vt);
                    }
                    steps.append(context.getString(R.string.diag_a_bpi,
                            piVerdict.startsWith("OK:") ? "OK" : piVerdict,
                            android.os.SystemClock.elapsedRealtime() - t1)).append('\n');
                    if (piVerdict.startsWith("OK:")) {
                        String msgPi = withNote(context.getString(R.string.log_shortcut_pi_ok, effectiveId,
                                context.getString(R.string.log_shortcut_how_binder)), idNote);
                        PrefsHelper.saveTriggerLog(context, sourceIntent, id, msgPi);
                        return msgPi;
                    }
                    errBinderPi = "send() заявил успех, но " + piVerdict;
                } else {
                    errBinderPi = sendErr;
                    steps.append(context.getString(R.string.diag_a_bpi, errBinderPi,
                            android.os.SystemClock.elapsedRealtime() - t1)).append('\n');
                }
            } else {
                errBinderPi = "getShortcutIntent через binder недоступен";
                steps.append(context.getString(R.string.diag_a_bpi, errBinderPi,
                        android.os.SystemClock.elapsedRealtime() - t1)).append('\n');
            }
        } else {
            errBinderPi = "бюджет исчерпан";
            steps.append(context.getString(R.string.diag_budget_skip,
                    context.getString(R.string.diag_a_bpi_short))).append('\n');
        }
        // 5) ПЕРЕСБОРКА РЕАЛЬНОГО интента и запуск из процесса shell (UserService,
        //    tx 8) с ВЕРИФИКАЦИЕЙ: действие/данные/флаги/extra с типами — включая
        //    вложенные PersistableBundle (у СберПэй: ru.sberbank.mobile.core.deeplink.
        //    DEEP_LINK_EXTRAS{from_app_shortcuts=true}). am start вложенные
        //    Bundle передать не умеет, поэтому СберПэй без этого extra
        //    показывает «ошибка», а пересборка в процессе shell даёт интент
        //    ПОБИТОВО равный системному. Старт из uid 2000 работает как
        //    am start у adb — без проверки прав ShortcutService.
        String errRebuilt = "UserService недоступен";
        if (svc != null && budgetLeft()) {
            long t2 = android.os.SystemClock.elapsedRealtime();
            // Вызов обёрнут: любая транспортная ошибка UserService превращается
            // в строку отчёта, и цепочка ДОХОДИТ до резервных способов (am start,
            // прямая активность) вместо краха всего каскада.
            String res;
            try {
                res = svc.startRebuiltIntentResult(useAct, useDat, useCmp, useTyp, useFlags,
                        useExtras, pkg);
            } catch (Throwable tr) {
                res = "вызов UserService не удался: " + ActionRunner.safeMsg(tr);
            }
            steps.append(context.getString(R.string.diag_a_rebuilt,
                    res != null && resultOk(res) ? "OK" : (res == null || res.isEmpty()
                            ? "вернул пусто" : res),
                    android.os.SystemClock.elapsedRealtime() - t2)).append('\n');
            if (resultOk(res)) {
                String msg = withNote(context.getString(R.string.log_shortcut_rebuilt_ok,
                        effectiveId, topFromResult(res)), idNote) + "\n" + sourceNote;
                PrefsHelper.saveTriggerLog(context, sourceIntent, id, msg);
                return msg;
            }
            errRebuilt = res != null && !res.isEmpty()
                    ? res : "startRebuiltIntent вернул false";
        } else if (svc != null) {
            steps.append(context.getString(R.string.diag_budget_skip,
                    context.getString(R.string.diag_a_rebuilt_short))).append('\n');
        }
        // 6) Пересобранный интент ярлыка через am start от имени shell:
        //    у shell есть START_ANY_ACTIVITY, экспортированность не важна.
        //    Extra ярлыка пересобираем из дамп-вывода — система хранит их
        //    отдельно от интента, и без них приложение открывается,
        //    но не на нужный экран. ОГРАНИЧЕНИЕ am: вложенные Bundle
        //    (DEEP_LINK_EXTRAS СберПэй) передать нельзя — они попадают
        //    только в путь 4 (пересборка в UserService); если сюда дошли,
        //    UserService уже недоступен, и это записано в отказе выше.
        AmResult am = startViaAm(useAct, useDat, useCmp,
                live != null ? live.typ : null,
                useExtras,
                live != null ? live.flags : null);
        if (am.err == null) {
            steps.append(context.getString(R.string.diag_a_am, "OK: " + am.detail)).append('\n');
            // В журнал идёт вся реконструкция: команда, источник данных,
            // строки Status/Activity из am start -W и сырой блок ярлыка из
            // дамп-вывода. По одному скриншоту журнала видно и что передали,
            // и что за ярлык был.
            String raw = live != null ? live.raw : "";
            String body = am.cmd + "; " + sourceNote
                    + (am.detail.isEmpty() ? "" : "; " + am.detail)
                    + (raw.isEmpty() ? "" : "\nБлок ярлыка: " + raw);
            String msg = withNote(context.getString(R.string.log_shortcut_am_ok, body), idNote);
            PrefsHelper.saveTriggerLog(context, sourceIntent, id, msg);
            return msg;
        }
        steps.append(context.getString(R.string.diag_a_am, am.err)).append('\n');
        // 7) Прямая активность ярлыка (экспортированная), без Shizuku.
        String direct = tryDirectComponent(context, pkg, cmp);
        if (direct != null) {
            steps.append(context.getString(R.string.diag_a_direct)).append(" → OK\n");
            String msg = context.getString(R.string.log_shortcut_direct_ok, direct);
            PrefsHelper.saveTriggerLog(context, sourceIntent, id, msg);
            return msg;
        }
        steps.append(context.getString(R.string.diag_a_direct)).append(" → —\n");
        // 8) Все способы не сработали — честная причина в журнал и всплывашку:
        // точный отказ прошивки + состояние ярлыка в системе (отключён Слером,
        // удалён или не опубликован) + факт смены id.
        sLastLaunchFailed = true;
        String state = diagnoseShortcutState(context, pkg, effectiveId);
        String msg = withNote(context.getString(R.string.log_shortcut_fallback,
                errUserService, errBinderStart + "; " + errBinderPi, errRebuilt, am.err), idNote);
        if (state != null) {
            msg = msg + "\n" + state;
        }
        steps.append(context.getString(R.string.diag_final, msg)).append('\n');
        PrefsHelper.saveTriggerLog(context, sourceIntent, id, msg);
        return msg;
    }

    /** Добавляет к сообщению журнала заметки о смене id ярлыка (если была). */
    private static String withNote(String msg, String note) {
        return note == null ? msg : msg + "\n" + note;
    }

    /** Версия сервера Shizuku для отчёта диагностики («?» — недоступно).
     *  Попутно показывает uid сервера: 2000 — ADB-режим (штатный путь),
     *  0 — root-режим (shell-контекст недоступен, работает сырой binder). */
    private static String safeVersion() {
        try {
            String v = "v" + rikka.shizuku.Shizuku.getVersion();
            try {
                int uid = rikka.shizuku.Shizuku.getUid();
                v += ", uid=" + uid + (uid == 2000 ? " (ADB)" : uid == 0 ? " (root)" : "");
            } catch (Throwable ignored) {
            }
            return v;
        } catch (Throwable t) {
            return "?";
        }
    }

    /**
     * Поиск актуального ярлыка по сохранённой подписи: приложение-владелец
     * может перевыпустить ярлык с другим id (СберБанк делает это при обновлении
     * — динамические ярлыки СберПэй публикуются заново из кода). Возвращает id
     * живого ярлыка с той же подписью, если сохранённого id в системе уже нет;
     * иначе null.
     */
    private static String findShortcutIdByLabel(IShortcutUserService svc, String pkg,
            String savedId, String savedLabel) {
        if (svc == null || savedLabel == null || savedLabel.trim().isEmpty()) return null;
        try {
            boolean savedExists = false;
            String byLabel = null;
            for (ShortcutInfo si : svc.getShortcuts(pkg)) {
                String sid = si.getId();
                if (sid == null) continue;
                if (sid.equals(savedId)) savedExists = true;
                if (byLabel == null && !sid.equals(savedId)
                        && (eqLabel(si.getShortLabel(), savedLabel)
                                || eqLabel(si.getLongLabel(), savedLabel))) {
                    byLabel = sid;
                }
            }
            if (!savedExists && byLabel != null) return byLabel;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean eqLabel(CharSequence label, String saved) {
        if (label == null) return false;
        String a = label.toString().trim();
        return !a.isEmpty() && a.equalsIgnoreCase(saved.trim());
    }

    /**
     * Entry из настоящего ShortcutInfo (живой список от LauncherApps через
     * UserService) — резерв, когда дамп cmd недоступен или ярлыка в нём нет.
     * Per-intent extra система в ShortcutInfo не отдаёт (они есть только в
     * дамп-выводе), поэтому для запуска дамп предпочтительнее.
     */
    private static Entry entryFromUserService(IShortcutUserService svc, String pkg,
            String shortcutId) {
        try {
            for (ShortcutInfo si : svc.getShortcuts(pkg)) {
                if (shortcutId.equals(si.getId())) return fromShortcutInfo(si);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Человеческий диагноз состояния ярлыка в системе по дамп-выводу —
     * добавляется к финальному отказу цепочки запуска. Так в журнале сразу
     * видно, что случилось с ярлыком Сбера (отключён/удалён/не опубликован).
     */
    private static String diagnoseShortcutState(Context context, String pkg, String shortcutId) {
        try {
            ShizukuHelper.ShellResult r = ShizukuHelper.runShell(
                    "cmd shortcut get-shortcuts --user 0 --flags 31 " + pkg);
            if (!r.ok() || r.stdOut.isEmpty()) return null;
            String[] lines = r.stdOut.split("\n");
            List<Integer> starts = new ArrayList<>();
            for (int i = 0; i < lines.length; i++) {
                if (P_ID.matcher(lines[i]).find()) starts.add(i);
            }
            starts.add(lines.length);
            for (int b = 0; b < starts.size() - 1; b++) {
                StringBuilder block = new StringBuilder();
                for (int i = starts.get(b); i < starts.get(b + 1); i++) {
                    block.append(lines[i]).append('\n');
                }
                String text = block.toString();
                if (!firstGroup(P_ID.matcher(text)).equals(shortcutId)) continue;
                String sflags = firstGroup(P_SFLAGS.matcher(text));
                String dis = firstGroup(P_DIS.matcher(text));
                boolean disabledNow = sflags.contains("Dis")
                        && (dis.isEmpty() || !"NOT_DISABLED".equals(dis));
                if (disabledNow) {
                    return context.getString(
                            dis.isEmpty() || "NOT_DISABLED".equals(dis)
                                    ? R.string.log_shortcut_state_disabled_noreason
                                    : R.string.log_shortcut_state_disabled, dis);
                }
                if (!sflags.contains("Dyn") && !sflags.contains("Man")) {
                    return context.getString(R.string.log_shortcut_state_no_dynamic, sflags);
                }
                return null;
            }
            return context.getString(R.string.log_shortcut_state_missing);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Запуск ярлыка через ShortcutUserService (наш код в процессе Shizuku):
     * сервис работает ТОЧЬ-В-ТОЧЬ как в DuoPress — публичный LauncherApps из
     * shell-контекста (createPackageContext("com.android.shell"),
     * callingPackage=com.android.shell, у shell есть ACCESS_SHORTCUTS),
     * поэтому публичные getShortcuts/getShortcutIntent/startShortcut проходят
     * все проверки системы (verifyCallingPackage, ensureShortcutPermission).
     *
     * ПОРЯДОК КАК В DUOPRESS (декомпилирован com.krayapp.duopress 2.5.5 —
     * у него ВСЕ ярлыки, включая СберПэй/MAX, запускаются стабильно):
     *   • Android 12+ — ОДИН основной способ, ровно как в DuoPress:
     *     getShortcutIntent из UserService (system_server сам собирает интент
     *     ярлыка со всеми extra) → send() ИЗ НАШЕГО приложения; на Android 14+
     *     — с ActivityOptions.setPendingIntentBackgroundActivityStartMode(
     *     MODE_BACKGROUND_ACTIVITY_START_ALLOWED): без этой опции Android 14+
     *     МОЛЧА блокирует старт активностей. Системный startShortcut в
     *     DuoPress на 12+ вообще запрещён («Check failed.»);
     *   • Android 11- — системный startShortcut из UserService (в DuoPress
     *     это единственный способ до Android 12);
     *   • страховки ПОСЛЕ дуопрессовских: startShortcut (12+), send()
     *     PendingIntent из процесса shell (работает и после закрытия
     *     нашей активности).
     * ВЕРИФИКАЦИЯ на итог НЕ влияет (в DuoPress её нет вовсе): send() без
     * исключения = успех; пост-проверка dumpsys из нашего процесса пишется
     * в журнал, повторных запусков и «ложных ошибок» больше нет.
     * null — успех (журнал уже записан), иначе человекочитаемая причина.
     */
    private static String launchViaUserService(Context context, Intent sourceIntent, String id,
                                               String pkg, String shortcutId, String expectedCmp,
                                               StringBuilder steps) {
        try {
            if (!ShortcutServiceClient.bind(context)) {
                return "bindUserService не удался: " + ShortcutServiceClient.lastBindError();
            }
            IShortcutUserService svc = ShortcutServiceClient.service();
            if (svc == null) {
                return "сервис ярлыков не привязан: " + ShortcutServiceClient.lastBindError();
            }
            // 1) DUOPRESS (Android 12+): системный PendingIntent ярлыка,
            //    отправленный из нашего приложения; на Android 14+ — с
            //    BAL-опцией MODE_BACKGROUND_ACTIVITY_START_ALLOWED.
            //    ПЕРВЫЙ способ: активность ещё видима, бюджет ещё не потрачен.
            String piErr = "недоступен";
            if (Build.VERSION.SDK_INT >= 31) {
                long t0 = android.os.SystemClock.elapsedRealtime();
                PendingIntent pi = null;
                Throwable gErr = null;
                try {
                    pi = svc.getShortcutIntent(pkg, shortcutId);
                } catch (Throwable t) {
                    gErr = t;
                }
                if (pi == null) {
                    // UserService не дал PendingIntent — тот же getShortcutIntent
                    // сырым binder'ом ILauncherApps из нашего процесса.
                    pi = shortcutIntentViaBinder(pkg, shortcutId);
                }
                if (pi != null) {
                    try {
                        sendShortcutPi(context, pi);
                        long ms = android.os.SystemClock.elapsedRealtime() - t0;
                        // Пост-проверка только для журнала: на итог НЕ влияет —
                        // send() без исключения считается успехом (как в DuoPress).
                        String outcome;
                        try {
                            String verdict = verifyTopFromApp(pkg, expectedCmp, POSTCHECK_MS);
                            outcome = verdict.startsWith("OK:")
                                    ? context.getString(R.string.diag_ok_short) + ": " + verdict.substring(3)
                                    : "send() выполнен; " + verdict;
                        } catch (Throwable vt) {
                            outcome = "send() выполнен; проверка не удалась: "
                                    + ActionRunner.safeMsg(vt);
                        }
                        steps.append(context.getString(R.string.diag_a_piapp, outcome, ms)).append('\n');
                        String msg = context.getString(R.string.log_shortcut_pi_ok, shortcutId,
                                context.getString(R.string.log_shortcut_how_pi));
                        PrefsHelper.saveTriggerLog(context, sourceIntent, id, msg);
                        return null;
                    } catch (Throwable t) {
                        piErr = "send() не удался: " + ActionRunner.safeMsg(t);
                        steps.append(context.getString(R.string.diag_a_piapp, piErr,
                                android.os.SystemClock.elapsedRealtime() - t0)).append('\n');
                    }
                } else {
                    piErr = gErr != null
                            ? "getShortcutIntent: " + ActionRunner.safeMsg(gErr)
                            : "getShortcutIntent вернул null (UserService и binder)";
                    steps.append(context.getString(R.string.diag_a_piapp, piErr,
                            android.os.SystemClock.elapsedRealtime() - t0)).append('\n');
                }
            }
            // 2) Системный startShortcut из UserService: единственный способ на
            //    Android 11-, страховка на 12+ (в DuoPress на 12+ он запрещён).
            String startErr;
            {
                long t0 = android.os.SystemClock.elapsedRealtime();
                String res = svc.startShortcutVerified(pkg, shortcutId, expectedCmp);
                long ms = android.os.SystemClock.elapsedRealtime() - t0;
                if (resultOk(res)) {
                    steps.append(context.getString(R.string.diag_a_start,
                            context.getString(R.string.diag_ok_short) + ": " + topFromResult(res),
                            ms)).append('\n');
                    String msg = context.getString(R.string.log_shortcut_verified_ok, shortcutId,
                            context.getString(R.string.log_shortcut_how_start), topFromResult(res));
                    PrefsHelper.saveTriggerLog(context, sourceIntent, id, msg);
                    return null;
                }
                startErr = res != null && !res.isEmpty() ? res : "вернул false";
                steps.append(context.getString(R.string.diag_a_start, startErr, ms)).append('\n');
            }
            // 3) Системный PendingIntent ярлыка, отправленный ВНУТРИ UserService
            //    (uid 2000): у shell свой путь запуска (как am start у adb) —
            //    работает и после закрытия нашей активности.
            String piSendErr = "sendShortcutIntent недоступен";
            if (Build.VERSION.SDK_INT >= 31 && budgetLeft()) {
                long t1 = android.os.SystemClock.elapsedRealtime();
                String res = svc.sendShortcutIntentResult(pkg, shortcutId, expectedCmp);
                long ms = android.os.SystemClock.elapsedRealtime() - t1;
                if (resultOk(res)) {
                    steps.append(context.getString(R.string.diag_a_pisend,
                            context.getString(R.string.diag_ok_short) + ": " + topFromResult(res),
                            ms)).append('\n');
                    String msg = context.getString(R.string.log_shortcut_verified_ok, shortcutId,
                            context.getString(R.string.log_shortcut_how_pi_send), topFromResult(res));
                    PrefsHelper.saveTriggerLog(context, sourceIntent, id, msg);
                    return null;
                }
                piSendErr = res != null && !res.isEmpty() ? res : "вернул false";
                steps.append(context.getString(R.string.diag_a_pisend, piSendErr, ms)).append('\n');
            } else if (!budgetLeft()) {
                piSendErr = "бюджет исчерпан";
                steps.append(context.getString(R.string.diag_budget_skip,
                        context.getString(R.string.diag_a_pisend_short))).append('\n');
            }
            return "PendingIntent (DuoPress): " + piErr + "; startShortcut: " + startErr
                    + "; PendingIntent из shell: " + piSendErr;
        } catch (Throwable t) {
            return ActionRunner.safeMsg(t);
        }
    }

    /**
     * Отправка системного PendingIntent ярлыка из нашего приложения — ровно
     * как в DuoPress (z0.n): на Android 14+ С ОБЯЗАТЕЛЬНОЙ опцией
     * ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED — без неё
     * Android 14+ МОЛЧА блокирует старт активностей (создатель PendingIntent —
     * целевое приложение, привилегий лаунчера у нас нет). На 13- — обычная
     * send(): старт разрешён, пока наша прозрачная активность видима.
     */
    private static void sendShortcutPi(Context context, PendingIntent pi)
            throws PendingIntent.CanceledException {
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                android.app.ActivityOptions opts = android.app.ActivityOptions.makeBasic();
                opts.setPendingIntentBackgroundActivityStartMode(
                        android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
                pi.send(opts.toBundle());
                return;
            } catch (NoSuchMethodError nse) {
                // Прошивка без send(Bundle)/опции — обычная отправка ниже.
            }
        }
        pi.send(context, 0, null);
    }

    /** «-» → null: плейсхолдер отсутствующей части в сохранённом значении. */
    private static String dashToNull(String s) {
        return (s == null || s.isEmpty() || "-".equals(s)) ? null : s;
    }

    /**
     * Общий каркас сырого binder-вызова ILauncherApps из нашего процесса
     * (binder заворачивается в ShizukuBinderWrapper — вызов идёт от uid shell).
     * Возвращает готовый объект или бросает исключение с причиной.
     */
    private static Object callLauncherApps(String method, String pkg, String shortcutId,
                                           Class<?> expectedReturn) throws Throwable {
        HiddenApiBypass.setHiddenApiExemptions(
                "Landroid/content/pm/ILauncherApps",
                "Landroid/content/pm/ILauncherApps$Stub");
        android.os.IBinder binder = new rikka.shizuku.ShizukuBinderWrapper(
                rikka.shizuku.SystemServiceHelper.getSystemService("launcherapps"));
        Class<?> iLa = Class.forName("android.content.pm.ILauncherApps");
        Object launcherApps = Class.forName("android.content.pm.ILauncherApps$Stub")
                .getMethod("asInterface", android.os.IBinder.class)
                .invoke(null, binder);

        // ВАЖНО: перебираем ВСЕ перегрузки метода и ДВА расклада String-слотов.
        // Порядок callingPackage→packageName→featureId→id (часть версий AOSP,
        // см. ILauncherApps.aidl) и callingPackage→featureId→packageName→id
        // (другие версии/прошивки) различается. Раньше брали первый попавшийся
        // метод и всегда клали packageName во второй String-слот: на прошивке
        // с другим порядком packageName уходил в featureId, система получала
        // packageName=null и вызов падал за 0 мс («неожиданная сигнатура»/false),
        // а цепочка уходила в заведомо худший fallback. Теперь опробуется каждый
        // вариант, а при полном провале в ошибку пишутся ВСЕ проверенные
        // сигнатуры с причинами — видно в отчёте диагностики.
        Object userHandle = Process.myUserHandle();
        StringBuilder tried = new StringBuilder();
        for (Method m : iLa.getDeclaredMethods()) {
            if (!method.equals(m.getName())) continue;
            Class<?>[] pt = m.getParameterTypes();
            boolean shellFirst = pt.length >= 2 && pt[0] == String.class;
            // HyperOS/Android 15+: startShortcut(IBinder token, String, …, int) —
            // 8 параметров с IBinder-токеном ПЕРВЫМ (диагностика v2.5.8:
            // «startShortcut/8 нет строкового слота»). Раньше такие сигнатуры
            // отбрасывались, и резервный путь startShortcut был мёртв на этих
            // прошивках. Теперь пробуем их с безымянным Binder()-токеном.
            boolean tokenFirst = pt.length >= 2 && pt[0] == android.os.IBinder.class;
            if (!shellFirst && !tokenFirst) {
                tried.append(method).append('/').append(pt.length)
                        .append("(нет строкового слота); ");
                continue;
            }
            int lastString = -1;
            int firstString = -1;
            int secondString = -1;
            for (int i = 1; i < pt.length; i++) {
                if (pt[i] == String.class) {
                    if (firstString < 0) firstString = i;
                    else if (secondString < 0) secondString = i;
                    lastString = i;
                }
            }
            if (lastString < 0) {
                tried.append(method).append('/').append(pt.length)
                        .append("(нет String id); ");
                continue;
            }
            // Вариант 1: packageName в первом String-слоте, featureId=null;
            // вариант 2: packageName во втором String-слоте, первый = featureId/null.
            for (int variant = 0; variant < 2; variant++) {
                if (variant == 1 && (secondString < 0 || secondString == lastString)) break;
                Object[] args = new Object[pt.length];
                boolean userDone = false;
                for (int i = 0; i < pt.length; i++) {
                    Class<?> t = pt[i];
                    if (i == 0) {
                        if (shellFirst) {
                            // callingPackage обязан принадлежать uid, от которого
                            // работает Shizuku-сервер (shell → com.android.shell).
                            // С нашим пакетом сервис отвечает SecurityException
                            // «Calling package name mismatch».
                            args[i] = "com.android.shell";
                        } else {
                            // IBinder-токен прошивки (HyperOS/Android 15+):
                            // пробуем безымянный токен — система либо примет,
                            // либо отклонит с честной причиной в отчёте.
                            args[i] = new android.os.Binder();
                        }
                    } else if (t == String.class) {
                        if (i == lastString) {
                            args[i] = shortcutId;
                        } else if (variant == 0) {
                            args[i] = (i == firstString) ? pkg : null;
                        } else {
                            args[i] = (i == secondString) ? pkg : null;
                        }
                    } else if (t == android.os.UserHandle.class && !userDone) {
                        args[i] = userHandle;
                        userDone = true;
                    } else if (t == int.class && !userDone) {
                        args[i] = 0;
                        userDone = true;
                    } else if (t == int.class) {
                        args[i] = 0;
                    } else {
                        args[i] = null; // Rect, Bundle и прочие опциональные параметры
                    }
                }
                try {
                    // Классы ILauncherApps сняты с скрытности в начале метода
                    // (setHiddenApiExemptions) — прямой invoke легален.
                    Object res = m.invoke(launcherApps, args);
                    if (Boolean.FALSE.equals(res)) {
                        tried.append(method).append('/').append(pt.length)
                                .append("[слот ").append(variant + 1).append("]=false; ");
                        continue;
                    }
                    return res;
                } catch (Throwable t2) {
                    tried.append(method).append('/').append(pt.length)
                            .append("[слот ").append(variant + 1).append("]=")
                            .append(ActionRunner.safeMsg(t2)).append("; ");
                }
            }
        }
        throw new IllegalStateException(method
                + ": все варианты сигнатуры отклонены системой. Проверено: "
                + (tried.length() == 0 ? "нет подходящих методов" : tried));
    }

    /**
     * Системный PendingIntent ярлыка через ILauncherApps.getShortcutIntent
     * (ShizukuBinderWrapper, callingPackage=com.android.shell). Запасной путь,
     * если bindUserService не сработал: binder Shizuku доступен, а UserService — нет.
     * null — не удалось; причина в журнале не нужна (цепочка продолжается).
     */
    private static PendingIntent shortcutIntentViaBinder(String pkg, String shortcutId) {
        try {
            if (Build.VERSION.SDK_INT < 31) return null;
            Object res = callLauncherApps("getShortcutIntent", pkg, shortcutId, null);
            return (PendingIntent) res;
        } catch (Throwable t) {
            return null;
        }
    }

    /** ILauncherApps.startShortcut через Shizuku; null — успех, иначе причина. */
    private static String startShortcutViaBinder(String pkg, String shortcutId) {
        try {
            Object res = callLauncherApps("startShortcut", pkg, shortcutId, null);
            // Часть прошивок возвращает boolean, часть — void.
            boolean ok = (res == null) || Boolean.TRUE.equals(res);
            return ok ? null : "startShortcut вернул false (подробности в logcat)";
        } catch (Throwable t) {
            return ActionRunner.safeMsg(t);
        }
    }

    /** Результат am start: err == null — успех; cmd — команда; detail — строки
     *  «Status:»/«Activity:» из вывода am start -W (для журнала). */
    private static class AmResult {
        final String err;
        final String cmd;
        final String detail;

        AmResult(String err, String cmd, String detail) {
            this.err = err;
            this.cmd = cmd;
            this.detail = detail == null ? "" : detail;
        }
    }

    /**
     * am start от имени shell (через Shizuku) — запуск пересобранного интента
     * ярлыка. Команда исполняется через /system/bin/sh -c, поэтому значения
     * act/dat/cmp и extra ОБЯЗАНЫ быть в кавычках: в URI ярлыков встречаются
     * & и ? (sberpay://…?a=1&b=2) — без кавычек shell разрывает команду на &,
     * и am получает обрезанный URI (открывается приложение, но не нужный
     * экран). Флаг -W: am ждёт завершения запуска и печатает «Status: ok» /
     * «Status: error(…)» и «Activity: …» — по ним отличаем настоящий успех от
     * «Starting:», которое am печатает даже при ошибке, и видим, ЧЬЯ
     * активность реально получила интент.
     */
    private static AmResult startViaAm(String act, String dat, String cmp, String typ,
                                       String extras, String flags) {
        try {
            if ((act == null || act.isEmpty()) && (cmp == null || cmp.isEmpty())) {
                return new AmResult(
                        "в ярлыке нет ни действия, ни компонента — перевыберите ярлык",
                        null, null);
            }
            StringBuilder cmd = new StringBuilder("am start --user 0");
            if (act != null && !act.isEmpty()) cmd.append(" -a ").append(shQuote(act));
            if (dat != null && !dat.isEmpty()) cmd.append(" -d ").append(shQuote(dat));
            if (cmp != null && !cmp.isEmpty()) cmd.append(" -n ").append(shQuote(cmp));
            if (typ != null && !typ.isEmpty()) cmd.append(" -t ").append(shQuote(typ));
            if (flags != null && !flags.isEmpty()) {
                try {
                    long f = Long.parseLong(flags, 16);
                    if (f != 0) cmd.append(" -f 0x").append(Long.toHexString(f));
                } catch (NumberFormatException ignored) {
                    // не hex — флаги из дамп-вывода разобрать нельзя, запускаем без них
                }
            }
            appendExtras(cmd, extras);
            cmd.append(" -W");
            ShizukuHelper.ShellResult r = ShizukuHelper.runShell(cmd.toString());
            String statusLine = lineStartingWith(r.stdOut, "Status:");
            String activityLine = lineStartingWith(r.stdOut, "Activity:");
            String out = (r.stdOut + "\n" + r.stdErr).toLowerCase();
            boolean started = r.stdOut.contains("Starting");
            boolean failed = out.contains("error") || out.contains("exception");
            boolean statusOk = statusLine.startsWith("Status: ok");
            // Есть «Status: ok» — успех (am честно дождался запуска). Если -W не
            // поддержан и строки Status нет — старая эвристика по отсутствию ошибок.
            boolean success = r.ok() && started
                    && (statusOk || (statusLine.isEmpty() && !failed));
            String detail = (statusLine.isEmpty() ? "" : statusLine)
                    + (activityLine.isEmpty() ? "" : " " + activityLine);
            if (success) return new AmResult(null, cmd.toString(), detail);
            String why = r.errorText();
            if (why.isEmpty() && !statusLine.isEmpty()) why = statusLine;
            if (why.isEmpty()) why = firstLine(r.stdOut);
            if (why.isEmpty()) why = "код выхода " + r.exitCode;
            return new AmResult("am start: " + why + " (команда: " + cmd + ")",
                    cmd.toString(), detail);
        } catch (Throwable t) {
            return new AmResult(ActionRunner.safeMsg(t), null, null);
        }
    }

    /** Флаги --es/--ei/--ez… для extra ярлыка (строка вида Bundle[{k=v,…}]). */
    private static void appendExtras(StringBuilder cmd, String extrasRaw) {
        if (extrasRaw == null || extrasRaw.isEmpty() || "-".equals(extrasRaw)) return;
        for (String[] kv : parseBundlePairs(extrasRaw)) {
            String flag = amExtraFlag(kv[0], kv[1]);
            if (flag != null) cmd.append(' ').append(flag);
        }
    }

    /**
     * Пары key=value из содержимого Bundle[{k=v, k2=v2}]: разрезаем по запятым
     * нулевой глубины (скобки учитываются), битые пары пропускаем.
     */
    private static List<String[]> parseBundlePairs(String inner) {
        List<String[]> out = new ArrayList<>();
        if (inner == null) return out;
        inner = inner.trim();
        if (inner.startsWith("{") && inner.endsWith("}")) {
            inner = inner.substring(1, inner.length() - 1);
        }
        int depth = 0;
        int start = 0;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (c == '{' || c == '[' || c == '(') {
                depth++;
            } else if (c == '}' || c == ']' || c == ')') {
                depth--;
            } else if (c == ',' && depth == 0) {
                addPair(out, inner.substring(start, i));
                start = i + 1;
            }
        }
        addPair(out, inner.substring(start));
        return out;
    }

    private static void addPair(List<String[]> out, String pair) {
        pair = pair.trim();
        if (pair.isEmpty()) return;
        int eq = pair.indexOf('=');
        if (eq <= 0) return;
        String k = pair.substring(0, eq).trim();
        String v = pair.substring(eq + 1).trim();
        if (!k.matches("[A-Za-z0-9_.$-]+") || v.isEmpty() || "null".equals(v)) return;
        out.add(new String[]{k, v});
    }

    /**
     * Флаг am start для одной пары extra. Тип в Bundle.toString() НЕ виден:
     * String «123» и Integer 123 печатаются одинаково. Банковские id/токены —
     * строки, а числовые extra обычно безопасно переживают дефолт, поэтому
     * передаём всё строкой: getStringExtra() возвращает значение, а
     * getIntExtra() на строке просто даёт дефолт (0) — маршрут не ломается на
     * null. true/false → --ez (Boolean-строки редки), массивы и вложенные
     * объекты (в значении есть «[» или «{») пропускаем — am их всё равно
     * не передаст.
     */
    /**
     * Внутренность вложенного Bundle-значения: «PersistableBundle[{k=v}]» /
     * «Bundle[{k=v}]» → текст между внешними скобками; не Bundle — null.
     * Скобки считаем — внутри бывают глубже (Bundle в Bundle).
     *
     * Это НЕ только косметика: у СберПэй в per-intent extra лежит вложенный
     * ru.sberbank.mobile.core.deeplink.DEEP_LINK_EXTRAS=PersistableBundle
     * [{from_app_shortcuts=true}] — без него Сбер открывает ссылку не как
     * ярлык приложения и показывает ошибку маршрута. am start вложенный
     * Bundle передать не умеет, а сборка реального интента (tx 8) — умеет.
     */
    static String nestedBundleInner(String v) {
        if (v == null) return null;
        String prefix;
        if (v.startsWith("PersistableBundle[")) prefix = "PersistableBundle[";
        else if (v.startsWith("Bundle[")) prefix = "Bundle[";
        else return null;
        int open = prefix.length() - 1; // на '['
        int depth = 0;
        for (int i = open; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '[' || c == '{') {
                depth++;
            } else if (c == ']' || c == '}') {
                depth--;
                if (depth == 0) return v.substring(open + 1, i);
            }
        }
        return null;
    }

    /**
     * Сборка РЕАЛЬНОГО интента ярлыка из разобранных частей дамп-вывода /
     * ShortcutInfo: действие, данные, MIME, компонент, флаги и extra С ТИПАМИ.
     * В отличие от am-реконструкции здесь передаются и вложенные
     * PersistableBundle (см. nestedBundleInner) — интент получается побитово
     * равен системному, собранному ShortcutInfo.getIntent().
     * null — в ярлыке нет ни действия, ни компонента.
     */
    static Intent buildIntentFromParts(String act, String dat, String cmp, String typ,
                                       String flags, String extras) {
        if ((act == null || act.isEmpty()) && (cmp == null || cmp.isEmpty())) return null;
        Intent i = new Intent();
        if (act != null && !act.isEmpty()) i.setAction(act);
        if (dat != null && !dat.isEmpty()) {
            try {
                Uri u = Uri.parse(dat);
                if (typ != null && !typ.isEmpty()) {
                    i.setDataAndType(u, typ);
                } else {
                    i.setData(u);
                }
            } catch (Throwable ignored) {
                // битый URI — запускаем без данных
            }
        } else if (typ != null && !typ.isEmpty()) {
            i.setType(typ);
        }
        if (cmp != null && !cmp.isEmpty()) {
            ComponentName cn = ComponentName.unflattenFromString(cmp);
            if (cn != null) {
                i.setComponent(cn);
            }
        }
        if (flags != null && !flags.isEmpty()) {
            try {
                long f = Long.parseLong(flags, 16);
                if (f != 0) i.addFlags((int) f);
            } catch (NumberFormatException ignored) {
                // не hex — флаги из дамп-вывода разобрать нельзя
            }
        }
        // Запуск из неактивити-контекста (UserService процесса shell) требует
        // NEW_TASK — системный startShortcut добавляет его так же.
        if ((i.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) == 0) {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        appendTypedExtras(i, extras);
        return i;
    }

    /**
     * Extra с ТИПАМИ в реальный интент: true/false → boolean, вложенные
     * PersistableBundle/Bundle → настоящий PersistableBundle (рекурсивно,
     * значения «null» пропускаются), остальное → строка. Числовые extra
     * остаются строками — как в am-реконструкции: тип в дамп-выводе не виден,
     * а строки безопасно читаются getStringExtra и не ломают маршрут.
     */
    static void appendTypedExtras(Intent i, String extrasRaw) {
        if (extrasRaw == null || extrasRaw.isEmpty() || "-".equals(extrasRaw)) return;
        for (String[] kv : parseBundlePairs(extrasRaw)) {
            String k = kv[0];
            String v = kv[1];
            if ("true".equalsIgnoreCase(v)) {
                i.putExtra(k, true);
                continue;
            }
            if ("false".equalsIgnoreCase(v)) {
                i.putExtra(k, false);
                continue;
            }
            String nested = nestedBundleInner(v);
            if (nested != null) {
                PersistableBundle pb = buildPersistableBundle(nested);
                if (pb != null) {
                    i.putExtra(k, pb);
                    continue;
                }
            }
            i.putExtra(k, v);
        }
    }

    /**
     * Вложенный PersistableBundle из текста {k=v, …}: true/false → boolean,
     * вложенные Bundle — рекурсивно, остальное → строка.
     * null — ни одной пары разобрать не удалось.
     */
    static PersistableBundle buildPersistableBundle(String inner) {
        PersistableBundle pb = new PersistableBundle();
        boolean any = false;
        for (String[] kv : parseBundlePairs(inner)) {
            String k = kv[0];
            String v = kv[1];
            if ("true".equalsIgnoreCase(v)) {
                pb.putBoolean(k, true);
                any = true;
            } else if ("false".equalsIgnoreCase(v)) {
                pb.putBoolean(k, false);
                any = true;
            } else {
                String nested = nestedBundleInner(v);
                if (nested != null) {
                    PersistableBundle deep = buildPersistableBundle(nested);
                    if (deep != null) {
                        pb.putPersistableBundle(k, deep);
                        any = true;
                        continue;
                    }
                }
                pb.putString(k, v);
                any = true;
            }
        }
        return any ? pb : null;
    }

    private static String amExtraFlag(String k, String v) {
        String qk = shQuote(k);
        if ("true".equalsIgnoreCase(v) || "false".equalsIgnoreCase(v)) {
            return "--ez " + qk + " " + v.toLowerCase();
        }
        if (v.contains("[") || v.contains("{")) return null;
        return "--es " + qk + " " + shQuote(v);
    }

    /** Одинарные кавычки для shell-аргумента: ' → '\''. */
    private static String shQuote(String v) {
        return "'" + v.replace("'", "'\\''") + "'";
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        return (i < 0 ? s : s.substring(0, i)).trim();
    }

    /** Первая строка вывода с данным префиксом («Status:», «Activity:») — для журнала. */
    private static String lineStartingWith(String s, String prefix) {
        if (s == null) return "";
        for (String ln : s.split("\n")) {
            String t = ln.trim();
            if (t.startsWith(prefix)) return t;
        }
        return "";
    }

    /**
     * Живое чтение ВСЕХ ярлыков пакета при каждом запуске: выбор сохраняет только
     * указатель (пакет + id), а актуальные act/dat/cmp/flg/typ/extras берём из
     * дамп-вывода на месте — приложение могло обновить/переиздать ярлык после
     * выбора. Сырой текст блока кладётся в Entry.raw для журнала; пустой список —
     * дамп недоступен или в нём нет ни одного ярлыка.
     */
    private static List<Entry> fetchLiveEntries(String pkg) {
        List<Entry> out = new ArrayList<>();
        try {
            ShizukuHelper.ShellResult r = ShizukuHelper.runShell(
                    "cmd shortcut get-shortcuts --user 0 --flags 31 " + pkg);
            if (!r.ok() || r.stdOut.isEmpty()) return out;
            String[] lines = r.stdOut.split("\n");
            List<Integer> starts = new ArrayList<>();
            for (int i = 0; i < lines.length; i++) {
                if (P_ID.matcher(lines[i]).find()) starts.add(i);
            }
            starts.add(lines.length);
            for (int b = 0; b < starts.size() - 1; b++) {
                StringBuilder block = new StringBuilder();
                for (int i = starts.get(b); i < starts.get(b + 1); i++) {
                    block.append(lines[i]).append('\n');
                }
                String text = block.toString();
                Entry e = parseBlock(text);
                if (e != null) {
                    e.raw = text.replace(">>>", "> >");
                    out.add(e);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** Ярлык с точно таким же id из живого списка — null, если нет. */
    private static Entry pickEntryById(List<Entry> all, String shortcutId) {
        if (shortcutId == null) return null;
        for (Entry e : all) {
            if (shortcutId.equals(e.id)) return e;
        }
        return null;
    }

    /** Ярлык с той же подписью (короткой или длинной, без учёта регистра). */
    private static Entry pickEntryByLabel(List<Entry> all, String savedLabel) {
        if (savedLabel == null || savedLabel.trim().isEmpty()) return null;
        for (Entry e : all) {
            if (e.label != null && !e.label.isEmpty()
                    && e.label.trim().equalsIgnoreCase(savedLabel.trim())) return e;
        }
        return null;
    }

    /**
     * Ярлык с тем же действием и URI — Сбер при переиздании динамического
     * ярлыка обычно сохраняет содержимое интента, меняя только id/подпись.
     */
    private static Entry pickEntryByUri(List<Entry> all, String savedAct, String savedDat) {
        if (savedAct == null || savedAct.isEmpty()) return null;
        for (Entry e : all) {
            boolean actEq = savedAct.equalsIgnoreCase(e.action);
            boolean datEq = (savedDat == null || savedDat.isEmpty())
                    ? (e.data == null || e.data.isEmpty())
                    : savedDat.equalsIgnoreCase(e.data);
            if (actEq && datEq) return e;
        }
        return null;
    }

    /** Ярлык с тем же целевым компонентом (последний резерв поиска). */
    private static Entry pickEntryByComponent(List<Entry> all, String savedCmp) {
        if (savedCmp == null || savedCmp.isEmpty() || "-".equals(savedCmp)) return null;
        for (Entry e : all) {
            if (savedCmp.equalsIgnoreCase(e.component)) return e;
        }
        return null;
    }

    /** Прямой запуск активности ярлыка без Shizuku — только если она экспортирована. */
    private static String tryDirectComponent(Context context, String pkg, String activity) {
        if (activity == null || activity.isEmpty() || "-".equals(activity)) return null;
        try {
            android.content.pm.PackageManager pm = context.getPackageManager();
            android.content.pm.ActivityInfo ai =
                    pm.getActivityInfo(new android.content.ComponentName(pkg, activity), 0);
            if (ai == null || !ai.exported) return null;
            Intent i = new Intent();
            i.setClassName(pkg, ai.name);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            context.startActivity(i);
            return ai.name;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Есть ли у приложения ярлыки (быстрая проверка для подписей в пикере).
     * Возвращает количество или -1, если Shizuku недоступен.
     */
    public static int shortcutCount(Context context, String pkg) {
        if (!ShizukuHelper.isUsable()) return -1;
        return listShortcuts(context, pkg).size();
    }
}
