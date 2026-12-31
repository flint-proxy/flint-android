package io.github.oviron.flint.adb

// A command as `help` tells of it: its parameters, a trailing ? for one that
// may be left out, and what it takes as input.
internal data class AdbCommand(
    val does: String,
    val params: List<String> = emptyList(),
    val input: String? = null,
)

private const val PROFILE = "profile"

internal val adbCommands: Map<String, AdbCommand> = linkedMapOf(
    "status" to AdbCommand("what runs: on or off, the profile, what the network rules want"),
    "on" to AdbCommand("turns Flint on and waits until it runs"),
    "off" to AdbCommand("turns Flint off and waits until it stopped"),
    "profiles" to AdbCommand("the profiles"),
    "profiles/add" to AdbCommand(
        "adds a profile; select=1 switches to it",
        listOf("name?", "select?"),
        "a subscription link, server links, or a mihomo config in YAML",
    ),
    "profiles/replace" to AdbCommand(
        "gives a profile another config; one that does not load leaves the old one",
        listOf(PROFILE),
        "server links or a mihomo config in YAML",
    ),
    "profiles/select" to AdbCommand("switches to a profile", listOf(PROFILE)),
    "profiles/update" to AdbCommand("downloads a profile's subscription again", listOf(PROFILE)),
    "profiles/rename" to AdbCommand("renames a profile", listOf(PROFILE, "name")),
    "profiles/remove" to AdbCommand("removes a profile", listOf(PROFILE)),
    "rules" to AdbCommand("the network rules: which network turns Flint on or off, and with which profile"),
    "rules/set" to AdbCommand(
        "sets what the input names and leaves the rest; rules is the whole list, first match first",
        input = """{"enabled":true,"default":"turnOn|turnOff|leaveAsIs","rules":[{"name":"Home",""" +
            """"when":[{"kind":"wifi_named","ssid":"Home","match":"exact|prefix|contains"}],""" +
            """"match":"all|any","vpn":"turnOn|turnOff|leave","profile":"ID or name","enabled":true}]}; """ +
            """other kinds: any_wifi, any_cellular, any_ethernet, {"kind":"profile_is","profile":…}, """ +
            """{"kind":"not","condition":{…}}""",
    ),
    "groups" to AdbCommand("the groups of the profile and the server each uses"),
    "groups/select" to AdbCommand(
        "picks a server in a group; no proxy lets an automatic group pick again",
        listOf("group", "proxy?"),
    ),
    "delay" to AdbCommand("measures a group's servers, or one server, in ms; null is no answer", listOf("group?", "proxy?")),
    "connections" to AdbCommand("the open connections, newest first", listOf("limit?")),
    "connections/close" to AdbCommand("closes one connection, or all of them", listOf("id?")),
)

internal fun adbCommand(name: String): AdbCommand? = adbCommands[name]

internal fun adbHelp(packageName: String): Map<String, Any> {
    val uri = "content://$packageName.adb"
    return mapOf(
        "read" to "adb shell \"content read --uri '$uri/<command>?<name>=<value>&…'\"",
        "write" to "adb shell \"content write --uri '$uri/input/<name>'\" < file, then the command with input=<name>",
        "notes" to "Values are percent-encoded. A profile is named by its id or its exact name. " +
            "Watch \"ok\": the exit code is 0 for an error too.",
        "commands" to adbCommands.map { (name, command) ->
            buildMap {
                put("name", name)
                put("does", command.does)
                if (command.params.isNotEmpty()) put("params", command.params)
                command.input?.let { put("input", it) }
            }
        },
    )
}
