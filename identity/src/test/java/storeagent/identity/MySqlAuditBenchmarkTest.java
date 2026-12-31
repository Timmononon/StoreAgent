package storeagent.identity;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Opt-in, single JDBC connection, synthetic data only. No DDL or DML on real account tables. Run
 * after applying the Flyway migrations in a dedicated loopback test database.
 */
@EnabledIfEnvironmentVariable(named = "STOREAGENT_AUDIT_BENCHMARK", matches = "true")
@EnabledIfEnvironmentVariable(
    named = "IDENTITY_JDBC_URL",
    matches = "jdbc:mysql://127[.]0[.]0[.]1:3306/storeagent_identity_test(\\?.*)?")
class MySqlAuditBenchmarkTest {
  private static final int SAMPLES = 60;
  private static final int WARMUPS = 5;

  private record Workload(String name, String filter, String page) {
    String select(String table) {
      return """
SELECT e.id, e.actor_id, actor.username, e.target_id, target.username, e.operation, e.created_at
FROM %s e
LEFT JOIN bench_actors actor ON actor.id=e.actor_id
LEFT JOIN bench_targets target ON target.id=e.target_id
WHERE %s ORDER BY e.created_at DESC, e.id DESC LIMIT 26 %s
"""
          .formatted(table, filter, page);
    }
  }

  private static final List<Workload> CASES =
      List.of(
          new Workload("target", "e.target_id=101", ""),
          new Workload(
              "interval",
              "e.created_at >= '2026-01-01 01:00:00' AND e.created_at < '2026-01-01 01:01:00'",
              ""),
          new Workload("actor", "e.actor_id=17", ""),
          new Workload("deep_offset", "e.target_id=1", "OFFSET 40000"),
          new Workload(
              "deep_cursor",
              """
              e.target_id=1 AND (e.created_at < '2026-01-01 00:33:20' OR
              (e.created_at = '2026-01-01 00:33:20' AND e.id < 20002))
              """,
              ""));

  private static final String[] TABLES = {"bench_baseline", "bench_two", "bench_indexed"};

  private static void prepare(Statement st) throws SQLException {
    // One row per number, stable distribution. Five digit tables avoid changing server limits.
    for (int i = 0; i < 5; i++) {
      st.execute("CREATE TEMPORARY TABLE digit_" + i + " (n INT PRIMARY KEY)");
      st.execute("INSERT INTO digit_" + i + " VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9)");
    }
    st.execute(
        """
        CREATE TEMPORARY TABLE bench_numbers (n INT PRIMARY KEY)
        SELECT 1+a.n+10*b.n+100*c.n+1000*d.n+10000*e.n AS n
        FROM digit_0 a CROSS JOIN digit_1 b CROSS JOIN digit_2 c
         CROSS JOIN digit_3 d CROSS JOIN digit_4 e
        """);
    for (String who : List.of("actors", "targets")) {
      st.execute(
          "CREATE TEMPORARY TABLE bench_"
              + who
              + " (id INT PRIMARY KEY, username VARCHAR(100)) ENGINE=InnoDB");
      st.execute(
          "INSERT INTO bench_"
              + who
              + " SELECT n,CONCAT('synthetic_',n) FROM bench_numbers WHERE n<=1001");
    }
    for (String table : TABLES) {
      st.execute("CREATE TEMPORARY TABLE " + table + " LIKE account_admin_events");
    }
    st.execute(
        """
        ALTER TABLE bench_baseline DROP INDEX ix_admin_target_time, DROP INDEX ix_admin_time,
        DROP INDEX ix_admin_actor_time
        """);
    st.execute("ALTER TABLE bench_two DROP INDEX ix_admin_actor_time");
  }

  private static void load(Statement st) throws SQLException {
    var samples = new double[TABLES.length][9];
    for (int pass = -1; pass < samples[0].length; pass++) {
      for (int turn = 0; turn < TABLES.length; turn++) {
        int index = Math.floorMod(turn + pass, TABLES.length);
        String name = TABLES[index];
        st.execute("TRUNCATE TABLE " + name);
        String insert =
            """
            INSERT INTO %s (id,actor_id,target_id,operation,created_at)
            SELECT n,1+MOD(n,1000),IF(MOD(n,2)=0,1,2+MOD(n DIV 2,1000)),
              'account_changed',TIMESTAMPADD(SECOND,(n-1) DIV 10,'2026-01-01 00:00:00')
            FROM bench_numbers ORDER BY n
            """
                .formatted(name);
        long start = System.nanoTime();
        int count = st.executeUpdate(insert);
        double duration = (System.nanoTime() - start) / 1e6;
        assertEquals(100000, count);
        if (pass >= 0) samples[index][pass] = duration;
      }
    }
    for (int i = 0; i < TABLES.length; i++) {
      System.out.printf(
          Locale.ROOT, "BENCH inserts %s ms %s%n", TABLES[i], Arrays.toString(samples[i]));
      report("insert_100k", TABLES[i], samples[i]);
    }
  }

  private static List<Long> rows(Statement st, String query) throws SQLException {
    var result = new ArrayList<Long>();
    try (var rs = st.executeQuery(query)) {
      while (rs.next()) result.add(rs.getLong(1));
    }
    return result;
  }

  private static void report(String name, String table, double[] values) {
    Arrays.sort(values);
    System.out.printf(
        Locale.ROOT,
        "BENCH %s %s n=%d p50=%.3fms p95=%.3fms%n",
        name,
        table,
        values.length,
        values[(values.length - 1) / 2],
        values[(int) Math.ceil(values.length * .95) - 1]);
  }

  @Test
  void compareEquivalentResultsAndPlans() throws SQLException {
    try (Connection db =
            DriverManager.getConnection(
                System.getenv("IDENTITY_JDBC_URL"),
                System.getenv("IDENTITY_DB_USER"),
                System.getenv("IDENTITY_DB_PASSWORD"));
        Statement st = db.createStatement()) {
      assertEquals("storeagent_identity_test", db.getCatalog());
      System.out.println("BENCH MySQL " + db.getMetaData().getDatabaseProductVersion());
      prepare(st);
      load(st);
      List<Long> offset = null;
      for (Workload workload : CASES) {
        List<Long> expected = rows(st, workload.select(TABLES[0]));
        assertEquals(26, expected.size());
        if (workload.name().equals("deep_offset")) offset = expected;
        if (workload.name().equals("deep_cursor")) assertEquals(offset, expected);
        double[][] times = new double[TABLES.length][SAMPLES];
        for (int pass = -WARMUPS; pass < SAMPLES; pass++) {
          for (int turn = 0; turn < TABLES.length; turn++) {
            int index = Math.floorMod(turn + pass, TABLES.length);
            String sql = workload.select(TABLES[index]);
            long start = System.nanoTime();
            var found = rows(st, sql);
            double duration = (System.nanoTime() - start) / 1e6;
            assertEquals(expected, found);
            if (pass >= 0) times[index][pass] = duration;
          }
        }
        for (int i = 0; i < TABLES.length; i++) {
          System.out.printf(
              Locale.ROOT,
              "SAMPLES %s %s ms %s%n",
              workload.name(),
              TABLES[i],
              Arrays.toString(times[i]));
          report(workload.name(), TABLES[i], times[i]);
          try (var rs = st.executeQuery("EXPLAIN ANALYZE " + workload.select(TABLES[i]))) {
            assertTrue(rs.next());
            System.out.println(rs.getString(1));
          }
        }
      }
    }
  }
}
