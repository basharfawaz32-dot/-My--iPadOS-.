// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of path::resolve (built for Android, run on the device): "." and ".." are
// looked up inside a directory, as XNU's namei does, so a path prefix that is a file is
// ENOTDIR and one that is not there ENOENT; symbolic links are resolved before them.
//   scripts/test-host.sh
#include <atomic>
#include <cerrno>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>
#include <vector>

#include "../../kernel/darwin.h"
#include "../../kernel/path.h"

namespace idroid {
uint32_t g_log_mask = 0;
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc(10, stderr);
}
[[noreturn]] void fatal(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  abort();
}
}  // namespace idroid

using namespace idroid;

static int failures;

// Resolves path; it has to fail with want (0: succeed), into host_want when given.
static void expect(const char* path, int want, const char* host_want = nullptr, bool follow = true,
                   bool no_link_anywhere = false) {
  char host[path::kMax];
  int e = path::resolve(path, follow, host, nullptr, nullptr, no_link_anywhere);
  if (e != want) {
    fprintf(stderr, "FAIL %s: errno %d, want %d\n", path, e, want);
    ++failures;
  } else if (want == 0 && host_want && strcmp(host, host_want) != 0) {
    fprintf(stderr, "FAIL %s: host %s, want %s\n", path, host, host_want);
    ++failures;
  } else {
    printf("ok %s\n", path);
  }
}

// Linux CI normally permits link(2). Exercise the same fallback as a denied Android link
// for both iOS (NetworkCache) and macOS Safari (WebKitCache/Version 17/Records/...).
static bool cache_links(const char* base_guest, bool nested_records) {
  std::string cache = std::string(path::root()) + base_guest;
  std::string blobs = cache + "/Blobs", records = cache + "/Records";
  std::string rec_dir = nested_records ? records + "/part/Resource" : records;
  std::string hash = blobs + "/hash";
  std::string record = rec_dir + "/key-blob", other = rec_dir + "/other-blob";
  if (mkdir(cache.c_str(), 0700) || mkdir(blobs.c_str(), 0700) || mkdir(records.c_str(), 0700)) return false;
  if (nested_records && (mkdir((records + "/part").c_str(), 0700) || mkdir(rec_dir.c_str(), 0700))) return false;
  FILE* f = fopen(hash.c_str(), "w");
  if (!f) return false;
  fputs("body", f);
  fclose(f);

  char body[path::kMax];
  auto check = [&](const char* guest, unsigned links) {
    struct stat st;
    if (path::resolve(guest, true, body) || stat(body, &st)) return false;
    darwin::apply_guest_mode(st, body, -1);
    return st.st_nlink == links && st.st_size == 4;
  };
  std::string source = std::string(base_guest) + "/Blobs/hash";
  std::string rec_guest = std::string(base_guest) + (nested_records ? "/Records/part/Resource/key-blob" : "/Records/key-blob");
  bool ok = path::link_fallback(hash.c_str(), record.c_str(), EACCES) == 0 && check(source.c_str(), 2);
  if (ok) ok = path::link_fallback(body, other.c_str(), EPERM) == 0 && check(source.c_str(), 3);
  if (ok) ok = check(rec_guest.c_str(), 3);
  if (path::unlink_file(record.c_str()) || !check(source.c_str(), 2)) ok = false;
  if (path::unlink_file(other.c_str()) || !check(source.c_str(), 1)) ok = false;
  if (path::unlink_file(hash.c_str()) || access(body, F_OK) == 0 || errno != ENOENT) ok = false;
  rmdir((blobs + "/.idroid").c_str());
  rmdir(blobs.c_str());
  if (nested_records) {
    rmdir(rec_dir.c_str());
    rmdir((records + "/part").c_str());
  }
  rmdir(records.c_str());
  rmdir(cache.c_str());
  return ok;
}

int main() {
  const char* tmp = getenv("TMPDIR");
  if (!tmp || !*tmp) tmp = access("/data/local/tmp", W_OK) == 0 ? "/data/local/tmp" : "/tmp";
  char root[path::kMax], p[path::kMax], want[path::kMax];
  snprintf(root, sizeof root, "%s/pathtest.XXXXXX", tmp);
  if (!mkdtemp(root)) {
    perror("mkdtemp");
    return 2;
  }
  auto at = [&](const char* rel, char* out) { snprintf(out, path::kMax, "%s%s", root, rel); };
  at("/dir", p); mkdir(p, 0755);
  at("/dir/sub", p); mkdir(p, 0755);
  at("/dir/file", p); if (FILE* f = fopen(p, "w")) fclose(f);
  at("/other", p); mkdir(p, 0755);
  at("/link", p); symlink("dir", p);
  path::set_root(root);
  if (!cache_links("/NetworkCache", false)) {
    fprintf(stderr, "FAIL NetworkCache blob links\n");
    ++failures;
  }
  at("/WebKitCache", p); mkdir(p, 0700);
  if (!cache_links("/WebKitCache/Version 17", true)) {
    fprintf(stderr, "FAIL WebKitCache blob links\n");
    ++failures;
  }
  // Unrelated directories and cross-cache targets must keep the original link(2) error.
  std::string unrelated_src = std::string(root) + "/dir/file";
  std::string unrelated_dst = std::string(root) + "/other/key-blob";
  if (path::link_fallback(unrelated_src.c_str(), unrelated_dst.c_str(), EACCES) != EACCES) {
    fprintf(stderr, "FAIL unrelated link_fallback should return EACCES\n");
    ++failures;
  }
  std::string cross_src = std::string(root) + "/NetworkCache/Blobs/hash";
  std::string cross_dst = std::string(root) + "/WebKitCache/Records/key-blob";
  if (path::link_fallback(cross_src.c_str(), cross_dst.c_str(), EACCES) != EACCES) {
    fprintf(stderr, "FAIL cross-cache link_fallback should return EACCES\n");
    ++failures;
  }
  at("/WebKitCache", p); rmdir(p);

  // A path through directories: "." and ".." take back what they follow.
  at("/dir/file", want);
  expect("/dir/sub/../file", 0, want);
  expect("/.nofollow/dir/file", 0, want, false);
  expect("/.nofollow//dir/file", 0, want);
  expect("/.nofollow/link/file", darwin::ELOOP_, nullptr, false);
  expect("/.nofollow/link", darwin::ELOOP_);
  at("/link", want);
  expect("/.nofollow/link", 0, want, false);
  at("/.nofollow-other", want);
  expect("/.nofollow-other", 0, want);
  at("/dir", want);
  expect("/dir/../dir", 0, want);
  expect("/dir/sub/../../dir", 0, want);
  // The guest's "/" is the root and a slash: resolve keeps it as root + "/".
  snprintf(want, sizeof want, "%s/", root);
  expect("/..", 0, want);
  expect("/.", 0, want);

  // What ".." follows must be a directory, as XNU's namei checks: a file is ENOTDIR,
  // and a component that is not there is ENOENT, never skipped over.
  expect("/dir/file/..", darwin::ENOTDIR_);
  expect("/dir/file/.", darwin::ENOTDIR_);
  expect("/dir/file/.", darwin::ENOTDIR_, nullptr, false);
  expect("/missing/../dir", darwin::ENOENT_);

  // A symbolic link is resolved first: ".." is the target's.
  at("/dir/file", want);
  expect("/link/../dir/file", 0, want);

  // Relative paths start from the working directory, which is a directory too.
  if (path::chdir("/dir")) {
    fprintf(stderr, "FAIL chdir /dir\n");
    ++failures;
  } else {
    at("/dir/file", want);
    expect("sub/../file", 0, want);
    snprintf(want, sizeof want, "%s/", root);
    expect("..", 0, want);
  }

  // "/.nofollow/" (XNU CN_NOFOLLOW_ANY) forbids traversing any symlink: following calls
  // fail with ELOOP on a link anywhere (last component included), while non-following calls
  // (follow = false, e.g. lstat/unlink/rename/open(O_SYMLINK)) still address a final link
  // itself and fail with ELOOP only when a link lies in the middle.
  at("/dir/file", want);
  expect("/.nofollow/dir/file", 0, want);
  at("/dir", want);  // without the prefix a link is followed
  expect("/link", 0, want);
  expect("/.nofollow/link", darwin::ELOOP_, nullptr, true);
  at("/link", want);
  expect("/.nofollow/link", 0, want, false);
  expect("/.nofollow/link/file", darwin::ELOOP_, nullptr, false);
  expect("/.nofollow/link/../dir", darwin::ELOOP_, nullptr, true);
  at("/dir/file", want);
  expect("/.nofollow/dir/../dir/file", 0, want);
  expect("/.nofollow/missing", 0, nullptr);  // resolve does not look: the host call reports it
  // Explicit no_link_anywhere (FSOPT_NOFOLLOW_ANY): ELOOP on a link in the middle, while
  // follow = false still reaches a link at the end.
  at("/dir/file", want);
  expect("/link/file", 0, want, true, false);
  expect("/link/file", darwin::ELOOP_, nullptr, true, true);
  expect("/link/file", darwin::ELOOP_, nullptr, false, true);
  at("/link", want);
  expect("/link", 0, want, false, true);
  at("/dir/file", want);
  expect("/dir/sub/../file", 0, want, true, true);
  // The name alone is not the prefix: it is an ordinary component, which is not there.
  snprintf(want, sizeof want, "%s/.nofollow", root);
  expect("/.nofollow", 0, want);
  // With the slash after it the prefix is the whole path: the root, as XNU resolves it.
  snprintf(want, sizeof want, "%s/", root);
  expect("/.nofollow/", 0, want);

  // System path cache: writable iOS roots (g_macos_ssv == false) must never cache
  // symlinks across mutations, while sealed macOS roots cache eligible entries, reuse
  // final lstat metadata in resolve_stat, and stay race-free on slot collisions.
  {
    auto mk = [&](const char* rel) {
      at(rel, p);
      mkdir(p, 0755);
    };
    auto touch = [&](const char* rel, const char* body) {
      at(rel, p);
      if (FILE* f = fopen(p, "w")) {
        fputs(body, f);
        fclose(f);
      }
    };
    mk("/usr");
    mk("/usr/lib");
    mk("/usr/local");
    mk("/System");
    mk("/System/Library");
    mk("/System/Library/Caches");
    mk("/System/Volumes");
    mk("/System/Volumes/Data");
    touch("/usr/lib/a", "a");
    touch("/usr/lib/b", "bb");
    touch("/usr/local/a", "a");
    touch("/usr/local/b", "bb");
    at("/usr/lib/link", p);
    symlink("a", p);
    at("/usr/local/link", p);
    symlink("a", p);

    // 1. iOS (unsealed): replacing symlink must be visible immediately.
    darwin::g_macos_ssv = false;
    at("/usr/lib/a", want);
    expect("/usr/lib/link", 0, want);
    at("/usr/lib/link", p);
    unlink(p);
    symlink("b", p);
    at("/usr/lib/b", want);
    expect("/usr/lib/link", 0, want);

    // 2. macOS sealed root: verify resolve_stat returns final metadata and exclusions stay uncached.
    darwin::g_macos_ssv = true;
    struct stat rst{};
    bool have_st = false;
    char host_buf[path::kMax];
    if (path::resolve_stat("/usr/lib/b", true, host_buf, &rst, &have_st) != 0 || !have_st ||
        rst.st_size != 2) {
      fprintf(stderr, "FAIL resolve_stat metadata reuse\n");
      ++failures;
    } else {
      printf("ok resolve_stat metadata reuse\n");
    }
    // Excluded writable subtree (/usr/local) must reflect symlink replacement even when ssv=true.
    at("/usr/local/a", want);
    expect("/usr/local/link", 0, want);
    at("/usr/local/link", p);
    unlink(p);
    symlink("b", p);
    at("/usr/local/b", want);
    expect("/usr/local/link", 0, want);

    // A cached link does not take a lookup that may pass through none past it: with
    // /usr/lib/link resolved (and cached) above, "/.nofollow/" and FSOPT_NOFOLLOW_ANY
    // still answer ELOOP for it, the last component (when followed) and the middle of a path alike.
    {
      char through[path::kMax];
      // Resolved the way most callers do (no nofollow asked for), which caches the link.
      at("/usr/lib/b", want);
      if (path::resolve("/usr/lib/link", true, through) != 0 || strcmp(through, want) != 0) {
        fprintf(stderr, "FAIL /usr/lib/link before the cached-link checks\n");
        ++failures;
      }
      if (path::resolve("/.nofollow/usr/lib/link", true, through) != darwin::ELOOP_) {
        fprintf(stderr, "FAIL /.nofollow/ past a cached link\n");
        ++failures;
      }
      struct stat lst{};
      bool got = false;
      if (path::resolve_stat("/.nofollow/usr/lib/link", true, through, &lst, &got) !=
              darwin::ELOOP_ || got) {
        fprintf(stderr, "FAIL resolve_stat /.nofollow/ past a cached link\n");
        ++failures;
      }
      at("/usr/lib/link", want);
      if (path::resolve("/.nofollow/usr/lib/link", false, through) != 0 ||
          strcmp(through, want) != 0) {
        fprintf(stderr, "FAIL /.nofollow/ non-following on a cached link\n");
        ++failures;
      }
      at("/usr/lib/linkdir", p);
      symlink(".", p);
      if (path::resolve("/usr/lib/linkdir/b", true, through) != 0) {  // caches the link on the way
        fprintf(stderr, "FAIL /usr/lib/linkdir/b\n");
        ++failures;
      }
      if (path::resolve("/usr/lib/linkdir/b", true, through, nullptr, nullptr, true) !=
          darwin::ELOOP_) {
        fprintf(stderr, "FAIL no link anywhere past a cached link\n");
        ++failures;
      }
      at("/usr/lib/linkdir", p);
      unlink(p);
    }

    // 3. Concurrent lookups and replacements across colliding hash slots (TSan-safe).
    auto fnv1a_test = [](const char* s, size_t n) {
      uint64_t h = 14695981039346656037ull;
      for (size_t i = 0; i < n; ++i) {
        h ^= static_cast<uint8_t>(s[i]);
        h *= 1099511628211ull;
      }
      return h;
    };
    struct Entry {
      std::string guest;
      std::string host;
    };
    std::vector<Entry> entries;
    // Build 8 distinct /usr/lib/<name> entries hashing to the same slot so threads churn it.
    const uint64_t target_slot = fnv1a_test("/usr/lib/c0", 11) & 1023;
    for (int i = 0; entries.size() < 8 && i < 100000; ++i) {
      std::string g = "/usr/lib/c" + std::to_string(i);
      if ((fnv1a_test(g.c_str(), g.size()) & 1023) == target_slot) {
        std::string tg = "/usr/lib/t" + std::to_string(entries.size());
        at(tg.c_str(), p);
        if (FILE* f = fopen(p, "w")) fclose(f);
        at(g.c_str(), p);
        symlink(tg.c_str() + 9, p);
        at(tg.c_str(), want);
        entries.push_back({g, want});
      }
    }
    std::atomic<int> bad{0};
    std::vector<std::thread> workers;
    for (int t = 0; t < 4; ++t) {
      workers.emplace_back([&, t]() {
        char h[path::kMax];
        for (int iter = 0; iter < 4000; ++iter) {
          const Entry& e = entries[(iter + t) % entries.size()];
          struct stat st_local{};
          bool got_st = false;
          if (path::resolve_stat(e.guest.c_str(), true, h, &st_local, &got_st) != 0 || !got_st ||
              e.host != h) {
            bad.fetch_add(1, std::memory_order_relaxed);
            break;
          }
        }
      });
    }
    for (auto& w : workers) w.join();
    if (bad.load() != 0) {
      fprintf(stderr, "FAIL concurrent path cache collision stress (%d)\n", bad.load());
      ++failures;
    } else {
      printf("ok concurrent path cache collision stress\n");
    }

    // Cleanup temporary trees.
    darwin::g_macos_ssv = false;
    for (size_t i = 0; i < entries.size(); ++i) {
      unlink((std::string(root) + entries[i].guest).c_str());
      unlink((std::string(root) + "/usr/lib/t" + std::to_string(i)).c_str());
    }
    for (const char* f : {"/usr/lib/a", "/usr/lib/b", "/usr/lib/link",
                          "/usr/local/a", "/usr/local/b", "/usr/local/link"}) {
      at(f, p);
      unlink(p);
    }
    for (const char* d : {"/usr/lib", "/usr/local", "/usr",
                          "/System/Library/Caches", "/System/Library",
                          "/System/Volumes/Data", "/System/Volumes", "/System"}) {
      at(d, p);
      rmdir(p);
    }
  }

  // Host bind mounts (--mount / --mount-ro): forward resolution (including /.nofollow/),
  // reverse path::from_host, symlink confinement inside guest root, read-only guards,
  // and virtualized mobile ownership (501) for paths mounted under /private/var/mobile.
  {
    char ext[path::kMax];
    snprintf(ext, sizeof ext, "%s/pathtest-ext.XXXXXX", tmp);
    if (!mkdtemp(ext)) {
      perror("mkdtemp ext");
      ++failures;
    } else {
      char ext_real[path::kMax];
      const char* ext_canon = realpath(ext, ext_real) ? ext_real : ext;
      std::string ext_books = std::string(ext_canon) + "/Books";
      std::string ext_epub = ext_books + "/dune.epub";
      std::string ext_escape = std::string(ext_canon) + "/escape";
      std::string ext_rel = std::string(ext_canon) + "/rel";
      mkdir(ext_books.c_str(), 0755);
      if (FILE* f = fopen(ext_epub.c_str(), "w")) {
        fputs("epub-bytes", f);
        fclose(f);
      }
      chmod(ext_epub.c_str(), 0644);
      symlink("/dir/file", ext_escape.c_str());
      symlink("Books/dune.epub", ext_rel.c_str());

      const char* guest_dirs[] = {
          "/private",
          "/private/var",
          "/private/var/mobile",
          "/private/var/mobile/Containers",
          "/private/var/mobile/Containers/Shared",
          "/private/var/mobile/Containers/Shared/AppGroup",
          "/private/var/mobile/Containers/Shared/AppGroup/TEST-UUID",
          "/private/var/mobile/Containers/Shared/AppGroup/TEST-UUID/File Provider Storage",
          "/private/var/mobile/Containers/Shared/AppGroup/TEST-UUID/File Provider Storage/Android",
      };
      for (const char* gd : guest_dirs) {
        at(gd, p);
        mkdir(p, 0755);
      }
      const char* mount_guest =
          "/private/var/mobile/Containers/Shared/AppGroup/TEST-UUID/File Provider Storage/Android";

      // Validation checks.
      if (path::add_mount("/", ext_canon, true) ||
          path::add_mount("relative/path", ext_canon, true) ||
          path::add_mount("/private/../tmp", ext_canon, true) ||
          path::add_mount(mount_guest, "/", true)) {
        fprintf(stderr, "FAIL add_mount accepted invalid path\n");
        ++failures;
      }

      std::string mount_with_slash = std::string(mount_guest) + "/";
      if (!path::add_mount(mount_with_slash.c_str(), ext_canon, true)) {
        fprintf(stderr, "FAIL add_mount ro\n");
        ++failures;
      } else {
        // Forward resolution, including /.nofollow/ used by LocalStorageFileProvider.
        expect(mount_guest, 0, ext_canon);
        std::string epub_guest = std::string(mount_guest) + "/Books/dune.epub";
        expect(epub_guest.c_str(), 0, ext_epub.c_str());
        std::string nofollow_epub = std::string("/.nofollow") + epub_guest;
        expect(nofollow_epub.c_str(), 0, ext_epub.c_str());
        // Sibling sharing name prefix must NOT match the mount.
        std::string sibling = std::string(mount_guest) + "Extra";
        at(sibling.c_str(), want);
        expect(sibling.c_str(), 0, want);
        // ".." inside and crossing out of the mount point.
        std::string dotdot_in = std::string(mount_guest) + "/Books/../Books/dune.epub";
        expect(dotdot_in.c_str(), 0, ext_epub.c_str());
        std::string dotdot_out = std::string(mount_guest) + "/..";
        at("/private/var/mobile/Containers/Shared/AppGroup/TEST-UUID/File Provider Storage", want);
        expect(dotdot_out.c_str(), 0, want);
        // Absolute symlink inside mounted host tree stays confined to guest root.
        std::string escape_guest = std::string(mount_guest) + "/escape";
        at("/dir/file", want);
        expect(escape_guest.c_str(), 0, want);
        // /.nofollow/ still rejects symlinks inside the mounted tree.
        std::string nofollow_rel = std::string("/.nofollow") + mount_guest + "/rel";
        expect(nofollow_rel.c_str(), darwin::ELOOP_);

        // Reverse lookup path::from_host.
        char rev[path::kMax];
        if (!path::from_host(ext_canon, rev, sizeof rev) || strcmp(rev, mount_guest) != 0) {
          fprintf(stderr, "FAIL from_host mount root: %s\n", rev);
          ++failures;
        }
        if (!path::from_host(ext_epub.c_str(), rev, sizeof rev) || strcmp(rev, epub_guest.c_str()) != 0) {
          fprintf(stderr, "FAIL from_host epub: %s\n", rev);
          ++failures;
        }
        std::string bad_sibling_host = std::string(ext_canon) + "2/file";
        if (path::from_host(bad_sibling_host.c_str(), rev, sizeof rev)) {
          fprintf(stderr, "FAIL from_host matched sibling host prefix\n");
          ++failures;
        }
        at("/dir/file", p);
        if (!path::from_host(p, rev, sizeof rev) || strcmp(rev, "/dir/file") != 0) {
          fprintf(stderr, "FAIL from_host guest root file: %s\n", rev);
          ++failures;
        }

        // Read-only predicates, ownership (mobile 501), and mode write-bit stripping.
        if (!path::is_mounted_host(ext_epub.c_str()) ||
            !path::is_readonly_host(ext_epub.c_str()) ||
            !path::is_readonly_guest(epub_guest.c_str()) ||
            !path::is_mount_point_guest(mount_guest) ||
            !path::is_mount_point_host(ext_canon) ||
            path::is_mount_point_host(ext_epub.c_str()) ||
            !darwin::is_readonly_host_path(ext_epub.c_str()) ||
            !darwin::is_readonly_guest_path(epub_guest.c_str())) {
          fprintf(stderr, "FAIL ro mount predicates\n");
          ++failures;
        }
        if (darwin::set_guest_mode(ext_epub.c_str(), -1, 0600) != darwin::EROFS_ ||
            darwin::set_owner(ext_epub.c_str(), -1, 501, 501) != darwin::EROFS_ ||
            darwin::set_guest_flags(ext_epub.c_str(), -1, 0) != darwin::EROFS_) {
          fprintf(stderr, "FAIL ro mount write guards\n");
          ++failures;
        }
        struct stat st{};
        if (stat(ext_epub.c_str(), &st) != 0) {
          fprintf(stderr, "FAIL stat ext_epub\n");
          ++failures;
        } else {
          darwin::apply_guest_mode(st, ext_epub.c_str(), -1);
          if (st.st_uid != 501 || st.st_gid != 501 || (st.st_mode & 0777) != 0644) {
            fprintf(stderr, "FAIL ro mount apply_guest_mode uid=%u gid=%u mode=%o\n",
                    static_cast<unsigned>(st.st_uid), static_cast<unsigned>(st.st_gid),
                    static_cast<unsigned>(st.st_mode & 0777));
            ++failures;
          } else {
            printf("ok bind mount ro owner and mode\n");
          }
          // Group-only FUSE permissions (0060) are promoted to owner bits for mobile (501).
          struct stat fuse_st = st;
          fuse_st.st_mode = S_IFREG | 0060;
          darwin::apply_guest_mode(fuse_st, ext_epub.c_str(), -1);
          if (fuse_st.st_uid != 501 || (fuse_st.st_mode & 0777) != 0660) {
            fprintf(stderr, "FAIL fuse group-only mode promotion mode=%o\n",
                    static_cast<unsigned>(fuse_st.st_mode & 0777));
            ++failures;
          } else {
            printf("ok bind mount fuse group-only mode promotion\n");
          }
        }

        // Replacing same guest mount point as read-write flips read-only flags cleanly.
        if (!path::add_mount(mount_guest, ext_canon, false) ||
            path::is_readonly_host(ext_epub.c_str()) ||
            path::is_readonly_guest(epub_guest.c_str()) ||
            darwin::is_readonly_host_path(ext_epub.c_str())) {
          fprintf(stderr, "FAIL rw mount override\n");
          ++failures;
        } else if (stat(ext_epub.c_str(), &st) == 0) {
          darwin::apply_guest_mode(st, ext_epub.c_str(), -1);
          if (st.st_uid != 501 || st.st_gid != 501 || (st.st_mode & 0200) == 0) {
            fprintf(stderr, "FAIL rw mount apply_guest_mode uid=%u gid=%u mode=%o\n",
                    static_cast<unsigned>(st.st_uid), static_cast<unsigned>(st.st_gid),
                    static_cast<unsigned>(st.st_mode & 0777));
            ++failures;
          } else if (darwin::set_owner(ext_epub.c_str(), -1, 501, 501) != 0 ||
                     darwin::set_guest_flags(ext_epub.c_str(), -1, 0) != 0) {
            fprintf(stderr, "FAIL rw mount metadata no-op\n");
            ++failures;
          } else {
            printf("ok bind mount rw owner and mode\n");
          }
        }
      }

      path::clear_mounts();
      for (int idx = static_cast<int>(sizeof(guest_dirs) / sizeof(guest_dirs[0])) - 1; idx >= 0; --idx) {
        at(guest_dirs[idx], p);
        rmdir(p);
      }
      unlink(ext_rel.c_str());
      unlink(ext_escape.c_str());
      unlink(ext_epub.c_str());
      rmdir(ext_books.c_str());
      rmdir(ext_canon);
    }
  }

  // Clean up.
  at("/dir/file", p); unlink(p);
  at("/dir/sub", p); rmdir(p);
  at("/dir", p); rmdir(p);
  at("/link", p); unlink(p);
  at("/other", p); rmdir(p);
  rmdir(root);

  if (failures) {
    fprintf(stderr, "pathtest: %d failed\n", failures);
    return 1;
  }
  printf("pathtest: all ok\n");
  return 0;
}
