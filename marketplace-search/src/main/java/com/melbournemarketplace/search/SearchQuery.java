package com.melbournemarketplace.search;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

final class SearchQuery {
    private final Map<String, Set<String>> alternatives = new HashMap<>();

    SearchQuery(List<ListingSearch.Equivalent> equivalents) {
        for (var pair : equivalents) {
            var words = SearchText.words(pair.alternative());
            if (words.size() == 1) {
                alternatives.computeIfAbsent(pair.term(), key -> new TreeSet<>()).add(words.getFirst());
            }
        }
    }

    String expression(List<String> words) {
        var clauses = new LinkedHashSet<String>();
        for (var word : words) {
            if (SearchText.han(word)) {
                splitHan(word, clauses);
            } else {
                clauses.add(clause(word));
            }
        }
        return String.join(" & ", clauses);
    }

    // Prefer the longest enabled term at each boundary and keep the surrounding text as phrases.
    private void splitHan(String text, Set<String> clauses) {
        int start = 0;
        int offset = 0;
        while (offset < text.length()) {
            String match = "";
            for (var term : alternatives.keySet()) {
                if (term.length() > match.length() && text.startsWith(term, offset)) match = term;
            }
            if (match.isEmpty()) {
                offset += Character.charCount(text.codePointAt(offset));
            } else {
                if (start < offset) clauses.add(literal(text.substring(start, offset)));
                clauses.add(clause(match));
                offset += match.length();
                start = offset;
            }
        }
        if (start < offset) clauses.add(literal(text.substring(start)));
    }

    private String clause(String word) {
        var terms = new TreeSet<>(alternatives.getOrDefault(word, Set.of()));
        terms.add(word);
        return terms.stream().map(SearchQuery::literal).collect(Collectors.joining(" | ", "(", ")"));
    }

    private static String literal(String word) {
        if (!SearchText.han(word)) return "'" + word + "'";
        return word.codePoints().mapToObj(c -> "'" + Character.toString(c) + "'")
                .collect(Collectors.joining(" <-> ", "(", ")"));
    }
}
