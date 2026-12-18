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

    @Test
    fun disableGtkTrueInjectsShimAfterRuby() {
        val command =
            formatProxyLaunchCommand(
                template = "ruby /opt/lich/lich.rbw --host {host} --port {port}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
                gtkShimPath = "/opt/warlock/gtk_webui_shim.rb",
            )
        assertEquals(
            "ruby -r /opt/warlock/gtk_webui_shim.rb /opt/lich/lich.rbw --host game.example.com --port 1234 --no-gtk",
            command,
        )
    }

    @Test
    fun disableGtkTrueInjectsQuotedShimAfterQuotedRubyw() {
        val command =
            formatProxyLaunchCommand(
                template = "\"C:\\Program Files\\Ruby\\bin\\rubyw.exe\" lich.rbw --port {port}",
                home = "C:\\Users\\player",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
                gtkShimPath = "C:\\Users\\player\\AppData\\Local\\Warlock\\webui shim\\gtk_webui_shim.rb",
            )
        assertEquals(
            "\"C:\\Program Files\\Ruby\\bin\\rubyw.exe\" -r \"C:\\Users\\player\\AppData\\Local\\Warlock\\webui shim\\gtk_webui_shim.rb\" lich.rbw --port 1234 --no-gtk",
            command,
        )
    }

    @Test
    fun disableGtkTrueStillInjectsShimWhenNoGtkFlagAlreadyPresent() {
        val command =
            formatProxyLaunchCommand(
                template = "ruby lich.rbw --no-gtk --port {port}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
                gtkShimPath = "/opt/warlock/gtk_webui_shim.rb",
            )
        assertEquals(
            "ruby -r /opt/warlock/gtk_webui_shim.rb lich.rbw --no-gtk --port 1234",
            command,
        )
    }

    @Test
    fun disableGtkFalseDoesNotInjectShim() {
        val command =
            formatProxyLaunchCommand(
                template = "ruby /opt/lich/lich.rbw --host {host} --port {port}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = false,
                gtkShimPath = "/opt/warlock/gtk_webui_shim.rb",
            )
        assertEquals("ruby /opt/lich/lich.rbw --host game.example.com --port 1234", command)
    }

    @Test
    fun disableGtkTrueDoesNotInjectShimIntoNonRubyCommand() {
        val command =
            formatProxyLaunchCommand(
                template = "mudproxy --home {home} --host {host} --port {port}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
                gtkShimPath = "/opt/warlock/gtk_webui_shim.rb",
            )
        assertEquals("mudproxy --home /home/user --host game.example.com --port 1234 --no-gtk", command)
    }
}
