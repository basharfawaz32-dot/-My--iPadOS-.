#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Build BlueZ SBC (LGPL-2.1-or-later) from the pinned upstream release.
set -eu
out=$1
cc=$2
src=work/bt/sbc-2.1
if [ ! -s "$src/sbc/sbc.c" ]; then
  mkdir -p work/bt
  curl -fLsS https://www.kernel.org/pub/linux/bluetooth/sbc-2.1.tar.xz -o "$src.tar.xz"
  echo "426633cabd7c798236443516dfa8335b47e004b0ef37ff107e0c7ead3299fcc2  $src.tar.xz" | shasum -a 256 -c -
  tar -xJf "$src.tar.xz" -C work/bt
fi
mkdir -p "$out/assets/licenses" "$out/lib/arm64-v8a"
cp "$src/COPYING.LIB" "$out/assets/licenses/sbc.txt"
"$cc" -O2 -shared -fPIC -Wl,-z,max-page-size=16384 -Wl,--no-undefined -I "$src/sbc" \
  -o "$out/lib/arm64-v8a/libidroidsbc.so" app/jni/media_sbc.c "$src/sbc/sbc.c" "$src/sbc/sbc_primitives.c"
(cd "$out" && zip -q base.apk lib/arm64-v8a/libidroidsbc.so assets/licenses/sbc.txt)
