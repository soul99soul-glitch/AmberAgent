#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
set -eu
set -o pipefail
umask 077
models="$PREFIX/no_backup/tinyasr"
catalog="$PREFIX/local/bin/tinyasr-models.txt"
engine="$NATIVE_LIB_DIR/libtinyasr.so"
usage() {
    echo 'tinyasr models | download zh|en | [--lang zh|en|auto] [--json] FILE (or - for mono 16 kHz PCM16)' >&2
    exit 2
}
valid() {
    [ -f "$1" ] && [ "$(stat -c %s "$1")" = "$2" ] && [ "$(sha256sum "$1" | cut -d ' ' -f1)" = "$3" ]
}
ready() {
    { read -r base
      while read -r group name zipped hash size digest; do
          [ "$group" = common ] || [ "$group" = "$1" ] || continue
          if [ "$name" = tinypar.tpar ] && [ ! -e "$models/$name" ]; then continue; fi
          valid "$models/$name" "$size" "$digest" || return 1
      done
    } < "$catalog"
}
case "${1:-}" in
    models)
        for lang in zh en; do
            if ready "$lang"; then echo "$lang installed"; else echo "$lang not installed"; fi
        done
        exit 0 ;;
    download)
        case "${2:-}" in zh|en) ;; *) usage ;; esac
        mkdir -p "$models"
        tmp=$(mktemp -d "$models/.install.XXXXXX")
        trap 'rm -rf "$tmp"' EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
        { read -r base
          while read -r group name zipped hash size digest; do
              [ "$group" = common ] || [ "$group" = "$2" ] || continue
              valid "$models/$name" "$size" "$digest" && continue
              wget -O "$tmp/model.gz" "$base/$name.gz"
              valid "$tmp/model.gz" "$zipped" "$hash" || { echo "Invalid $name.gz" >&2; exit 1; }
              gzip -dc "$tmp/model.gz" > "$tmp/model"
              valid "$tmp/model" "$size" "$digest" || { echo "Invalid $name" >&2; exit 1; }
              mv -f "$tmp/model" "$models/$name"
          done
        } < "$catalog"
        echo "$2 installed"
        exit 0 ;;
esac
lang=auto
json=
while [ "$#" -gt 0 ]; do
    case "$1" in
        --lang) [ "$#" -ge 2 ] || usage; lang=$2; shift 2 ;;
        --json) json=--json; shift ;;
        *) break ;;
    esac
done
[ "$#" -eq 1 ] || usage
case "$lang" in
    zh|en) ready "$lang" || { echo "Run tinyasr download $lang" >&2; exit 1; } ;;
    auto)
        if ready zh; then
            ready en || lang=zh
        elif ready en; then
            lang=en
        else
            echo 'Run tinyasr download zh or tinyasr download en' >&2
            exit 1
        fi ;;
    *) usage ;;
esac
if [ "$1" = - ]; then exec "$engine" "$models" "$lang" $json; fi
command -v ffmpeg >/dev/null || { echo 'Install ffmpeg first: apk add ffmpeg' >&2; exit 1; }
ffmpeg -nostdin -v error -i "$1" -map 0:a:0 -ac 1 -ar 16000 -f s16le - | "$engine" "$models" "$lang" $json
