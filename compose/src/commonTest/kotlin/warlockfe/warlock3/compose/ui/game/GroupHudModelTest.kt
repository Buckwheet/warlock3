package warlockfe.warlock3.compose.ui.game

import warlockfe.warlock3.core.client.PanelJustify
import warlockfe.warlock3.core.client.PanelObject
import warlockfe.warlock3.core.client.Percentage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GroupHudModelTest {
    private fun bar(
        id: String,
        pct: Int,
        text: String,
        fieldExp: Long? = null,
        maxFieldExp: Long? = null,
        ascensionExp: Long? = null,
    ) = PanelObject.ProgressBar(
        id = id,
        left = null,
        top = null,
        width = null,
        height = null,
        align = null,
        topAnchor = null,
        leftAnchor = null,
        tooltip = null,
        value = Percentage(pct),
        text = text,
        fieldExp = fieldExp,
        maxFieldExp = maxFieldExp,
        ascensionExp = ascensionExp,
    )

    private fun label(
        id: String,
        value: String,
    ) = PanelObject.Label(
        id = id,
        left = null,
        top = null,
        width = null,
        height = null,
        align = null,
        topAnchor = null,
        leftAnchor = null,
        tooltip = null,
        value = value,
        justify = PanelJustify.Left,
    )

    private fun image(
        id: String,
        name: String,
    ) = PanelObject.Image(
        id = id,
        left = null,
        top = null,
        width = null,
        height = null,
        align = null,
        topAnchor = null,
        leftAnchor = null,
        tooltip = null,
        name = name,
        cmd = null,
        echo = null,
    )

    @Test
    fun extractsAllUberBarFieldsAndInjuries() {
        val objects =
            listOf(
                bar("ubhea", 100, "252/252"),
                bar("ubman", 80, "280/359"),
                bar("ubsta", 100, "143/143"),
                bar("ubspi", 100, "11/11"),
                bar("ubmind", 90, "must rest (1130/1246)"),
                bar("ubnext", 65, "395 until TP"),
                bar("ubatp", 10, "50000 until next ATP [ 0 ]"),
                label("ubroom", "Room: 29881"),
                label("ubtoday", "44744"),
                label("ubavg", "2330"),
                label("ubpulse", "44"),
                label("ubsilv", "987,165"),
                label("ubbounty", "0"),
                label("ubfavor", "18,495,480"),
                image("head", "Injury2"),
                image("leftArm", "Scar1"),
                image("chest", "Health"),
            )

        val member = extractGroupHudMember(id = "tab-1", name = "Prisym", uberBar = objects, isLeader = true)

        assertEquals("Prisym", member.name)
        assertTrue(member.isLeader)
        assertEquals(HudVitalBar(100, "252/252"), member.health)
        assertEquals(HudVitalBar(80, "280/359"), member.mana)
        assertEquals(HudVitalBar(100, "143/143"), member.stamina)
        assertEquals(HudVitalBar(100, "11/11"), member.spirit)
        assertEquals("must rest (1130/1246)", member.mind?.text)
        assertEquals("29881", member.room)
        assertEquals("44744", member.todayXp)
        assertEquals("2330", member.avgHrXp)
        assertEquals("44", member.pulseXp)
        assertEquals("987,165", member.silver)
        assertEquals("0", member.bounty)
        assertEquals("18,495,480", member.favor)
        assertEquals(
            listOf(HudInjuryBadge("head", "W2"), HudInjuryBadge("leftArm", "S1")),
            member.injuries,
        )
    }

    @Test
    fun extractsValueLabelsRatherThanCaptions() {
        val objects =
            listOf(
                label("ubroom", "Room:"),
                label("ubfavor", "Favor"),
                label("ublog", "Today:"),
                label("ubhour", "AVG/Hr:"),
                label("ublast", "Pulse:"),
                label("ubsil", "Silver:"),
                label("ubbounty", "Bounty:"),
                label("ubroomv", "29881"),
                label("ubfavorv", "18,495,480"),
                label("ublogv", "12,345"),
                label("ubhourv", "5,000"),
                label("ublastv", "150"),
                label("ubsilv", "250,000"),
                label("ubbountyv", "1,200"),
            )

        val member = extractGroupHudMember(id = "tab-1", name = "Prisym", uberBar = objects)

        assertEquals("29881", member.room)
        assertEquals("12,345", member.todayXp)
        assertEquals("5,000", member.avgHrXp)
        assertEquals("150", member.pulseXp)
        assertEquals("250,000", member.silver)
        assertEquals("1,200", member.bounty)
        assertEquals("18,495,480", member.favor)
    }

    @Test
    fun prefersValueLabelsWhenCaptionKeysAlsoHoldValidValues() {
        val objects =
            listOf(
                label("ubroom", "11111"),
                label("ubroomv", "29881"),
                label("ubfavor", "22222"),
                label("ubfavorv", "18,495,480"),
            )

        val member = extractGroupHudMember(id = "tab-1", name = "Prisym", uberBar = objects)

        assertEquals("29881", member.room)
        assertEquals("18,495,480", member.favor)
    }

    @Test
    fun ignoresCaptionOnlyLabels() {
        val objects =
            listOf(
                label("ubroom", "Room:"),
                label("ubfavor", "Favor"),
                label("ublog", "Today:"),
                label("ubhour", "AVG/Hr:"),
                label("ublast", "Pulse:"),
                label("ubsil", "Silver:"),
                label("ubbounty", "Bounty:"),
            )

        val member = extractGroupHudMember(id = "tab-1", name = "Prisym", uberBar = objects)

        assertEquals(null, member.room)
        assertEquals(null, member.favor)
        assertEquals(null, member.todayXp)
        assertEquals(null, member.avgHrXp)
        assertEquals(null, member.pulseXp)
        assertEquals(null, member.silver)
        assertEquals(null, member.bounty)
    }

    @Test
    fun extractsNativeWraythPanelsWithoutUberBar() {
        val miniVitals =
            listOf(
                bar("health", 95, "180/190"),
                bar("mana", 70, "350/500"),
                bar("stamina", 88, "120/136"),
                bar("spirit", 60, "9/15"),
                bar(
                    "mindState",
                    100,
                    "clear as a bell",
                    fieldExp = 1200,
                    maxFieldExp = 1500,
                    ascensionExp = 120_000L,
                ),
            )
        val injuriesPanel =
            listOf(
                image("head", "Injury2"),
                image("nsys", "Nsys2"),
            )
        val exprPanel = listOf(bar("nextLvlPB", 40, "2365 until next level"))

        val member =
            extractGroupHudMember(
                id = "tab-1",
                name = "Prisym",
                uberBar = emptyList(),
                miniVitals = miniVitals,
                injuriesPanel = injuriesPanel,
                exprPanel = exprPanel,
                nativeRoomId = "29881",
            )

        assertEquals(HudVitalBar(95, "180/190"), member.health)
        assertEquals(HudVitalBar(70, "350/500"), member.mana)
        assertEquals(HudVitalBar(88, "120/136"), member.stamina)
        assertEquals(HudVitalBar(60, "9/15"), member.spirit)
        assertEquals(HudVitalBar(100, "clear as a bell (1200/1500)"), member.mind)
        assertEquals("u29881", member.room)
        assertEquals(
            listOf(HudInjuryBadge("head", "W2"), HudInjuryBadge("nsys", "N2")),
            member.injuries,
        )
        assertEquals(HudVitalBar(40, "2365 until next level"), member.tp)
        assertEquals(HudVitalBar(40, "30000 until next ATP"), member.atp)
    }

    @Test
    fun keepsLegacyMindBarSeparateFromNativeMindState() {
        val member =
            extractGroupHudMember(
                id = "tab-1",
                name = "Prisym",
                uberBar = listOf(bar("ubmind", 70, "must rest")),
                miniVitals =
                    listOf(
                        bar(
                            "mindState",
                            100,
                            "saturated",
                            fieldExp = 900,
                            maxFieldExp = 1000,
                        ),
                    ),
            )

        assertEquals(HudVitalBar(70, "must rest"), member.mind)
    }

    @Test
    fun resolvesTpFallbackFromExactExprPanelId() {
        val competingUberBar = listOf(bar("nextlvlLookalike", 12, "wrong panel"))
        val member =
            extractGroupHudMember(
                id = "tab-1",
                name = "Prisym",
                uberBar = competingUberBar,
                exprPanel = listOf(bar("nextLvlPB", 40, "2365 until next level")),
            )
        assertEquals(HudVitalBar(40, "2365 until next level"), member.tp)

        val withoutExpr =
            extractGroupHudMember(
                id = "tab-2",
                name = "Prisym",
                uberBar = competingUberBar,
                exprPanel = emptyList(),
            )
        assertEquals(null, withoutExpr.tp)
    }

    @Test
    fun prefersSpecifiedUberBarIdsThenNativeFallbacksThenLegacyAliases() {
        val uberBar =
            listOf(
                bar("ubnext", 10, "uber next"),
                bar("ubtp", 20, "legacy ub tp"),
                bar("ubascnext", 30, "uber ascnext"),
                bar("ubatp", 40, "legacy ub atp"),
            )
        val miniVitals =
            listOf(
                bar("mindState", 100, "clear as a bell", ascensionExp = 120_000L),
            )
        val exprPanel = listOf(bar("nextLvlPB", 35, "expr next"))

        val withSpecified =
            extractGroupHudMember(
                id = "tab-1",
                name = "Prisym",
                uberBar = uberBar,
                miniVitals = miniVitals,
                exprPanel = exprPanel,
            )
        assertEquals(HudVitalBar(10, "uber next"), withSpecified.tp)
        assertEquals(HudVitalBar(30, "uber ascnext"), withSpecified.atp)

        val withoutSpecified =
            extractGroupHudMember(
                id = "tab-2",
                name = "Prisym",
                uberBar =
                    listOf(
                        bar("ubtp", 20, "legacy ub tp"),
                        bar("ubatp", 40, "legacy ub atp"),
                    ),
                miniVitals = miniVitals,
                exprPanel = exprPanel,
            )
        assertEquals(HudVitalBar(35, "expr next"), withoutSpecified.tp)
        assertEquals(HudVitalBar(40, "30000 until next ATP"), withoutSpecified.atp)
    }

    @Test
    fun preservesParenthesizedMindTextEvenWithXpAttributes() {
        val miniVitals =
            listOf(
                bar(
                    "mindState",
                    90,
                    "must rest (1130/1246)",
                    fieldExp = 1200,
                    maxFieldExp = 1500,
                ),
            )

        val member =
            extractGroupHudMember(
                id = "tab-1",
                name = "Prisym",
                uberBar = emptyList(),
                miniVitals = miniVitals,
            )

        assertEquals(HudVitalBar(90, "must rest (1130/1246)"), member.mind)
    }

    @Test
    fun comparesRoomIdsRegardlessOfNativePrefix() {
        assertEquals(false, isRoomMismatch("29881", "u29881"))
        assertEquals(true, isRoomMismatch("29881", "u29882"))
        assertEquals(false, isRoomMismatch(null, "u29881"))
        assertEquals(false, isRoomMismatch("29881", null))
    }

    @Test
    fun extractsDeadIndicator() {
        val dead = extractGroupHudMember(id = "tab-1", name = "Prisym", uberBar = emptyList(), isDead = true)
        val alive = extractGroupHudMember(id = "tab-1", name = "Prisym", uberBar = emptyList())

        assertTrue(dead.isDead)
        assertEquals(false, alive.isDead)
    }

    @Test
    fun allUberBarColumnsDefaultToVisible() {
        assertEquals(GroupHudColumn.entries.toSet(), GroupHudColumn.defaultSet)
    }
}
