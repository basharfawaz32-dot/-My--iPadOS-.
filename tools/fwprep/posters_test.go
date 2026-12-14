// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"database/sql"
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"testing"
)

// The posters of a store a boot before the prune made: MercuryPoster's Lock Screen poster, the
// one the user chose, and two StandBy posters.
const (
	lockPoster  = "4BB1DA0A-06D5-4EC9-9C63-DD9B5B4F40E4"
	clockPoster = "201971D3-375A-45A0-813E-EC69F0AC7D01"
	photoPoster = "F3890716-5943-4A75-83AE-915C32660B4A"
)

// makePosterStore makes a data store schema in dir as PosterBoard files it: the database's
// tables (as PosterBoard declares them, but their conflict clauses), each poster's rows, and its
// directory under Extensions, with the store's other files beside them.
func makePosterStore(t *testing.T, dir string) {
	t.Helper()
	files := []string{
		"Extensions/com.apple.MercuryPoster/configurations/" + lockPoster + "/contents",
		"Extensions/com.apple.MercuryPoster/ProviderInfo.plist",
		"Extensions/com.apple.ClockPoster.ClockPosterExtension/configurations/" + clockPoster + "/contents",
		"Extensions/com.apple.ClockPoster.ClockPosterExtension/ProviderInfo.plist",
		"Extensions/com.apple.PhotosUIPrivate.PhotosAmbientPosterProvider/configurations/" + photoPoster + "/contents",
		"GalleryCache/PRPosterRoleLockScreen/gallery",
		"PRPosterRoleLockScreen-switcher-index.json",
	}
	for _, f := range files {
		f = filepath.Join(dir, f)
		if err := os.MkdirAll(filepath.Dir(f), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(f, []byte("x"), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	db, err := sql.Open("sqlite3", filepath.Join(dir, posterDatabase))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	for _, statement := range []string{
		"PRAGMA journal_mode=WAL",
		`CREATE TABLE "poster" ("posterId" INTEGER PRIMARY KEY AUTOINCREMENT, "UUID" TEXT UNIQUE, "providerId" TEXT NOT NULL)`,
		`CREATE TABLE "posterRoles" ("roleIdentifier" TEXT PRIMARY KEY NOT NULL, "displayName" NOT NULL UNIQUE)`,
		`CREATE TABLE "posterRoleMembership" ("posterUUID" TEXT NOT NULL, "roleId" TEXT NOT NULL, "roleSortKey" INTEGER NOT NULL,
			CONSTRAINT posters FOREIGN KEY (posterUUID) REFERENCES poster(UUID) ON DELETE CASCADE,
			CONSTRAINT roles FOREIGN KEY (roleId) REFERENCES posterRoles(roleIdentifier) ON DELETE CASCADE)`,
		`CREATE TABLE "posterMetadata" ("key" TEXT NOT NULL UNIQUE PRIMARY KEY, "value" TEXT NOT NULL)`,
		`CREATE TABLE "posterAttributes" ("posterUUID" TEXT NOT NULL, "roleId" TEXT NOT NULL, "attributeIdentifier" TEXT NOT NULL,
			"attributePayload" TEXT NOT NULL,
			CONSTRAINT posters FOREIGN KEY (posterUUID) REFERENCES poster(UUID) ON DELETE CASCADE,
			CONSTRAINT roles FOREIGN KEY (roleId) REFERENCES posterRoles(roleIdentifier) ON DELETE CASCADE,
			UNIQUE (posterUUID, roleID, attributeIdentifier))`,
		`INSERT INTO posterRoles VALUES ('PRPosterRoleLockScreen', 'Lock Screen'), ('PRPosterRoleAmbient', 'PRPosterRoleAmbient')`,
		`INSERT INTO posterMetadata VALUES ('version', '2'), ('deviceClass', '0')`,
		`INSERT INTO poster (UUID, providerId) VALUES ('` + lockPoster + `', 'com.apple.MercuryPoster'),
			('` + clockPoster + `', 'com.apple.ClockPoster.ClockPosterExtension'),
			('` + photoPoster + `', 'com.apple.PhotosUIPrivate.PhotosAmbientPosterProvider')`,
		`INSERT INTO posterRoleMembership VALUES ('` + lockPoster + `', 'PRPosterRoleLockScreen', 1),
			('` + clockPoster + `', 'PRPosterRoleAmbient', 1), ('` + photoPoster + `', 'PRPosterRoleAmbient', 2)`,
		`INSERT INTO posterAttributes VALUES ('` + lockPoster + `', 'PRPosterRoleLockScreen', 'SELECTED', '1'),
			('` + lockPoster + `', 'PRPosterRoleLockScreen', 'PRPosterRoleAttributeTypeUsageMetadata', '{}'),
			('` + clockPoster + `', 'PRPosterRoleAmbient', 'SELECTED', '1'),
			('` + photoPoster + `', 'PRPosterRoleAmbient', 'PRPosterRoleAttributeTypeAmbientConfiguration', '{}')`,
	} {
		if _, err := db.Exec(statement); err != nil {
			t.Fatalf("%s: %v", statement, err)
		}
	}
}

// posterRows gives each table's rows in dir's database, one string a row.
func posterRows(t *testing.T, dir string) map[string][]string {
	t.Helper()
	db, err := sql.Open("sqlite3", filepath.Join(dir, posterDatabase))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	got := map[string][]string{}
	for table, query := range map[string]string{
		"poster":               "SELECT UUID || ' ' || providerId FROM poster",
		"posterRoles":          "SELECT roleIdentifier FROM posterRoles",
		"posterRoleMembership": "SELECT posterUUID || ' ' || roleId FROM posterRoleMembership",
		"posterAttributes":     "SELECT posterUUID || ' ' || attributeIdentifier FROM posterAttributes",
		"posterMetadata":       "SELECT key FROM posterMetadata",
	} {
		rows, err := db.Query(query)
		if err != nil {
			t.Fatalf("%s: %v", query, err)
		}
		for rows.Next() {
			var row string
			if err := rows.Scan(&row); err != nil {
				t.Fatal(err)
			}
			got[table] = append(got[table], row)
		}
		rows.Close()
		sort.Strings(got[table])
	}
	return got
}

func exists(path string) bool {
	_, err := os.Lstat(path)
	return err == nil
}

// A store a boot before the prune made loses its StandBy posters alone: the Lock Screen poster the
// user chose keeps its rows, its files and the store's other files, and a second run, finding no
// StandBy provider, changes nothing.
func TestCleanAmbientPosterStores(t *testing.T) {
	root := t.TempDir()
	appSupport := filepath.Join(root, "private/var/mobile/Library/Application Support")
	posterKit := filepath.Join(appSupport, "com.apple.PosterKit")
	for _, f := range []string{"temp/com.apple.ClockPoster.ClockPosterExtension_1/staged", "trash/com.apple.MercuryPoster_2/staged"} {
		f = filepath.Join(posterKit, f)
		if err := os.MkdirAll(filepath.Dir(f), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(f, []byte("x"), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	schema := filepath.Join(appSupport, "PRBPosterExtensionDataStore/61")
	makePosterStore(t, schema)

	for run := 1; run <= 2; run++ {
		if err := cleanAmbientPosterStores(root); err != nil {
			t.Fatalf("run %d: %v", run, err)
		}
		for _, gone := range []string{
			filepath.Join(posterKit, "temp"),
			filepath.Join(posterKit, "trash"),
			filepath.Join(schema, "Extensions/com.apple.ClockPoster.ClockPosterExtension"),
			filepath.Join(schema, "Extensions/com.apple.PhotosUIPrivate.PhotosAmbientPosterProvider"),
		} {
			if exists(gone) {
				t.Errorf("run %d: %s kept", run, gone)
			}
		}
		for _, kept := range []string{
			"Extensions/com.apple.MercuryPoster/configurations/" + lockPoster + "/contents",
			"Extensions/com.apple.MercuryPoster/ProviderInfo.plist",
			"GalleryCache/PRPosterRoleLockScreen/gallery",
			"PRPosterRoleLockScreen-switcher-index.json",
		} {
			if !exists(filepath.Join(schema, kept)) {
				t.Errorf("run %d: the chosen poster's %s removed", run, kept)
			}
		}
		want := map[string][]string{
			"poster":               {lockPoster + " com.apple.MercuryPoster"},
			"posterRoles":          {"PRPosterRoleAmbient", "PRPosterRoleLockScreen"},
			"posterRoleMembership": {lockPoster + " PRPosterRoleLockScreen"},
			"posterAttributes":     {lockPoster + " PRPosterRoleAttributeTypeUsageMetadata", lockPoster + " SELECTED"},
			"posterMetadata":       {"deviceClass", "version"},
		}
		if got := posterRows(t, schema); !reflect.DeepEqual(got, want) {
			t.Errorf("run %d: rows\n got %v\nwant %v", run, got, want)
		}
	}
}

// A schema whose database is not the one this knows keeps everything, its StandBy providers'
// directories too, and the job goes on; a schema without a database loses those directories.
func TestCleanAmbientPosterStoresLeavesUnknownDatabases(t *testing.T) {
	root := t.TempDir()
	store := filepath.Join(root, "private/var/mobile/Library/Application Support/PRBPosterExtensionDataStore")
	clock := "Extensions/com.apple.ClockPoster.ClockPosterExtension/configurations/" + clockPoster + "/contents"
	for _, f := range []string{"60/" + posterDatabase, "60/" + clock, "61/" + clock} {
		f = filepath.Join(store, f)
		if err := os.MkdirAll(filepath.Dir(f), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(f, []byte("not a database"), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	if err := cleanAmbientPosterStores(root); err != nil {
		t.Fatal(err)
	}
	if raw, err := os.ReadFile(filepath.Join(store, "60", posterDatabase)); err != nil || string(raw) != "not a database" {
		t.Errorf("the unknown database changed: %q, %v", raw, err)
	}
	if !exists(filepath.Join(store, "60", clock)) {
		t.Error("a schema whose database could not be changed lost its StandBy poster's directory")
	}
	if exists(filepath.Join(store, "61/Extensions/com.apple.ClockPoster.ClockPosterExtension")) {
		t.Error("a schema without a database kept its StandBy provider's directory")
	}
}
