package grok_connect.utils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Properties;

/**
 * Opens a JDBC connection in this JVM and optionally prints the first row of a query. The image
 * smoke test uses it for drivers that are not reachable through the HTTP API.
 * Usage: JdbcProbe &lt;jdbc url&gt; [--sql &lt;query&gt;] [key=value ...]
 * Exit code: 0 connected, 1 the driver or one of its classes is missing, 2 any other failure.
 */
public class JdbcProbe {
    public static void main(String[] args) {
        if (args.length == 0) {
            System.err.println("Usage: JdbcProbe <jdbc url> [--sql <query>] [key=value ...]");
            System.exit(2);
        }
        String sql = null;
        Properties properties = new Properties();
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--sql") && i + 1 < args.length)
                sql = args[++i];
            else {
                int eq = args[i].indexOf('=');
                properties.put(args[i].substring(0, eq), args[i].substring(eq + 1));
            }
        }
        try (Connection connection = DriverManager.getConnection(args[0], properties)) {
            if (sql == null) {
                System.out.println("connected");
                return;
            }
            try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
                StringBuilder row = new StringBuilder();
                if (rs.next())
                    for (int c = 1; c <= rs.getMetaData().getColumnCount(); c++)
                        row.append(c > 1 ? "|" : "").append(rs.getString(c));
                System.out.println(row);
            }
        } catch (Throwable e) {
            System.out.println("failed: " + e);
            for (Throwable c = e; c != null; c = c.getCause())
                if (c instanceof LinkageError || c instanceof ClassNotFoundException)
                    System.exit(1);
            System.exit(2);
        }
    }
}
