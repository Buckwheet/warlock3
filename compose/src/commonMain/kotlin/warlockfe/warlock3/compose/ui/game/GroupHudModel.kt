package warlockfe.warlock3.compose.ui.game

import warlockfe.warlock3.core.client.PanelObject
import warlockfe.warlock3.core.client.Percentage

/** Columns the user can toggle in the Group HUD. Everything UberBar offers defaults to ON. */
enum class GroupHudColumn(
    val label: String,
    val defaultVisible: Boolean = true,
) {
    HEALTH("HP"),
    MANA("Mana"),
    STAMINA("Stam"),
    SPIRIT("Spir"),
    MIND("Mind"),
    ROOM("Room"),
    INJURIES("Injuries"),
    XP_TODAY("Today"),
    XP_AVG_HR("AVG/Hr"),
    XP_PULSE("Pulse"),
    XP_TP("TP"),
    XP_ATP("ATP"),
    SILVER("Silver"),
    BOUNTY("Bounty"),
    FAVOR("Favor"),
    ;

    companion object {
        val defaultSet: Set<GroupHudColumn> = entries.filter { it.defaultVisible }.toSet()
    }
}

data class HudVitalBar(
    val percent: Int,
    val text: String,
)

data class HudInjuryBadge(
    val location: String,
    val severity: String,
)

data class GroupHudMember(
    val id: String,
    val name: String,
    val isLeader: Boolean = false,
    val isActive: Boolean = false,
    val health: HudVitalBar? = null,
    val mana: HudVitalBar? = null,
    val stamina: HudVitalBar? = null,
    val spirit: HudVitalBar? = null,
    val mind: HudVitalBar? = null,
    val room: String? = null,
    val injuries: List<HudInjuryBadge> = emptyList(),
    val todayXp: String? = null,
    val avgHrXp: String? = null,
    val pulseXp: String? = null,
    val tp: HudVitalBar? = null,
    val atp: HudVitalBar? = null,
    val silver: String? = null,
    val bounty: String? = null,
    val favor: String? = null,
    val isDead: Boolean = false,
)

/**
 * Pure extractor that reads a character's live `UberBar` (and optional `minivitals`) [PanelObject]
 * list into a compact [GroupHudMember]. Resilient to both standard Lich `uberbar` / `uberbarv_d`
 * IDs and fallback label text matching.
 */
fun extractGroupHudMember(
    id: String,
    name: String,
    uberBar: List<PanelObject>,
    miniVitals: List<PanelObject> = emptyList(),
    injuriesPanel: List<PanelObject> = emptyList(),
    exprPanel: List<PanelObject> = emptyList(),
    nativeRoomId: String? = null,
    isLeader: Boolean = false,
    isActive: Boolean = false,
    isDead: Boolean = false,
): GroupHudMember {
    val bars = mutableMapOf<String, PanelObject.ProgressBar>()
    val labels = mutableMapOf<String, String>()
    val injuries = mutableListOf<HudInjuryBadge>()

    fun indexObjects(objects: List<PanelObject>) {
        for (obj in objects) {
            val key = obj.id.lowercase()
            when (obj) {
                is PanelObject.ProgressBar -> {
                    bars.putIfAbsent(key, obj)
                }

                is PanelObject.Label -> {
                    val v = obj.value?.trim().orEmpty()
                    if (v.isNotEmpty()) labels.putIfAbsent(key, v)
                }

                is PanelObject.Image -> {
                    parseInjuryImage(obj)?.let { injuries += it }
                }

                else -> {
                    Unit
                }
            }
        }
    }

    indexObjects(uberBar)
    indexObjects(miniVitals)
    indexObjects(injuriesPanel)
    indexObjects(exprPanel)

    fun exactBars(objects: List<PanelObject>): Map<String, PanelObject.ProgressBar> {
        val map = mutableMapOf<String, PanelObject.ProgressBar>()
        for (obj in objects) {
            if (obj is PanelObject.ProgressBar) {
                map.putIfAbsent(obj.id.lowercase(), obj)
            }
        }
        return map
    }

    val miniVitalBars = exactBars(miniVitals)
    val exprBars = exactBars(exprPanel)

    fun barText(match: PanelObject.ProgressBar): String =
        match.text
            ?.trim()
            .orEmpty()
            .ifEmpty { "${match.value.value}%" }

    fun progressBarBy(vararg keys: String): PanelObject.ProgressBar? {
        for (k in keys) {
            val match = bars[k] ?: bars.entries.firstOrNull { it.key.contains(k) }?.value
            if (match != null) return match
        }
        return null
    }

    fun vitalBarOf(match: PanelObject.ProgressBar): HudVitalBar =
        HudVitalBar(percent = match.value.value.coerceIn(0, 100), text = barText(match))

    fun barBy(vararg keys: String): HudVitalBar? = progressBarBy(*keys)?.let(::vitalBarOf)

    fun labelBy(vararg keys: String): String? {
        for (k in keys) {
            val exact = labels[k] ?: continue
            cleanLabelValue(exact)?.let { return it }
        }
        for (k in keys) {
            val wantsValueLabel = k.endsWith("v")
            for ((labelKey, raw) in labels) {
                if (labelKey == k) continue
                if (!labelKey.contains(k)) continue
                // An un-suffixed key must not match a v-suffixed value label, or caption
                // lookups like "ubroom" would silently pick up "ubroomv".
                if (labelKey.endsWith("v") && !wantsValueLabel) continue
                cleanLabelValue(raw)?.let { return it }
            }
        }
        return null
    }

    // The legacy uberbar mind bar takes precedence; when it is present, build its display entirely
    // from that bar. The native display is built from `minivitals`' mindState bar alone, so the
    // two sources never combine into one value.
    val legacyMindBar = progressBarBy("ubmind")
    val mindStateBar = miniVitalBars["mindstate"]
    val mind =
        when {
            legacyMindBar != null -> {
                vitalBarOf(legacyMindBar)
            }

            mindStateBar != null -> {
                val text = barText(mindStateBar)
                val fieldExp = mindStateBar.fieldExp
                val maxFieldExp = mindStateBar.maxFieldExp
                val display =
                    if (fieldExp != null && maxFieldExp != null && '(' !in text) {
                        "$text ($fieldExp/$maxFieldExp)"
                    } else {
                        text
                    }
                HudVitalBar(percent = mindStateBar.value.value.coerceIn(0, 100), text = display)
            }

            else -> {
                barBy("mind")
            }
        }
    val atp =
        barBy("ubascnext")
            ?: mindStateBar?.ascensionExp?.let { axp ->
                val untilNextAtp = 50_000L - (axp % 50_000L)
                val percent = (((50_000L - untilNextAtp) * 100L) / 50_000L).toInt().coerceIn(0, 100)
                HudVitalBar(percent = percent, text = "$untilNextAtp until next ATP")
            }
            ?: barBy("ubatp", "atp")
    val tp =
        barBy("ubnext")
            ?: exprBars["nextlvlpb"]?.let(::vitalBarOf)
            ?: barBy("ubtp", "tp")

    return GroupHudMember(
        id = id,
        name = name,
        isLeader = isLeader,
        isActive = isActive,
        health = barBy("ubhea", "health", "pbarhealth"),
        mana = barBy("ubman", "mana", "pbarmana"),
        stamina = barBy("ubsta", "stamina", "pbarstamina"),
        spirit = barBy("ubspi", "spirit", "pbarspirit"),
        mind = mind,
        room = labelBy("ubroomv", "ubroom", "room") ?: nativeRoomId?.let { "u$it" },
        injuries = injuries.distinctBy { it.location },
        todayXp = labelBy("ublogv", "ublog", "ubtodayv", "ubtoday", "today"),
        avgHrXp = labelBy("ubhourv", "ubhour", "ubavgv", "ubavg", "avghr", "avg"),
        pulseXp = labelBy("ublastv", "ublast", "ubpulsev", "ubpulse", "pulse"),
        tp = tp,
        atp = atp,
        silver = labelBy("ubsilv", "ubsil", "silver"),
        bounty = labelBy("ubbountyv", "ubbounty", "bounty"),
        favor = labelBy("ubfavorv", "ubfavor", "favor"),
        isDead = isDead,
    )
}

/** Captions used by `uberbar_eo.lic` labels that carry no stat value on their own. */
private val UBERBAR_CAPTION_VALUES =
    setOf("room", "favor", "today", "avg/hr", "pulse", "silver", "bounty")

private fun cleanLabelValue(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    // Strip leading "Room: " / "Today: " prefixes if the label embeds its own caption.
    val stripped = trimmed.substringAfter(':', trimmed).trim().ifEmpty { trimmed }
    val normalized = stripped.trimEnd(':').trim().lowercase()
    if (normalized.isEmpty() || normalized in UBERBAR_CAPTION_VALUES) return null
    return stripped
}

private val INJURY_IMAGE_REGEX = Regex("^(Injury|Scar|Nsys)([1-3])$", RegexOption.IGNORE_CASE)

private fun parseInjuryImage(image: PanelObject.Image): HudInjuryBadge? {
    val rawName = image.name?.trim() ?: return null
    val match = INJURY_IMAGE_REGEX.matchEntire(rawName) ?: return null
    val kind = match.groupValues[1].lowercase()
    val rank = match.groupValues[2]
    val prefix =
        when (kind) {
            "scar" -> "S"
            "nsys" -> "N"
            else -> "W"
        }
    val loc =
        image.id
            .removePrefix("ub")
            .removePrefix("inj")
            .ifEmpty { image.id }
    return HudInjuryBadge(location = loc, severity = "$prefix$rank")
}

internal fun Percentage.asPercentInt(): Int = value.coerceIn(0, 100)
