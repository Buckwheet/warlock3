package warlockfe.warlock3.compose

import kotlin.test.Test
import kotlin.test.assertEquals

class ConnectToGameUseCaseProxyCommandTest {
    @Test
    fun disableGtkFalseLeavesCommandUnchanged() {
        val command =
            formatProxyLaunchCommand(
                template = "mudproxy --home {home} --host {host} --port {port}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = false,
            )
        assertEquals("mudproxy --home /home/user --host game.example.com --port 1234", command)
    }

    @Test
    fun disableGtkTrueAppendsFlag() {
        val command =
            formatProxyLaunchCommand(
                template = "mudproxy --home {home} --host {host} --port {port}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
            )
        assertEquals("mudproxy --home /home/user --host game.example.com --port 1234 --no-gtk", command)
    }

    @Test
    fun disableGtkTrueDoesNotDuplicateExistingGtkFlag() {
        val command =
            formatProxyLaunchCommand(
                template = "mudproxy --no-gtk --home {home}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
            )
        assertEquals("mudproxy --no-gtk --home /home/user", command)
    }

    @Test
    fun disableGtkTrueDoesNotDuplicateExistingGuiFlag() {
        val command =
            formatProxyLaunchCommand(
                template = "mudproxy --home {home} --NO-GUI",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
            )
        assertEquals("mudproxy --home /home/user --NO-GUI", command)
    }

    @Test
    fun disableGtkTrueAppendsWhenOnlySimilarFlagPresent() {
        val command =
            formatProxyLaunchCommand(
                template = "mudproxy --no-gtk-foo --home {home}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
            )
        assertEquals("mudproxy --no-gtk-foo --home /home/user --no-gtk", command)
    }
}
