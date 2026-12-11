#!/bin/bash
# Copies one test module's flow output into the folder the Widgetizer testing hub reads, and writes its index.json.
#
#   eo-ui-flows-collect.sh <test output dir> <hub dir> <folder>
#
# The test output dir is the module's build/outputs/managed_device_android_test_additional_output/debug/ciDevice.
# The result is <hub dir>/<folder>/flows/ with the flows.*.json files, settings.json, the <folder>.state.*.png
# screenshots and index.json ({prefix, settings, files}), the same layout as Widgetizer's src/assets/testing-hub.
# A failed test leaves FAILED-<TestClass>.<method>.png in the test output dir. These go to <hub dir>/<folder>/failures/
# and index.json lists them under the optional key "failures", as paths relative to flows/ ("../failures/<name>").
# Without failures, index.json has no "failures" key.
set -euo pipefail

out="$1"
hub="$2"
folder="$3"
dest="$hub/$folder/flows"
failDest="$hub/$folder/failures"

# index.json is written with printf, so every name in it must be JSON-safe. Allow only plain file-name characters.
safe() { [[ "$1" =~ ^[A-Za-z0-9._-]+$ ]] || { echo "Unsafe name for index.json: $1" >&2; exit 1; }; }
safe "$folder"

shopt -s nullglob
flows=("$out"/flows.*.json)
pngs=("$out/$folder".state.*.png)
fails=("$out"/FAILED-*.png)
if [ ${#flows[@]} -eq 0 ]; then
    echo "No flows in $out"
    exit 1
fi
for f in "${flows[@]}" ${fails[@]+"${fails[@]}"}; do safe "$(basename "$f")"; done
mkdir -p "$dest"
cp "${flows[@]}" "$dest/"
[ ${#pngs[@]} -gt 0 ] && cp "${pngs[@]}" "$dest/"
[ -f "$out/settings.json" ] && cp "$out/settings.json" "$dest/"
if [ ${#fails[@]} -gt 0 ]; then
    mkdir -p "$failDest"
    cp "${fails[@]}" "$failDest/"
fi

{
    printf '{\n "prefix": "%s",\n' "$folder"
    [ -f "$dest/settings.json" ] && printf ' "settings": "settings.json",\n'
    printf ' "files": [\n'
    first=1
    for f in "${flows[@]}"; do
        name=$(basename "$f")
        [ $first -eq 1 ] || printf ',\n'
        printf '  "%s"' "$name"
        first=0
    done
    printf '\n ]'
    if [ ${#fails[@]} -gt 0 ]; then
        printf ',\n "failures": [\n'
        first=1
        for f in "${fails[@]}"; do
            [ $first -eq 1 ] || printf ',\n'
            printf '  "../failures/%s"' "$(basename "$f")"
            first=0
        done
        printf '\n ]'
    fi
    printf '\n}\n'
} > "$dest/index.json"

echo "$folder: ${#flows[@]} flow files, ${#pngs[@]} screenshots, ${#fails[@]} failure screenshots"
