// SPDX-License-Identifier: GPL-3.0-or-later

// The choices made in iOS's Settings, in the section "iDroid" (docs/settings.md). `fwprep
// settings` puts the section there and leaves a table of the settings (tools/fwprep/settings.go).
// iOS keeps the choices in a property list of its own preferences. Here they are read, checked,
// and said on to everything that is not iOS: ikernel's own options, the GPU's host, the app.
#pragma once
#include <cstddef>
#include <string>
#include <vector>

namespace idroid::settings {

// Reads the table and the choices under a root (a host path), decides whether this start is
// with them or with the defaults, and writes the plain file /private/var/idroid/settings, one
// KEY=value a line, for whoever else wants to know. May be called again: it decides the same.
// False: the root has no table, and there are no settings.
bool load(const char* root);

// What was chosen when iOS started: "" for a key there is not.
const char* value(const char* key);
inline bool on(const char* key) { return value(key)[0] == 'o' && value(key)[1] == 'n' && !value(key)[2]; }

// The options a program is to be started with, by the choices.
std::vector<std::string> options(const char* program);

// ikernel's command line up to the guest's program, whose arguments are not ikernel's. Each of
// ikernel's options has one operand.
struct CommandLine {
  int program;                     // where the guest's program is; argc without one
  const char* root = nullptr;      // --root
  const char* settings = nullptr;  // --settings
  bool log = false;                // whether there is a --log
};
CommandLine command_line(int argc, char* const* argv);
// The options chosen for ikernel, for a command line of its own: they go in front, so that the
// given ones win. One that adds up, as --log does, is left out where it is given.
std::vector<std::string> options_before(const CommandLine& given);

// iOS starts with what load() decided: from here on an end before the Home Screen counts
// against the choices. Before anything can fail because of them.
void begin();

// For launchd's ikernel, before the first fork: follows the changes made while iOS runs, and
// remembers that iOS came up with these choices. `home` is the process that shows the Home
// Screen, or 0; `restart` ends iOS for another start and does not return.
struct Host {
  int (*home)();
  void (*restart)();
};
void follow(const Host& host);
// iOS draws on the GPU, for the page: it says so.
void drawn_by_gpu();

// Settings is about to read a file: its page is made anew when it is that one.
void opening(const char* host_path);

// The parts of it, for the tests.
namespace detail {
// The top dictionary of a binary property list: true, false, whole numbers and strings, as text.
struct Entry {
  std::string key, value;
};
bool read_bplist(const unsigned char* data, size_t size, std::vector<Entry>* out);
std::string render(const std::string& page, const std::vector<Entry>& values);
}  // namespace detail

}  // namespace idroid::settings
