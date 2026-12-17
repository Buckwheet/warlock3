package warlockfe.warlock3.compose.ui.webui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import warlockfe.warlock3.core.webui.WebUiNode

@Composable
fun LichWebUiNodeView(
    node: WebUiNode,
    onEvent: (cid: String, event: String, payload: JsonElement?) -> Unit,
    modifier: Modifier = Modifier,
) {
    RenderNode(node = node, onEvent = onEvent, modifier = modifier)
}

@Composable
private fun RenderNode(
    node: WebUiNode,
    onEvent: (cid: String, event: String, payload: JsonElement?) -> Unit,
    modifier: Modifier = Modifier,
) {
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
                    RenderNode(node = child, onEvent = onEvent)
                }
            }
        }

        "card", "section" -> {
            Column(
                modifier =
                    modifier
                        .border(1.dp, Color.Gray)
                        .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                node.stringProp("title")?.let { title ->
                    BasicText(text = title)
                }
                node.children.forEach { child ->
                    RenderNode(node = child, onEvent = onEvent)
                }
            }
        }

        "text", "label", "heading" -> {
            BasicText(
                text = node.stringProp("text") ?: node.stringProp("label") ?: "",
                modifier = modifier,
            )
        }

        "button" -> {
            val enabled = node.booleanProp("disabled") != true
            Box(
                modifier =
                    modifier.clickable(
                        enabled = enabled,
                        role = Role.Button,
                    ) {
                        onEvent(node.cid, "click", null)
                    },
            ) {
                BasicText(text = node.stringProp("label") ?: node.stringProp("text") ?: "Button")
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
                            .border(1.dp, Color.Gray)
                            .testTag("checkbox-box"),
                    contentAlignment = Alignment.Center,
                ) {
                    if (checked) {
                        Box(
                            modifier =
                                Modifier
                                    .size(8.dp)
                                    .background(Color.Gray)
                                    .testTag("checkbox-mark"),
                        )
                    }
                }
                node.stringProp("label")?.let { label ->
                    BasicText(text = label)
                }
            }
        }

        "input", "text_input" -> {
            Column(
                modifier = modifier,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                node.stringProp("label")?.let { label ->
                    BasicText(text = label)
                }
                BasicTextField(
                    value = node.stringProp("value") ?: "",
                    onValueChange = { value ->
                        onEvent(node.cid, "change", JsonPrimitive(value))
                    },
                    enabled = node.booleanProp("disabled") != true,
                )
            }
        }

        "divider" -> {
            Box(
                modifier =
                    modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(Color.Gray),
            )
        }

        else -> {
            if (node.children.isEmpty()) {
                BasicText(
                    text = "[unsupported: ${node.type}]",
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

private fun WebUiNode.stringProp(key: String): String? = (props[key] as? JsonPrimitive)?.contentOrNull

private fun WebUiNode.booleanProp(key: String): Boolean? = (props[key] as? JsonPrimitive)?.booleanOrNull
