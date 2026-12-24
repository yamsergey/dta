package io.yamsergey.dta.demo.markets.core

import kotlin.test.Test
import kotlin.test.assertEquals

class PriceFormatTest {
  @Test fun `price decimals follow its size and thousands are grouped`() {
    assertEquals("97 214.30", PriceFormat.price(97214.3))
    assertEquals("3 412.85", PriceFormat.price(3412.85))
    assertEquals("186.42", PriceFormat.price(186.42))
    assertEquals("2.1843", PriceFormat.price(2.1843))
    assertEquals("0.3127", PriceFormat.price(0.3127))
    assertEquals("0.012345", PriceFormat.price(0.012345))
  }

  @Test fun `change with its sign`() {
    assertEquals("+2.84%", PriceFormat.pct(2.8412))
    assertEquals("−3.05%", PriceFormat.pct(-3.05))
    assertEquals("+0.00%", PriceFormat.pct(0.0))
  }

  @Test fun `amount of the book and trades`() {
    assertEquals("0.412", PriceFormat.qty(0.412))
    assertEquals("1.083", PriceFormat.qty(1.0834))
    assertEquals("0.0042", PriceFormat.qty(0.0042))
    assertEquals("1 842.6", PriceFormat.qty(1842.6))
  }

  @Test fun `compact drops trailing zeros`() {
    assertEquals("0.1", PriceFormat.compact(0.0999999999))
    assertEquals("1.5", PriceFormat.compact(1.5))
    assertEquals("12", PriceFormat.compact(12.0))
    assertEquals("0.012345", PriceFormat.compact(0.012345))
  }
}
