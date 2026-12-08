package com.nuvio.app.features.updater

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdaterRunNotesTest {
    @Test fun `real release omits the manual install section from summary and details`() {
        val notes = javaClass.getResource("/updater/release-1.1.39.2.md")!!.readText()
        val parsed = ReleaseNotesParser.parse(notes)
        val entry = ReleaseNoteEntry(NuvioRoidVersion.parse("1.1.39.2")!!, "1.1.39.2", "1.1.39.2", "Update", notes)
        val rendered = parsed.sections.joinToString { it.title + it.items.joinToString() }
        for (manual in listOf("Install (macOS", "drag NuvioRoid", "blocks the first launch", "does not update itself")) {
            assertFalse(rendered.contains(manual), manual)
            assertFalse(ReleaseNotesParser.formatBannerSummary(listOf(entry))!!.contains(manual), manual)
        }
        assertTrue(rendered.contains("Surprise me"))
        assertTrue(rendered.contains("Desktop controls"))
    }

    @Test fun `install heading prefixes omit nested content for every heading style`() {
        for (heading in listOf("## Install (macOS, Apple silicon)", "**Installation notes**", "Installing:")) {
            val parsed = ReleaseNotesParser.parse("$heading\nManual step.\n### First launch\nManual launch.\n## Fixed\n- Saved data stays safe.")
            assertEquals(listOf("Saved data stays safe."), parsed.sections.flatMap { it.items }, heading)
        }
    }

    @Test fun `ordinary install prose remains part of the changes`() {
        val items = listOf("Installed updates keep your settings.", "Installer errors are easier to read.", "Install updates whenever you are ready.", "The next fix stays visible.")
        val parsed = ReleaseNotesParser.parse("## Fixed\n" + items.joinToString("\n"))
        assertEquals(items, parsed.sections.single().items)
    }

    @Test fun `bold subheadings cannot expose the body of an omitted markdown section`() {
        for (label in listOf("First launch", "Fixed")) {
            val parsed = ReleaseNotesParser.parse("## Install\nManual step.\n**$label**\nManual launch.\n## Fixed\n- Saved data stays safe.")
            assertEquals(listOf("Saved data stays safe."), parsed.sections.flatMap { it.items }, label)
        }
    }

    @Test fun `plain install headings require a section label or a colon`() {
        for (heading in listOf("Install", "Installation", "Installation notes:", "Installing:")) {
            val parsed = ReleaseNotesParser.parse("$heading\nManual step.\nFixed:\n- Saved data stays safe.")
            assertEquals(listOf("Saved data stays safe."), parsed.sections.flatMap { it.items }, heading)
        }
    }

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
