// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"database/sql"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	_ "github.com/mattn/go-sqlite3"
)

// The StandBy-only (PRPosterRoleAmbient) poster providers whose extensions
// launchdDisabledAppExtensions prunes, by the bundle identifiers PosterBoard files their posters
// under: PRBPosterExtensionDataStore/<schema>/Extensions/<id>, and the poster table's providerId
// in the schema's PBFPosterExtensionDataStoreSQLiteDatabase.sqlite3 (measured on a Data volume
// iOS 27.2.1 (24B156) booted before the prune: these three, each with its StandBy posters, beside
// MercuryPoster's Lock Screen one).
var ambientPosterProviders = []string{
	"com.apple.ClockPoster.ClockPosterExtension",
	"com.apple.PhotosUIPrivate.PhotosAmbientPosterProvider",
	"com.apple.ambient.AmbientUI.InfographPoster",
}

// The data store's SQLite database in each schema's directory.
const posterDatabase = "PBFPosterExtensionDataStoreSQLiteDatabase.sqlite3"

// cleanAmbientPosterStores takes out of a Data volume what PosterBoard keeps of the StandBy-only
// posters a boot before the prune made: PosterKit's staging and trash directories, which the
// providers' refresh crash loops filled, and, in each schema of PRBPosterExtensionDataStore that
// still files one of ambientPosterProviders, those providers' posters alone: their rows in the
// schema's database (the poster, its role memberships and its attributes) and their directories.
// Every other poster stays as it is, the Lock Screen and Home Screen wallpapers the user chose
// among them, with their rows, their files and the store's other files. A schema that files none
// of them is not opened, so this changes nothing once they are gone.
//
// Only an error removing PosterKit's directories is returned. A schema whose database cannot be
// changed so (its tables are not the ones this knows) is left whole, providers' directories and
// all, with a warning, rather than holding up the job and the boot behind it.
func cleanAmbientPosterStores(root string) error {
	appSupport := filepath.Join(root, "private/var/mobile/Library/Application Support")
	posterKit := filepath.Join(appSupport, "com.apple.PosterKit")
	for _, sub := range []string{"temp", "trash"} {
		if err := os.RemoveAll(filepath.Join(posterKit, sub)); err != nil {
			return err
		}
	}
	store := filepath.Join(appSupport, "PRBPosterExtensionDataStore")
	schemas, err := os.ReadDir(store)
	if err != nil {
		if !os.IsNotExist(err) {
			fmt.Fprintf(os.Stderr, "fwprep: %s: %v; StandBy posters left\n", store, err)
		}
		return nil
	}
	for _, schema := range schemas {
		if !schema.IsDir() {
			continue
		}
		dir := filepath.Join(store, schema.Name())
		if err := removeAmbientPosters(dir); err != nil {
			fmt.Fprintf(os.Stderr, "fwprep: %s: %v; StandBy posters left\n", dir, err)
		}
	}
	return nil
}

// removeAmbientPosters takes ambientPosterProviders' posters out of the data store schema in dir:
// their rows first, in one transaction, then their directories, so a run cut short between the
// two finds the directories and does it again.
func removeAmbientPosters(dir string) error {
	var filed []string
	for _, id := range ambientPosterProviders {
		if _, err := os.Lstat(filepath.Join(dir, "Extensions", id)); err == nil {
			filed = append(filed, id)
		}
	}
	if len(filed) == 0 {
		return nil
	}
	database := filepath.Join(dir, posterDatabase)
	if _, err := os.Stat(database); err == nil {
		if err := deleteAmbientPosterRows(database); err != nil {
			return err
		}
	} else if !os.IsNotExist(err) {
		return err
	}
	for _, id := range filed {
		if err := os.RemoveAll(filepath.Join(dir, "Extensions", id)); err != nil {
			return err
		}
	}
	return nil
}

// deleteAmbientPosterRows deletes ambientPosterProviders' posters from the data store database at
// path: each poster's attributes and role memberships, then the poster.
func deleteAmbientPosterRows(path string) error {
	db, err := sql.Open("sqlite3", path)
	if err != nil {
		return err
	}
	defer db.Close()
	tx, err := db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	providers := strings.TrimSuffix(strings.Repeat("?,", len(ambientPosterProviders)), ",")
	posters := "SELECT UUID FROM poster WHERE providerId IN (" + providers + ")"
	args := make([]any, len(ambientPosterProviders))
	for i, id := range ambientPosterProviders {
		args[i] = id
	}
	for _, statement := range []string{
		"DELETE FROM posterAttributes WHERE posterUUID IN (" + posters + ")",
		"DELETE FROM posterRoleMembership WHERE posterUUID IN (" + posters + ")",
		"DELETE FROM poster WHERE providerId IN (" + providers + ")",
	} {
		if _, err := tx.Exec(statement, args...); err != nil {
			return err
		}
	}
	return tx.Commit()
}
