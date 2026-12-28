package warlockfe.warlock3.compose

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ConnectToGameUseCaseProxyCommandTest {
    @Test
    fun disableGtkFalseLeavesCommandUnchanged() {
        val argv =
            formatProxyLaunchCommand(
                template = "mudproxy --home {home} --host {host} --port {port}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = false,
            )
        assertEquals(
            listOf("mudproxy", "--home", "/home/user", "--host", "game.example.com", "--port", "1234"),
            argv,
        )
    }

    @Test
    fun disableGtkTrueAppendsFlag() {
        val argv =
            formatProxyLaunchCommand(
                template = "mudproxy --home {home} --host {host} --port {port}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
            )
        assertEquals(
            listOf("mudproxy", "--home", "/home/user", "--host", "game.example.com", "--port", "1234", "--no-gtk"),
            argv,
        )
    }

    @Test
    fun disableGtkTrueDoesNotDuplicateExistingGtkFlag() {
        val argv =
            formatProxyLaunchCommand(
                template = "mudproxy --no-gtk --home {home}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
            )
        assertEquals(listOf("mudproxy", "--no-gtk", "--home", "/home/user"), argv)
    }

    @Test
    fun disableGtkTrueDoesNotDuplicateExistingGuiFlag() {
        val argv =
            formatProxyLaunchCommand(
                template = "mudproxy --home {home} --NO-GUI",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
            )
        assertEquals(listOf("mudproxy", "--home", "/home/user", "--NO-GUI"), argv)
    }

    @Test
    fun disableGtkTrueAppendsWhenOnlySimilarFlagPresent() {
        val argv =
            formatProxyLaunchCommand(
                template = "mudproxy --no-gtk-foo --home {home}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
            )
        assertEquals(listOf("mudproxy", "--no-gtk-foo", "--home", "/home/user", "--no-gtk"), argv)
    }

    @Test
    fun disableGtkTrueInjectsShimAfterRuby() {
        val argv =
            formatProxyLaunchCommand(
                template = "ruby /opt/lich/lich.rbw --host {host} --port {port}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
                gtkShimPath = "/opt/warlock/gtk_webui_shim.rb",
            )
        assertEquals(
            listOf(
                "ruby",
                "-r",
                "/opt/warlock/gtk_webui_shim.rb",
                "/opt/lich/lich.rbw",
                "--host",
                "game.example.com",
                "--port",
                "1234",
                "--no-gtk",
            ),
            argv,
        )
    }

    @Test
    fun disableGtkTrueInjectsQuotedShimAfterQuotedRubyw() {
        val argv =
            formatProxyLaunchCommand(
                template = "\"C:\\Program Files\\Ruby\\bin\\rubyw.exe\" lich.rbw --port {port}",
                home = "C:\\Users\\player",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
                gtkShimPath = "C:\\Users\\player\\AppData\\Local\\Warlock\\webui shim\\gtk_webui_shim.rb",
            )
        assertEquals(
            listOf(
                "C:\\Program Files\\Ruby\\bin\\rubyw.exe",
                "-r",
                "C:\\Users\\player\\AppData\\Local\\Warlock\\webui shim\\gtk_webui_shim.rb",
                "lich.rbw",
                "--port",
                "1234",
                "--no-gtk",
            ),
            argv,
        )
    }

    @Test
    fun disableGtkTrueStillInjectsShimWhenNoGtkFlagAlreadyPresent() {
        val argv =
            formatProxyLaunchCommand(
                template = "ruby lich.rbw --no-gtk --port {port}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
                gtkShimPath = "/opt/warlock/gtk_webui_shim.rb",
            )
        assertEquals(
            listOf(
                "ruby",
                "-r",
                "/opt/warlock/gtk_webui_shim.rb",
                "lich.rbw",
                "--no-gtk",
                "--port",
                "1234",
            ),
            argv,
        )
    }

    @Test
    fun disableGtkFalseDoesNotInjectShim() {
        val argv =
            formatProxyLaunchCommand(
                template = "ruby /opt/lich/lich.rbw --host {host} --port {port}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = false,
                gtkShimPath = "/opt/warlock/gtk_webui_shim.rb",
            )
        assertEquals(
            listOf("ruby", "/opt/lich/lich.rbw", "--host", "game.example.com", "--port", "1234"),
            argv,
        )
    }

    @Test
    fun disableGtkTrueDoesNotInjectShimIntoNonRubyCommand() {
        val argv =
            formatProxyLaunchCommand(
                template = "mudproxy --home {home} --host {host} --port {port}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = true,
                gtkShimPath = "/opt/warlock/gtk_webui_shim.rb",
            )
        assertEquals(
            listOf("mudproxy", "--home", "/home/user", "--host", "game.example.com", "--port", "1234", "--no-gtk"),
            argv,
        )
    }

    @Test
    fun homeWithSpacesStaysOneToken() {
        val home = "/Users/Jane Doe/Library/Application Support/Warlock"
        val argv =
            formatProxyLaunchCommand(
                template = "mudproxy --home {home} --host {host} --port {port}",
                home = home,
                host = "game.example.com",
                port = 1234,
                disableGtk = false,
            )
        assertEquals(
            listOf("mudproxy", "--home", home, "--host", "game.example.com", "--port", "1234"),
            argv,
        )
    }

    @Test
    fun substitutionsRemainInsideTheirTemplateTokens() {
        val argv =
            formatProxyLaunchCommand(
                template = "proxy --home=\"{home}\" --host={host} --port={port}",
                home = "/home/with space --not-a-flag",
                host = "game.example.com",
                port = 1234,
                disableGtk = false,
            )
        assertEquals(
            listOf(
                "proxy",
                "--home=/home/with space --not-a-flag",
                "--host=game.example.com",
                "--port=1234",
            ),
            argv,
        )
    }

    @Test
    fun acceptsHostnamesIpv4AndIpv6() {
        for (host in listOf(
            "game.example.com",
            "game.example.com.",
            "localhost",
            "localhost.",
            "127.0.0.1",
            "::1",
            "2001:db8::1",
            "::ffff:192.0.2.1",
        )) {
            val argv =
                formatProxyLaunchCommand(
                    template = "proxy --host {host} --port {port}",
                    home = "/home/user",
                    host = host,
                    port = 1234,
                    disableGtk = false,
                )
            assertEquals(listOf("proxy", "--host", host, "--port", "1234"), argv)
        }
    }

    @Test
    fun acceptsAbsoluteHostnameWithTerminalRootDot() {
        val argv =
            formatProxyLaunchCommand(
                template = "proxy --host {host} --port {port}",
                home = "/home/user",
                host = "game.example.com.",
                port = 1234,
                disableGtk = false,
            )
        assertEquals(listOf("proxy", "--host", "game.example.com.", "--port", "1234"), argv)
    }

    @Test
    fun rejectsInvalidHosts() {
        val invalidHosts =
            listOf(
                "127.0.0.1 -e system('calc')",
                "\"evil\"",
                "-e",
                "",
                "   ",
                ".",
                "..",
                "game.example.com..",
                ".game.example.com.",
                "127.0.0.1.",
                "game.example.com;rm -rf /",
                "game.example.com\n--no-gtk",
                "game.example.com\tevil",
                "evil\"host",
                "host_with_underscore",
                "999.999.999.999",
                "--host=evil",
                "192.0.2.1::",
            )
        for (host in invalidHosts) {
            assertFailsWith<IllegalArgumentException>("expected host to be rejected: $host") {
                formatProxyLaunchCommand(
                    template = "proxy --host {host} --port {port}",
                    home = "/home/user",
                    host = host,
                    port = 1234,
                    disableGtk = false,
                )
            }
        }
    }

    @Test
    fun rejectsInvalidPorts() {
        for (port in listOf(-1, 0, 65536, 70000)) {
            assertFailsWith<IllegalArgumentException>("expected port to be rejected: $port") {
                formatProxyLaunchCommand(
                    template = "proxy --host {host} --port {port}",
                    home = "/home/user",
                    host = "game.example.com",
                    port = port,
                    disableGtk = false,
                )
            }
        }
    }

    @Test
    fun localPortPlaceholderGetsResolvedProxyPort() {
        val argv =
            formatProxyLaunchCommand(
                template = "proxy --listen={localPort}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = false,
                localPort = 54321,
            )
        assertEquals(listOf("proxy", "--listen=54321"), argv)
    }

    @Test
    fun ephemeralLichLaunchAddsDetachableClientPort() {
        val argv =
            formatProxyLaunchCommand(
                template = "ruby lich.rbw -g {host}:{port}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = false,
                localPort = 54321,
                ephemeralPort = 54321,
            )
        assertEquals(
            listOf("ruby", "lich.rbw", "-g", "game.example.com:1234", "--detachable-client=54321"),
            argv,
        )
    }

    @Test
    fun ephemeralLichLaunchKeepsExistingDetachableClientFlag() {
        val argv =
            formatProxyLaunchCommand(
                template = "ruby lich.rbw -g {host}:{port} --detachable-client={localPort}",
                home = "/home/user",
                host = "game.example.com",
                port = 1234,
                disableGtk = false,
                localPort = 54321,
                ephemeralPort = 54321,
            )
        assertEquals(
            listOf("ruby", "lich.rbw", "-g", "game.example.com:1234", "--detachable-client=54321"),
            argv,
        )
    }
}
