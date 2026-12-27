package grok_connect.managers.string_column;

import grok_connect.resultset.ColumnMeta;
import serialization.Column;
import serialization.StringColumn;
import java.sql.ResultSet;
import java.sql.SQLException;

/// Keeps text as the UTF-8 bytes the server sent, which is what the encoder needs: no String is made.
public class PostgresStringColumnManager extends DefaultStringColumnManager {
    @Override
    public void readFast(ResultSet resultSet, int index, Column<?> column, ColumnMeta columnMeta) throws SQLException {
        ((StringColumn) column).addUtf8(resultSet.getBytes(index));
    }
}
