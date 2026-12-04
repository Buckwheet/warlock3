package warlockfe.warlock3.compose.ui.dashboard

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import warlockfe.warlock3.core.sge.StoredConnection

/** The connections ticked for a multi launch, by id. In memory only: the dashboard view model holds one. */
internal class MultiLaunchSelection {
    private var ids by mutableStateOf(emptySet<String>())

    val selectedIds: Set<String> get() = ids

    fun isSelected(id: String): Boolean = id in ids

    /** How many of [connections] are ticked. A tick for a connection that is no longer listed is not counted. */
    fun tickedCount(connections: List<StoredConnection>): Int = connections.count { it.id in ids }

    fun toggle(id: String) {
        ids = if (id in ids) ids - id else ids + id
    }

    fun clear() {
        ids = emptySet()
    }

    /** Drops [id]'s tick, if any. Called when its connection is deleted. */
    fun remove(id: String) {
        ids = ids - id
    }
}
