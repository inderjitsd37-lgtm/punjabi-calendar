package com.punjabicalendar.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * Decides whether a Hukamnama API reply can really be shown. Follows the same rules as
 * parseHukamnamaJson() in index.html, so an error message sent as JSON neither stops the second
 * source from being tried nor replaces the last good saved copy.
 */
final class HukamnamaReply {
    /** Same scan limit as HUKAM_MAX_SCAN_ITEMS in index.html. */
    private static final int MAX_SCAN_ITEMS = 2000;

    final String raw;
    final String source;

    private HukamnamaReply(String raw, String source) {
        this.raw = raw;
        this.source = source;
    }

    interface Fetcher {
        /** Reply text, or null when the request failed. */
        String get(String url);
    }

    /**
     * Tries each {url, source name} in order.
     *
     * @return the first usable reply, or null when no source gave one.
     */
    static HukamnamaReply firstUsable(Fetcher fetcher, String[][] sources) {
        for (String[] s : sources) {
            String raw = fetcher.get(s[0]);
            if (isUsable(raw)) return new HukamnamaReply(raw, s[1]);
        }
        return null;
    }

    /** True when the reply has at least one verse with Gurmukhi text. */
    static boolean isUsable(String raw) {
        if (raw == null || raw.isEmpty()) return false;
        try {
            JSONTokener tokener = new JSONTokener(raw);
            Object value = tokener.nextValue();
            // The page's JSON.parse refuses extra text after the object, so refuse it here too
            if (!(value instanceof JSONObject) || tokener.nextClean() != 0) return false;
            JSONObject reply = (JSONObject) value;
            JSONArray shabads = reply.optJSONArray("shabads");
            if (shabads != null && shabads.length() > 0) return hasBaniDbVerse(shabads);
            JSONArray lines = reply.optJSONArray("hukamnama");
            return lines != null && hasGurbaniNowLine(lines);
        } catch (JSONException | StackOverflowError e) {
            // StackOverflowError: Android's JSON parser has no limit on nested brackets
            return false;
        }
    }

    private static boolean hasBaniDbVerse(JSONArray shabads) {
        int scanned = 0;
        for (int i = 0; i < shabads.length(); i++) {
            if (++scanned > MAX_SCAN_ITEMS) return false;
            JSONObject shabad = shabads.optJSONObject(i);
            JSONArray verses = shabad == null ? null : shabad.optJSONArray("verses");
            if (verses == null) continue;
            for (int j = 0; j < verses.length(); j++) {
                if (++scanned > MAX_SCAN_ITEMS) return false;
                JSONObject verse = verses.optJSONObject(j);
                if (verse != null && hasText(verse.optJSONObject("verse"))) return true;
            }
        }
        return false;
    }

    private static boolean hasGurbaniNowLine(JSONArray lines) {
        for (int i = 0; i < lines.length() && i < MAX_SCAN_ITEMS; i++) {
            JSONObject row = lines.optJSONObject(i);
            JSONObject line = row == null ? null : row.optJSONObject("line");
            if (line != null && hasText(line.optJSONObject("gurmukhi"))) return true;
        }
        return false;
    }

    private static boolean hasText(JSONObject text) {
        Object unicode = text == null ? null : text.opt("unicode");
        return unicode instanceof String && !((String) unicode).trim().isEmpty();
    }
}
