package com.melbournemarketplace.search;

import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ListingSearch {
    default List<UUID> matching(String keywords) {
        var query = expression(keywords);
        return query.isEmpty() ? List.of() : ranked(query);
    }

    default String expression(String keywords) {
        var words = SearchText.words(keywords);
        if (words.isEmpty()) return "";
        var terms = new SearchQuery(equivalents(String.join(" ", words)));
        return terms.expression(words);
    }

    record Equivalent(String term, String alternative) {}

    // Bound expansion after deduplication. The original words are always searched.
    @Select("""
            SELECT DISTINCT source.normalized_term AS term, target.normalized_term AS alternative
            FROM search_synonyms source JOIN search_synonyms target USING (group_id)
            WHERE source.enabled AND target.enabled AND source.normalized_term<>target.normalized_term
              AND strpos(#{keywords},source.normalized_term)>0
            ORDER BY term, alternative LIMIT 64
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    List<Equivalent> equivalents(String keywords);

    String RANKED = """
            WITH query AS (SELECT CAST(#{expression} AS tsquery) AS terms)
            SELECT listing_id FROM live_listing_search CROSS JOIN query
            WHERE search_vector @@ terms
            ORDER BY ts_rank_cd(search_vector, terms) DESC, published_at DESC, listing_id DESC
            """;

    @Select(RANKED)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    List<UUID> ranked(String expression);
}
