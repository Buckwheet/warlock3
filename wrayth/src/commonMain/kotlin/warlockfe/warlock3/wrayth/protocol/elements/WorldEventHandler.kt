package warlockfe.warlock3.wrayth.protocol.elements

import warlockfe.warlock3.wrayth.protocol.BaseElementListener
import warlockfe.warlock3.wrayth.protocol.WraythEvent
import warlockfe.warlock3.wrayth.protocol.WraythHandledEvent
import warlockfe.warlock3.wrayth.protocol.WraythWorldEvent

class WorldEventHandler : BaseElementListener() {
    // The body text is accumulated by the protocol handler and supplied on close, so this listener
    // holds no state.
    override fun characters(data: String): WraythEvent = WraythHandledEvent

    override fun endElement(
        attributes: Map<String, String>,
        text: String,
    ): WraythEvent =
        WraythWorldEvent(
            realm = attributes["realm"],
            expires = attributes["expires"]?.toLongOrNull(),
            time = attributes["time"]?.toLongOrNull(),
            text = text,
        )
}
