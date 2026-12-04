package warlockfe.warlock3.core.util

import kotlin.test.Test
import kotlin.test.assertEquals

class StringExtTest {
    @Test
    fun splitsOnSpacesAndTabs() {
        assertEquals(Pair("look", "at"), "look\tat".splitFirstWord())
    }

    @Test
    fun aRunOfSeparatorsIsOneSeparator() {
        assertEquals(Pair("look", "at  it"), "look   at  it ".splitFirstWord())
    }

    @Test
    fun keepsTheRestWhole() {
        assertEquals(Pair("look", "at  it"), "look   at  it ".splitFirstWord())
    }

    @Test
    fun aSingleWordHasNoRest() {
        assertEquals(Pair("look", null), "look".splitFirstWord())
        assertEquals(Pair("", null), "".splitFirstWord())
    }

    @Test
    fun aNonSeparatorIsNotASplit() {
        assertEquals(Pair("look,at", null), "look,at".splitFirstWord())
    }
}
