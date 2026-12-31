# Control over adb

A computer connected to the phone with [adb](https://developer.android.com/tools/adb), by USB or Wi-Fi, can ask Flint what runs, turn it on and off, and manage profiles, network rules and servers. Nothing is tapped: the screen may be off, locked or in use, and Flint may be closed. It is there for scripts and AI agents, from Flint 1.2.0.

The desktop Flint wraps all of this: `flintctl phone status` in a terminal, and `flintctl mcp` for an AI agent. See its [README](https://github.com/flint-proxy/flint#command-line--ai-agents).

## Commands

```sh
adb shell "content read --uri 'content://io.github.oviron.flint.adb/status'"
```

```json
{"ok":true,"result":{"state":"on","since":1798713302000,"vpn":true,"port":7890,"profile":{"id":"389787047885279232","name":"Home"},"version":"1.2.0"}}
```

The answer is one line: `{"ok":true,"result":…}`, or `{"ok":false,"error":{"code":"…","message":"…"}}`. Look at `ok`: `content` exits with 0 either way. A command answers once what it changed is done and kept.

| Command | Parameters | |
| :--- | :--- | :--- |
| `help` | | every command with its parameters, as JSON |
| `status` | | on or off, since when, the profile, and what the network rules want |
| `on`, `off` | | turns Flint on or off and waits until it is |
| `profiles` | | the profiles, the selected one marked |
| `profiles/add` | `name?`, `select?=1`, `input` | adds a profile from a subscription link, server links or a mihomo config |
| `profiles/replace` | `profile`, `input` | gives a profile another config; one that does not load leaves the old one |
| `profiles/select`, `profiles/update`, `profiles/remove` | `profile` | |
| `profiles/rename` | `profile`, `name` | |
| `rules` | | the network rules |
| `rules/set` | `input` | sets what the input names, see below |
| `groups` | | the groups and the server each uses |
| `groups/select` | `group`, `proxy?` | without `proxy`, an automatic group picks by itself again |
| `delay` | `group?`, `proxy?` | milliseconds by server, `null` for no answer |
| `connections` | `limit?` | the open connections, newest first |
| `connections/close` | `id?` | one, or all of them |

Parameters go into the query, percent-encoded: `profiles/select?profile=Home%20Wi-Fi`. A profile is named by its `id` or its exact name. Keep the quotes around the address: without them the phone's shell cuts it at `&`.

`io.github.oviron.flint` is the stable app; for Canary and Dev it is `io.github.oviron.flint.canary.adb` and `io.github.oviron.flint.dev.adb`.

### Input

A config or a link goes in first, under a name of your choice, and the command that takes it names it:

```sh
adb shell "content write --uri 'content://io.github.oviron.flint.adb/input/home'" < home.yaml
adb shell "content read --uri 'content://io.github.oviron.flint.adb/profiles/add?name=Home&select=1&input=home'"
```

It is not part of the address because addresses show in the list of processes, and profiles hold keys. An input is used once and then deleted.

### Network rules

`rules/set` takes JSON and leaves alone what it does not name. `rules` is the whole list, checked from the first; a rule that keeps its `id` stays the same rule.

```json
{
  "enabled": true,
  "default": "leaveAsIs",
  "rules": [
    {
      "name": "Home",
      "when": [{"kind": "wifi_named", "ssid": "Home", "match": "prefix"}],
      "vpn": "turnOn",
      "profile": "Home"
    },
    {"name": "Anywhere else", "when": [{"kind": "any_cellular"}, {"kind": "any_wifi"}], "match": "any", "vpn": "turnOn", "profile": "Mobile"}
  ]
}
```

- `vpn` is `turnOn`, `turnOff` or `leave`; `default` is `turnOn`, `turnOff` or `leaveAsIs`.
- A condition is `wifi_named` (`match`: `exact`, `prefix` or `contains`), `any_wifi`, `any_cellular`, `any_ethernet`, `profile_is` with a `profile`, or `not` with a `condition`. `match` of a rule is `all` of them or `any`.
- A field or a value Flint does not know is refused with its name, and nothing changes.
- The answer has `location`: a rule for a named Wi-Fi network works only when it is `granted`. `acting` says that the rules are in force.

## Errors

| Code | |
| :--- | :--- |
| `setup_required` | Flint was never opened: it asks a question or two at the first start |
| `consent_required` | Android has not let Flint run a VPN yet; turn it on once in the app |
| `no_profile`, `not_found`, `bad_request`, `bad_input`, `no_input`, `unknown_command` | what was asked cannot be done, `message` says why |
| `refused` | the core did not take the profile, or a download failed; what was there stays |
| `start_failed`, `stop_failed`, `no_answer`, `failed`, `not_kept` | it was tried and did not work |
| `timeout`, `app_closed` | no answer; what was asked may still be done |

## How it works

`AdbProvider` is a content provider that answers the shell (adb) and root alone, by their uid. Other apps cannot reach it. An app you gave shell rights to with Shizuku runs as the shell, so it can. No answer carries a config, a key, the address of a server or a subscription's link.

Android starts Flint for a command and may stop it after. `status`, `on` and `off` are answered by the service's own code. The others need the app: when it is closed, it starts without a screen and leaves 20 seconds after the last command; when it is open, the command goes to it, and what changed shows at once. An app started this way connects nothing by itself.
