package db.migration;

import com.melbournemarketplace.search.SearchText;
import java.sql.Connection;
import java.sql.SQLException;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V7__listing_search extends BaseJavaMigration {
    @Override
    public void migrate(Context context) throws SQLException {
        var connection = context.getConnection();
        backfill(connection);
        try (var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE VIEW live_listing_search AS
                    SELECT l.id AS listing_id, l.content_version, l.read_version, l.published_at, l.expires_at,
                           v.search_vector, v.title, v.category_id, c.parent_id AS parent_category_id,
                           v.suburb_id, v.price_cents, v.price_mode, v.appearance, v.delivery_modes
                    FROM listings l
                    JOIN listing_versions v ON v.listing_id=l.id AND v.version_no=l.content_version
                    LEFT JOIN categories c ON c.id=v.category_id
                    WHERE l.status='AVAILABLE' AND l.expires_at>statement_timestamp()
                    """);
            statement.execute("""
                    INSERT INTO search_synonyms(group_id,language,term,normalized_term)
                    SELECT group_id::uuid, lang, word, word
                    FROM (VALUES
                        ('e21d37e7-ad02-4414-9826-620acfa30001', ARRAY['laptop'], ARRAY['笔记本电脑']),
                        ('e21d37e7-ad02-4414-9826-620acfa30002', ARRAY['bike','bicycle'], ARRAY['单车','自行车']),
                        ('e21d37e7-ad02-4414-9826-620acfa30003', ARRAY['sofa','couch'], ARRAY['沙发']),
                        ('e21d37e7-ad02-4414-9826-620acfa30004', ARRAY['chair'], ARRAY['椅子']),
                        ('e21d37e7-ad02-4414-9826-620acfa30005', ARRAY['desk'], ARRAY['书桌']),
                        ('e21d37e7-ad02-4414-9826-620acfa30006', ARRAY['table'], ARRAY['桌子','餐桌']),
                        ('e21d37e7-ad02-4414-9826-620acfa30007', ARRAY['bed'], ARRAY['床']),
                        ('e21d37e7-ad02-4414-9826-620acfa30008', ARRAY['mattress'], ARRAY['床垫'])
                    ) groups(group_id,en,zh)
                    CROSS JOIN LATERAL (SELECT 'en' AS lang, unnest(en) AS word
                                        UNION ALL SELECT 'zh', unnest(zh)) words
                    """);
        }
    }

    private void backfill(Connection connection) throws SQLException {
        try (var read = connection.prepareStatement("""
                SELECT v.listing_id, v.version_no, v.title, v.description,
                       concat_ws(' ',p.name_en,p.name_zh,c.name_en,c.name_zh) AS categories
                FROM listing_versions v LEFT JOIN categories c ON c.id=v.category_id
                LEFT JOIN categories p ON p.id=c.parent_id
                """);
             var write = connection.prepareStatement("""
                UPDATE listing_versions SET search_vector=CAST(? AS tsvector)
                WHERE listing_id=? AND version_no=?
                """)) {
            read.setFetchSize(500);
            try (var rows = read.executeQuery()) {
                int count = 0;
                while (rows.next()) {
                    write.setString(1, SearchText.document(rows.getString("title"), rows.getString("description"),
                            rows.getString("categories")));
                    write.setObject(2, rows.getObject("listing_id"));
                    write.setLong(3, rows.getLong("version_no"));
                    write.addBatch();
                    if (++count % 500 == 0) write.executeBatch();
                }
                if (count % 500 != 0) write.executeBatch();
            }
        }
    }
}
