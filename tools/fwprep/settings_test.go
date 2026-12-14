// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/blacktop/go-plist"
)

func mustParse(t *testing.T, s string) *settingsFile {
	t.Helper()
	f, err := parseSettings([]byte(s))
	if err != nil {
		t.Fatal(err)
	}
	return f
}

// iDroid's own file is in order on every platform.
func TestOwnSettings(t *testing.T) {
	for _, platform := range []string{"android", "linux", "shell"} {
		f, err := parseSettings(ownSettings)
		if err != nil {
			t.Fatal(err)
		}
		if err := f.forPlatform(platform); err != nil {
			t.Fatal(err)
		}
		// scripts/boot.sh starts iOS once: there an end would be the end.
		if (f.find("Restart") != nil) != (platform != "shell") {
			t.Error(platform, "and Restart iOS")
		}
		if (f.find("FrameHints") != nil) != (platform == "android") {
			t.Error("FrameHints is Android's")
		}
		page, err := f.page()
		if err != nil {
			t.Fatal(err)
		}
		if n := bytes.Count(page, []byte("@note@")); n != 1 {
			t.Errorf("%s: ikernel's word on the choices is there %d times", platform, n)
		}
	}
}

func TestSettingsMistakes(t *testing.T) {
	for what, s := range map[string]string{
		"a mistyped field":     `{"groups":[{"title":"A","settings":[{"key":"Ab","title":"A","type":"switch","defualt":"on"}]}]}`,
		"a second value":       `{"groups":[]}{}`,
		"no default":           `{"groups":[{"title":"A","settings":[{"key":"Ab","title":"A","type":"switch"}]}]}`,
		"a lower-case key":     `{"groups":[{"title":"A","settings":[{"key":"ab","title":"A","type":"switch","default":"on"}]}]}`,
		"an unknown type":      `{"groups":[{"title":"A","settings":[{"key":"Ab","title":"A","type":"slider","default":"on"}]}]}`,
		"a default of no list": `{"groups":[{"title":"A","settings":[{"key":"Ab","title":"A","type":"list","default":"c","choices":[{"value":"a","title":"A"}]}]}]}`,
		"a choice twice":       `{"groups":[{"title":"A","settings":[{"key":"Ab","title":"A","type":"list","default":"a","choices":[{"value":"a","title":"A"},{"value":"a","title":"B"}]}]}]}`,
		"a tab":                `{"groups":[{"title":"A","settings":[{"key":"Ab","title":"A\tB","type":"switch","default":"on"}]}]}`,
		"a line in an option":  `{"groups":[{"title":"A","settings":[{"key":"Ab","title":"A","type":"switch","default":"on","options":{"on":{"ikernel":["a\nb"]}}}]}]}`,
		"options of no value":  `{"groups":[{"title":"A","settings":[{"key":"Ab","title":"A","type":"switch","default":"on","options":{"yes":{"ikernel":["a"]}}}]}]}`,
		"unknown information":  `{"groups":[{"title":"A","settings":[{"title":"A","type":"info","info":"serial"}]}]}`,
		"a key twice":          `{"groups":[{"title":"A","settings":[{"key":"Ab","title":"A","type":"switch","default":"on"},{"key":"Ab","title":"A","type":"switch","default":"on"}]}]}`,
		"an unknown applies":   `{"groups":[{"title":"A","settings":[{"key":"Ab","title":"A","type":"switch","default":"on","applies":"soon"}]}]}`,
		"an action with a -":   `{"groups":[{"title":"A","settings":[{"key":"Ab","title":"A","type":"action","choices":[{"value":"re-start","title":"A"}]}]}]}`,
	} {
		f, err := parseSettings([]byte(s))
		if err == nil {
			err = f.forPlatform("android")
		}
		if err == nil {
			t.Error("accepted:", what)
		}
	}
}

const baseSettings = `{"title":"iDroid","groups":[
 {"title":"One","settings":[
  {"key":"Sw","title":"Switch","type":"switch","default":"off","applies":"ios","text":"Why.","options":{"on":{"ikernel":["--a","b c"],"gpu-host":["--x"]}}},
  {"key":"Gone","title":"Gone","type":"switch","default":"off"}]},
 {"title":"Last","settings":[
  {"key":"Li","title":"List","type":"list","default":"a","choices":[{"value":"a","title":"A"},{"value":"b","title":"B"}]},
  {"key":"Tx","title":"Text","type":"text","options":{"*":{"ikernel":["--name=%"]}}},
  {"key":"Re","title":"Restart","type":"action","choices":[{"value":"restart","title":"Now"}]},
  {"title":"Linux","type":"info","info":"linux"}]}]}`

const addedSettings = `{"groups":[
 {"title":"New","before":"Last","settings":[{"key":"Ne","title":"New","type":"switch","default":"on","platforms":["linux"]}]},
 {"title":"One","settings":[{"key":"Sw","default":"on"},{"key":"Gone","hide":true},{"key":"Ad","title":"Added","type":"switch","default":"off"}]}]}`

func TestSettingsTable(t *testing.T) {
	f := mustParse(t, baseSettings)
	f.add(mustParse(t, addedSettings))
	if err := f.forPlatform("linux"); err != nil {
		t.Fatal(err)
	}
	want := strings.Join([]string{
		"setting\tSw\tswitch\ton\toff\ton",
		"option\tSw\ton\tgpu-host\t--x",
		"option\tSw\ton\tikernel\t--a",
		"option\tSw\ton\tikernel\tb c",
		"setting\tAd\tswitch\toff\toff\ton",
		"setting\tNe\tswitch\ton\toff\ton",
		"setting\tLi\tlist\ta\ta\tb",
		"setting\tTx\ttext\t",
		"option\tTx\t*\tikernel\t--name=%",
		"setting\tRe\taction\t\trestart",
		""}, "\n")
	if got := string(f.table()); got != want {
		t.Errorf("table:\n%s\nwant:\n%s", got, want)
	}
}

func TestSettingsPage(t *testing.T) {
	f := mustParse(t, baseSettings)
	if err := f.forPlatform("android"); err != nil {
		t.Fatal(err)
	}
	b, err := f.page()
	if err != nil {
		t.Fatal(err)
	}
	page := map[string]any{}
	if _, err := plist.Unmarshal(b, &page); err != nil {
		t.Fatal(err)
	}
	var cells []string
	var items []map[string]any
	rows := map[string]map[string]any{}
	for _, x := range page["items"].([]any) {
		i := x.(map[string]any)
		items = append(items, i)
		cells = append(cells, strings.TrimPrefix(i["cell"].(string), "PS"))
		if k, ok := i["key"].(string); ok {
			rows[k] = i
		}
	}
	// A group ends at the row it explains.
	want := "GroupCell SwitchCell GroupCell SwitchCell GroupCell LinkListCell EditTextCell GroupCell LinkListCell GroupCell TitleValueCell"
	if got := strings.Join(cells, " "); page["title"] != "iDroid" || got != want {
		t.Errorf("%s: %s\nwant %s", page["title"], got, want)
	}
	if g := items[0]; g["label"] != "One" || g["footerText"] != "Why. Takes effect after iOS restarts." {
		t.Errorf("group %v", g)
	}
	if s := rows["Sw"]; s["default"] != false || s["defaults"] != settingsDomain || s["PostNotification"] != settingsNotice {
		t.Errorf("switch %v", s)
	}
	if v := rows["Re"]["validValues"].([]any); v[0] != "@idle.Re@" || v[1] != "restart-@now@" {
		t.Errorf("action %v", v)
	}
	if rows["linux"]["default"] != "@linux@" {
		t.Errorf("information %v", rows["linux"])
	}
}

// fakeSettingsRoot has the two files of iOS's Settings that the section needs.
func fakeSettingsRoot(t *testing.T) string {
	root := t.TempDir()
	for _, p := range []string{settingsStrings, settingsList, settingsManaged} {
		if err := os.MkdirAll(filepath.Dir(filepath.Join(root, p)), 0o755); err != nil {
			t.Fatal(err)
		}
	}
	if err := writePlist(filepath.Join(root, settingsStrings), map[string]any{
		"LocProvenance": map[string]any{"en": 3},
		"en":            map[string]any{settingsRowTitle: settingsRowTitle, "Wi-Fi": "Wi-Fi"},
		"de":            map[string]any{settingsRowTitle: "Etwas", "Wi-Fi": "WLAN"}}); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(filepath.Join(root, settingsList), map[string]any{"title": "Theirs"}); err != nil {
		t.Fatal(err)
	}
	return root
}

func TestSettingsCommand(t *testing.T) {
	root := fakeSettingsRoot(t)
	strs, list, managed := filepath.Join(root, settingsStrings), filepath.Join(root, settingsList), filepath.Join(root, settingsManaged)
	if err := writePlist(managed, map[string]any{"Other": "kept"}); err != nil {
		t.Fatal(err)
	}
	theirStrings, _ := os.ReadFile(strs)
	theirList, _ := os.ReadFile(list)
	added := filepath.Join(t.TempDir(), "more.json")
	if err := os.WriteFile(added, []byte(`{"groups":[{"title":"Mine","settings":[{"key":"Mine","title":"Mine","type":"switch","default":"on"}]}]}`), 0o644); err != nil {
		t.Fatal(err)
	}
	for range 2 { // the second time finds its own work
		if err := settingsCmd([]string{"-root", root, "-add", added}); err != nil {
			t.Fatal(err)
		}
	}
	doc := readDict(t, strs)
	for _, lang := range []string{"en", "de"} {
		if l := doc[lang].(map[string]any); l[settingsRowTitle] != "iDroid" || l["Wi-Fi"] == nil {
			t.Errorf("%s: %v", lang, l)
		}
	}
	if m := readDict(t, managed); m[settingsRowKey] != true || m["Other"] != "kept" {
		t.Errorf("managed %v", m)
	}
	if table, err := os.ReadFile(filepath.Join(root, settingsTable)); err != nil || !bytes.Contains(table, []byte("setting\tMine\tswitch\ton")) {
		t.Errorf("table %q %v", table, err)
	}
	if page, err := os.ReadFile(filepath.Join(root, settingsPage)); err != nil || !bytes.Contains(page, []byte("@now@")) {
		t.Errorf("page: %v", err)
	}
	// ikernel writes the page itself.
	if err := os.WriteFile(list, []byte("ours"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := settingsCmd([]string{"-root", root, "-off"}); err != nil {
		t.Fatal(err)
	}
	if b, _ := os.ReadFile(strs); !bytes.Equal(b, theirStrings) {
		t.Error("the strings are not the firmware's again")
	}
	if b, _ := os.ReadFile(list); !bytes.Equal(b, theirList) {
		t.Error("the list is not the firmware's again")
	}
	if m := readDict(t, managed); m[settingsRowKey] != nil || m["Other"] != "kept" {
		t.Errorf("managed %v", m)
	}
	if _, err := os.Stat(filepath.Join(root, settingsTable)); !os.IsNotExist(err) {
		t.Error("the table is still there")
	}
	if err := settingsCmd([]string{"-root", root, "-off"}); err != nil {
		t.Error("off twice:", err)
	}
}

// Managed preferences that are no dictionary are left as they are, and so is the rest.
func TestSettingsManagedUnreadable(t *testing.T) {
	for what, bad := range map[string][]byte{
		"no property list": []byte("not a list"),
		"no dictionary":    []byte(`<?xml version="1.0"?><plist version="1.0"><array><string>a</string></array></plist>`),
	} {
		root := fakeSettingsRoot(t)
		managed := filepath.Join(root, settingsManaged)
		if err := os.MkdirAll(filepath.Dir(managed), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(managed, bad, 0o644); err != nil {
			t.Fatal(err)
		}
		if err := settingsCmd([]string{"-root", root}); err == nil {
			t.Error(what, "and no word of it")
		}
		if b, _ := os.ReadFile(managed); !bytes.Equal(b, bad) {
			t.Errorf("%s: now %q", what, b)
		}
		for _, p := range []string{settingsTable, settingsStrings + ".orig", settingsList + ".orig"} {
			if _, err := os.Stat(filepath.Join(root, p)); !os.IsNotExist(err) {
				t.Error(what, p, "was made")
			}
		}
	}
}

// A firmware whose Settings has no such row is left as it is.
func TestSettingsOtherFirmware(t *testing.T) {
	root := fakeSettingsRoot(t)
	if err := writePlist(filepath.Join(root, settingsStrings), map[string]any{"en": map[string]any{"Wi-Fi": "Wi-Fi"}}); err != nil {
		t.Fatal(err)
	}
	if err := settingsCmd([]string{"-root", root}); err == nil {
		t.Fatal("no row, and no word of it")
	}
	for _, p := range []string{settingsTable, settingsPage, settingsManaged, settingsList + ".orig"} {
		if _, err := os.Stat(filepath.Join(root, p)); !os.IsNotExist(err) {
			t.Error(p, "was made")
		}
	}
}
