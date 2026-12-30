package grok_connect.resultset;

import org.postgresql.core.Tuple;
import serialization.BufferAccessor;
import serialization.Column;
import serialization.StringColumn;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/// A column of rows as the server sent them, parsed when it is encoded: one thread fetches rows, many encode columns.
final class UnparsedColumn<T> implements Column<T> {
    private final Column<T> column;
    private final PostgresValues parser;
    private final int index;
    private List<Tuple> rows;

    UnparsedColumn(Column<T> column, PostgresValues parser, List<Tuple> rows, int index) {
        this.column = column;
        this.parser = parser;
        this.rows = rows;
        this.index = index;
    }

    private Column<T> parsed() {
        try {
            if (rows != null)
                for (Tuple row : rows)
                    parser.add(row.get(index), column);
            rows = null;
            return column;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot read a value of " + getName(), e);
        }
    }

    /// The fetching thread asks, to choose the size of the next chunk: the more of the rows held and what is made of them.
    @Override
    public long memoryInBytes() {
        if (rows == null)
            return column.memoryInBytes();
        long bytes = receivedBytes();
        return column instanceof StringColumn ? bytes * 2 + rows.size() * 16L : Math.max(bytes, column.memoryInBytes());
    }

    @Override
    public long textLength() {
        return rows == null || !(column instanceof StringColumn) ? column.textLength() : receivedBytes();
    }

    /// Estimated from up to 1000 rows or so.
    private long receivedBytes() {
        long bytes = 0;
        int step = 1 + rows.size() / 1000;
        for (int i = 0; i < rows.size(); i += step) {
            byte[] value = rows.get(i).get(index);
            bytes += value == null ? 0 : value.length;
        }
        return bytes * step;
    }

    @Override public int getLength() { return rows == null ? column.getLength() : rows.size(); }
    @Override public void add(T value) { parsed().add(value); }
    @Override public void addAll(T[] values) { parsed().addAll(values); }
    @Override public void encode(BufferAccessor buf) { parsed().encode(buf); }
    @Override public void decode(BufferAccessor buf) { parsed().decode(buf); }
    @Override public T get(int idx) { return parsed().get(idx); }
    @Override public void set(int index, T value) { parsed().set(index, value); }
    @Override public boolean isNone(int idx) { return parsed().isNone(idx); }
    @Override public Object toArray() { return parsed().toArray(); }
    @Override public void empty() { parsed().empty(); }
    @Override public String getName() { return column.getName(); }
    @Override public void setName(String name) { column.setName(name); }
    @Override public String getType() { return column.getType(); }
    @Override public int getInitColumnSize() { return column.getInitColumnSize(); }
    @Override public void setInitColumnSize(int size) { column.setInitColumnSize(size); }
    @Override public Map<String, String> getTags() { return column.getTags(); }
}
