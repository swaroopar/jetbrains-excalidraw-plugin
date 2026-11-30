#!/usr/bin/env bash
# Model-check every TLA+ spec in this folder with TLC.
#
# Each property is checked on its own, once against the code as it is today
# (Fixed = FALSE) and once against the proposed fix (Fixed = TRUE), so every
# violation maps to exactly one property.
#
# Needs Java 11+ and tla2tools.jar (https://github.com/tlaplus/tlaplus/releases).
# Set TLA2TOOLS to the jar path, default: ~/.cache/tla/tla2tools.jar
#
# Usage: specs/tla/check.sh            # all models
#        specs/tla/check.sh CloseFlush # one model
set -uo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
JAR="${TLA2TOOLS:-$HOME/.cache/tla/tla2tools.jar}"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# model | constants | kind:property ...   (kind: INVARIANT or PROPERTY)
CHECKS=(
  "PngAutosave|MaxEdits = 3|INVARIANT:TypeOK INVARIANT:NeverWriteStale INVARIANT:QuiescentSaved INVARIANT:ModifiedHonest PROPERTY:NoRollback PROPERTY:EventuallyExtracted"
  "CloseFlush|MaxEdits = 3|INVARIANT:TypeOK INVARIANT:NoLossOnClose"
  "ExternalChange||INVARIANT:ExternalKept INVARIANT:UserKept"
  "LoadRace|MaxEdits = 2|INVARIANT:OriginalKept"
  "ExportSlot||INVARIANT:RightContent INVARIANT:AllWritten"
  "ThemeSync|MaxLafChanges = 2|INVARIANT:TypeOK PROPERTY:EventuallyInSync"
)

fail=0
printf '%-15s %-20s %-8s %s\n' MODEL PROPERTY FIXED RESULT
for entry in "${CHECKS[@]}"; do
  IFS='|' read -r model consts props <<<"$entry"
  [[ $# -gt 0 && "$1" != "$model" ]] && continue
  for fixed in FALSE TRUE; do
    for kp in $props; do
      kind="${kp%%:*}"; prop="${kp#*:}"
      run="$WORK/$model-$prop-$fixed"; mkdir -p "$run"
      cp "$DIR/$model.tla" "$run/"
      {
        echo "SPECIFICATION Spec"
        echo "CONSTANTS Fixed = $fixed"
        [[ -n "$consts" ]] && echo "CONSTANTS $consts"
        echo "$kind $prop"
      } >"$run/$model.cfg"
      out="$(cd "$run" && java -XX:+UseParallelGC -cp "$JAR" tlc2.TLC \
              -deadlock -workers auto -cleanup "$model.tla" 2>&1)"
      if grep -q "No error has been found" <<<"$out"; then
        res="PASS"
      elif grep -qE "violated" <<<"$out"; then
        res="VIOLATED"
        [[ "$fixed" == TRUE ]] && fail=1
        echo "$out" >"$DIR/trace-$model-$prop.txt"
      else
        res="ERROR"; fail=1
        echo "$out" >"$DIR/trace-$model-$prop-error.txt"
      fi
      printf '%-15s %-20s %-8s %s\n' "$model" "$prop" "$fixed" "$res"
    done
  done
done
# exit 1 if a *fixed* design violates a property or TLC errored
exit $fail
