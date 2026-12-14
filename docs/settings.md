# The section "iDroid" in iOS's Settings

iOS's own Settings app has a row **iDroid**, in the same group as *Developer*. Its page holds
iDroid's switches and lists, a way to restart iOS, and what is running (versions, memory,
temperature). Everything on it comes from one file,
[`tools/fwprep/settings.json`](../tools/fwprep/settings.json).

## Adding a setting

Say the GPU's host has a new option `--no-batch` and it should be a switch. Add this to the
group "Graphics" in `settings.json`:

```json
{
  "key": "BatchCalls",
  "title": "Send Calls Together",
  "type": "switch",
  "default": "on",
  "applies": "ios",
  "text": "Holds small calls back and sends them as one. Off is for finding faults.",
  "options": {"off": {"gpu-host": ["--no-batch"]}}
}
```

That is all: the row, its explanation, the stored choice, its check and the option of the next
start follow from it. `options` says what a value stands for: the options a program is started
with, `ikernel` or `gpu-host`. For a variable of the GPU library use gpu-host's
`["--env", "NAME=VALUE"]`.

Where an option is not the way, leave `options` out and read the value in the code:

- in ikernel, `settings::on("BatchCalls")` or `settings::value("KEY")` ([`kernel/settings.h`](../kernel/settings.h));
  it is what iOS was started with, the same in every process;
- anywhere else, a line `BatchCalls=on` in the plain file `/private/var/idroid/settings` of the
  root. It is replaced by a new file at each change, so `inotify` (`IN_MOVED_TO` on its
  directory) tells of one at once. No file or no line: use your own default.

`tools/fwprep/settings_test.go` checks the file; run it as the other Go tests
([building.md](building.md)).

## The fields

| Field | Meaning |
| --- | --- |
| `key` | Letters and digits, a capital first. The name under which the choice is stored; do not give an old one a new meaning |
| `title` | The row's name |
| `type` | `switch` (`on`, `off`), `list` (one of `choices`), `text` (up to 64 bytes typed in), `action` (does something at once), `info` (shows something) |
| `default` | The value without a choice |
| `choices` | Of a list or an action: `{"value": "a", "title": "A"}` each |
| `text` | The explanation under the row |
| `applies` | When a change takes effect: `ios` (after iOS restarts), `phone` (after the phone does), `now`. The page says so; the code has to keep the word |
| `platforms` | Where it is shown: `android`, or what a host of another kind gives to `fwprep settings -platform`. Everywhere without it. `scripts/boot.sh` gives `shell`: it starts iOS once, so *Restart iOS* is not there |
| `options` | What a value stands for: `{"VALUE": {"PROGRAM": ["OPTION", ...]}}`. For a text the value is `"*"`, and `%` in an option is what was typed |
| `info` | Of an info row: `ikernel`, `fwprep`, `gpu`, `linux`, `memory` or `temperature` |

The one action is `restart`: iOS ends and the host starts it again.

## Settings of one device

A port to a particular device keeps its settings in a file of its own, laid over iDroid's:
`fwprep settings -root ROOT -platform linux -add mine.json`. The file has the same form. A
setting whose key exists gets the fields the file names (`{"key": "DetailedLogs", "default":
"frames"}`); `"hide": true` takes one out; a new group can say which one it goes `before`.

## How it works

Nothing of ours runs inside Settings, and no code of iOS is changed.

Settings' list of rows is compiled into the app. Next to *Developer* it has a row "Continuity
Debugging", which shows when the key `IDSDiagnosticsEnabled` of Settings' own preferences is set,
and opens `IDSExternalSettings.bundle`, whose class loads its rows from a property list. An
ordinary iPhone never shows it. `fwprep settings` ([`settings.go`](../tools/fwprep/settings.go))
runs before each boot and, where they are not so already,

1. sets that key as a managed preference;
2. makes the row's name "iDroid" in `Localizable.loctable`, in every language;
3. writes the page and a table of the settings to `System/Library/Caches/idroid/`.

The firmware's two files are kept beside the new ones as `.orig`; `fwprep settings -off` puts
them back. Apple's logging page, which the row had, is not reachable meanwhile.

ikernel ([`settings.cpp`](../kernel/settings.cpp)) does the rest:

- **The page** is written into the bundle each time Settings opens it, with the present versions,
  memory and temperature in their places.
- **The choice** is stored by iOS, as any app's preference: the domain `dev.idroid.settings`,
  with the Darwin notification `dev.idroid.settings.changed` after it. ikernel reads
  the property list when iOS starts and follows it while iOS runs. A value that is not one of the
  setting's is its default; so is everything if the file cannot be read.
- **The options** of ikernel go in front of those of its command line, so `ikernel.args` has the
  last word; a `--log` there takes the place of the chosen one. The options of the GPU's host are printed by `ikernel --root ROOT --settings
  gpu-host`, one a line; the app asks for them before it starts the host.

### When a choice goes wrong

A start with new choices is on trial until SpringBoard has run for 30 seconds. If iOS ends before
that, the next start uses the defaults, and the page says so. The choices stay stored; changing
one of them is a new trial. An end within the first 15 seconds counts only when it comes five
times in a row, since launchd can trap there for reasons of its own. The files `trying`, `good`
and `failed` beside the plain file hold this.

### By hand

```sh
adb shell run-as dev.idroid.panel cat files/root/private/var/idroid/settings  # what iOS runs with
adb shell run-as dev.idroid.panel rm files/root/private/var/mobile/Library/Preferences/dev.idroid.settings.plist  # all defaults, with iOS off
```
