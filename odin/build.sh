#!/bin/sh
# Builds a package of this directory into build/: `build.sh <package> <output> [odin flags]`. It adds where libpq is, which
# Homebrew leaves out of the linker's path: LIBPQ_DIR if set, or Homebrew's.
set -e
cd "$(dirname "$0")"
package=$1 output=$2
shift 2
for lib in /opt/homebrew/opt/libpq/lib /usr/local/opt/libpq/lib; do
  if [ -z "$LIBPQ_DIR" ] && [ -d "$lib" ]; then
    LIBPQ_DIR=$lib
  fi
done
mkdir -p build
exec mise x -- odin build "$package" -out:"build/$output" -vet -strict-style -warnings-as-errors \
  ${LIBPQ_DIR:+-extra-linker-flags:"-L$LIBPQ_DIR"} "$@"
