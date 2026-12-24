package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.search.ListingSearch;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ListingSearchTests extends ListingHttpSupport {
    @Autowired ListingSearch search;

    @Test
    void literalWordsAndAdjacentHanCharactersMatchAcrossScriptsAndFields() throws Exception {
        jdbc.update("UPDATE categories SET name_en='Devices', name_zh='数码电子' WHERE id=?", root);
        jdbc.update("UPDATE categories SET name_en='Computers', name_zh='电脑与配件' WHERE id=?", leaf);
        var english = publish("Library ＬＡＰＴＯＰ XPS13", "Silver keyboard");
        var chinese = publish("全新银色笔记本电脑出售", "图书馆自取ＸＰＳ１３");
        var other = publish("笔记", "本电脑 XPS130");
        assertThat(search.matching("laptop")).contains(english, chinese).doesNotContain(other);
        assertThat(search.matching("笔记本电脑")).contains(english, chinese).doesNotContain(other);
        assertThat(search.matching("library 笔记本电脑")).containsExactly(english);
        assertThat(search.matching("ＬＡＰＴＯＰ图书馆 xps13")).containsExactly(chinese);
        assertThat(search.matching("自取 记本电")).containsExactly(chinese);
        assertThat(search.matching("XPS13 devices 数码电子 电脑与配件 COMPUTERS"))
                .containsExactlyInAnyOrder(chinese, english);
        assertThat(search.matching("Library | !图书馆")).isEmpty();
        assertThat(search.matching("   <-> :* ' ")).isEmpty();
        assertThat(search.matching("xps:*")).doesNotContain(english, chinese, other);
    }

    @Test
    void disablingEitherSideRemovesOnlyExpansionAndDoesNotReindex() throws Exception {
        var chinese = publish("高档折叠单车", "可自取");
        var english = publish("Bicycle", "折叠");
        var before = jdbc.queryForList("""
                SELECT search_vector::text FROM listing_versions WHERE listing_id IN (?,?) ORDER BY listing_id
                """, String.class, chinese, english);
        for (var query : new String[]{"bike", "BICYCLE", "单车", "自行车", "折叠自行车"}) {
            assertThat(search.matching(query)).contains(chinese, english);
        }
        try {
            jdbc.update("UPDATE search_synonyms SET enabled=false WHERE term='单车'");
            assertThat(search.matching("单车")).contains(chinese).doesNotContain(english);
            assertThat(search.matching("bike")).contains(english).doesNotContain(chinese);
            jdbc.update("""
                    UPDATE search_synonyms SET enabled=false
                    WHERE group_id IN (SELECT group_id FROM search_synonyms WHERE term='bike')
                    """);
            assertThat(search.matching("自行车")).doesNotContain(chinese, english);
            assertThat(search.matching("bicycle")).contains(english);
        } finally {
            jdbc.update("""
                    UPDATE search_synonyms SET enabled=true
                    WHERE group_id IN (SELECT group_id FROM search_synonyms WHERE term='bike')
                    """);
        }
        assertThat(search.matching("自行车")).contains(chinese, english);
        assertThat(jdbc.queryForList("""
                SELECT search_vector::text FROM listing_versions WHERE listing_id IN (?,?) ORDER BY listing_id
                """, String.class, chinese, english)).isEqualTo(before);
    }

    @Test
    void titleBeatsDescriptionThenTimeAndIdBreakTies() throws Exception {
        var title = publish("Velvet sofa", "Spare");
        var first = publish("Spare", "Velvet sofa");
        var second = publish("Spare", "Velvet sofa");
        assertThat(search.matching("velvet")).containsExactly(title, second, first);
        jdbc.update("UPDATE listings SET published_at=now() WHERE id IN (?,?)", first, second);
        var ties = jdbc.queryForList("SELECT id FROM listings WHERE id IN (?,?) ORDER BY id DESC",
                UUID.class, first, second);
        assertThat(search.matching("velvet 沙发")).containsExactly(title, ties.getFirst(), ties.getLast());
        assertThat(search.matching("velvet couch")).containsExactly(title, ties.getFirst(), ties.getLast());
        api.expect(command(title, "unpublish", 2, UUID.randomUUID().toString()), 200);
        assertThat(search.matching("velvet sofa")).containsExactlyElementsOf(ties);
    }

    @Test
    @Transactional
    void repeatedMembershipCannotMultiplyOrExhaustTheExpansionBudget() {
        jdbc.update("""
                INSERT INTO search_synonyms(group_id,language,term,normalized_term)
                SELECT g.id,'en',word,word FROM (SELECT gen_random_uuid() AS id FROM generate_series(1,2)) g
                CROSS JOIN (SELECT 'alias' AS word UNION ALL SELECT 'label'||n FROM generate_series(1,80) n) w
                """);
        var alternatives = search.equivalents("alias");
        assertThat(alternatives).hasSize(64).doesNotHaveDuplicates();
        assertThat(search.equivalents("alias")).containsExactlyElementsOf(alternatives);
    }

    private UUID publish(String title, String description) throws Exception {
        var id = draft(valid().put("title", title).put("description", description));
        api.expect(command(id, "publish", 1, UUID.randomUUID().toString()), 200);
        return id;
    }
}
