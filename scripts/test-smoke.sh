#!/usr/bin/env bash
set -euo pipefail
unset CDPATH

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)

case $# in
  0)
    cd "$root"
    sbt 'Debian / packageBin'
    exec "$root/smoke/run" "$root/target/podcasts-rss_1.0_all.deb"
    ;;
  1)
    exec "$root/smoke/run" "$1"
    ;;
  *)
    echo "Usage: scripts/test-smoke.sh [PACKAGE.deb]" >&2
    exit 2
    ;;
esac
