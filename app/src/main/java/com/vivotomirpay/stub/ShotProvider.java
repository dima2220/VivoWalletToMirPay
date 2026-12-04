package com.vivotomirpay.stub;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Мини-провайдер снимка экрана для вариации CTS «скриншот → Lens»:
 * отдаёт content://<pkg>.shot/shot.png — файл из внешнего приватного каталога
 * приложения (Android/data/<pkg>/files). Права на накопитель не нужны:
 * при запуске активности с FLAG_GRANT_READ_URI_PERMISSION получатель (Lens/
 * Gemini) получает разовый доступ на чтение. Это чинит старую схему с file://
 * (FileUriExposedException) и MediaStore-сканом (нужны разрешения).
 *
 * ЭКСПОРТ И БЕЗОПАСНОСТЬ: провайдер экспортирован (exported=true), потому что
 * запасной путь «скриншот → Lens» идёт через am start от имени shell — там
 * grant-механика с ClipData недоступна, и единственный способ отдать файл
 * получателю — открыть провайдер. Доступ при этом закрыт uid-фильтром:
 * читать снимок могут только uid приложения Google (Lens), uid приложения
 * Gemini (fallback) и наш собственный uid. Все остальные пакеты (включая
 * произвольные приложения) получают SecurityException. Файл живёт ~30 секунд
 * и удаляется shell-ом после отправки.
 */
public class ShotProvider extends ContentProvider {

    private static final String SHOT_NAME = "cts_shot.png";
    /** Получатели снимка: Lens (приложение Google) и Gemini. */
    private static final String[] ALLOWED_PACKAGES = {
            "com.google.android.googlequicksearchbox",
            "com.google.android.apps.bard",
    };

    @Override
    public boolean onCreate() {
        return true;
    }

    /** Uri снимка для отправки получателю (Lens/Gemini). */
    public static Uri shotUri(Context context) {
        return Uri.parse("content://" + context.getPackageName() + ".shot/shot.png");
    }

    private File shotFile() {
        File dir = getContext().getExternalFilesDir(null);
        return new File(dir, SHOT_NAME);
    }

    /** Чтение разрешено только нашему uid и uid пакетов Google (см. шапку). */
    private void checkAccess() {
        int callingUid = Binder.getCallingUid();
        try {
            if (callingUid == android.os.Process.myUid()) {
                return;
            }
            PackageManager pm = getContext().getPackageManager();
            for (String pkg : ALLOWED_PACKAGES) {
                if (pm.getPackageUid(pkg, 0) == callingUid) {
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
        throw new SecurityException("ShotProvider доступен только получателю снимка (Google/Gemini)");
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        checkAccess();
        if (!"r".equals(mode)) {
            throw new FileNotFoundException("read-only provider");
        }
        File f = shotFile();
        if (!f.exists() || f.length() == 0) {
            throw new FileNotFoundException(f.getAbsolutePath());
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        checkAccess();
        // Получатели часто запрашивают метаданные — отдаём имя и размер.
        if (projection == null) {
            projection = new String[]{"_display_name", "_size"};
        }
        MatrixCursor cursor = new MatrixCursor(projection);
        File f = shotFile();
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : projection) {
            if ("_display_name".equals(column)) {
                row.add(SHOT_NAME);
            } else if ("_size".equals(column)) {
                row.add(f.exists() ? f.length() : 0L);
            } else {
                row.add(null);
            }
        }
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        return "image/png";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        checkAccess();
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        checkAccess();
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        checkAccess();
        return 0;
    }
}
