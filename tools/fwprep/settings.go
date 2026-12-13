// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	_ "embed"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"

	"github.com/blacktop/go-plist"
)

// The section "iDroid" in iOS's own Settings (docs/settings.md). What it holds is declared in
// settings.json. `fwprep settings` makes two files of it for ikernel, which fills in the rest
// (kernel/settings.cpp): the page, and a table of the keys, their values and what each value
// stands for.
//
// iOS's Settings has no place where a new row can be put: its list is compiled in. One of its
// rows, "Continuity Debugging" beside "Developer", waits for a key of Settings' own preferences
// and opens a bundle whose one class loads its rows from a property list. No iPhone shows it
// unless asked to. The section is that row: the key as a managed preference, the row's name
// replaced in Settings' table of strings, and the page in place of the bundle's list. The
// firmware's two files are kept beside ours, and -off puts them back.

//go:embed settings.json
var ownSettings []byte

// The version of this build, for the page (scripts/build-fwprep.sh sets it).
var version = "unknown"

const (
	settingsTable = "System/Library/Caches/idroid/settings.table"
	settingsPage  = "System/Library/Caches/idroid/settings.page"

	settingsRowKey   = "IDSDiagnosticsEnabled" // shows the row
	settingsRowTitle = "Continuity Debugging"  // its name, a key of Settings' strings
	settingsStrings  = "Applications/Preferences.app/Localizable.loctable"
	settingsList     = "System/Library/PreferenceBundles/IDSExternalSettings.bundle/IDSExternalSettings.plist"
	settingsManaged  = "private/var/Managed Preferences/mobile/com.apple.Preferences.plist"

	settingsDomain = "dev.idroid.settings"
	settingsNotice = "dev.idroid.settings.changed"
)

type settingsFile struct {
	Title  string          `json:"title,omitempty"`
	Groups []settingsGroup `json:"groups"`
}

type settingsGroup struct {
	Title    string    `json:"title"`
	Before   string    `json:"before,omitempty"` // a group of an added file: goes before this one
	Settings []setting `json:"settings"`
}

type setting struct {
	Key       string   `json:"key,omitempty"`
	Title     string   `json:"title,omitempty"`
	Type      string   `json:"type,omitempty"` // switch, list, text, action, info
	Default   string   `json:"default,omitempty"`
	Text      string   `json:"text,omitempty"`    // the explanation under the row
	Applies   string   `json:"applies,omitempty"` // when a change takes effect: now, ios, phone
	Platforms []string `json:"platforms,omitempty"`
	Choices   []choice `json:"choices,omitempty"` // of a list or an action
	Info      string   `json:"info,omitempty"`    // of an info row: what ikernel fills in
	// What a value stands for: the options each program is started with. For a text the value
	// is "*", and "%" in an option is what was typed.
	Options map[string]map[string][]string `json:"options,omitempty"`
	Hide    bool                           `json:"hide,omitempty"` // in an added file: takes the setting out
}

type choice struct {
	Value string `json:"value"`
	Title string `json:"title"`
}

var (
	settingKey   = regexp.MustCompile(`^[A-Z][A-Za-z0-9]{1,39}$`)
	settingValue = regexp.MustCompile(`^[A-Za-z0-9._-]{1,40}$`)
	settingProg  = regexp.MustCompile(`^[a-z][a-z0-9-]{0,30}$`)
	// What ikernel knows to put into an info row (kernel/settings.cpp, info()), and fwprep itself.
	settingInfos = []string{"ikernel", "fwprep", "gpu", "linux", "memory", "temperature"}
	appliesTexts = map[string]string{
		"":      "",
		"now":   "",
		"ios":   "Takes effect after iOS restarts.",
		"phone": "Takes effect after the phone restarts.",
	}
)

func parseSettings(raw []byte) (*settingsFile, error) {
	d := json.NewDecoder(bytes.NewReader(raw))
	d.DisallowUnknownFields() // a mistyped name is a mistake, not a setting that does nothing
	f := &settingsFile{}
	if err := d.Decode(f); err != nil {
		return nil, err
	}
	if _, err := d.Token(); err != io.EOF {
		return nil, errors.New("more than one JSON value")
	}
	return f, nil
}

// values are the values a setting can have, besides a text's.
func (s *setting) values() []string {
	if s.Type == "switch" {
		return []string{"off", "on"}
	}
	var v []string
	for _, c := range s.Choices {
		v = append(v, c.Value)
	}
	return v
}

// check says what is wrong with a setting. The table ikernel reads has a line for each, its
// fields separated by tabs, so nothing in it may have a control character.
func (s *setting) check() error {
	for _, t := range []string{s.Title, s.Text, s.Default} {
		if strings.ContainsFunc(t, func(r rune) bool { return r < 0x20 || r == 0x7f }) {
			return errors.New("a control character in a text")
		}
	}
	if s.Title == "" {
		return errors.New("no title")
	}
	if s.Type == "info" {
		if !slices.Contains(settingInfos, s.Info) {
			return fmt.Errorf("info %q is not one of %s", s.Info, strings.Join(settingInfos, ", "))
		}
		return nil
	}
	if !settingKey.MatchString(s.Key) {
		return fmt.Errorf("key %q: letters and digits, the first a capital", s.Key)
	}
	if _, ok := appliesTexts[s.Applies]; !ok {
		return fmt.Errorf("applies %q is not now, ios or phone", s.Applies)
	}
	switch s.Type {
	case "switch":
		if len(s.Choices) != 0 {
			return errors.New("a switch has no choices")
		}
	case "list", "action":
		if len(s.Choices) == 0 {
			return errors.New("no choices")
		}
		for i, c := range s.Choices {
			if !settingValue.MatchString(c.Value) || c.Title == "" ||
				slices.ContainsFunc(s.Choices[:i], func(o choice) bool { return o.Value == c.Value }) {
				return fmt.Errorf("choice %d", i+1)
			}
		}
	case "text":
	default:
		return fmt.Errorf("type %q is not switch, list, text, action or info", s.Type)
	}
	if s.Type == "action" {
		if s.Default != "" || len(s.Options) != 0 {
			return errors.New("an action has no default and no options")
		}
		// The two ends of a value are taken apart at its first "-" (settingsItems).
		for _, c := range s.Choices {
			if strings.Contains(c.Value, "-") {
				return fmt.Errorf("the action %q has a \"-\"", c.Value)
			}
		}
		return nil
	}
	if s.Type != "text" && !slices.Contains(s.values(), s.Default) {
		return fmt.Errorf("default %q is none of its values", s.Default)
	}
	for value, programs := range s.Options {
		if s.Type == "text" && value != "*" || s.Type != "text" && !slices.Contains(s.values(), value) {
			return fmt.Errorf("options for %q, which is none of its values", value)
		}
		for program, options := range programs {
			if !settingProg.MatchString(program) {
				return fmt.Errorf("options for the program %q", program)
			}
			for _, o := range options {
				if o == "" || strings.ContainsFunc(o, func(r rune) bool { return r < 0x20 || r == 0x7f }) {
					return fmt.Errorf("option %q of %s", o, program)
				}
			}
		}
	}
	return nil
}

// add lays another file over this one: a key that is there already gets the fields the other
// file names, a new setting goes to the end of the group of that title, a new group before the
// one it says or to the end.
func (f *settingsFile) add(o *settingsFile) {
	if o.Title != "" {
		f.Title = o.Title
	}
	for _, g := range o.Groups {
		var fresh []setting
		for _, s := range g.Settings {
			if old := f.find(s.Key); old != nil {
				old.override(s)
			} else {
				fresh = append(fresh, s)
			}
		}
		if len(fresh) == 0 {
			continue
		}
		at := func(title string) int {
			return slices.IndexFunc(f.Groups, func(x settingsGroup) bool { return x.Title == title })
		}
		if i := at(g.Title); i >= 0 {
			f.Groups[i].Settings = append(f.Groups[i].Settings, fresh...)
			continue
		}
		g.Settings = fresh
		if i := at(g.Before); i >= 0 {
			f.Groups = slices.Insert(f.Groups, i, g)
		} else {
			f.Groups = append(f.Groups, g)
		}
	}
}

func (f *settingsFile) find(key string) *setting {
	for i := range f.Groups {
		for j := range f.Groups[i].Settings {
			if s := &f.Groups[i].Settings[j]; key != "" && s.Key == key {
				return s
			}
		}
	}
	return nil
}

func (s *setting) override(o setting) {
	for _, p := range []struct {
		to   *string
		from string
	}{{&s.Title, o.Title}, {&s.Type, o.Type}, {&s.Default, o.Default}, {&s.Text, o.Text}, {&s.Applies, o.Applies}} {
		if p.from != "" {
			*p.to = p.from
		}
	}
	if o.Platforms != nil {
		s.Platforms = o.Platforms
	}
	if o.Choices != nil {
		s.Choices = o.Choices
	}
	if o.Options != nil {
		s.Options = o.Options
	}
	s.Hide = o.Hide
}

// forPlatform leaves the settings this platform has, checked, and drops a group without any.
func (f *settingsFile) forPlatform(platform string) error {
	seen := map[string]bool{}
	var groups []settingsGroup
	for _, g := range f.Groups {
		var keep []setting
		for _, s := range g.Settings {
			if err := s.check(); err != nil {
				return fmt.Errorf("%s %s: %w", g.Title, s.Key, err)
			}
			if s.Key != "" && seen[s.Key] {
				return fmt.Errorf("%s is there twice", s.Key)
			}
			seen[s.Key] = true
			if !s.Hide && (len(s.Platforms) == 0 || slices.Contains(s.Platforms, platform)) {
				keep = append(keep, s)
			}
		}
		if len(keep) != 0 {
			g.Settings = keep
			groups = append(groups, g)
		}
	}
	f.Groups = groups
	return nil
}

// table is what ikernel reads, a line for each thing, its fields separated by tabs:
//
//	setting KEY TYPE DEFAULT VALUE...          the values it can have; none for a text
//	option  KEY VALUE PROGRAM OPTION           in their order
func (f *settingsFile) table() []byte {
	var b bytes.Buffer
	line := func(fields ...string) { b.WriteString(strings.Join(fields, "\t") + "\n") }
	for _, g := range f.Groups {
		for _, s := range g.Settings {
			if s.Type == "info" {
				continue
			}
			line(append([]string{"setting", s.Key, s.Type, s.Default}, s.values()...)...)
			values := s.values()
			if s.Type == "text" {
				values = []string{"*"}
			}
			for _, v := range values {
				for _, program := range sortedKeys(s.Options[v]) {
					for _, o := range s.Options[v][program] {
						line("option", s.Key, v, program, o)
					}
				}
			}
		}
	}
	return b.Bytes()
}

func sortedKeys(m map[string][]string) []string {
	var keys []string
	for k := range m {
		keys = append(keys, k)
	}
	slices.Sort(keys)
	return keys
}

// page is the list of rows Settings shows, as PSListController reads it from a property list.
// ikernel puts a value in place of each @name@ when Settings opens the page.
func (f *settingsFile) page() ([]byte, error) {
	var items []any
	// What ikernel has to say of the choices (@note@) stands under the action, or under the
	// first setting where there is none.
	note := ""
	for _, g := range f.Groups {
		for _, s := range g.Settings {
			if s.Type == "action" || note == "" && s.Type != "info" {
				note = s.Key
			}
		}
	}
	for _, g := range f.Groups {
		title := g.Title // over the group's first row
		open := false    // whether the last group of rows takes another
		for _, s := range g.Settings {
			footer := strings.TrimSpace(s.Text + " " + appliesTexts[s.Applies])
			if s.Key != "" && s.Key == note {
				footer = strings.TrimSpace(footer + " @note@")
			}
			if !open || footer != "" {
				group := map[string]any{"cell": "PSGroupCell"}
				if title != "" {
					group["label"] = title
					title = ""
				}
				if footer != "" {
					group["footerText"] = footer
				}
				items = append(items, group)
			}
			open = footer == ""
			items = append(items, s.row())
		}
	}
	b, err := plist.MarshalIndent(map[string]any{"title": f.Title, "items": items}, plist.XMLFormat, "\t")
	return append(b, '\n'), err
}

func (s *setting) row() map[string]any {
	if s.Type == "info" {
		// A row that shows a value: the default of a key nobody writes.
		value := "@" + s.Info + "@"
		if s.Info == "fwprep" {
			value = version
		}
		return map[string]any{"cell": "PSTitleValueCell", "label": s.Title, "default": value,
			"defaults": settingsDomain + ".info", "key": s.Info}
	}
	row := map[string]any{"label": s.Title, "id": s.Key, "key": s.Key, "defaults": settingsDomain,
		"PostNotification": settingsNotice}
	switch s.Type {
	case "switch":
		row["cell"], row["default"] = "PSSwitchCell", s.Default == "on"
	case "text":
		row["cell"], row["default"], row["autoCorrection"], row["autoCaps"] = "PSEditTextCell", s.Default, 1, "none"
	case "list", "action":
		var values, titles []any
		if s.Type == "action" {
			// The value that is stored stands for "nothing"; each action has one that was never
			// stored before, so that choosing it twice is a change twice.
			idle := "@idle." + s.Key + "@"
			values, titles = append(values, idle), append(titles, "Not Now")
			row["default"] = idle
		} else {
			row["default"] = s.Default
		}
		for _, c := range s.Choices {
			v := c.Value
			if s.Type == "action" {
				v += "-@now@"
			}
			values, titles = append(values, v), append(titles, c.Title)
		}
		row["cell"], row["detail"], row["validValues"], row["validTitles"] = "PSLinkListCell", "PSListItemsController", values, titles
	}
	return row
}

// replaceIfChanged writes a file where it differs, as `fwprep settings` runs before every boot.
func replaceIfChanged(path string, b []byte) error {
	if old, err := os.ReadFile(path); err == nil && bytes.Equal(old, b) {
		return nil
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	return writeFileAtomic(path, b)
}

// keepOriginal moves nothing: it copies the firmware's file to PATH.orig, once.
func keepOriginal(path string) error {
	if _, err := os.Lstat(path + ".orig"); err == nil {
		return nil
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	return writeFileAtomic(path+".orig", b)
}

func installSettings(root string, f *settingsFile) error {
	strs, list := filepath.Join(root, settingsStrings), filepath.Join(root, settingsList)
	// All that is read is read first: a firmware laid out otherwise is left as it is.
	named, err := nameSettingsRow(strs, f.Title)
	if err != nil {
		return err
	}
	page, err := f.page()
	if err != nil {
		return err
	}
	if _, err := managedSettings(root); err != nil {
		return err
	}
	if err := keepOriginal(list); err != nil {
		return err
	}
	if err := replaceIfChanged(filepath.Join(root, settingsTable), f.table()); err != nil {
		return err
	}
	if err := replaceIfChanged(filepath.Join(root, settingsPage), page); err != nil {
		return err
	}
	if named != nil {
		if err := keepOriginal(strs); err != nil {
			return err
		}
		if err := writeFileAtomic(strs, named); err != nil {
			return err
		}
	}
	return showSettingsRow(root, true)
}

// nameSettingsRow gives the row our title in every language of Settings' strings: the file's new
// bytes, or nil where it has the title already.
func nameSettingsRow(path, title string) ([]byte, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	doc := map[string]any{}
	if _, err := plist.Unmarshal(b, &doc); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	found, changed := false, false
	for _, v := range doc {
		if lang, ok := v.(map[string]any); ok {
			if old, ok := lang[settingsRowTitle]; ok {
				found = true
				if old != title {
					lang[settingsRowTitle], changed = title, true
				}
			}
		}
	}
	if !found {
		return nil, fmt.Errorf("%s has no %q", path, settingsRowTitle)
	}
	if !changed {
		return nil, nil
	}
	return plist.Marshal(doc, plist.BinaryFormat)
}

// managedSettings reads the managed preferences of Settings, empty without a file. One that is no
// dictionary is an error, not an empty one: written anew it would lose what is in it.
func managedSettings(root string) (map[string]any, error) {
	path := filepath.Join(root, settingsManaged)
	doc := map[string]any{}
	b, err := os.ReadFile(path)
	if errors.Is(err, fs.ErrNotExist) {
		return doc, nil
	} else if err != nil {
		return nil, err
	}
	if _, err := plist.Unmarshal(b, &doc); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	if doc == nil {
		return nil, fmt.Errorf("%s: not a dictionary", path)
	}
	return doc, nil
}

// showSettingsRow sets the key the row waits for, or takes it out. Other keys of the file stay.
func showSettingsRow(root string, show bool) error {
	path := filepath.Join(root, settingsManaged)
	doc, err := managedSettings(root)
	if err != nil {
		return err
	}
	if was, _ := doc[settingsRowKey].(bool); was == show {
		return nil
	}
	if show {
		doc[settingsRowKey] = true
	} else {
		delete(doc, settingsRowKey)
	}
	if len(doc) == 0 {
		return os.Remove(path)
	}
	b, err := plist.Marshal(doc, plist.BinaryFormat)
	if err != nil {
		return err
	}
	return replaceIfChanged(path, b)
}

// removeSettings takes the section out: the firmware's files are back, and without the table
// ikernel starts with no settings. What was chosen stays, for the next time.
func removeSettings(root string) error {
	errs := []error{showSettingsRow(root, false)}
	for _, p := range []string{settingsTable, settingsPage} {
		if err := os.Remove(filepath.Join(root, p)); !errors.Is(err, fs.ErrNotExist) {
			errs = append(errs, err)
		}
	}
	for _, p := range []string{settingsStrings, settingsList} {
		if err := os.Rename(filepath.Join(root, p+".orig"), filepath.Join(root, p)); !errors.Is(err, fs.ErrNotExist) {
			errs = append(errs, err)
		}
	}
	return errors.Join(errs...)
}

func settingsCmd(args []string) error {
	fl := flag.NewFlagSet("settings", flag.ExitOnError)
	root := fl.String("root", "", "the root")
	platform := fl.String("platform", "android", "what iDroid runs on: settings name the platforms they are for")
	off := fl.Bool("off", false, "take the section out")
	var added []string
	fl.Func("add", "a settings file laid over iDroid's own (may be given again)", func(s string) error {
		added = append(added, s)
		return nil
	})
	fl.Parse(args)
	if *root == "" || fl.NArg() != 0 {
		usage()
	}
	if isWatch(*root) || isMac(*root) { // their Settings are other programs
		return nil
	}
	if *off {
		return removeSettings(*root)
	}
	f, err := parseSettings(ownSettings)
	if err != nil {
		return err
	}
	for _, path := range added {
		b, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		o, err := parseSettings(b)
		if err != nil {
			return fmt.Errorf("%s: %w", path, err)
		}
		f.add(o)
	}
	if err := f.forPlatform(*platform); err != nil {
		return err
	}
	return installSettings(*root, f)
}
