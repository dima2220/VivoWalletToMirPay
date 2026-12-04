package com.vivotomirpay.stub;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Тесты верификации запуска ярлыка (2.5.5): разбор верхней активности из
 * dumpsys и правило «заявленный успех — не успех без подтверждения».
 */
public class ShortcutVerifyTest {

    // ---- parseTopActivity: dumpsys activity activities ----

    @Test
    public void topResumedActivity_android12plus() {
        String out = "  ACTIVITY MANAGER ACTIVITIES (dumpsys activity activities)\n"
                + "  Display #0:\n"
                + "    topResumedActivity=ActivityRecord{328bde3 u0 ru.sberbankmobile"
                + "/.deeplink.DeeplinkActivity t42}\n";
        assertEquals("ru.sberbankmobile/.deeplink.DeeplinkActivity",
                ShortcutAction.parseTopActivity(out));
    }

    @Test
    public void mResumedActivity_android10_11_colonSeparator() {
        String out = "  mResumedActivity: ActivityRecord{2c4b4e1 u0 com.example.app"
                + "/com.example.app.MainActivity t7}\n";
        assertEquals("com.example.app/com.example.app.MainActivity",
                ShortcutAction.parseTopActivity(out));
    }

    @Test
    public void mCurrentFocus_windowFallback() {
        String out = "  mCurrentFocus=Window{a1b2c3d u0 com.vivotomirpay.stub"
                + "/com.vivotomirpay.stub.SwipeEntryActivity}\n";
        assertEquals("com.vivotomirpay.stub/com.vivotomirpay.stub.SwipeEntryActivity",
                ShortcutAction.parseTopActivity(out));
    }

    @Test
    public void resumedActivityPreferredOverFocus() {
        String out = "  mCurrentFocus=Window{abc u0 com.one/.A}\n"
                + "  topResumedActivity=ActivityRecord{def u0 com.two/.B t1}\n";
        assertEquals("com.two/.B", ShortcutAction.parseTopActivity(out));
    }

    @Test
    public void parseTopActivity_emptyOrNull() {
        assertNull(ShortcutAction.parseTopActivity(null));
        assertNull(ShortcutAction.parseTopActivity(""));
        assertNull(ShortcutAction.parseTopActivity("всё пусто, активностей нет"));
    }

    // ---- expandClass: сокращённые имена классов ----

    @Test
    public void expandClass_dotPrefix() {
        assertEquals("ru.sberbankmobile.Qr", ShortcutAction.expandClass("ru.sberbankmobile", ".Qr"));
    }

    @Test
    public void expandClass_simpleName() {
        assertEquals("com.example.app.MainActivity",
                ShortcutAction.expandClass("com.example.app", "MainActivity"));
    }

    @Test
    public void expandClass_fullNameUnchanged() {
        assertEquals("a.b.C", ShortcutAction.expandClass("x.y", "a.b.C"));
        assertEquals("", ShortcutAction.expandClass("x.y", null));
        assertEquals("", ShortcutAction.expandClass("x.y", ""));
    }

    // ---- launchVerified: верхняя активность соответствует ожиданию? ----

    @Test
    public void verified_samePackageShortClass() {
        assertTrue(ShortcutAction.launchVerified("ru.sberbankmobile",
                "ru.sberbankmobile/.deeplink.DeeplinkActivity",
                "ru.sberbankmobile/.deeplink.DeeplinkActivity"));
    }

    @Test
    public void verified_fullVsShortNotation() {
        // В дампе ярлыка класс «ru.sberbankmobile/.d.DeeplinkActivity», а
        // в ActivityRecord — сокращённый; развёрнутые имена должны совпасть.
        assertTrue(ShortcutAction.launchVerified("ru.sberbankmobile",
                "ru.sberbankmobile.d.DeeplinkActivity",
                "ru.sberbankmobile/.d.DeeplinkActivity"));
    }

    @Test
    public void verified_simpleNameFallback() {
        // Прошивка может писать класс вообще без пакета — сверяем простые имена.
        assertTrue(ShortcutAction.launchVerified("com.example",
                "com.example.app.MainActivity", "com.example/MainActivity"));
    }

    @Test
    public void verified_packageMatchClassMismatch_notVerified() {
        // Сбер открылся, но не на экране ярлыка (главный вместо СберПэй) —
        // запуск НЕ считается подтверждённым, цепочка идёт к следующему способу.
        assertFalse(ShortcutAction.launchVerified("ru.sberbankmobile",
                "ru.sberbankmobile/.deeplink.DeeplinkActivity",
                "ru.sberbankmobile/com.sber.splash.SplashActivity"));
    }

    @Test
    public void verified_otherPackage_notVerified() {
        assertFalse(ShortcutAction.launchVerified("ru.sberbankmobile",
                "ru.sberbankmobile/.deeplink.DeeplinkActivity",
                "com.vivotomirpay.stub/com.vivotomirpay.stub.MenuActivity"));
    }

    @Test
    public void verified_nullOrBadTop_notVerified() {
        assertFalse(ShortcutAction.launchVerified("com.example", null, null));
        assertFalse(ShortcutAction.launchVerified("com.example", null, "без-слэша"));
        assertFalse(ShortcutAction.launchVerified(null, null, "com.example/.A"));
    }

    @Test
    public void verified_unknownComponent_packageOnly() {
        // Компонент неизвестен (дампа нет) — достаточно совпадения пакета.
        assertTrue(ShortcutAction.launchVerified("com.example", null,
                "com.example/whatever.Screen"));
        assertTrue(ShortcutAction.launchVerified("com.example", "-",
                "com.example/whatever.Screen"));
    }

    // ---- результат UserService "OK:<верх>" / причина ----

    @Test
    public void resultOk_parsing() {
        assertTrue(ShortcutAction.resultOk("OK:com.example/.MainActivity"));
        assertFalse(ShortcutAction.resultOk("активность не появилась; сверху: com.other/.X"));
        assertFalse(ShortcutAction.resultOk(null));
        assertEquals("com.example/.MainActivity",
                ShortcutAction.topFromResult("OK:com.example/.MainActivity"));
        assertNull(ShortcutAction.topFromResult("ошибка"));
    }
}
