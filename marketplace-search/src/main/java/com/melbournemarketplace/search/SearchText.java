package com.melbournemarketplace.search;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/** Shared by new versions, the V7 backfill and query terms. */
public final class SearchText {
    // Split on script changes. Bound individual words below PostgreSQL's 2 KiB lexeme limit.
    private static final Pattern WORD = Pattern.compile(
            "\\p{IsHan}+|[\\p{L}\\p{N}&&[^\\p{IsHan}]]{1,500}");
    private final StringBuilder vector = new StringBuilder();
    private int position;

    private SearchText() {}

    public static String document(String title, String description, String categories) {
        var text = new SearchText();
        text.append(title, 'A');
        text.append(categories, 'C');
        text.append(description, 'B');
        return text.vector.toString();
    }

    static List<String> words(String text) {
        var normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return WORD.matcher(normalized).results().map(MatchResult::group).toList();
    }

    static boolean han(String word) {
        return Character.UnicodeScript.of(word.codePointAt(0)) == Character.UnicodeScript.HAN;
    }

    private void append(String field, char weight) {
        if (field == null) return;
        for (var word : words(field)) {
            // Adjacent positions allow a phrase anywhere in a Han run, never across a field or separator.
            if (han(word)) {
                word.codePoints().forEach(c -> lexeme(Character.toString(c), weight));
            } else {
                lexeme(word, weight);
            }
            position++;
        }
    }

    private void lexeme(String word, char weight) {
        // Leave room for offsets and weights below the 1 MiB vector limit even for long UTF-8 words.
        if (position >= 16383 || vector.length() >= 250_000) return;
        vector.append("'").append(word).append("':").append(++position).append(weight).append(' ');
    }
}
