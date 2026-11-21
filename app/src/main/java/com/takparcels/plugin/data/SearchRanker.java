package com.takparcels.plugin.data;

import com.takparcels.plugin.model.ParcelRecord;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Ranks search matches so the most relevant come first: owner-name matches outrank address
 * matches, and surname / word-start matches outrank mid-word substrings. Owner names are often
 * stored "LAST, FIRST", so a surname query ranks "SURNAME, FIRSTNAME" above an owner that
 * only contains it mid-word.
 */
final class SearchRanker {

    private SearchRanker() { }

    static List<ParcelRecord> rank(List<ParcelRecord> matches, String query, int limit) {
        final String needle = query.trim().toUpperCase(Locale.US);
        List<ParcelRecord> sorted = new ArrayList<>(matches);
        Collections.sort(sorted, new Comparator<ParcelRecord>() {
            @Override
            public int compare(ParcelRecord a, ParcelRecord b) {
                int ra = score(a, needle), rb = score(b, needle);
                if (ra != rb) return rb - ra;
                String na = a.owner != null ? a.owner : "";
                String nb = b.owner != null ? b.owner : "";
                return na.compareToIgnoreCase(nb);
            }
        });
        return sorted.size() > limit ? new ArrayList<>(sorted.subList(0, limit)) : sorted;
    }

    static int score(ParcelRecord p, String needle) {
        int s = 0;
        String owner = up(p.owner), loc = up(p.siteAddress), addr = up(p.mailAddress), id = up(p.id);

        if (owner.equals(needle)) s = Math.max(s, 100);
        if (owner.startsWith(needle + ",") || owner.startsWith(needle + " ")) s = Math.max(s, 90);
        if (owner.startsWith(needle)) s = Math.max(s, 80);
        if (startsWord(owner, needle)) s = Math.max(s, 70);
        if (owner.contains(needle)) s = Math.max(s, 40);

        if (loc.startsWith(needle)) s = Math.max(s, 45);
        if (startsWord(loc, needle)) s = Math.max(s, 38);
        if (loc.contains(needle)) s = Math.max(s, 22);

        if (addr.startsWith(needle)) s = Math.max(s, 35);
        if (startsWord(addr, needle)) s = Math.max(s, 30);
        if (addr.contains(needle)) s = Math.max(s, 20);

        if (id.startsWith(needle)) s = Math.max(s, 25);
        if (id.contains(needle)) s = Math.max(s, 15);
        return s;
    }

    private static String up(String s) {
        return s != null ? s.toUpperCase(Locale.US) : "";
    }

    private static boolean startsWord(String hay, String needle) {
        if (hay.isEmpty()) return false;
        for (String w : hay.split("[\\s,.]+")) {
            if (w.startsWith(needle)) return true;
        }
        return false;
    }
}
