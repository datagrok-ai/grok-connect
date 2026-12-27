package serialization;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/// Columns written by the Crux ddt library read back as those of the Java encoders (needs GROK_CRUX_DDT_LIB).
public class CruxDdtTest {
    private static DataFrame table(int rows) {
        StringColumn smiles = new StringColumn("smiles");
        StringColumn unicode = new StringColumn("unicode");
        StringColumn missing = new StringColumn("missing");
        BigIntColumn wide = new BigIntColumn("wide");
        for (int i = 0; i < rows; i++) {
            smiles.add(i % 7 == 3 ? null : "CC(=O)Nc1ccc(O)cc1".repeat(8) + (i * 7919L % 100003));
            unicode.add(new String[]{"", "é", "\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00", "plain", null}[i % 5]);
            missing.add(null);
            wide.add(i % 5 == 1 ? null : String.valueOf(Long.MAX_VALUE - i));
        }
        return DataFrame.fromColumns(smiles, unicode, missing, wide);
    }

    private static int encoderId(byte[] bytes, int column) {
        BufferAccessor buf = new BufferAccessor(bytes);
        buf.bufPos = TablesBlob.fromByteArray(bytes).getColumnsOffsets(0)[column];
        return buf.readColumnEncoderId();
    }

    @Test
    public void sameValuesAsTheJavaEncoders() {
        Assumptions.assumeTrue(CruxDdt.isAvailable());
        for (boolean laterPart : new boolean[]{false, true})
        for (int rows : new int[]{0, 1, 3000, 6000}) {
            byte[] bytes = table(rows).toBlob(CruxDdt.LEVEL, laterPart).toByteArray();
            DataFrame actual = DataFrame.fromByteArray(bytes);
            DataFrame expected = DataFrame.fromByteArray(table(rows).toByteArray());
            Assertions.assertEquals(rows, actual.rowCount);
            for (int c = 0; c < expected.getColumnCount(); c++)
                for (int i = 0; i < rows; i++)
                    Assertions.assertEquals(expected.getColumn(c).get(i), actual.getColumn(c).get(i), c + " " + i);
            if (rows == 3000)
                Assertions.assertEquals(5, encoderId(bytes, 0), "a large column is compressed");
        }
    }

    @Test
    public void anOlderReaderGetsTheJavaEncoders() {
        Assertions.assertEquals(0, encoderId(table(3000).toByteArray(), 0));
    }
}
