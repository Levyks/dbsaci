import java.sql.*;
import java.util.Collections;
import java.util.Properties;

public class JdbcCompat {
    static int pass = 0, fail = 0;
    static void check(String name, Object got, Object want) {
        boolean ok = (got == null && want == null) || (got != null && got.equals(want));
        System.out.printf("%s %s -> %s%s%n", ok ? "PASS" : "FAIL", name, got, ok ? "" : " (want " + want + ")");
        if (ok) pass++; else fail++;
    }
    public static void main(String[] a) throws Exception {
        String host = System.getenv().getOrDefault("DBSACI_HOST", "127.0.0.1");
        String port = System.getenv().getOrDefault("DBSACI_PORT", "1521");
        String user = System.getenv().getOrDefault("DBSACI_USER", "corpus");
        String pw   = System.getenv().getOrDefault("DBSACI_PASSWORD", "corpus");
        String svc  = System.getenv().getOrDefault("DBSACI_SERVICE", "FREEPDB1");
        String url = "jdbc:oracle:thin:@//" + host + ":" + port + "/" + svc;
        System.out.println("connecting: " + url + " as " + user);
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            System.out.println("connected; " + c.getMetaData().getDatabaseProductVersion());
            check("isvalid_fresh_connection", c.isValid(5), true);
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT 1 FROM DUAL")) { r.next(); check("select_1", r.getInt(1), 1); }
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT name FROM people WHERE id = 1")) { r.next(); check("people_row", r.getString(1), "Ada"); }
            try (PreparedStatement p = c.prepareStatement("SELECT name FROM people WHERE id = ?")) {
                p.setInt(1, 3);
                try (ResultSet r = p.executeQuery()) { r.next(); check("bind", r.getString(1), "Linus"); }
            }
            c.setAutoCommit(false);
            try (PreparedStatement p = c.prepareStatement("INSERT INTO people (id, name, team_id) VALUES (?, ?, ?)")) {
                p.setInt(1, 91); p.setString(2, "Jdbc"); p.setInt(3, 2);
                check("insert_rows", p.executeUpdate(), 1);
            }
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT name FROM people WHERE id = 91")) {
                r.next(); check("insert_visible", r.getString(1), "Jdbc");
            }
            c.rollback();
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT COUNT(*) FROM people WHERE id = 91")) {
                r.next(); check("rollback", r.getInt(1), 0);
            }
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT LEVEL FROM DUAL CONNECT BY LEVEL <= 2500")) {
                int n = 0, last = 0; while (r.next()) { n++; last = r.getInt(1); }
                check("big_count", n, 2500); check("big_last", last, 2500);
            }
            try (PreparedStatement p = c.prepareStatement("INSERT INTO people (id, name, team_id) VALUES (?, ?, ?)")) {
                int[][] rows = {{201,1},{202,2},{203,3}};
                for (int[] rr : rows) { p.setInt(1, rr[0]); p.setString(2, "B" + rr[0]); p.setInt(3, rr[1]); p.addBatch(); }
                int[] counts = p.executeBatch();
                int sum = 0; for (int x : counts) sum += (x == Statement.SUCCESS_NO_INFO ? 1 : x);
                check("batch_insert_count", sum, 3);
            }
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT COUNT(*) FROM people WHERE id BETWEEN 201 AND 203")) {
                r.next(); check("batch_insert_visible", r.getInt(1), 3);
            }
            c.rollback();
            try (Statement s = c.createStatement()) {
                try { s.execute("DROP TABLE jdbc_types"); } catch (SQLException ignore) {}
                s.execute("CREATE TABLE jdbc_types (price NUMBER(10,2), dv BINARY_DOUBLE)");
                s.execute("INSERT INTO jdbc_types (price, dv) VALUES (1234.56, 3.5)");
            }
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT price, dv FROM jdbc_types")) {
                r.next();
                // Real NUMBER(p,s) via compact jdbc-describe scale (same as ODP.NET).
                check("number_ps_value", r.getBigDecimal(1).toPlainString(), "1234.56");
                check("number_ps_precision", r.getMetaData().getPrecision(1), 10);
                check("number_ps_scale", r.getMetaData().getScale(1), 2);
                check("binary_double_value", r.getDouble(2), 3.5);
            }
            try (Statement s = c.createStatement()) { s.execute("DROP TABLE jdbc_types"); }
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(
                    "SELECT CAST(TIMESTAMP '2024-02-29 13:14:15' AS TIMESTAMP) FROM DUAL")) {
                r.next();
                String tn = r.getMetaData().getColumnTypeName(1);
                check("timestamp_type_name", tn != null && tn.toUpperCase().contains("TIMESTAMP"), true);
            }
            try (Statement s1 = c.createStatement(); Statement s2 = c.createStatement()) {
                ResultSet r1 = s1.executeQuery("SELECT name FROM people WHERE id = 1");
                ResultSet r2 = s2.executeQuery("SELECT name FROM people WHERE id = 2");
                r1.next(); r2.next();
                check("multi_cursor_first", r1.getString(1), "Ada");
                check("multi_cursor_second", r2.getString(1), "Grace");
            }
            try (Statement s = c.createStatement()) {
                try {
                    s.execute("CREATE PROCEDURE open_emp (c OUT SYS_REFCURSOR) AS BEGIN OPEN c FOR SELECT 1 FROM dual; END;");
                    check("refcursor_rejected", false, true);
                } catch (SQLException e) {
                    check("refcursor_ora_3001", e.getMessage() != null && e.getMessage().contains("03001"), true);
                }
            }
            runNullWireProbe(c);
            runLongStatementProbes(c);
            runValidityProbes(c);
            runBillingAlternationProbe(c, url, user, pw);
            c.commit();
        }
        // Oracle's transaction model with autoCommit=true (the JDBC / HikariCP
        // default): writes persist without COMMIT, a session sees other
        // sessions' commits on its next statement, a reused PreparedStatement
        // re-executes.
        try (Connection setup = DriverManager.getConnection(url, user, pw); Statement s = setup.createStatement()) {
            try { s.execute("DROP TABLE jdbc_ac"); } catch (SQLException ignore) {}
            s.execute("CREATE TABLE jdbc_ac (n NUMBER(10))");
        }
        try (Connection w = DriverManager.getConnection(url, user, pw);
             PreparedStatement p = w.prepareStatement("INSERT INTO jdbc_ac VALUES (?)")) {
            w.setAutoCommit(true);
            int sum = 0;
            for (int i = 1; i <= 3; i++) { p.setInt(1, i); sum += p.executeUpdate(); }
            check("prepared_reexecute", sum, 3);
        }
        try (Connection r = DriverManager.getConnection(url, user, pw);
             Connection w = DriverManager.getConnection(url, user, pw);
             PreparedStatement q = r.prepareStatement("SELECT COUNT(*) FROM jdbc_ac")) {
            r.setAutoCommit(false);
            try (ResultSet rs = q.executeQuery()) { rs.next(); check("autocommit_write_persists", rs.getInt(1), 3); }
            w.setAutoCommit(true);
            try (Statement s = w.createStatement()) { s.executeUpdate("INSERT INTO jdbc_ac VALUES (4)"); }
            try (ResultSet rs = q.executeQuery()) { rs.next(); check("next_statement_sees_other_commit", rs.getInt(1), 4); }
            r.commit();
            try (Statement s = w.createStatement()) { s.execute("DROP TABLE jdbc_ac"); }
        }
        // ojdbc closes abandoned cursors by piggybacking a close-cursors call
        // (with the cursor ids) in front of the next Execute. Closing server
        // cursor 3 put the bytes `03 | 03 5e` next to each other, which 0.3.2
        // misread as TTC function 0x03 -> ORA-03001 (SQLState 0A000, evicted
        // by HikariCP). Abandon several cursors with rows left, in sequence.
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            int ok = 0;
            for (int i = 1; i <= 8; i++) {
                try (PreparedStatement p = c.prepareStatement("SELECT LEVEL * " + i + " FROM DUAL CONNECT BY LEVEL <= 50");
                     ResultSet r = p.executeQuery()) {
                    r.next();
                    ok++;
                } catch (SQLException e) {
                    System.out.println("   detail: " + e.getMessage().trim());
                }
            }
            check("abandoned_cursor_piggyback_close", ok, 8);
        }
        System.out.printf("%n%d/%d checks passed%n", pass, pass + fail);
        System.exit(fail == 0 ? 0 : 1);
    }

    static void runNullWireProbe(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            try { s.execute("DROP TABLE A_EQUIP_RELATIONSHIP"); } catch (SQLException ignore) {}
            try { s.execute("DROP TABLE A_EQUIP_METER"); } catch (SQLException ignore) {}
            try { s.execute("DROP TABLE A_DATA_CATALOGUE"); } catch (SQLException ignore) {}
            s.execute("CREATE TABLE A_DATA_CATALOGUE (METER_ID NUMBER(10), DATA_ID NUMBER(10), TF_NO NUMBER(10), C_DATE DATE, C_TS TIMESTAMP, C_V VARCHAR2(20))");
            s.execute("CREATE TABLE A_EQUIP_METER (METER_ID NUMBER(10), METER_NO VARCHAR2(30), ASSETNO VARCHAR2(30), M_POSITION VARCHAR2(30), STATUS VARCHAR2(2), PROTOCOL VARCHAR2(20), \"TYPE\" VARCHAR2(20), METER_MODEL VARCHAR2(40), ORG_NO VARCHAR2(20), WIRINGMODE VARCHAR2(20), INSTALLATIONDATE DATE, REMOVALDATE DATE)");
            s.execute("CREATE TABLE A_EQUIP_RELATIONSHIP (P_EQUIPMENT_ID VARCHAR2(30), EQUIPMENT_ID NUMBER(10), STATUS VARCHAR2(2))");
            s.execute("INSERT INTO A_EQUIP_METER (METER_ID, METER_NO, ASSETNO, M_POSITION, STATUS, PROTOCOL, \"TYPE\", METER_MODEL, ORG_NO, WIRINGMODE, INSTALLATIONDATE, REMOVALDATE) VALUES (10, 'MTR10', 'ASSET10', NULL, '01', NULL, NULL, NULL, NULL, NULL, NULL, NULL)");
            s.execute("INSERT INTO A_EQUIP_RELATIONSHIP (P_EQUIPMENT_ID, EQUIPMENT_ID, STATUS) VALUES ('BOX1', 10, '01')");
            for (int i = 0; i < 40; i++) {
                int meter = 100 + i;
                s.execute("INSERT INTO A_EQUIP_METER (METER_ID, METER_NO, STATUS) VALUES (" + meter + ", 'MTR" + meter + "', '01')");
                s.execute("INSERT INTO A_EQUIP_RELATIONSHIP (P_EQUIPMENT_ID, EQUIPMENT_ID, STATUS) VALUES ('BOXALL', " + meter + ", '01')");
                if (i % 2 == 0) {
                    s.execute("INSERT INTO A_DATA_CATALOGUE (METER_ID, DATA_ID, TF_NO) VALUES (" + meter + ", " + (1000 + i) + ", " + (i + 1) + ")");
                }
            }
        }
        String boxMembers =
            "SELECT c.DATA_ID DATA_ID, c.TF_NO TF_NO, r.P_EQUIPMENT_ID ED_ID, m.METER_ID METER_ID, m.METER_NO METER_NO, m.ASSETNO ASSETNO, " +
            "m.M_POSITION M_POSITION, m.STATUS STATUS, m.PROTOCOL PROTOCOL, m.\"TYPE\" \"TYPE\", m.METER_MODEL METER_MODEL, m.ORG_NO ORG_NO, " +
            "m.WIRINGMODE WIRINGMODE, m.INSTALLATIONDATE INSTALLATIONDATE, m.REMOVALDATE REMOVALDATE, r.P_EQUIPMENT_ID P_EQUIPMENT_ID " +
            "FROM A_EQUIP_RELATIONSHIP r " +
            "JOIN A_EQUIP_METER m ON m.METER_ID = r.EQUIPMENT_ID " +
            "LEFT JOIN A_DATA_CATALOGUE c ON c.METER_ID = m.METER_ID " +
            "WHERE r.P_EQUIPMENT_ID = ? AND r.STATUS = '01' " +
            "ORDER BY m.METER_NO";
        try (PreparedStatement p = c.prepareStatement(boxMembers)) {
            p.setString(1, "BOX1");
            try (ResultSet r = p.executeQuery()) {
                check("box_members_row", r.next(), true);
                check("null_number_getString", r.getString("DATA_ID"), null);
                check("null_number_getBigDecimal", r.getBigDecimal("TF_NO"), null);
                check("null_number_getLong_zero", r.getLong("TF_NO"), 0L);
                check("null_number_getLong_wasNull", r.wasNull(), true);
                check("null_date_getTimestamp", r.getTimestamp("INSTALLATIONDATE"), null);
                check("null_varchar_getString", r.getString("PROTOCOL"), null);
            }
        }
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(
                "SELECT c.DATA_ID DATA_ID, c.TF_NO TF_NO, m.METER_NO METER_NO FROM A_EQUIP_RELATIONSHIP r " +
                "JOIN A_EQUIP_METER m ON m.METER_ID = r.EQUIPMENT_ID " +
                "LEFT JOIN A_DATA_CATALOGUE c ON c.METER_ID = m.METER_ID " +
                "WHERE r.P_EQUIPMENT_ID = 'BOXALL' ORDER BY m.METER_NO")) {
            int rows = 0;
            while (r.next()) {
                int i = rows;
                if (i % 2 == 0) {
                    check("mixed_null_number_value_" + i, r.getBigDecimal("DATA_ID").intValue(), 1000 + i);
                    check("mixed_null_tf_value_" + i, r.getLong("TF_NO"), (long) i + 1);
                } else {
                    check("mixed_null_number_string_" + i, r.getString("DATA_ID"), null);
                    check("mixed_null_number_decimal_" + i, r.getBigDecimal("TF_NO"), null);
                }
                rows++;
            }
            check("mixed_null_row_count", rows, 40);
        }
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(
                "SELECT c.DATA_ID N, c.C_DATE D, c.C_TS TS, c.C_V V FROM A_EQUIP_RELATIONSHIP r " +
                "JOIN A_EQUIP_METER m ON m.METER_ID = r.EQUIPMENT_ID " +
                "LEFT JOIN A_DATA_CATALOGUE c ON c.METER_ID = m.METER_ID WHERE r.P_EQUIPMENT_ID = 'BOX1'")) {
            r.next();
            check("outer_null_date_getString", r.getString("D"), null);
            check("outer_null_timestamp_getTimestamp", r.getTimestamp("TS"), null);
            check("outer_null_varchar_getString", r.getString("V"), null);
        }
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(
                "SELECT CAST(NULL AS NUMBER) CN, CAST(NULL AS DATE) CD, CAST(NULL AS TIMESTAMP) CTS, CAST(NULL AS VARCHAR2(20)) CV FROM DUAL")) {
            r.next();
            check("computed_null_number_getString", r.getString("CN"), null);
            check("computed_null_number_getBigDecimal", r.getBigDecimal("CN"), null);
            check("computed_null_date_getTimestamp", r.getTimestamp("CD"), null);
            check("computed_null_timestamp_getTimestamp", r.getTimestamp("CTS"), null);
            check("computed_null_varchar_getString", r.getString("CV"), null);
        }
    }

    static void runBillingAlternationProbe(Connection c, String url, String user, String pw) throws SQLException {
        try (Statement s = c.createStatement()) {
            try { s.execute("DROP TABLE BIZ_PUB_DATA_F_ENERGY_C"); } catch (SQLException ignore) {}
            try { s.execute("DROP TABLE BIZ_PUB_DATA_BASE_C"); } catch (SQLException ignore) {}
            try { s.execute("DROP TABLE A_DATA_CAT_BILLING"); } catch (SQLException ignore) {}
            try { s.execute("DROP TABLE UAP_ORGANIZATION"); } catch (SQLException ignore) {}
            s.execute("CREATE TABLE A_DATA_CAT_BILLING (METER_ASSET_NO VARCHAR2(30), DATA_ID NUMBER(10), ORG_NO VARCHAR2(20))");
            s.execute("CREATE TABLE UAP_ORGANIZATION (NO VARCHAR2(20))");
            s.execute("CREATE TABLE BIZ_PUB_DATA_BASE_C (DATA_ID NUMBER(10), TV TIMESTAMP)");
            s.execute("CREATE TABLE BIZ_PUB_DATA_F_ENERGY_C (DATA_ID NUMBER(10), TV TIMESTAMP, FA NUMBER(18,6))");
            s.execute("INSERT INTO A_DATA_CAT_BILLING VALUES ('M1', 1, NULL)");
            s.execute("INSERT INTO BIZ_PUB_DATA_BASE_C VALUES (1, TIMESTAMP '2024-01-02 00:00:00')");
            s.execute("INSERT INTO BIZ_PUB_DATA_BASE_C VALUES (1, TIMESTAMP '2024-01-02 01:00:00')");
            s.execute("INSERT INTO BIZ_PUB_DATA_F_ENERGY_C VALUES (1, TIMESTAMP '2024-01-02 00:00:00', 10.5)");
            s.execute("INSERT INTO BIZ_PUB_DATA_F_ENERGY_C VALUES (1, TIMESTAMP '2024-01-02 01:00:00', 11.5)");
        }
        c.commit();
        String lastBilling =
            "SELECT a.meter_asset_no METER, b.tv TV, fe.fa AEDT " +
            "FROM A_DATA_CAT_BILLING a " +
            "JOIN biz_pub_data_base_c b ON a.data_id = b.data_id " +
            "LEFT JOIN uap_organization o ON a.org_no = o.no " +
            "LEFT JOIN biz_pub_data_f_energy_c fe ON b.data_id = fe.data_id AND b.tv = fe.tv " +
            "WHERE a.meter_asset_no = ? " +
            "AND b.tv = (SELECT MAX(b2.tv) FROM A_DATA_CAT_BILLING a2 " +
            "JOIN biz_pub_data_base_c b2 ON a2.data_id = b2.data_id " +
            "WHERE a2.meter_asset_no = ? AND b2.tv BETWEEN ? AND ?)";
        String dayBilling =
            "SELECT MAX(fe.tv) TV, MAX(fe.fa) AEDT FROM A_DATA_CAT_BILLING a " +
            "JOIN biz_pub_data_f_energy_c fe ON a.data_id = fe.data_id " +
            "WHERE a.meter_asset_no = ? AND fe.tv >= ? AND fe.tv < ? AND fe.fa IS NOT NULL";
        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", pw);
        props.setProperty("oracle.jdbc.implicitStatementCacheSize", "20");
        try (Connection cached = DriverManager.getConnection(url, props);
             PreparedStatement last = cached.prepareStatement(lastBilling);
             PreparedStatement day = cached.prepareStatement(dayBilling)) {
            for (int i = 0; i < 25; i++) {
                last.setString(1, "M1");
                last.setString(2, "M1");
                last.setDate(3, java.sql.Date.valueOf("2024-01-01"));
                last.setDate(4, java.sql.Date.valueOf("2024-01-03"));
                try (ResultSet r = last.executeQuery()) {
                    r.next();
                    check("last_billing_meter_" + i, r.getString("METER"), "M1");
                    check("last_billing_aedt_" + i, r.getBigDecimal("AEDT").stripTrailingZeros().toPlainString(), "11.5");
                }
                day.setString(1, "M1");
                day.setTimestamp(2, Timestamp.valueOf("2024-01-02 00:00:00"));
                day.setTimestamp(3, Timestamp.valueOf("2024-01-03 00:00:00"));
                try (ResultSet r = day.executeQuery()) {
                    r.next();
                    check("day_billing_aedt_" + i, r.getBigDecimal("AEDT").stripTrailingZeros().toPlainString(), "11.5");
                }
            }
        }
    }

    // Connection pools (HikariCP, the Micronaut JDBC health indicator) call
    // Connection.isValid(timeout), which ojdbc answers with a TTC ping. A false
    // result makes the pool discard the connection.
    static void runValidityProbes(Connection c) throws SQLException {
        check("isvalid_after_long_sql", c.isValid(5), true);
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT 1 FROM DUAL")) { r.next(); }
        check("isvalid_after_query", c.isValid(5), true);
        try { check("in_500_binds_for_isvalid", countInList(c, 500), 1); } catch (SQLException e) { check("in_500_binds_for_isvalid", e.getMessage(), "ok"); }
        check("isvalid_after_large_execute", c.isValid(5), true);
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT LEVEL FROM DUAL CONNECT BY LEVEL <= 2500")) {
            while (r.next()) { }
        }
        check("isvalid_after_many_row_fetch", c.isValid(5), true);
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT LEVEL FROM DUAL CONNECT BY LEVEL <= 2500")) {
            r.next();
            check("isvalid_with_open_cursor", c.isValid(5), true);
        }
        // HikariCP-style loop: validate, borrow-style query, validate again.
        boolean allValid = true;
        long worst = 0;
        for (int i = 0; i < 50; i++) {
            long t0 = System.nanoTime();
            allValid &= c.isValid(5);
            worst = Math.max(worst, (System.nanoTime() - t0) / 1_000_000);
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT 1 FROM DUAL")) { r.next(); }
        }
        check("isvalid_pool_loop_50", allValid, true);
        check("isvalid_pool_loop_fast", worst < 1000, true);
    }

    static void runLongStatementProbes(Connection c) throws SQLException {
        check("in_300_binds", countInList(c, 300), 1);
        check("isvalid_after_in_300_binds", c.isValid(5), true);
        check("in_500_binds", countInList(c, 500), 1);
        check("isvalid_after_in_500_binds", c.isValid(5), true);
        check("long_sql_4k_no_binds", longSelect(c, 4_200), 1);
        check("isvalid_after_long_sql_4k_no_binds", c.isValid(5), true);
        check("long_sql_32k_no_binds", longSelect(c, 33_000), 1);
        check("isvalid_after_long_sql_32k_no_binds", c.isValid(5), true);
    }

    static int countInList(Connection c, int n) throws SQLException {
        String marks = String.join(",", Collections.nCopies(n, "?"));
        try (PreparedStatement p = c.prepareStatement("SELECT COUNT(*) FROM people WHERE id IN (" + marks + ")")) {
            for (int i = 1; i <= n; i++) p.setLong(i, i == 1 ? 1 : 900000 + i);
            try (ResultSet r = p.executeQuery()) {
                r.next();
                return r.getInt(1);
            }
        }
    }

    static int longSelect(Connection c, int targetLength) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT 1 /*");
        while (sql.length() < targetLength) sql.append('x');
        sql.append("*/ FROM DUAL");
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql.toString())) {
            r.next();
            return r.getInt(1);
        }
    }
}
