package com.punjabicalendar.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/** A bad Hukamnama reply must not block the second source or be accepted for saving (PC-NEW-06). */
public class HukamnamaReplyTest {
    private static final String BANIDB = "{\"shabads\":[{\"verses\":[{\"verse\":{\"unicode\":\"ਸਲੋਕੁ ਮਃ ੩ ॥\"}}]}]}";
    private static final String GURBANINOW = "{\"hukamnama\":[{\"line\":{\"gurmukhi\":{\"unicode\":\"ਸੋਰਠਿ ਮਹਲਾ ੫ ॥\"}}}]}";
    private static final String[][] SOURCES = {{"url-1", "banidb"}, {"url-2", "gurbaninow"}};

    private final List<String> asked = new ArrayList<>();

    private HukamnamaReply fetch(String first, String second) {
        asked.clear();
        return HukamnamaReply.firstUsable(url -> {
            asked.add(url);
            return url.equals("url-1") ? first : second;
        }, SOURCES);
    }

    @Test
    public void validRepliesFromBothSourcesAreUsable() {
        assertTrue(HukamnamaReply.isUsable(BANIDB));
        assertTrue(HukamnamaReply.isUsable(GURBANINOW));
        assertTrue(HukamnamaReply.isUsable("\n " + BANIDB + " \n"));
    }

    @Test
    public void goodFirstReplyIsUsedWithoutAskingTheSecondSource() {
        HukamnamaReply reply = fetch(BANIDB, GURBANINOW);
        assertEquals(BANIDB, reply.raw);
        assertEquals("banidb", reply.source);
        assertEquals(Collections.singletonList("url-1"), asked);
    }

    @Test
    public void unusableFirstReplyFallsBackToTheSecondSource() {
        String[] bad = {
                null,
                "",
                "{}",
                "{\"error\":\"Server busy\"}",
                "{\"shabads\":[]}",
                "{\"shabads\":{}}",
                "{\"shabads\":[{\"verses\":[]}]}",
                "{\"shabads\":[[],null,{\"verses\":[null,{\"verse\":{\"unicode\":\"  \"}},{\"verse\":{\"unicode\":7}}]}]}",
                "{\"hukamnama\":[{\"line\":{}}]}",
                "[" + BANIDB + "]",
                BANIDB + " extra",
                BANIDB.substring(0, BANIDB.length() - 3),
                "<html>error</html>",
        };
        for (String first : bad) {
            HukamnamaReply reply = fetch(first, GURBANINOW);
            assertEquals("first reply: " + first, GURBANINOW, reply.raw);
            assertEquals("gurbaninow", reply.source);
            assertEquals(Arrays.asList("url-1", "url-2"), asked);
        }
    }

    @Test
    public void nothingIsReturnedWhenBothRepliesAreUnusable() {
        assertNull(fetch("{\"error\":\"busy\"}", "{\"error\":\"busy\"}"));
        assertNull(fetch(null, null));
    }

    @Test
    public void hugeOrDeeplyNestedRepliesAreRefusedWithoutCrashing() {
        char[] brackets = new char[300 * 1024];
        Arrays.fill(brackets, '[');
        assertFalse(HukamnamaReply.isUsable("{\"shabads\":" + new String(brackets)));

        StringBuilder many = new StringBuilder("{\"shabads\":[");
        for (int i = 0; i < 2000; i++) many.append("{},");
        many.append(BANIDB, "{\"shabads\":[".length(), BANIDB.length());
        // Its only verse is past the page's scan limit, so the page could not show it either
        assertFalse(HukamnamaReply.isUsable(many.toString()));
    }
}
