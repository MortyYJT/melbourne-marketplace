package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.melbournemarketplace.search.ListingSearch;
import java.net.URI;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ListingIndexTests extends ListingHttpSupport {
    @Test
    void onlyMaterialEditsAppendVectorsAndOnlyTheLiveHeadIsVisible(@Autowired ListingSearch search) throws Exception {
        var id = draft(valid().put("title", "FirstModel").put("description", "Silver"));
        var first = vectors(id).getFirst();
        assertThat(first).contains("firstmodel", "silver");
        assertThat(visible(id)).isEmpty();
        patchTitle(id, "FirstModel");
        assertThat(vectors(id)).containsExactly(first);
        api.expect(command(id, "publish", 1, key), 200);
        assertThat(visible(id)).containsExactly(first);
        api.expect(command(id, "unpublish", 2, UUID.randomUUID().toString()), 200);
        assertThat(visible(id)).isEmpty();
        patchTitle(id, "NextModel");
        var next = vectors(id).getLast();
        assertThat(next).contains("nextmodel", "silver").doesNotContain("firstmodel");
        api.expect(command(id, "publish", 4, UUID.randomUUID().toString()), 200);
        assertThat(vectors(id)).containsExactly(first, next);
        assertThat(visible(id)).containsExactly(next);
        assertThat(search.matching("firstmodel")).doesNotContain(id);
        assertThat(search.matching("nextmodel")).contains(id);
        jdbc.update("""
                UPDATE listings SET published_at=now()-interval '1 day', expires_at=now() WHERE id=?
                """, id);
        assertThat(visible(id)).isEmpty();
        assertThat(search.matching("nextmodel")).doesNotContain(id);
    }

    private void patchTitle(UUID id, String title) throws Exception {
        var body = json.createObjectNode().put("expectedContentVersion", 1).put("title", title);
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/listings/" + id))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + access)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body.toString()));
        api.expect(api.send(request), 200);
    }

    private List<String> visible(UUID id) {
        return jdbc.queryForList("SELECT search_vector::text FROM live_listing_search WHERE listing_id=?",
                String.class, id);
    }

    private List<String> vectors(UUID id) {
        return jdbc.queryForList("""
                SELECT search_vector::text FROM listing_versions WHERE listing_id=? ORDER BY version_no
                """, String.class, id);
    }
}
