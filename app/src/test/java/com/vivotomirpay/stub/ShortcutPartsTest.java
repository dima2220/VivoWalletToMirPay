package com.vivotomirpay.stub;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** Тесты разбора сохранённого действия-ярлыка (PrefsHelper.shortcutPartsOf). */
public class ShortcutPartsTest {

    private static final String FULL =
            PrefsHelper.SPECIAL_SHORTCUT_PREFIX
                    + "ru.sberbankmobile" + ">>>" + "sber_pay_nfc"
                    + ">>>" + "ru.sberbankmobile/.nfc.NfcPayScreen"
                    + ">>>" + "android.intent.action.VIEW"
                    + ">>>" + "sberpay://payments/nfc"
                    + ">>>" + "Оплатить NFC"
                    + ">>>" + "{pay_token=abc, screen=pay}";

    @Test
    public void fullValue_parsesAllSevenParts() {
        String[] parts = PrefsHelper.shortcutPartsOf(FULL);
        assertEquals(7, parts.length);
        assertEquals("ru.sberbankmobile", parts[0]);
        assertEquals("sber_pay_nfc", parts[1]);
        assertEquals("ru.sberbankmobile/.nfc.NfcPayScreen", parts[2]);
        assertEquals("android.intent.action.VIEW", parts[3]);
        assertEquals("sberpay://payments/nfc", parts[4]);
        assertEquals("Оплатить NFC", parts[5]);
        assertEquals("{pay_token=abc, screen=pay}", parts[6]);
    }

    @Test
    public void minimalValue_twoParts() {
        String[] parts = PrefsHelper.shortcutPartsOf(
                PrefsHelper.SPECIAL_SHORTCUT_PREFIX + "com.example" + ">>>" + "id1");
        assertArrayEquals(new String[]{"com.example", "id1"}, parts);
    }

    @Test
    public void extrasMayContainSeparator() {
        // extra — последняя часть: «>>>» внутри значений не ломает разбор.
        String[] parts = PrefsHelper.shortcutPartsOf(
                PrefsHelper.SPECIAL_SHORTCUT_PREFIX + "com.example" + ">>>" + "id1"
                        + ">>>" + "-" + ">>>" + "-" + ">>>" + "-" + ">>>" + "-"
                        + ">>>" + "{k=a>>>b}");
        assertEquals(7, parts.length);
        assertEquals("{k=a>>>b}", parts[6]);
    }

    @Test
    public void wrongPrefix_returnsNull() {
        assertNull(PrefsHelper.shortcutPartsOf("special:torch"));
        assertNull(PrefsHelper.shortcutPartsOf("ru.nspk.mirpay"));
        assertNull(PrefsHelper.shortcutPartsOf(null));
        assertNull(PrefsHelper.shortcutPartsOf(PrefsHelper.SPECIAL_SHORTCUT_PREFIX));
        assertNull(PrefsHelper.shortcutPartsOf(
                PrefsHelper.SPECIAL_SHORTCUT_PREFIX + "com.example")); // нет id
    }

    @Test
    public void appPackageOf_stripsPrefix() {
        assertEquals("com.example", PrefsHelper.appPackageOf("app:com.example"));
        assertNull(PrefsHelper.appPackageOf("special:torch"));
        assertNull(PrefsHelper.appPackageOf(null));
    }
}
