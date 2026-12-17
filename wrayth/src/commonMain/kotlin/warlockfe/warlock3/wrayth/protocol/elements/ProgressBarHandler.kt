package warlockfe.warlock3.wrayth.protocol.elements

import warlockfe.warlock3.core.client.PanelObject
import warlockfe.warlock3.core.client.Percentage
import warlockfe.warlock3.wrayth.protocol.BaseElementListener
import warlockfe.warlock3.wrayth.protocol.StartElement
import warlockfe.warlock3.wrayth.protocol.WraythDialogObjectEvent
import warlockfe.warlock3.wrayth.protocol.WraythEvent
import warlockfe.warlock3.wrayth.util.parseDistance

class ProgressBarHandler : BaseElementListener() {
    override fun startElement(element: StartElement): WraythEvent? {
        val id = element.attributes["id"] ?: return null
        return WraythDialogObjectEvent(
            PanelObject.ProgressBar(
                id = id,
                value = element.attributes["value"]?.let { Percentage.fromString(it) } ?: Percentage(0),
                text = element.attributes["text"],
                left = element.attributes["left"]?.let { parseDistance(it) },
                top = element.attributes["top"]?.let { parseDistance(it) },
                width = element.attributes["width"]?.let { parseDistance(it) },
                height = element.attributes["height"]?.let { parseDistance(it) },
                align = element.attributes["align"],
                topAnchor = element.attributes["anchor_top"],
                leftAnchor = element.attributes["anchor_left"],
                tooltip = element.attributes["tooltip"],
                fieldExp = element.attributes["field_exp"]?.toLongOrNull(),
                maxFieldExp = element.attributes["max_field_exp"]?.toLongOrNull(),
                exp = element.attributes["exp"]?.toLongOrNull(),
                ascensionExp = element.attributes["ascension_exp"]?.toLongOrNull(),
                untilNext = element.attributes["until_next"]?.toLongOrNull(),
            ),
        )
    }
}
