package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Sizes on the Downloads screen use decimal gigabytes, the same count as the storage limit. */
class DownloadSizeFormatTest {
    @Test
    fun a_storage_limit_is_shown_as_that_many_decimal_gigabytes() {
        listOf(10, 25, 50, 100, 250).forEach { limitGb ->
            val shown = formatBytes(limitGb * BytesPerGigabyte)
            assertEquals("$limitGb.0 GB", shown)
            assertEquals(shown, formatListedSize(limitGb * BytesPerGigabyte))
            assertTrue(shown.startsWith(limitGb.toString()), shown)
        }
    }

    @Test
    fun a_gibibyte_is_not_called_one_gigabyte() {
        assertEquals("1.1 GB", formatBytes(1024L * 1024 * 1024))
        assertEquals("1.0 GB", formatBytes(BytesPerGigabyte))
    }

    @Test
    fun smaller_sizes_use_decimal_units_too() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("999 B", formatBytes(999))
        assertEquals("1.0 KB", formatBytes(1_000))
        assertEquals("1.0 MB", formatBytes(1_000_000))
        assertEquals("8.5 MB", formatBytes(8_509_628))
    }

    @Test
    fun a_thousand_gigabytes_and_more_are_shown_as_terabytes() {
        assertEquals(DecimalByteSize("6.3", DecimalByteScale.Terabytes), decimalByteSize(6_337_900_000_000L))
        assertEquals("6.3 TB", formatListedSize(6_337_900_000_000L))
        assertEquals("6.3 TB", formatBytes(6_337_900_000_000L))
        assertEquals("1.0 TB", formatListedSize(1_000_000_000_000L))
        // Just under a thousand gigabytes is still counted in gigabytes.
        assertEquals(DecimalByteSize("999.9", DecimalByteScale.Gigabytes), decimalByteSize(999_900_000_000L))
        assertEquals("999.9 GB", formatListedSize(999_900_000_000L))
        assertEquals("999.9 GB", formatBytes(999_900_000_000L))
    }

    @Test
    fun a_size_that_rounds_to_a_thousand_of_a_unit_is_shown_in_the_next_one() {
        assertEquals("1.0 TB", formatListedSize(999_960_000_000L))
        assertEquals("1.0 GB", formatListedSize(999_960_000L))
        assertEquals("1.0 MB", formatListedSize(999_960L))
        assertEquals("999.9 GB", formatListedSize(999_940_000_000L))
    }
}
