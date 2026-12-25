package warlockfe.warlock3.compose.ui.game

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import warlockfe.warlock3.compose.ui.window.InteractionProfiling

private val HudSurface = Color(0xFF1A1B26)
private val HudText = Color(0xFFE0E4F0)
private val HudMutedText = Color(0xFF9AA5CE)
private val HudAccent = Color(0xFF7AA2F7)
private val HudDivider = Color(0xFF2F3549)
private val HealthColor = Color(0xFFD94A4A)
private val ManaColor = Color(0xFF3A82D9)
private val StaminaColor = Color(0xFFD9A63A)
private val SpiritColor = Color(0xFF9C5CD9)
private val MindColor = Color(0xFF5A789A)
private val TpColor = Color(0xFF6B849E)
private val AtpColor = Color(0xFF4A4E59)
private val HealthyGreen = Color(0xFF4CAF50)
private val WarningAmber = Color(0xFFFFB300)
private val DeadRed = Color(0xFFE53935)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GroupHudView(
    members: List<GroupHudMember>,
    visibleColumns: Set<GroupHudColumn>,
    onToggleColumn: (GroupHudColumn) -> Unit,
    onSelectMember: (String) -> Unit,
    modifier: Modifier = Modifier,
    alwaysOnTop: Boolean = false,
    onToggleAlwaysOnTop: (() -> Unit)? = null,
    onMinimize: (() -> Unit)? = null,
    onClose: (() -> Unit)? = null,
) {
    val hudStart = InteractionProfiling.begin()
    var showColumnPicker by remember { mutableStateOf(false) }
    val leaderRoom = remember(members) { members.firstOrNull { it.isLeader }?.room ?: members.firstOrNull()?.room }
    val orderedColumns = remember(visibleColumns) { GroupHudColumn.entries.filter { it in visibleColumns } }

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(HudSurface)
                .padding(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            BasicText(
                text = "Group HUD (${members.size})",
                style = TextStyle(color = HudText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                BasicText(
                    text = if (showColumnPicker) "Hide Columns" else "Columns (${orderedColumns.size}/${GroupHudColumn.entries.size})",
                    style = TextStyle(color = HudAccent, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .clickable { showColumnPicker = !showColumnPicker }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                )
                if (onToggleAlwaysOnTop != null) {
                    HudHeaderControl(
                        label = "Pin",
                        contentDescription = "Always on top",
                        stateDescription = if (alwaysOnTop) "On" else "Off",
                        highlighted = alwaysOnTop,
                        onClick = onToggleAlwaysOnTop,
                    )
                }
                if (onMinimize != null) {
                    HudHeaderControl(
                        label = "_",
                        contentDescription = "Minimize",
                        onClick = onMinimize,
                    )
                }
                if (onClose != null) {
                    HudHeaderControl(
                        label = "×",
                        contentDescription = "Close",
                        onClick = onClose,
                    )
                }
            }
        }

        if (showColumnPicker) {
            Spacer(Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            ) {
                GroupHudColumn.entries.forEach { column ->
                    val enabled = column in visibleColumns
                    val bg = if (enabled) HudAccent.copy(alpha = 0.22f) else HudDivider.copy(alpha = 0.45f)
                    BasicText(
                        text = if (enabled) "✓ ${column.label}" else column.label,
                        style = TextStyle(color = HudText, fontSize = 11.sp),
                        modifier =
                            Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(bg)
                                .border(Dp.Hairline, HudDivider, RoundedCornerShape(4.dp))
                                .clickable { onToggleColumn(column) }
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                    )
                }
            }
        }

        HudRule(modifier = Modifier.padding(vertical = 4.dp))

        if (members.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                BasicText(
                    text = "No connected characters in this window group.",
                    style = TextStyle(color = HudMutedText, fontSize = 12.sp),
                )
            }
            InteractionProfiling.end("group_hud_recompose", hudStart, members.size)
            return
        }

        val hScroll = rememberScrollState()
        val vScroll = rememberScrollState()
        val deadPulseAlpha =
            if (members.any { it.isDead }) {
                val transition = rememberInfiniteTransition(label = "deadPulse")
                val alpha by
                    transition.animateFloat(
                        initialValue = 0.12f,
                        targetValue = 0.38f,
                        animationSpec =
                            infiniteRepeatable(
                                animation = tween(durationMillis = 1400, easing = FastOutSlowInEasing),
                                repeatMode = RepeatMode.Reverse,
                            ),
                        label = "deadPulseAlpha",
                    )
                alpha
            } else {
                0.12f
            }

        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .horizontalScroll(hScroll)
                    .verticalScroll(vScroll),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(vertical = 4.dp),
            ) {
                HeaderCell("Character", 110.dp)
                orderedColumns.forEach { col ->
                    HeaderCell(col.label, col.columnWidth())
                }
            }
            HudRule()

            members.forEach { member ->
                key(member.id) {
                    val rowBg =
                        when {
                            member.isDead -> DeadRed.copy(alpha = deadPulseAlpha)
                            member.isActive -> HudAccent.copy(alpha = 0.12f)
                            else -> Color.Transparent
                        }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier =
                            Modifier
                                .background(rowBg)
                                .clickable { onSelectMember(member.id) }
                                .padding(vertical = 4.dp),
                    ) {
                        val namePrefix = if (member.isLeader) "★ " else "  "
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.width(110.dp).padding(end = 6.dp),
                        ) {
                            BasicText(
                                text = "$namePrefix${member.name}",
                                style =
                                    TextStyle(
                                        color = HudText,
                                        fontSize = 12.sp,
                                        fontWeight = if (member.isActive || member.isLeader) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (member.isDead) {
                                Spacer(Modifier.width(3.dp))
                                BasicText(
                                    text = "DEAD",
                                    style =
                                        TextStyle(
                                            color = Color.White,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                    modifier =
                                        Modifier
                                            .clip(RoundedCornerShape(3.dp))
                                            .background(DeadRed)
                                            .padding(horizontal = 4.dp, vertical = 1.dp),
                                )
                            }
                        }
                        orderedColumns.forEach { col ->
                            MemberCell(member = member, column = col, leaderRoom = leaderRoom)
                        }
                    }
                    HudRule(alpha = 0.45f)
                }
            }
        }
    }
    InteractionProfiling.end("group_hud_recompose", hudStart, members.size)
}

@Composable
private fun HudHeaderControl(
    label: String,
    contentDescription: String,
    onClick: () -> Unit,
    stateDescription: String? = null,
    highlighted: Boolean = false,
) {
    BasicText(
        text = label,
        style =
            TextStyle(
                color = if (highlighted) HudText else HudAccent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            ),
        modifier =
            Modifier
                .clip(RoundedCornerShape(4.dp))
                .background(if (highlighted) HudAccent.copy(alpha = 0.25f) else Color.Transparent)
                .then(
                    if (highlighted) {
                        Modifier.border(Dp.Hairline, HudAccent, RoundedCornerShape(4.dp))
                    } else {
                        Modifier
                    },
                ).clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    this.contentDescription = contentDescription
                    if (stateDescription != null) {
                        this.stateDescription = stateDescription
                    }
                }.padding(horizontal = 6.dp, vertical = 4.dp),
    )
}

@Composable
private fun HudRule(
    modifier: Modifier = Modifier,
    alpha: Float = 1f,
) {
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(HudDivider.copy(alpha = alpha)),
    )
}

@Composable
private fun HeaderCell(
    text: String,
    width: Dp,
) {
    BasicText(
        text = text,
        style = TextStyle(color = HudMutedText, fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.width(width).padding(end = 6.dp),
    )
}

@Composable
private fun MemberCell(
    member: GroupHudMember,
    column: GroupHudColumn,
    leaderRoom: String?,
) {
    val width = column.columnWidth()
    when (column) {
        GroupHudColumn.HEALTH -> {
            VitalBarCell(member.health, HealthColor, width)
        }

        GroupHudColumn.MANA -> {
            VitalBarCell(member.mana, ManaColor, width)
        }

        GroupHudColumn.STAMINA -> {
            VitalBarCell(member.stamina, StaminaColor, width)
        }

        GroupHudColumn.SPIRIT -> {
            VitalBarCell(member.spirit, SpiritColor, width)
        }

        GroupHudColumn.MIND -> {
            VitalBarCell(member.mind, MindColor, width)
        }

        GroupHudColumn.XP_TP -> {
            VitalBarCell(member.tp, TpColor, width)
        }

        GroupHudColumn.XP_ATP -> {
            VitalBarCell(member.atp, AtpColor, width)
        }

        GroupHudColumn.ROOM -> {
            val mismatch = isRoomMismatch(leaderRoom, member.room)
            TextCell(
                text = member.room ?: "—",
                width = width,
                color = if (mismatch) WarningAmber else HudText,
                bold = mismatch,
            )
        }

        GroupHudColumn.INJURIES -> {
            val text =
                if (member.injuries.isEmpty()) {
                    "●"
                } else {
                    member.injuries.joinToString(" ") { "${it.location}:${it.severity}" }
                }
            TextCell(
                text = text,
                width = width,
                color = if (member.injuries.isEmpty()) HealthyGreen else HealthColor,
                bold = member.injuries.isNotEmpty(),
            )
        }

        GroupHudColumn.XP_TODAY -> {
            TextCell(member.todayXp ?: "—", width)
        }

        GroupHudColumn.XP_AVG_HR -> {
            TextCell(member.avgHrXp ?: "—", width)
        }

        GroupHudColumn.XP_PULSE -> {
            TextCell(member.pulseXp ?: "—", width)
        }

        GroupHudColumn.SILVER -> {
            TextCell(member.silver ?: "—", width)
        }

        GroupHudColumn.BOUNTY -> {
            TextCell(member.bounty ?: "—", width)
        }

        GroupHudColumn.FAVOR -> {
            TextCell(member.favor ?: "—", width)
        }
    }
}

@Composable
private fun VitalBarCell(
    bar: HudVitalBar?,
    fillColor: Color,
    width: Dp,
) {
    Box(
        modifier =
            Modifier
                .width(width)
                .padding(end = 6.dp)
                .height(18.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color.Black.copy(alpha = 0.35f)),
        contentAlignment = Alignment.Center,
    ) {
        if (bar != null) {
            Box(
                modifier =
                    Modifier
                        .align(Alignment.CenterStart)
                        .fillMaxWidth(bar.percent / 100f)
                        .height(18.dp)
                        .background(fillColor.copy(alpha = 0.85f)),
            )
            BasicText(
                text = bar.text,
                style = TextStyle(color = Color.White, fontSize = 11.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        } else {
            BasicText(text = "—", style = TextStyle(color = HudMutedText, fontSize = 11.sp))
        }
    }
}

@Composable
private fun TextCell(
    text: String,
    width: Dp,
    color: Color = HudText,
    bold: Boolean = false,
) {
    BasicText(
        text = text,
        style = TextStyle(color = color, fontSize = 12.sp, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.width(width).padding(end = 6.dp),
    )
}

private fun GroupHudColumn.columnWidth(): Dp =
    when (this) {
        GroupHudColumn.HEALTH,
        GroupHudColumn.MANA,
        GroupHudColumn.STAMINA,
        -> 82.dp

        GroupHudColumn.SPIRIT -> 62.dp

        GroupHudColumn.MIND -> 140.dp

        GroupHudColumn.ROOM -> 62.dp

        GroupHudColumn.INJURIES -> 96.dp

        GroupHudColumn.XP_TODAY,
        GroupHudColumn.XP_AVG_HR,
        GroupHudColumn.BOUNTY,
        -> 64.dp

        GroupHudColumn.XP_PULSE -> 50.dp

        GroupHudColumn.XP_TP -> 108.dp

        GroupHudColumn.XP_ATP -> 148.dp

        GroupHudColumn.SILVER,
        GroupHudColumn.FAVOR,
        -> 88.dp
    }

internal fun isRoomMismatch(
    leaderRoom: String?,
    memberRoom: String?,
): Boolean = leaderRoom != null && memberRoom != null && normalizeRoomId(leaderRoom) != normalizeRoomId(memberRoom)

private fun normalizeRoomId(room: String): String = room.trim().removePrefix("u").removePrefix("U")
