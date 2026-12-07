package com.nuvio.app.features.updater

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdaterRunNotesTest {
    @Test fun `banner and details keep link labels without raw link markup`() {
        val notes = "## Fixed\n- Keep streams working ([#168](https://example.test/pull/168)). Read [FORK.md](https://example.test/docs/FORK.md)."
        val parsed = ReleaseNotesParser.parse(notes)
        val entry = ReleaseNoteEntry(NuvioRoidVersion.parse("1.1.40.1")!!, "1.1.40.1", "1.1.40.1", "Update", notes)
        val expected = "Keep streams working (#168). Read FORK.md."
        assertEquals(expected, parsed.sections.single().items.single())
        assertEquals(expected, ReleaseNotesParser.formatBannerSummary(listOf(entry)))
    }

    @Test fun `install section including nested headings is omitted but later changes remain`() {
        val notes = """
            ## Install
            Download and drag the app by hand. This app does not update itself.
            ### First run
            Do this by hand too.
            ## Fixed
            - Keep saved settings.
            ## Installation
            More manual steps.
            ## Known issues
            - None today.
        """.trimIndent()
        val parsed = ReleaseNotesParser.parse(notes)
        assertEquals("Keep saved settings.", parsed.headline)
        assertEquals(listOf("Keep saved settings.", "None today."), parsed.sections.flatMap { it.items })
        assertFalse(parsed.sections.any { it.title.contains("Install") })
    }

    @Test fun `link destinations with nested parentheses and reference links stay plain`() {
        val parsed = ReleaseNotesParser.parse("""
            ## Fixed
            - Read [guide](https://example.test/a_(b)) and [notes][release].
            [release]: https://example.test/releases
        """.trimIndent())
        assertEquals(listOf("Read guide and notes."), parsed.sections.single().items)
        assertTrue(parsed.headline!!.none { it == '[' || it == ']' })
    }
}
