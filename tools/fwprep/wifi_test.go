// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"os"
	"path/filepath"
	"reflect"
	"testing"

	"github.com/blacktop/go-plist"
)

func TestSyncWifiServiceMissingFile(t *testing.T) {
	if err := syncWifiService(t.TempDir(), true); err != nil {
		t.Fatalf("missing preferences.plist should be a no-op: %v", err)
	}
}

func TestSyncWifiServiceAddIdempotentAndRemove(t *testing.T) {
	root := t.TempDir()
	path := filepath.Join(root, scPrefsRelPath)
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	const existingID = "18F9EAB2-7470-4BC1-9C82-A6EB47982190"
	const setID = "F9010AE2-1709-456F-BAF5-E721C802085C"
	initial := map[string]any{
		"CurrentSet": "/Sets/" + setID,
		"NetworkServices": map[string]any{
			existingID: map[string]any{
				"IPv4": map[string]any{"ConfigMethod": "DHCP"},
				"Interface": map[string]any{
					"DeviceName":      "en0",
					"Hardware":        "AirPort",
					"Type":            "Ethernet",
					"UserDefinedName": "Wi-Fi",
				},
				"UserDefinedName": "Wi-Fi",
			},
		},
		"Sets": map[string]any{
			setID: map[string]any{
				"Network": map[string]any{
					"Global": map[string]any{
						"IPv4": map[string]any{
							"ServiceOrder": []any{existingID},
						},
					},
					"Service": map[string]any{
						existingID: map[string]any{"__LINK__": "/NetworkServices/" + existingID},
					},
				},
			},
		},
	}
	if err := writePlist(path, initial); err != nil {
		t.Fatal(err)
	}

	if err := syncWifiService(root, true); err != nil {
		t.Fatalf("enable failed: %v", err)
	}
	readDoc := func() map[string]any {
		raw, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		doc := map[string]any{}
		if _, err := plist.Unmarshal(raw, &doc); err != nil {
			t.Fatal(err)
		}
		return doc
	}
	doc := readDoc()
	services := doc["NetworkServices"].(map[string]any)
	svc, ok := services[wifiServiceID].(map[string]any)
	if !ok {
		t.Fatalf("missing NetworkServices/%s", wifiServiceID)
	}
	iface := svc["Interface"].(map[string]any)
	if iface["DeviceName"] != "en0" || iface["Hardware"] != "AirPort" || iface["Type"] != "Ethernet" {
		t.Fatalf("unexpected Interface: %#v", iface)
	}
	netMap := doc["Sets"].(map[string]any)[setID].(map[string]any)["Network"].(map[string]any)
	link := netMap["Service"].(map[string]any)[wifiServiceID].(map[string]any)
	if link["__LINK__"] != "/NetworkServices/"+wifiServiceID {
		t.Fatalf("unexpected link: %#v", link)
	}
	order := netMap["Global"].(map[string]any)["IPv4"].(map[string]any)["ServiceOrder"].([]any)
	wantOrder := []any{wifiServiceID, existingID}
	if !reflect.DeepEqual(order, wantOrder) {
		t.Fatalf("ServiceOrder = %#v, want %#v", order, wantOrder)
	}

	// Second call is a no-op.
	st1, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := syncWifiService(root, true); err != nil {
		t.Fatalf("second enable failed: %v", err)
	}
	st2, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if !st1.ModTime().Equal(st2.ModTime()) {
		t.Fatalf("expected idempotent no-op without rewrite")
	}

	// Removal restores the original service set and order.
	if err := syncWifiService(root, false); err != nil {
		t.Fatalf("remove failed: %v", err)
	}
	doc = readDoc()
	if _, exists := doc["NetworkServices"].(map[string]any)[wifiServiceID]; exists {
		t.Fatalf("NetworkServices/%s not removed", wifiServiceID)
	}
	netMap = doc["Sets"].(map[string]any)[setID].(map[string]any)["Network"].(map[string]any)
	if _, exists := netMap["Service"].(map[string]any)[wifiServiceID]; exists {
		t.Fatalf("Service/%s not removed", wifiServiceID)
	}
	order = netMap["Global"].(map[string]any)["IPv4"].(map[string]any)["ServiceOrder"].([]any)
	if !reflect.DeepEqual(order, []any{existingID}) {
		t.Fatalf("ServiceOrder after remove = %#v, want [%s]", order, existingID)
	}
}
