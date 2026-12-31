package warlockfe.warlock3.core.sge

/**
 * A saved Lich MicroVM character group: a named set of saved [StoredConnection.id]s that launch
 * together in one microVM session. Grouping lives separately from a connection's row mode, so a
 * character in a group can still be launched on its own from Saved Connections.
 */
data class MicroVmGroup(
    val id: String,
    val name: String,
    val connectionIds: List<String>,
)
