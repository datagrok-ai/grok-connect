package grok_connect.resultset;

import grok_connect.managers.ColumnManager;
import org.postgresql.core.Tuple;
import org.postgresql.jdbc.PgResultSet;
import org.postgresql.jdbc.RawRow;
import serialization.BigIntColumn;
import serialization.Column;
import serialization.StringColumn;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/// Keeps the rows as the driver has them: [UnparsedColumn]s read the types [PostgresValues] parses. The others are read here.
public class PostgresResultSetManager extends DefaultResultSetManager {
    private PgResultSet source;
    private PostgresValues[] parsers;
    private List<Tuple> rows = new ArrayList<>();

    public PostgresResultSetManager(Collection<ColumnManager<?>> columnManagers) {
        super(columnManagers);
    }

    @Override
    public void init(ResultSetMetaData meta, int initColumnSize) {
        super.init(meta, initColumnSize);
        parsers = null;
        rows = new ArrayList<>();
    }

    @Override
    public boolean readFast(ResultSet resultSet, int index) throws SQLException {
        if (parsers == null) {
            parsers = new PostgresValues[columns.length];
            source = resultSet.isWrapperFor(PgResultSet.class) ? resultSet.unwrap(PgResultSet.class) : null;
            for (int i = 0; i < parsers.length && source != null; i++)
                parsers[i] = fastRead[i] && columns[i] instanceof StringColumn ? PostgresValues.STRING : PostgresValues.of(columnsMeta[i].getTypeName(), RawRow.isBinary(source, i + 1));
        }
        if (source == null)
            return super.readFast(resultSet, index);
        if (index == 1)
            rows.add(RawRow.of(source));
        if (parsers[index - 1] != null)
            return true;
        // whether a column is `int` depends on the chunks before it
        if (!(columns[index - 1] instanceof BigIntColumn ints) || !columnsMeta[index - 1].getTypeName().equals("int8"))
            return super.readFast(resultSet, index);
        long value = source.getLong(index);
        ints.add(value == 0 && source.wasNull() ? null : value == BigIntColumn.None ? source.getObject(index) : (Long) value);
        return true;
    }

    @Override
    public Column<?>[] getProcessedColumns() {
        if (rows.isEmpty())
            return columns;
        Column<?>[] result = columns.clone();
        for (int i = 0; i < result.length; i++)
            if (parsers[i] != null)
                result[i] = new UnparsedColumn<>(columns[i], parsers[i], rows, i);
        return result;
    }

    @Override
    public void detach(int nextColSize) {
        super.detach(nextColSize);
        rows = new ArrayList<>(nextColSize);
    }
}
