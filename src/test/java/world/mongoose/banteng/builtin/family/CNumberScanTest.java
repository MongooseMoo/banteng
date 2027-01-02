package world.mongoose.banteng.builtin.family;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class CNumberScanTest {
  /** Each expectation was observed from glibc 2.36's strtod on x86-64. */
  @ParameterizedTest
  @CsvSource({
    "0e-999,false",
    "0.0,false",
    "1e-999,true",
    "-1e999,true",
    "1e-310,true",
    "2.2250738585072011e-308,true",
    "2.2250738585072013e-308,false",
    "2.2250738585072014e-308,false",
    "1.7976931348623157e308,false",
  })
  void reportsRangeErrorsLikeGlibc(String decimal, boolean expected) {
    assertEquals(expected, CNumberScan.isRangeError(decimal, Double.parseDouble(decimal)));
  }

  @Test
  void anExactSubnormalIsNoRangeError() {
    String least = new BigDecimal(Double.MIN_VALUE).toPlainString();
    assertEquals(false, CNumberScan.isRangeError(least, Double.MIN_VALUE));
    assertEquals(true, CNumberScan.isRangeError(least + "1", Double.MIN_VALUE));
  }

  @Test
  void castsToIntLikeX86() {
    assertEquals(Integer.MIN_VALUE, CNumberScan.truncateToInt(Double.NaN));
    assertEquals(Integer.MIN_VALUE, CNumberScan.truncateToInt(0x1p31));
    assertEquals(Integer.MIN_VALUE, CNumberScan.truncateToInt(-0x1p31 - 0.5));
    assertEquals(Integer.MAX_VALUE, CNumberScan.truncateToInt(0x1p31 - 0.5));
    assertEquals(-1, CNumberScan.truncateToInt(-1.9));
  }
}
