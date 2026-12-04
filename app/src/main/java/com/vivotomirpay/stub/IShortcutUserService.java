package com.vivotomirpay.stub;

import android.app.PendingIntent;
import android.content.pm.ShortcutInfo;
import android.graphics.Bitmap;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.Parcelable;

import java.util.List;

/**
 * Интерфейс «нашего кода в процессе shell»: сервис ShortcutUserService
 * запускается внутри процесса Shizuku (uid 2000) через bindUserService и
 * вызывает системный LauncherApps от имени shell. У shell есть доступ к
 * ярлыкам и к запуску неэкспортированных активностей — то же, что у штатного
 * лаунчера, поэтому ярлык запускается системой ЦЕЛИКОМ (синтент + extra),
 * без нашей реконструкции через am start.
 *
 * Проводной формат транзакций (повторяет проверенный паттерн DuoPress):
 *   2 — getShortcuts(pkg) → список ShortcutInfo;
 *   3 — getShortcutIntent(pkg, id) → PendingIntent (Android 12+);
 *   4 — startShortcut(pkg, id) → boolean (реально ли запущено);
 *   5 — getIcon(info, density, size) → Bitmap;
 *   6 — getStartShortcutError() → String|null: ПОЧЕМУ последняя операция
 *       запуска не сработала (SecurityException прошивки и т.п.) —
 *       без неё цепочка запуска не может объяснить отказ в журнале.
 *       Смысл: код последней неудавшейся операции (startShortcut /
 *       sendShortcutIntent / startRebuiltIntent);
 *   7 — sendShortcutIntentResult(pkg, id, cmp) → String: системный
 *       PendingIntent ярлыка, отправленный ВНУТРИ UserService (uid 2000),
 *       с ВЕРИФИКАЦИЕЙ реального появления активности. Создатель этого
 *       PendingIntent — system_server, поэтому фоновые ограничения Android
 *       12+ на send() не действуют — ярлык стартует из любого фона.
 *       Результат: "OK:<верхняя активность>" или причина отказа;
 *   8 — startRebuiltIntentResult(act, dat, cmp, typ, flg, extras, pkg)
 *       → String: пересобранный РЕАЛЬНЫЙ интент ярлыка (действие/данные/
 *       флаги/extra С ТИПАМИ, включая вложенные PersistableBundle — у
 *       СберПэй это DEEP_LINK_EXTRAS{from_app_shortcuts=true}, без
 *       которого Сбер показывает ошибку маршрута) запускается startActivity
 *       ИЗ ПРОЦЕССА shell + верификация: "OK:<верхняя активность>" или
 *       причина. Раньше метод возвращал boolean — startActivity не бросает
 *       исключение, даже если приложение молча закрывает активность, и
 *       цепочка останавливалась на «успехе» при чёрном экране;
 *   9 — startShortcutVerified(pkg, id, cmp) → String: системный startShortcut
 *       + верификация: "OK:<верхняя активность>" или причина. Верификация
 *       обязательна: ILauncherApps.startShortcut возвращает true и тогда,
 *       когда активность стартует и мгновенно закрывается приложением;
 *   10 — verifyTop(pkg, cmp, timeoutMs) → String: появилась ли сверху
 *       ожидаемая активность (polling dumpsys): "OK:<верхняя>" или причина.
 *       Используется для верификации send() из нашего процесса.
 *
 * Формат результата "OK:<верхняя активность>" — строка вида pkg/cls.
 */
public interface IShortcutUserService extends IInterface {

    String DESCRIPTOR = "com.vivotomirpay.stub.IShortcutUserService";

    /** Список включённых ярлыков пакета (динамические, закреплённые, манифестные). */
    List<ShortcutInfo> getShortcuts(String packageName);

    /** Системный PendingIntent ярлыка — интент собран системой из ShortcutInfo. */
    PendingIntent getShortcutIntent(String packageName, String shortcutId);

    /**
     * Прямой системный запуск ярлыка (используется на Android 11 и ниже).
     * Возвращает true только если система реально запустила ярлык — иначе
     * вызывающая цепочка обязана перейти к следующему способу.
     */
    boolean startShortcut(String packageName, String shortcutId);

    /** Иконка ярлыка в битмапе (для пикера), null если недоступна. */
    Bitmap getIcon(ShortcutInfo info, int densityDpi, int sizePx);

    /** Причина последней неудачи запуска на стороне сервиса (null — ошибок нет). */
    String getStartShortcutError();

    /**
     * Системный PendingIntent ярлыка, отправленный ВНУТРИ UserService (uid 2000,
     * Android 12+) с верификацией появления активности. Результат: "OK:<верх>"
     * или причина отказа.
     */
    String sendShortcutIntentResult(String packageName, String shortcutId,
                                    String expectedComponent);

    /**
     * Пересобранный интент ярлыка запускается startActivity из процесса shell
     * с верификацией появления активности. act/dat/cmp/typ — строки из
     * дамп-вывода (dat — URI, cmp — «pkg/cls»), flg — hex-флаги без «0x»,
     * extras — содержимое Bundle[{k=v, …}]. Результат: "OK:<верх>" или причина.
     */
    String startRebuiltIntentResult(String act, String dat, String cmp, String typ,
                                    String flg, String extras, String expectedPkg);

    /**
     * Системный startShortcut с верификацией реального появления активности:
     * возвращает true и тогда, когда активность стартует и мгновенно
     * закрывается приложением. Результат: "OK:<верх>" или причина отказа.
     */
    String startShortcutVerified(String packageName, String shortcutId,
                                 String expectedComponent);

    /**
     * Появилась ли сверху ожидаемая активность (polling dumpsys, до timeoutMs).
     * Результат: "OK:<верх>" или причина (что осталось сверху).
     */
    String verifyTop(String expectedPkg, String expectedComponent, long timeoutMs);

    /** Прокси: те же транзакции через Parcel к binder'у сервиса (чужой процесс).
     *  Транспортные ошибки — RuntimeException (checked RemoteException не
     *  протаскиваем наружу: все вызовы и так под try/catch). */
    class Proxy implements IShortcutUserService {

        private final IBinder remote;

        public Proxy(IBinder remote) {
            this.remote = remote;
        }

        @Override
        public IBinder asBinder() {
            return remote;
        }

        private Parcel call(int code, Parcel data) {
            Parcel out = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                remote.transact(code, data, out, 0);
                out.readException();
                return out;
            } catch (Throwable t) {
                // ВАЖНО: data ПРИНАДЛЕЖИТ вызывающему методу — его finally
                // уничтожает data ровно один раз. Прежний код уничтожал data
                // здесь, а finally вызывающего — ВТОРЫМ, и система отвечала
                // «Recycle called on unowned Parcel. (recycle twice?)» —
                // эта вторичная ошибка ЗАТИРАЛА реальную причину отказа
                // транзакции на КАЖДОМ шаге каскада (verifyTop, 831/870 в
                // ShortcutAction: стек из диагностики v2.5.8). Теперь здесь
                // уничтожается только СВОЙ out, а настоящая причина летит
                // наверх в сообщении RuntimeException и попадает в отчёт.
                android.util.Log.w("IShortcutUserService",
                        "tx " + code + " не удался", t);
                out.recycle();
                throw new RuntimeException(t.getMessage() != null
                        ? t.getMessage() : t.getClass().getSimpleName(), t);
            }
        }

        @Override
        public List<ShortcutInfo> getShortcuts(String packageName) {
            Parcel data = Parcel.obtain();
            Parcel out = null;
            try {
                data.writeString(packageName);
                out = call(2, data);
                return out.createTypedArrayList(ShortcutInfo.CREATOR);
            } finally {
                if (out != null) out.recycle();
                data.recycle();
            }
        }

        @Override
        public PendingIntent getShortcutIntent(String packageName, String shortcutId) {
            Parcel data = Parcel.obtain();
            Parcel out = null;
            try {
                data.writeString(packageName);
                data.writeString(shortcutId);
                out = call(3, data);
                // Сервис пишет ровно один nullable-маркер (writeTypedObject) —
                // читаем тем же методом, иначе смещение на 4 байта ломает
                // разбор PendingIntent и send() уходит в fallback.
                return out.readTypedObject(PendingIntent.CREATOR);
            } finally {
                if (out != null) out.recycle();
                data.recycle();
            }
        }

        @Override
        public boolean startShortcut(String packageName, String shortcutId) {
            Parcel data = Parcel.obtain();
            Parcel out = null;
            try {
                data.writeString(packageName);
                data.writeString(shortcutId);
                out = call(4, data);
                return out.readInt() != 0;
            } finally {
                if (out != null) out.recycle();
                data.recycle();
            }
        }

        @Override
        public Bitmap getIcon(ShortcutInfo info, int densityDpi, int sizePx) {
            Parcel data = Parcel.obtain();
            Parcel out = null;
            try {
                data.writeParcelable(info, 0);
                data.writeInt(densityDpi);
                data.writeInt(sizePx);
                out = call(5, data);
                return out.readInt() != 0 ? Bitmap.CREATOR.createFromParcel(out) : null;
            } finally {
                if (out != null) out.recycle();
                data.recycle();
            }
        }

        @Override
        public String getStartShortcutError() {
            Parcel data = Parcel.obtain();
            Parcel out = null;
            try {
                out = call(6, data);
                return out.readString();
            } finally {
                if (out != null) out.recycle();
                data.recycle();
            }
        }

        @Override
        public String sendShortcutIntentResult(String packageName, String shortcutId,
                                               String expectedComponent) {
            Parcel data = Parcel.obtain();
            Parcel out = null;
            try {
                data.writeString(packageName);
                data.writeString(shortcutId);
                data.writeString(expectedComponent);
                out = call(7, data);
                return out.readString();
            } finally {
                if (out != null) out.recycle();
                data.recycle();
            }
        }

        @Override
        public String startRebuiltIntentResult(String act, String dat, String cmp, String typ,
                                               String flg, String extras, String expectedPkg) {
            Parcel data = Parcel.obtain();
            Parcel out = null;
            try {
                data.writeString(act);
                data.writeString(dat);
                data.writeString(cmp);
                data.writeString(typ);
                data.writeString(flg);
                data.writeString(extras);
                data.writeString(expectedPkg);
                out = call(8, data);
                return out.readString();
            } finally {
                if (out != null) out.recycle();
                data.recycle();
            }
        }

        @Override
        public String startShortcutVerified(String packageName, String shortcutId,
                                            String expectedComponent) {
            Parcel data = Parcel.obtain();
            Parcel out = null;
            try {
                data.writeString(packageName);
                data.writeString(shortcutId);
                data.writeString(expectedComponent);
                out = call(9, data);
                return out.readString();
            } finally {
                if (out != null) out.recycle();
                data.recycle();
            }
        }

        @Override
        public String verifyTop(String expectedPkg, String expectedComponent, long timeoutMs) {
            Parcel data = Parcel.obtain();
            Parcel out = null;
            try {
                data.writeString(expectedPkg);
                data.writeString(expectedComponent);
                data.writeLong(timeoutMs);
                out = call(10, data);
                return out.readString();
            } finally {
                if (out != null) out.recycle();
                data.recycle();
            }
        }
    }
}
