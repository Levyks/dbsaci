# MERGE: the standard Oracle upsert, ubiquitous in ETL / staging-to-target
# loads. PostgreSQL 15+ has MERGE with compatible syntax, so the gap here is
# mostly routing (DbSaci treats MERGE as neither a query nor known DML).
# `MERGE` is a hard PostgreSQL 15 floor with no portable lowering (the
# rowcount-reporting case in particular cannot be a DO block), so this group is
# skipped on older backends.
# requires-pg: 15
#
# Cases that need to inspect the result run the MERGE in `-- setup:` and assert
# the resulting table state in the body.

-- fixture: CREATE TABLE IF NOT EXISTS mtgt (id INT PRIMARY KEY, val TEXT)
-- fixture: CREATE TABLE IF NOT EXISTS msrc (id INT PRIMARY KEY, val TEXT)
-- fixture: CREATE TABLE IF NOT EXISTS rv_mt (id INT, v VARCHAR(10))

-- case: merge_update_reports_rowcount
-- setup: TRUNCATE mtgt
-- setup: INSERT INTO mtgt (id, val) VALUES (1, 'old')
MERGE INTO mtgt d USING (SELECT 1 AS id, 'new' AS val FROM DUAL) s ON (d.id = s.id)
WHEN MATCHED THEN UPDATE SET d.val = s.val
-- rowcount: 1
-- end

-- case: merge_updates_the_row
-- setup: TRUNCATE mtgt
-- setup: INSERT INTO mtgt (id, val) VALUES (1, 'old')
-- setup: MERGE INTO mtgt d USING (SELECT 1 AS id, 'new' AS val FROM DUAL) s ON (d.id = s.id) WHEN MATCHED THEN UPDATE SET d.val = s.val
SELECT val FROM mtgt WHERE id = 1
-- expect:
new
-- end

-- case: merge_inserts_when_not_matched
-- setup: TRUNCATE mtgt
-- setup: MERGE INTO mtgt d USING (SELECT 2 AS id, 'fresh' AS val FROM DUAL) s ON (d.id = s.id) WHEN NOT MATCHED THEN INSERT (id, val) VALUES (s.id, s.val)
SELECT val FROM mtgt WHERE id = 2
-- expect:
fresh
-- end

-- case: merge_both_branches
-- setup: TRUNCATE mtgt
-- setup: INSERT INTO mtgt (id, val) VALUES (1, 'old')
-- setup: CREATE TABLE IF NOT EXISTS msrc2 (id INT, val TEXT)
-- setup: TRUNCATE msrc2
-- setup: INSERT INTO msrc2 VALUES (1, 'upd'), (3, 'ins')
-- setup: MERGE INTO mtgt d USING msrc2 s ON (d.id = s.id) WHEN MATCHED THEN UPDATE SET d.val = s.val WHEN NOT MATCHED THEN INSERT (id, val) VALUES (s.id, s.val)
SELECT id, val FROM mtgt ORDER BY id
-- expect:
1 | upd
3 | ins
-- end

-- case: merge_matched_delete_clause
-- setup: TRUNCATE mtgt
-- setup: INSERT INTO mtgt (id, val) VALUES (1, 'keep'), (2, 'drop')
-- setup: MERGE INTO mtgt d USING (SELECT 2 AS id FROM DUAL) s ON (d.id = s.id) WHEN MATCHED THEN UPDATE SET d.val = 'updated' DELETE WHERE d.val = 'updated'
SELECT id FROM mtgt ORDER BY id
-- expect:
1
-- end

# MERGE semantics from the 0.3.0 translator review (no unique key on the
# target, UPDATE/INSERT WHERE filters, DELETE WHERE after UPDATE).

-- case: merge_without_unique_key_honours_on
-- setup: DELETE FROM rv_mt
-- setup: INSERT INTO rv_mt (id, v) VALUES (1, 'a')
-- setup: MERGE INTO rv_mt d USING (SELECT 1 id, 'b' v FROM DUAL UNION ALL SELECT 2, 'c' FROM DUAL) s ON (d.id = s.id) WHEN MATCHED THEN UPDATE SET d.v = s.v WHEN NOT MATCHED THEN INSERT (id, v) VALUES (s.id, s.v)
SELECT id, v FROM rv_mt ORDER BY id
-- expect:
1 | b
2 | c
-- end

-- case: merge_update_where_and_insert_where
-- setup: DELETE FROM rv_mt
-- setup: INSERT INTO rv_mt (id, v) VALUES (1, 'a')
-- setup: INSERT INTO rv_mt (id, v) VALUES (3, 'z')
-- setup: MERGE INTO rv_mt d USING (SELECT 1 id, 'b' v FROM DUAL UNION ALL SELECT 2, 'c' FROM DUAL UNION ALL SELECT 3, 'y' FROM DUAL UNION ALL SELECT 4, 'q' FROM DUAL) s ON (d.id = s.id) WHEN MATCHED THEN UPDATE SET d.v = s.v WHERE s.id <> 3 WHEN NOT MATCHED THEN INSERT (id, v) VALUES (s.id, s.v) WHERE s.id <> 4
SELECT id, v FROM rv_mt ORDER BY id
-- expect:
1 | b
2 | c
3 | z
-- end

-- case: merge_delete_only_updated_rows
-- setup: DELETE FROM rv_mt
-- setup: INSERT INTO rv_mt (id, v) VALUES (1, 'a')
-- setup: MERGE INTO rv_mt d USING (SELECT 1 id, 'gone' v FROM DUAL UNION ALL SELECT 2, 'gone' FROM DUAL) s ON (d.id = s.id) WHEN MATCHED THEN UPDATE SET d.v = s.v DELETE WHERE d.v = 'gone' WHEN NOT MATCHED THEN INSERT (id, v) VALUES (s.id, s.v)
SELECT id, v FROM rv_mt ORDER BY id
-- expect:
2 | gone
-- end
