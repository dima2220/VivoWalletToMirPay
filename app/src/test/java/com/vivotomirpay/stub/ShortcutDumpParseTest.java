package com.vivotomirpay.stub;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Тесты парсера дампа `cmd shortcut get-shortcuts` (ShortcutAction.parseBlock).
 * Формат блока сверен с исходниками AOSP (ShortcutInfo.toDumpString): одно
 * поле на строку, интенты в intents=[Intent {…}/PersistableBundle[…]],
 * короткратный extra — отдельным полем extras=.
 */
public class ShortcutDumpParseTest {

    /** Реалистичный блок ярлыка с per-intent extra (типичный кейс СберПэй). */
    private static final String SBERPAY_LIKE =
            "ShortcutInfo {id=sber_pay_nfc, flags=0x205 [Man Pin]\n"
            + "  packageName=ru.sberbankmobile\n"
            + "  activity=ComponentInfo{ru.sberbankmobile/com.sberbankmobile.nfc.ShortcutEntry}\n"
            + "  shortLabel=Оплата, resId=0[null]\n"
            + "  longLabel=Оплатить NFC, resId=0[null]\n"
            + "  disabledMessage=null, resId=0[null]\n"
            + "  disabledReason=NOT_DISABLED\n"
            + "  categories=[]\n"
            + "  persons=[]\n"
            + "  icon=Icon(typ=RESOURCE mResId=17370522)\n"
            + "  rank=0, timestamp=1764000000000\n"
            + "  intents=[Intent { act=android.intent.action.VIEW"
            + " dat=sberpay://payments/nfc?card=1,2,3"
            + " flg=0x10000000"
            + " cmp=ComponentInfo{ru.sberbankmobile/.nfc.NfcPayScreen}"
            + " }/PersistableBundle[{pay_token=abcdef123456, screen=pay_nfc, retry=true}]]\n"
            + "  extras=null\n"
            + "  iconRes=17370522[nfc_icon], bitmapPath=null, iconUri=null\n"
            + "}";

    @Test
    public void sberpayLike_perIntentExtrasAreParsed() {
        ShortcutAction.Entry e = ShortcutAction.parseBlock(SBERPAY_LIKE);
        assertNotNull(e);
        assertEquals("sber_pay_nfc", e.id);
        assertEquals("Оплатить NFC", e.label);
        assertEquals("android.intent.action.VIEW", e.action);
        assertEquals("sberpay://payments/nfc?card=1,2,3", e.data);
        assertEquals("10000000", e.flags); // P_FLG захватывает hex без «0x»
        assertEquals("ru.sberbankmobile/.nfc.NfcPayScreen", e.component);
        // Главный регресс 2.5.x: per-intent extra после intents=[Intent {…}/…]
        assertTrue("extra должны попадать в реконструкцию am start",
                e.extras != null && e.extras.contains("pay_token=abcdef123456"));
        assertTrue(e.extras.contains("screen=pay_nfc"));
        assertTrue(e.extras.contains("retry=true"));
    }

    /** ShortLabel используется, когда longLabel пуст. */
    @Test
    public void shortLabelFallback() {
        String block = SBERPAY_LIKE
                .replace("longLabel=Оплатить NFC, resId=0[null]", "longLabel=null, resId=0[null]");
        assertEquals("Оплата", ShortcutAction.parseBlock(block).label);
    }

    /** Компонент собирается из activity=, если в интенте нет cmp=. */
    @Test
    public void activityFallbackWhenNoComponent() {
        String block = SBERPAY_LIKE.replace(
                " cmp=ComponentInfo{ru.sberbankmobile/.nfc.NfcPayScreen}", "");
        ShortcutAction.Entry e = ShortcutAction.parseBlock(block);
        assertEquals("ru.sberbankmobile/com.sberbankmobile.nfc.ShortcutEntry", e.component);
        assertEquals("10000000", e.flags); // P_FLG захватывает hex без «0x»
    }

    /** Система запускает ПОСЛЕДНИЙ интент массива — парсер должен взять его. */
    @Test
    public void lastIntentWins() {
        String block =
                "ShortcutInfo {id=multi, flags=0x0 []\n"
                + "  packageName=com.example\n"
                + "  activity=ComponentInfo{com.example/.Main}\n"
                + "  shortLabel=M, resId=0[null]\n"
                + "  longLabel=null, resId=0[null]\n"
                + "  disabledMessage=null, resId=0[null]\n"
                + "  disabledReason=NOT_DISABLED\n"
                + "  categories=[]\n"
                + "  persons=[]\n"
                + "  icon=null\n"
                + "  rank=0, timestamp=1\n"
                + "  intents=[Intent { act=com.example.FIRST dat=first://1 }/null, "
                + "Intent { act=com.example.SECOND dat=second://2 }/"
                + "PersistableBundle[{from=second}]]\n"
                + "  extras=PersistableBundle[{shortcut_level=yes}]\n"
                + "  iconRes=0[null], bitmapPath=null, iconUri=null\n"
                + "}";
        ShortcutAction.Entry e = ShortcutAction.parseBlock(block);
        assertEquals("com.example.SECOND", e.action);
        assertEquals("second://2", e.data);
        assertNotNull(e.extras);
        assertTrue(e.extras.contains("from=second"));
        // Per-intent extra важнее короткратного extras= (у системы именно так).
        assertTrue(!e.extras.contains("shortcut_level"));
    }

    /** Нет per-intent extra → используется короткратный extras=. */
    @Test
    public void shortcutLevelExtrasFallback() {
        String block =
                "ShortcutInfo {id=plain, flags=0x0 []\n"
                + "  packageName=com.example\n"
                + "  activity=ComponentInfo{com.example/.Main}\n"
                + "  shortLabel=P, resId=0[null]\n"
                + "  longLabel=null, resId=0[null]\n"
                + "  disabledMessage=null, resId=0[null]\n"
                + "  disabledReason=NOT_DISABLED\n"
                + "  categories=[]\n"
                + "  persons=[]\n"
                + "  icon=null\n"
                + "  rank=0, timestamp=1\n"
                + "  intents=[Intent { act=com.example.OPEN dat=mypay://x?ids=7,8,9 }/null]\n"
                + "  extras=PersistableBundle[{key1=value1, key2=42}]\n"
                + "  iconRes=0[null], bitmapPath=null, iconUri=null\n"
                + "}";
        ShortcutAction.Entry e = ShortcutAction.parseBlock(block);
        assertNotNull(e.extras);
        assertTrue(e.extras.contains("key1=value1"));
        assertTrue(e.extras.contains("key2=42"));
        assertEquals("mypay://x?ids=7,8,9", e.data);
    }

    /** URI с запятыми не обрезается, вложенные Bundle в extra читаются целиком. */
    @Test
    public void nestedExtrasAndCommaUri() {
        String block =
                "ShortcutInfo {id=nested, flags=0x0 []\n"
                + "  packageName=com.example\n"
                + "  activity=ComponentInfo{com.example/.Main}\n"
                + "  shortLabel=N, resId=0[null]\n"
                + "  longLabel=null, resId=0[null]\n"
                + "  disabledMessage=null, resId=0[null]\n"
                + "  disabledReason=NOT_DISABLED\n"
                + "  categories=[]\n"
                + "  persons=[]\n"
                + "  icon=null\n"
                + "  rank=0, timestamp=1\n"
                + "  intents=[Intent { act=com.example.OPEN"
                + " dat=pkg://x?cards=1,2,3"
                + " }/PersistableBundle[{outer={inner=1, inner2=2}, arr=[a, b]}]]\n"
                + "  extras=null\n"
                + "  iconRes=0[null], bitmapPath=null, iconUri=null\n"
                + "}";
        ShortcutAction.Entry e = ShortcutAction.parseBlock(block);
        assertEquals("pkg://x?cards=1,2,3", e.data);
        assertNotNull(e.extras);
        assertTrue(e.extras.contains("outer={inner=1, inner2=2}"));
        assertTrue(e.extras.contains("arr=[a, b]"));
    }

    /** Блок без интента не должен ронять парсер. */
    @Test
    public void blockWithoutIntentDoesNotCrash() {
        String block =
                "ShortcutInfo {id=empty, flags=0x0 []\n"
                + "  packageName=com.example\n"
                + "  activity=ComponentInfo{com.example/.Main}\n"
                + "  shortLabel=E, resId=0[null]\n"
                + "  longLabel=null, resId=0[null]\n"
                + "  disabledMessage=null, resId=0[null]\n"
                + "  disabledReason=NOT_DISABLED\n"
                + "  categories=[]\n"
                + "  persons=[]\n"
                + "  icon=null\n"
                + "  rank=0, timestamp=1\n"
                + "  intents=null\n"
                + "  extras=null\n"
                + "  iconRes=0[null], bitmapPath=null, iconUri=null\n"
                + "}";
        ShortcutAction.Entry e = ShortcutAction.parseBlock(block);
        assertNotNull(e);
        assertEquals("empty", e.id);
        assertEquals("com.example/.Main", e.component); // короткая форма — am start -n её понимает
        assertNull(e.extras);
        assertEquals("", e.action);
    }

    /** Новый в 2.5.3: из шапки блока читаются ярлыковые флаги и disabledReason —
     *  по ним цепочка запуска объясняет отказ («ярлык отключён приложением»). */
    @Test
    public void sberpayLike_shortcutFlagsAndDisabledReasonParsed() {
        ShortcutAction.Entry e = ShortcutAction.parseBlock(SBERPAY_LIKE);
        assertEquals("Man Pin", e.sflags);
        assertEquals("NOT_DISABLED", e.disabledReason);

        String disabled = SBERPAY_LIKE
                .replace("flags=0x205 [Man Pin]", "flags=0x275 [Dis Man Pin]")
                .replace("disabledReason=NOT_DISABLED", "disabledReason=DISABLED_BY_APP");
        ShortcutAction.Entry d = ShortcutAction.parseBlock(disabled);
        assertEquals("Dis Man Pin", d.sflags);
        assertEquals("DISABLED_BY_APP", d.disabledReason);
    }

    /**
     * Новый в 2.5.4: per-intent extra СберПэй содержит ВЛОЖЕННЫЙ
     * PersistableBundle — ru.sberbank.mobile.core.deeplink.DEEP_LINK_EXTRAS =
     * PersistableBundle[{from_app_shortcuts=true}] (точная структура из
     * реверс-инжиниринга СберБанк Онлайн: h0.g.E/G — компонент
     * DeeplinkActivity, действие VIEW, extra URI_PARAM/IS_INTERNAL/
     * DEEP_LINK_EXTRAS). Парсер обязан донести вложенный Bundle целиком —
     * из него tx 8 собирает настоящий PersistableBundle; am start такой
     * extra передать не умеет, и именно из-за его потери Сбер показывал
     * ошибку маршрута.
     */
    private static final String SBERPAY_NFC_REAL =
            "ShortcutInfo {id=sber_pay_nfc_payment_shortcut_id, flags=0x205 [Man Pin]\n"
            + "  packageName=ru.sberbankmobile\n"
            + "  activity=ComponentInfo{ru.sberbankmobile/com.sberbankmobile.app.splash.SplashActivity}\n"
            + "  shortLabel=SberPay, resId=0[null]\n"
            + "  longLabel=SberPay — оплата, resId=0[null]\n"
            + "  disabledMessage=null, resId=0[null]\n"
            + "  disabledReason=NOT_DISABLED\n"
            + "  categories=[]\n"
            + "  persons=[]\n"
            + "  icon=Icon(typ=RESOURCE mResId=17370522)\n"
            + "  rank=0, timestamp=1764000000000\n"
            + "  intents=[Intent { act=android.intent.action.VIEW"
            + " dat=sberpay://pay/nfc?token=abc123"
            + " flg=0x10000000"
            + " cmp=ComponentInfo{ru.sberbankmobile/ru.sberbank.mobile.core.deeplink.impl.view.DeeplinkActivity}"
            + " }/PersistableBundle["
            + "{ru.sberbank.mobile.core.deeplink.URI_PARAM=sberpay://pay/nfc?token=abc123, "
            + "ru.sberbank.mobile.core.deeplink.IS_INTERNAL=true, "
            + "ru.sberbank.mobile.core.deeplink.DEEP_LINK_EXTRAS="
            + "PersistableBundle[{from_app_shortcuts=true}]}]]\n"
            + "  extras=null\n"
            + "  iconRes=0[null], bitmapPath=null, iconUri=null\n"
            + "}";

    @Test
    public void sberpayNfc_nestedDeepLinkExtrasSurviveParsing() {
        ShortcutAction.Entry e = ShortcutAction.parseBlock(SBERPAY_NFC_REAL);
        assertNotNull(e);
        assertEquals("sber_pay_nfc_payment_shortcut_id", e.id);
        assertEquals("android.intent.action.VIEW", e.action);
        assertEquals("sberpay://pay/nfc?token=abc123", e.data);
        assertEquals("ru.sberbankmobile/ru.sberbank.mobile.core.deeplink.impl.view.DeeplinkActivity",
                e.component);
        assertNotNull(e.extras);
        // Вложенный DEEP_LINK_EXTRAS должен дойти до сборки интента ЦЕЛИКОМ.
        assertTrue("вложенный PersistableBundle должен остаться в extra",
                e.extras.contains("ru.sberbank.mobile.core.deeplink.DEEP_LINK_EXTRAS="
                        + "PersistableBundle[{from_app_shortcuts=true}]"));
        assertTrue(e.extras.contains("IS_INTERNAL=true"));
    }

    /** Вложенный Bundle распознаётся: текст между скобками извлекается. */
    @Test
    public void nestedBundleInner_extractsBundleText() {
        assertEquals("{from_app_shortcuts=true}", ShortcutAction.nestedBundleInner(
                "PersistableBundle[{from_app_shortcuts=true}]"));
        assertEquals("{from_app_shortcuts=true}", ShortcutAction.nestedBundleInner(
                "Bundle[{from_app_shortcuts=true}]"));
        assertNull(ShortcutAction.nestedBundleInner("sberpay://pay/nfc?token=abc123"));
        assertNull(ShortcutAction.nestedBundleInner(null));
        // Вложенность в глубину: скобки считаются до парной внешней.
        assertEquals("{a={b={c=1}}}", ShortcutAction.nestedBundleInner(
                "PersistableBundle[{a={b={c=1}}}]"));
    }
}
