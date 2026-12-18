package warlockfe.warlock3.compose.ui.webui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import warlockfe.warlock3.core.webui.WebUiNode
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import coil3.size.Size as CoilSize

@Composable
fun LichWebUiNodeView(
    node: WebUiNode,
    onEvent: (cid: String, event: String, payload: JsonElement?) -> Unit,
    modifier: Modifier = Modifier,
) {
    RenderNode(node = node, onEvent = onEvent, modifier = modifier)
}

private data class GridPlacement(
    val node: WebUiNode,
    val order: Int,
    val left: Int,
    val top: Int,
    val width: Int,
)

@Composable
private fun RenderNode(
    node: WebUiNode,
    onEvent: (cid: String, event: String, payload: JsonElement?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalLichWebUiColors.current
    when (node.type) {
        "column", "vstack", "page", "form" -> {
            Column(
                modifier = modifier,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                node.children.forEach { child ->
                    RenderNode(node = child, onEvent = onEvent)
                }
            }
        }

        "row", "hstack" -> {
            Row(
                modifier = modifier,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                node.children.forEach { child ->
                    val childModifier =
                        if (child.isRowFlexible()) {
                            Modifier.weight(1f, fill = false)
                        } else {
                            Modifier
                        }
                    RenderNode(node = child, onEvent = onEvent, modifier = childModifier)
                }
            }
        }

        "grid" -> {
            val children = node.children
            val explicitTop = children.any { it.intProp("grid_top") != null }
            val placements =
                children.mapIndexed { index, child ->
                    GridPlacement(
                        node = child,
                        order = index,
                        left = child.intProp("grid_left") ?: 0,
                        top = child.intProp("grid_top") ?: if (explicitTop) 0 else index,
                        width = (child.intProp("grid_width") ?: 1).coerceAtLeast(1),
                    )
                }
            val minLeft = placements.minOfOrNull { it.left } ?: 0
            val maxRight = placements.maxOfOrNull { it.left + it.width } ?: (minLeft + 1)
            Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                placements
                    .groupBy { it.top }
                    .entries
                    .sortedBy { it.key }
                    .forEach { (_, row) ->
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                            var nextColumn = minLeft
                            row.sortedWith(compareBy<GridPlacement> { it.left }.thenBy { it.order }).forEach { item ->
                                val gapColumns = item.left - nextColumn
                                if (gapColumns > 0) Spacer(Modifier.weight(gapColumns.toFloat()))
                                RenderNode(
                                    node = item.node,
                                    onEvent = onEvent,
                                    modifier = Modifier.weight(item.width.toFloat()).padding(horizontal = 4.dp),
                                )
                                nextColumn = maxOf(nextColumn, item.left + item.width)
                            }
                            val trailingColumns = maxRight - nextColumn
                            if (trailingColumns > 0) Spacer(Modifier.weight(trailingColumns.toFloat()))
                        }
                    }
            }
        }

        "scrolled", "scrolled_window" -> {
            val density = LocalDensity.current
            val heightModifier =
                node.numberProp("height")?.takeIf { it > 0f }?.let { raw ->
                    Modifier.height((raw / density.density).dp)
                } ?: Modifier.heightIn(max = 240.dp)
            WebUiVerticalScrollColumn(
                modifier = modifier.then(heightModifier),
                scrollModifier = Modifier.testTag("webui-scrolled"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                node.children.forEach { child ->
                    RenderNode(node = child, onEvent = onEvent)
                }
            }
        }

        "card", "section" -> {
            Column(
                modifier =
                    modifier
                        .background(colors.surface)
                        .border(1.dp, colors.border)
                        .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                node.stringProp("title")?.let { title ->
                    BasicText(text = title, style = TextStyle(color = colors.text))
                }
                node.children.forEach { child ->
                    RenderNode(node = child, onEvent = onEvent)
                }
            }
        }

        "text", "label", "heading" -> {
            BasicText(
                text = node.stringProp("text") ?: node.stringProp("label") ?: "",
                style = TextStyle(color = colors.text),
                modifier = modifier,
            )
        }

        "button" -> {
            val enabled = node.booleanProp("disabled") != true
            Box(
                modifier =
                    modifier
                        .background(colors.inputBackground)
                        .border(1.dp, colors.border)
                        .clickable(
                            enabled = enabled,
                            role = Role.Button,
                        ) {
                            onEvent(node.cid, "click", null)
                        }.padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                BasicText(
                    text = node.stringProp("label") ?: node.stringProp("text") ?: "Button",
                    style = TextStyle(color = if (enabled) colors.text else colors.mutedText),
                )
            }
        }

        "checkbox", "toggle" -> {
            val checked = node.booleanProp("checked") == true
            val enabled = node.booleanProp("disabled") != true
            Row(
                modifier =
                    modifier.toggleable(
                        value = checked,
                        enabled = enabled,
                        role = Role.Checkbox,
                        onValueChange = { value ->
                            onEvent(node.cid, "change", JsonPrimitive(value))
                        },
                    ),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier =
                        Modifier
                            .size(16.dp)
                            .border(1.dp, if (checked) colors.accent else colors.border)
                            .testTag("checkbox-box"),
                    contentAlignment = Alignment.Center,
                ) {
                    if (checked) {
                        Box(
                            modifier =
                                Modifier
                                    .size(8.dp)
                                    .background(colors.accent)
                                    .testTag("checkbox-mark"),
                        )
                    }
                }
                node.stringProp("label")?.let { label ->
                    BasicText(
                        text = label,
                        style = TextStyle(color = if (enabled) colors.text else colors.mutedText),
                    )
                }
            }
        }

        "input", "text_input" -> {
            val enabled = node.booleanProp("disabled") != true
            Column(
                modifier = modifier,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                node.stringProp("label")?.let { label ->
                    BasicText(text = label, style = TextStyle(color = colors.mutedText))
                }
                BasicTextField(
                    value = node.stringProp("value") ?: "",
                    onValueChange = { value ->
                        onEvent(node.cid, "change", JsonPrimitive(value))
                    },
                    enabled = enabled,
                    textStyle = TextStyle(color = if (enabled) colors.text else colors.mutedText),
                    cursorBrush = SolidColor(colors.accent),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .background(colors.inputBackground)
                            .border(1.dp, colors.border)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }

        "select" -> {
            val options = node.stringListProp("options")
            val active = node.intProp("active") ?: -1
            val enabled = node.booleanProp("disabled") != true
            var open by remember(node.cid) { mutableStateOf(false) }
            val textColor = if (enabled) colors.text else colors.mutedText
            val selectedOption = options.getOrNull(active)
            val placeholder =
                node.stringProp("placeholder")?.takeIf { it.isNotBlank() }
                    ?: node.stringProp("label")?.takeIf { it.isNotBlank() }
                    ?: "Select..."
            val triggerText = selectedOption ?: placeholder
            val triggerColor = if (enabled && selectedOption != null) colors.text else colors.mutedText
            Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier =
                        Modifier
                            .background(colors.inputBackground)
                            .border(1.dp, colors.border)
                            .clickable(enabled = enabled, role = Role.Button) { open = !open }
                            .padding(horizontal = 8.dp, vertical = 6.dp)
                            .testTag("webui-select"),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicText(
                        text = triggerText,
                        style = TextStyle(color = triggerColor),
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    BasicText(
                        text = if (open) "^" else "v",
                        style = TextStyle(color = colors.mutedText),
                    )
                }
                if (open && options.isNotEmpty()) {
                    Column(modifier = Modifier.background(colors.surface).border(1.dp, colors.border)) {
                        options.forEachIndexed { index, option ->
                            val selected = index == active
                            BasicText(
                                text = option,
                                style = TextStyle(color = if (selected) Color.White else textColor),
                                modifier =
                                    Modifier
                                        .background(if (selected) colors.accent else colors.surface)
                                        .clickable(enabled = enabled) {
                                            open = false
                                            onEvent(node.cid, "change", JsonPrimitive(index))
                                        }.padding(horizontal = 8.dp, vertical = 4.dp)
                                        .testTag("webui-select-option-$index"),
                            )
                        }
                    }
                }
            }
        }

        "expander" -> {
            val expanded = node.booleanProp("expanded") == true
            val label = node.stringProp("label") ?: ""
            Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                BasicText(
                    text = if (expanded) "v $label" else "> $label",
                    style = TextStyle(color = colors.text),
                    modifier =
                        Modifier
                            .clickable(role = Role.Button) {
                                onEvent(node.cid, "toggle", JsonPrimitive(!expanded))
                            }.padding(vertical = 4.dp)
                            .testTag("webui-expander"),
                )
                if (expanded) {
                    node.children.forEach { RenderNode(node = it, onEvent = onEvent) }
                }
            }
        }

        "table" -> {
            val columns = node.stringListProp("columns")
            val rows = node.tableRows()
            val selectedRow = node.intProp("selected_row") ?: -1
            val columnCount = maxOf(columns.size, rows.maxOfOrNull { it.size } ?: 0)
            Column(modifier = modifier.border(1.dp, colors.border)) {
                if (columnCount > 0) {
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .background(colors.surface),
                    ) {
                        repeat(columnCount) { column ->
                            TableCell(
                                text = columns.getOrElse(column) { "" },
                                color = colors.mutedText,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                rows.forEachIndexed { rowIndex, row ->
                    val selected = rowIndex == selectedRow
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .background(if (selected) colors.accent else colors.inputBackground)
                                .clickable { onEvent(node.cid, "select_row", JsonPrimitive(rowIndex)) }
                                .testTag("webui-table-row-$rowIndex"),
                        verticalAlignment = Alignment.Top,
                    ) {
                        repeat(columnCount) { column ->
                            TableCell(
                                text = row.getOrElse(column) { "" },
                                color = if (selected) Color.White else colors.text,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }

        "divider" -> {
            Box(
                modifier =
                    modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(colors.border),
            )
        }

        "image", "canvas" -> {
            RenderImageOrCanvas(node = node, onEvent = onEvent, modifier = modifier)
        }

        "notebook" -> {
            val children = node.children
            val activeIndex =
                if (children.isEmpty()) {
                    -1
                } else {
                    (node.intProp("active_tab") ?: 0).coerceIn(0, children.size - 1)
                }
            val tabLabels = node.stringListProp("tab_labels")
            Column(
                modifier = modifier,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (children.isNotEmpty()) {
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        children.indices.forEach { index ->
                            val label =
                                tabLabels.getOrNull(index)?.takeIf { it.isNotBlank() }
                                    ?: "Tab ${index + 1}"
                            val active = index == activeIndex
                            Box(
                                modifier =
                                    Modifier
                                        .background(if (active) colors.accent else colors.surface)
                                        .border(1.dp, if (active) colors.accent else colors.border)
                                        .clickable(role = Role.Tab) {
                                            onEvent(node.cid, "select_tab", JsonPrimitive(index))
                                        }.padding(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                BasicText(
                                    text = label,
                                    style = TextStyle(color = if (active) Color.White else colors.mutedText),
                                )
                            }
                        }
                    }
                }
                if (activeIndex in children.indices) {
                    val activeChild = children[activeIndex]
                    key(node.cid, activeIndex, activeChild.cid) {
                        RenderNode(node = activeChild, onEvent = onEvent)
                    }
                }
            }
        }

        "menu" -> {
            Column(
                modifier =
                    modifier
                        .background(colors.surface)
                        .border(1.dp, colors.border)
                        .padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                node.stringProp("label")?.let { label ->
                    BasicText(
                        text = label,
                        style = TextStyle(color = colors.mutedText),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
                node.children.forEach { child ->
                    RenderNode(node = child, onEvent = onEvent)
                }
            }
        }

        "menu_item" -> {
            val separator = node.booleanProp("separator") == true
            if (separator) {
                Box(
                    modifier =
                        modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .height(1.dp)
                            .background(colors.border),
                )
            } else {
                val label = node.stringProp("label") ?: node.stringProp("text") ?: ""
                val enabled = node.booleanProp("disabled") != true
                val checked = node.booleanProp("checked") == true
                Column(modifier = modifier) {
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .then(
                                    if (enabled) {
                                        Modifier.clickable(role = Role.Button) {
                                            onEvent(node.cid, "click", null)
                                        }
                                    } else {
                                        Modifier
                                    },
                                ).padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (checked) {
                            BasicText(text = "✓", style = TextStyle(color = colors.accent))
                        }
                        BasicText(
                            text = label,
                            style = TextStyle(color = if (enabled) colors.text else colors.mutedText),
                        )
                    }
                    node.children.forEach { child ->
                        RenderNode(node = child, onEvent = onEvent)
                    }
                }
            }
        }

        else -> {
            if (node.children.isEmpty()) {
                BasicText(
                    text = "[unsupported: ${node.type}]",
                    style = TextStyle(color = colors.mutedText),
                    modifier = modifier,
                )
            } else {
                Column(
                    modifier = modifier,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    node.children.forEach { child ->
                        RenderNode(node = child, onEvent = onEvent)
                    }
                }
            }
        }
    }
}

@Composable
private fun RenderImageOrCanvas(
    node: WebUiNode,
    onEvent: (cid: String, event: String, payload: JsonElement?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val widthPx = node.numberProp("width")
    val heightPx = node.numberProp("height")
    val widthDp = widthPx?.let { (it / density.density).dp } ?: 320.dp
    val heightDp = heightPx?.let { (it / density.density).dp } ?: 240.dp
    val markers = remember(node.props["markers"]) { node.parseMarkers() }
    val currentOnEvent = rememberUpdatedState(onEvent)
    val src = node.stringProp("src")?.takeIf { it.isNotBlank() }
    Box(
        modifier =
            modifier
                .size(widthDp, heightDp)
                .pointerInput(node.cid) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type == PointerEventType.Press) {
                                val change = event.changes.firstOrNull() ?: continue
                                val button =
                                    when {
                                        event.buttons.isTertiaryPressed -> 2
                                        event.buttons.isSecondaryPressed -> 3
                                        else -> 1
                                    }
                                val payload =
                                    buildJsonObject {
                                        put("x", JsonPrimitive(change.position.x.roundToInt()))
                                        put("y", JsonPrimitive(change.position.y.roundToInt()))
                                        put("button", JsonPrimitive(button))
                                    }
                                currentOnEvent.value(node.cid, "click", payload)
                            }
                        }
                    }
                }.testTag(if (node.type == "image") "webui-image" else "webui-canvas"),
    ) {
        if (src != null) {
            val painter =
                rememberAsyncImagePainter(
                    ImageRequest
                        .Builder(LocalPlatformContext.current)
                        .data(src)
                        .size(CoilSize.ORIGINAL)
                        .build(),
                )
            Image(
                painter = painter,
                contentDescription = null,
                modifier = Modifier.matchParentSize(),
                contentScale = ContentScale.FillBounds,
            )
        }
        Canvas(modifier = Modifier.matchParentSize()) {
            drawMarkers(markers)
        }
    }
}

@Composable
private fun TableCell(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.padding(horizontal = 6.dp, vertical = 4.dp)) {
        BasicText(text = text, style = TextStyle(color = color))
    }
}

private fun WebUiNode.parseMarkers(): List<JsonObject> {
    val raw = props["markers"] ?: return emptyList()
    val array =
        when (raw) {
            is JsonArray -> {
                raw
            }

            is JsonPrimitive -> {
                val text = raw.contentOrNull ?: return emptyList()
                runCatching { Json.parseToJsonElement(text) as? JsonArray }.getOrNull()
            }

            else -> {
                null
            }
        } ?: return emptyList()
    return array.filterIsInstance<JsonObject>()
}

private fun DrawScope.drawMarkers(markers: List<JsonObject>) {
    markers.forEach { marker ->
        val type =
            marker.stringValue("type")
                ?: marker.stringValue("kind")
                ?: marker.stringValue("shape")
                ?: return@forEach
        val fill = marker.colorValue("fill") ?: marker.colorValue("color")
        val stroke = marker.colorValue("stroke")
        val strokeWidth =
            marker.floatValue("stroke_width")
                ?: marker.floatValue("strokeWidth")
                ?: 1f
        when (type) {
            "circle" -> {
                val cx = marker.floatValue("cx") ?: marker.floatValue("x") ?: 0f
                val cy = marker.floatValue("cy") ?: marker.floatValue("y") ?: 0f
                val r = marker.floatValue("r") ?: marker.floatValue("radius") ?: 0f
                val center = Offset(cx, cy)
                if (fill != null) {
                    drawCircle(color = fill, radius = r, center = center, style = Fill)
                }
                if (stroke != null) {
                    drawCircle(color = stroke, radius = r, center = center, style = Stroke(width = strokeWidth))
                }
            }

            "arc" -> {
                val cx = marker.floatValue("cx") ?: marker.floatValue("x") ?: 0f
                val cy = marker.floatValue("cy") ?: marker.floatValue("y") ?: 0f
                val r = marker.floatValue("r") ?: marker.floatValue("radius") ?: 0f
                val start =
                    marker.floatValue("start")
                        ?: marker.floatValue("start_angle")
                        ?: marker.floatValue("angle1")
                        ?: marker.floatValue("a1")
                        ?: 0f
                val sweep = marker.floatValue("sweep")
                val end =
                    marker.floatValue("end")
                        ?: marker.floatValue("end_angle")
                        ?: marker.floatValue("angle2")
                        ?: marker.floatValue("a2")
                        ?: sweep?.let { start + it }
                        ?: (2f * PI.toFloat())
                val startDegrees = start * 180f / PI.toFloat()
                val sweepDegrees = (end - start) * 180f / PI.toFloat()
                val topLeft = Offset(cx - r, cy - r)
                val arcSize = Size(r * 2f, r * 2f)
                if (abs(sweepDegrees) >= 359.9f) {
                    if (fill != null) {
                        drawCircle(color = fill, radius = r, center = Offset(cx, cy), style = Fill)
                    }
                    if (stroke != null) {
                        drawCircle(
                            color = stroke,
                            radius = r,
                            center = Offset(cx, cy),
                            style = Stroke(width = strokeWidth),
                        )
                    }
                } else {
                    if (fill != null) {
                        drawArc(
                            color = fill,
                            startAngle = startDegrees,
                            sweepAngle = sweepDegrees,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Fill,
                        )
                    }
                    if (stroke != null) {
                        drawArc(
                            color = stroke,
                            startAngle = startDegrees,
                            sweepAngle = sweepDegrees,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(width = strokeWidth),
                        )
                    }
                }
            }

            "rect" -> {
                val x = marker.floatValue("x") ?: 0f
                val y = marker.floatValue("y") ?: 0f
                val w = marker.floatValue("w") ?: marker.floatValue("width") ?: 0f
                val h = marker.floatValue("h") ?: marker.floatValue("height") ?: 0f
                val topLeft = Offset(x, y)
                val rectSize = Size(w, h)
                if (fill != null) {
                    drawRect(color = fill, topLeft = topLeft, size = rectSize, style = Fill)
                }
                if (stroke != null) {
                    drawRect(
                        color = stroke,
                        topLeft = topLeft,
                        size = rectSize,
                        style = Stroke(width = strokeWidth),
                    )
                }
            }

            "line" -> {
                val color = stroke ?: fill ?: return@forEach
                val x1 = marker.floatValue("x1") ?: 0f
                val y1 = marker.floatValue("y1") ?: 0f
                val x2 = marker.floatValue("x2") ?: 0f
                val y2 = marker.floatValue("y2") ?: 0f
                drawLine(
                    color = color,
                    start = Offset(x1, y1),
                    end = Offset(x2, y2),
                    strokeWidth = strokeWidth,
                )
            }
        }
    }
}

private fun JsonObject.stringValue(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

private fun JsonObject.floatValue(key: String): Float? =
    when (val value = this[key]) {
        is JsonPrimitive -> value.floatOrNull
        else -> null
    }

private fun JsonObject.colorValue(key: String): Color? = parseColor(this[key])

private fun parseColor(element: JsonElement?): Color? =
    when (element) {
        is JsonArray -> {
            val values = element.mapNotNull { (it as? JsonPrimitive)?.floatOrNull }
            if (values.size < 3) {
                null
            } else {
                val scale = if (values.take(3).any { it > 1f }) 1f / 255f else 1f
                val alphaValue = values.getOrElse(3) { 1f }
                val alphaScale = if (values.size >= 4 && alphaValue > 1f) 1f / 255f else 1f
                val r = (values[0] * scale).coerceIn(0f, 1f)
                val g = (values[1] * scale).coerceIn(0f, 1f)
                val b = (values[2] * scale).coerceIn(0f, 1f)
                val a = (alphaValue * alphaScale).coerceIn(0f, 1f)
                Color(r, g, b, a)
            }
        }

        is JsonObject -> {
            val r = element.getNumber("r", "red")
            val g = element.getNumber("g", "green")
            val b = element.getNumber("b", "blue")
            if (r == null || g == null || b == null) {
                null
            } else {
                val a = element.getNumber("a", "alpha") ?: 1f
                val scale = if (r > 1f || g > 1f || b > 1f) 1f / 255f else 1f
                Color(
                    (r * scale).coerceIn(0f, 1f),
                    (g * scale).coerceIn(0f, 1f),
                    (b * scale).coerceIn(0f, 1f),
                    (a * scale).coerceIn(0f, 1f),
                )
            }
        }

        is JsonPrimitive -> {
            parseColorString(element.contentOrNull)
        }

        else -> {
            null
        }
    }

private fun JsonObject.getNumber(vararg keys: String): Float? {
    for (key in keys) {
        val value = floatValue(key)
        if (value != null) return value
    }
    return null
}

private fun parseColorString(value: String?): Color? {
    val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (trimmed.startsWith("#")) {
        val hex = trimmed.substring(1)
        return when (hex.length) {
            3 -> {
                val r = hex.substring(0, 1).toIntOrNull(16) ?: return null
                val g = hex.substring(1, 2).toIntOrNull(16) ?: return null
                val b = hex.substring(2, 3).toIntOrNull(16) ?: return null
                Color((r * 17) / 255f, (g * 17) / 255f, (b * 17) / 255f, 1f)
            }

            6 -> {
                val r = hex.substring(0, 2).toIntOrNull(16) ?: return null
                val g = hex.substring(2, 4).toIntOrNull(16) ?: return null
                val b = hex.substring(4, 6).toIntOrNull(16) ?: return null
                Color(r / 255f, g / 255f, b / 255f, 1f)
            }

            8 -> {
                val r = hex.substring(0, 2).toIntOrNull(16) ?: return null
                val g = hex.substring(2, 4).toIntOrNull(16) ?: return null
                val b = hex.substring(4, 6).toIntOrNull(16) ?: return null
                val a = hex.substring(6, 8).toIntOrNull(16) ?: return null
                Color(r / 255f, g / 255f, b / 255f, a / 255f)
            }

            else -> {
                null
            }
        }
    }
    return when (trimmed.lowercase()) {
        "white" -> Color.White
        "black" -> Color.Black
        "red" -> Color.Red
        "green" -> Color.Green
        "blue" -> Color.Blue
        "yellow" -> Color.Yellow
        "gray", "grey" -> Color.Gray
        else -> null
    }
}

private fun WebUiNode.stringProp(key: String): String? = (props[key] as? JsonPrimitive)?.contentOrNull

private fun WebUiNode.booleanProp(key: String): Boolean? = (props[key] as? JsonPrimitive)?.booleanOrNull

private fun WebUiNode.intProp(key: String): Int? = (props[key] as? JsonPrimitive)?.intOrNull

private fun WebUiNode.numberProp(key: String): Float? = (props[key] as? JsonPrimitive)?.floatOrNull

private fun WebUiNode.stringListProp(key: String): List<String> =
    (props[key] as? JsonArray)?.mapNotNull { element ->
        (element as? JsonPrimitive)?.contentOrNull
    } ?: emptyList()

private fun WebUiNode.tableRows(): List<List<String>> =
    (props["rows"] as? JsonArray)?.map { row ->
        (row as? JsonArray)?.map { cell -> (cell as? JsonPrimitive)?.contentOrNull ?: "" } ?: emptyList()
    } ?: emptyList()

private fun WebUiNode.isRowFlexible(): Boolean =
    when (type) {
        "input",
        "text_input",
        "select",
        "table",
        "grid",
        "notebook",
        "divider",
        "scrolled",
        "scrolled_window",
        -> true

        "expander" -> booleanProp("expanded") == true && children.any { it.isRowFlexible() }

        "column",
        "vstack",
        "page",
        "form",
        "row",
        "hstack",
        "card",
        "section",
        "menu",
        -> children.any { it.isRowFlexible() }

        "text",
        "label",
        "heading",
        "button",
        "checkbox",
        "toggle",
        "image",
        "canvas",
        "menu_item",
        -> false

        else -> children.any { it.isRowFlexible() }
    }
