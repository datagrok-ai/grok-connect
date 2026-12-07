package grok_connect.providers;

import grok_connect.connectors_info.Credentials;
import grok_connect.connectors_info.DataConnection;
import grok_connect.connectors_info.DbCredentials;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import serialization.DataFrame;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

class DatabricksProviderTest {
    @Test
    void schemaGoesIntoUrlPath() {
        DatabricksProvider provider = new DatabricksProvider();
        DataConnection conn = new DataConnection();
        conn.credentials = new Credentials();
        conn.parameters.put("workspaceURL", "dbc-1.cloud.databricks.com");
        Assertions.assertTrue(provider.getConnectionStringImpl(conn).endsWith(":443/default"));
        conn.parameters.put(DbCredentials.SCHEMA, "sales");
        Assertions.assertTrue(provider.getConnectionStringImpl(conn).endsWith(":443/sales"));
        Assertions.assertNull(provider.getProperties(conn).getProperty("ConnSchema"));
    }

    private static Properties properties(String httpPath, String connString) {
        DataConnection conn = new DataConnection();
        conn.credentials = new Credentials();
        conn.parameters.put("workspaceURL", "dbc-1.cloud.databricks.com");
        conn.parameters.put("httpPath", httpPath);
        if (connString != null)
            conn.parameters.put(DbCredentials.CONNECTION_STRING, connString);
        conn.parameters.put(DbCredentials.DB, "main");
        conn.credentials.parameters.put("token", "t");
        return new DatabricksProvider().getProperties(conn);
    }

    @Test
    void resultFileDownloadThreadsDefaultTo10() {
        Properties props = properties("/sql/1.0/warehouses/w1", null);
        Assertions.assertEquals("10", props.getProperty("MaxResultFileDownloadThreads"));
        props.remove("MaxResultFileDownloadThreads");
        Properties expected = new Properties();
        expected.setProperty("SSL", "1");
        expected.setProperty("ConnCatalog", "main");
        expected.setProperty("AuthMech", "3");
        expected.setProperty(DbCredentials.UID, "token");
        expected.setProperty(DbCredentials.PWD, "t");
        Assertions.assertEquals(expected, props, "the other properties are unchanged");
    }

    @Test
    void resultFileDownloadThreadsInTheUrlAreTheUsers() {
        for (String setting : new String[] {"MaxResultFileDownloadThreads=4", "maxresultfiledownloadthreads=4",
                "MAXRESULTFILEDOWNLOADTHREADS = 4"})
            Assertions.assertNull(properties("/sql/1.0/warehouses/w1;" + setting, null).getProperty("MaxResultFileDownloadThreads"), setting);
        Assertions.assertNull(properties(null, "jdbc:databricks://h:443/default;httpPath=/x;MaxResultFileDownloadThreads=4;AuthMech=3")
                .getProperty("MaxResultFileDownloadThreads"));
        Assertions.assertEquals("10", properties(null, "jdbc:databricks://h:443/default;httpPath=/x;AuthMech=3")
                .getProperty("MaxResultFileDownloadThreads"));
        Assertions.assertEquals("10", properties("/sql/1.0/warehouses/MaxResultFileDownloadThreadsX", null)
                .getProperty("MaxResultFileDownloadThreads"), "only a setting counts, not the name inside a value");
    }

    // The two views with the columns Unity Catalog documents, in SQLite: the query itself is run, not read
    private static final String[] CONSTRAINT_VIEWS = {
            "CREATE TABLE referential_constraints (constraint_catalog TEXT, constraint_schema TEXT, constraint_name TEXT, " +
                    "unique_constraint_catalog TEXT, unique_constraint_schema TEXT, unique_constraint_name TEXT)",
            "CREATE TABLE key_column_usage (constraint_catalog TEXT, constraint_schema TEXT, constraint_name TEXT, " +
                    "table_catalog TEXT, table_schema TEXT, table_name TEXT, column_name TEXT, " +
                    "ordinal_position INTEGER, position_in_unique_constraint INTEGER)",
            // primary keys: one column, two columns, and one in another schema
            "INSERT INTO key_column_usage VALUES ('main', 'sales', 'customers_pk', 'main', 'sales', 'customers', 'customer_id', 1, NULL)",
            "INSERT INTO key_column_usage VALUES ('main', 'sales', 'order_lines_pk', 'main', 'sales', 'order_lines', 'order_id', 1, NULL)",
            "INSERT INTO key_column_usage VALUES ('main', 'sales', 'order_lines_pk', 'main', 'sales', 'order_lines', 'line_no', 2, NULL)",
            "INSERT INTO key_column_usage VALUES ('main', 'crm', 'regions_pk', 'main', 'crm', 'regions', 'region_id', 1, NULL)",
            // a key of one column
            "INSERT INTO referential_constraints VALUES ('main', 'sales', 'orders_customer_fk', 'main', 'sales', 'customers_pk')",
            "INSERT INTO key_column_usage VALUES ('main', 'sales', 'orders_customer_fk', 'main', 'sales', 'orders', 'customer_id', 1, 1)",
            // a key of two columns, declared in the other order than the key it points at
            "INSERT INTO referential_constraints VALUES ('main', 'sales', 'shipments_line_fk', 'main', 'sales', 'order_lines_pk')",
            "INSERT INTO key_column_usage VALUES ('main', 'sales', 'shipments_line_fk', 'main', 'sales', 'shipments', 'line_no', 1, 2)",
            "INSERT INTO key_column_usage VALUES ('main', 'sales', 'shipments_line_fk', 'main', 'sales', 'shipments', 'order_id', 2, 1)",
            // a key that points into another schema
            "INSERT INTO referential_constraints VALUES ('main', 'sales', 'orders_region_fk', 'main', 'crm', 'regions_pk')",
            "INSERT INTO key_column_usage VALUES ('main', 'sales', 'orders_region_fk', 'main', 'sales', 'orders', 'region_id', 1, 1)",
            // a key of another schema
            "INSERT INTO referential_constraints VALUES ('main', 'crm', 'contacts_region_fk', 'main', 'crm', 'regions_pk')",
            "INSERT INTO key_column_usage VALUES ('main', 'crm', 'contacts_region_fk', 'main', 'crm', 'contacts', 'region_id', 1, 1)",
    };

    private static List<String> foreignKeys(String schema) throws SQLException, ClassNotFoundException {
        Class.forName("org.sqlite.JDBC");
        try (Connection db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            try (Statement st = db.createStatement()) {
                for (String sql : CONSTRAINT_VIEWS)
                    st.executeUpdate(sql);
            }
            List<String> rows = new ArrayList<>();
            try (PreparedStatement ps = db.prepareStatement(DatabricksProvider.getForeignKeysSql("main", schema != null))) {
                if (schema != null)
                    ps.setString(1, schema);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next())
                        rows.add(String.join(" ", rs.getString("table_schema"), rs.getString("constraint_name"),
                                rs.getString("table_name") + "." + rs.getString("column_name"), "->",
                                rs.getString("foreign_table_name") + "." + rs.getString("foreign_column_name")));
                }
            }
            return rows;
        }
    }

    @Test
    void foreignKeysOfSchemaPairEachColumnWithTheKeyColumnItPointsAt() throws SQLException, ClassNotFoundException {
        Assertions.assertEquals(Arrays.asList(
                "sales orders_customer_fk orders.customer_id -> customers.customer_id",
                "sales shipments_line_fk shipments.line_no -> order_lines.line_no",
                "sales shipments_line_fk shipments.order_id -> order_lines.order_id"), foreignKeys("SALES"));
    }

    @Test
    void foreignKeysOfCatalogLeaveOutTheOnesThatPointIntoAnotherSchema() throws SQLException, ClassNotFoundException {
        Assertions.assertEquals(Arrays.asList(
                "crm contacts_region_fk contacts.region_id -> regions.region_id",
                "sales orders_customer_fk orders.customer_id -> customers.customer_id",
                "sales shipments_line_fk shipments.line_no -> order_lines.line_no",
                "sales shipments_line_fk shipments.order_id -> order_lines.order_id"), foreignKeys(null));
    }

    // information_schema.tables and .columns as Unity Catalog stores them (names lower-case), plus a schema stored in
    // mixed case, as a federated catalog might: the schema filter compares the stored name lower-cased
    private static final String[] INFO_SCHEMA_VIEWS = {
            "CREATE TABLE tables (table_catalog TEXT, table_schema TEXT, table_name TEXT, table_type TEXT)",
            "CREATE TABLE columns (table_catalog TEXT, table_schema TEXT, table_name TEXT, column_name TEXT, " +
                    "data_type TEXT, ordinal_position INTEGER)",
            "INSERT INTO tables VALUES ('main', 'sales', 'orders', 'MANAGED')",
            "INSERT INTO tables VALUES ('main', 'sales', 'orders_v', 'VIEW')",
            "INSERT INTO tables VALUES ('main', 'crm', 'orders', 'MANAGED')",
            "INSERT INTO tables VALUES ('other', 'sales', 'orders', 'MANAGED')",
            "INSERT INTO tables VALUES ('fed', 'Sales', 'Orders', 'FOREIGN')",
            "INSERT INTO columns VALUES ('main', 'sales', 'orders', 'id', 'INT', 1)",
            "INSERT INTO columns VALUES ('main', 'sales', 'orders', 'amount', 'DECIMAL(10,2)', 2)",
            "INSERT INTO columns VALUES ('main', 'sales', 'orders_v', 'id', 'INT', 1)",
            "INSERT INTO columns VALUES ('main', 'crm', 'orders', 'name', 'STRING', 1)",
            "INSERT INTO columns VALUES ('other', 'sales', 'orders', 'other_id', 'INT', 1)",
            "INSERT INTO columns VALUES ('fed', 'Sales', 'Orders', 'Id', 'INT', 1)",
    };

    // DatabricksProvider.getSchema's information_schema query, run in SQLite: catalog.schema.table.column is_view
    private static List<String> schema(String catalog, String schema, String table) throws SQLException, ClassNotFoundException {
        Class.forName("org.sqlite.JDBC");
        try (Connection db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            try (Statement st = db.createStatement()) {
                for (String sql : INFO_SCHEMA_VIEWS)
                    st.executeUpdate(sql);
            }
            DataFrame df = new DatabricksProvider().tryGetSchemaWithCatalogColumn(db, "main", catalog, schema, table, true);
            Assertions.assertNotNull(df);
            List<String> rows = new ArrayList<>();
            for (int i = 0; i < df.rowCount; i++)
                rows.add(df.getColumn(0).get(i) + "." + df.getColumn(1).get(i) + "." + df.getColumn(2).get(i) + "."
                        + df.getColumn(3).get(i) + " " + df.getColumn(5).get(i));
            return rows;
        }
    }

    @Test
    void schemaGivenInAnyCaseFindsTheLowerCaseSchema() throws SQLException, ClassNotFoundException {
        List<String> expected = Arrays.asList("main.sales.orders.id 0", "main.sales.orders.amount 0", "main.sales.orders_v.id 1");
        Assertions.assertEquals(expected, schema("main", "sales", null));
        Assertions.assertEquals(expected, schema("main", "Sales", null));
        Assertions.assertEquals(expected, schema("main", "SALES", null));
    }

    @Test
    void schemaStoredInMixedCaseIsStillFound() throws SQLException, ClassNotFoundException {
        Assertions.assertEquals(Collections.singletonList("fed.Sales.Orders.Id 0"), schema("fed", "Sales", null));
        Assertions.assertEquals(Collections.singletonList("fed.Sales.Orders.Id 0"), schema("fed", "sales", null));
        Assertions.assertEquals(Collections.emptyList(), schema("main", "nowhere", null));
    }

    @Test
    void schemaJoinsColumnsOfTheSameCatalogSchemaAndTable() throws SQLException, ClassNotFoundException {
        Assertions.assertEquals(Arrays.asList("main.crm.orders.name 0", "main.sales.orders.id 0", "main.sales.orders.amount 0"),
                schema("main", null, "orders"));
        Assertions.assertEquals(Arrays.asList("main.sales.orders.id 0", "main.sales.orders.amount 0"),
                schema("main", "sales", "orders"));
        Assertions.assertEquals(Collections.emptyList(), schema("main", "sales", "ORDERS"), "table names stay case-sensitive");
    }

    private static DataConnection connection(String token, String httpPath, String catalog) {
        DataConnection conn = new DataConnection();
        conn.credentials = new Credentials();
        conn.parameters.put("workspaceURL", "dbc-1.cloud.databricks.com");
        conn.parameters.put("httpPath", httpPath);
        conn.parameters.put(DbCredentials.DB, catalog);
        conn.credentials.parameters.put("token", token);
        return conn;
    }

    private static DataConnection connection() {
        return connection("a", "/sql/1.0/warehouses/w1", "main");
    }

    // SHOW CATALOGS lists the given catalogs; every other probe fails
    private static Connection catalogs(String... names) throws SQLException {
        Connection db = Mockito.mock(Connection.class);
        Statement st = Mockito.mock(Statement.class);
        Mockito.when(db.createStatement()).thenReturn(st);
        Mockito.when(st.executeQuery(Mockito.anyString())).thenThrow(new SQLException("[INSUFFICIENT_PERMISSIONS]"));
        if (names.length > 0)
            Mockito.doAnswer(call -> catalogRows(names)).when(st).executeQuery("SHOW CATALOGS");
        return db;
    }

    private static ResultSet catalogRows(String... names) throws SQLException {
        ResultSet rs = Mockito.mock(ResultSet.class);
        int[] row = {-1};
        Mockito.when(rs.next()).thenAnswer(i -> ++row[0] < names.length);
        Mockito.when(rs.getString(1)).thenAnswer(i -> names[row[0]]);
        return rs;
    }

    @Test
    void unityCatalogIsDetectedOncePerConnection() throws SQLException {
        DatabricksProvider provider = new DatabricksProvider();
        Connection db = catalogs("main", "system");
        Assertions.assertEquals(Boolean.TRUE, provider.isUnityCatalog(connection(), db));
        Assertions.assertEquals(Boolean.TRUE, provider.isUnityCatalog(connection(), db));
        Mockito.verify(db, Mockito.times(1)).createStatement();

        DataConnection[] others = {connection("b", "/sql/1.0/warehouses/w1", "main"),
                connection("a", "/sql/1.0/warehouses/w2", "main"), connection("a", "/sql/1.0/warehouses/w1", "dev")};
        for (DataConnection other : others) {
            Connection probed = catalogs("system");
            Assertions.assertEquals(Boolean.TRUE, provider.isUnityCatalog(other, probed));
            Mockito.verify(probed, Mockito.times(1)).createStatement();
        }
    }

    @Test
    void schemaOfTheConnectionDoesNotChangeTheCacheEntry() throws SQLException {
        DatabricksProvider provider = new DatabricksProvider();
        Connection db = catalogs("system");
        for (String schema : new String[] {null, "sales", "Sales", "crm"}) {
            DataConnection conn = connection();
            if (schema != null)
                conn.parameters.put(DbCredentials.SCHEMA, schema);
            Assertions.assertEquals(Boolean.TRUE, provider.isUnityCatalog(conn, db));
        }
        Mockito.verify(db, Mockito.times(1)).createStatement();
    }

    @Test
    void legacyAndInconclusiveAnswersAreDetectedEachTime() throws SQLException {
        DatabricksProvider provider = new DatabricksProvider();
        Connection legacy = catalogs("hive_metastore");
        Assertions.assertEquals(Boolean.FALSE, provider.isUnityCatalog(connection(), legacy));
        Assertions.assertEquals(Boolean.FALSE, provider.isUnityCatalog(connection(), legacy));
        Mockito.verify(legacy, Mockito.times(2)).createStatement();

        Connection failing = catalogs();
        Assertions.assertNull(provider.isUnityCatalog(connection(), failing));
        Assertions.assertNull(provider.isUnityCatalog(connection(), failing));
        Mockito.verify(failing, Mockito.times(6)).createStatement();

        Assertions.assertEquals(Boolean.TRUE, provider.isUnityCatalog(connection(), catalogs("system")));
    }
}
